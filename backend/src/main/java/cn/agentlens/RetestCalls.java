package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import java.net.http.HttpTimeoutException;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import static cn.agentlens.Json.*;

/** Both single and batch calls fetch answers only. A reviewer signs off each retest separately. */
@Component
class RetestCalls {
    private static final String KIND = "failure_case_call";
    static final String BATCH = "failure_case_batch";
    private final TransactionTemplate tx;
    private final Store store;
    private final AgentClient client;
    private final FailureVerificationService verification;
    private final ExecutorService pool = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(8), Thread.ofPlatform().name("retest-", 0).factory());

    RetestCalls(Store store, AgentClient client, TransactionTemplate tx, FailureVerificationService verification) {
        this.store = store; this.client = client; this.tx = tx;
        this.verification = verification;
    }

    @PostConstruct void recover() {
        // Single-instance deployment: never replay a possibly completed external request.
        for (ObjectNode call : store.all(KIND)) {
            if (Set.of("QUEUED", "RUNNING").contains(str(call, "status"))) {
                fail(call, "INTERRUPTED");
                store.save(call.put("finished_at", now()));
            }
        }
    }
    @PreDestroy void stop() { pool.shutdownNow(); }

    ObjectNode get(ObjectNode record, String id, Authentication auth) {
        ObjectNode call = store.get(id, KIND);
        check(str(call, "project_id").equals(str(record, "project_id"))
                && str(call, "failure_case_id").equals(str(record, "id"))
                && str(call, "created_by").equals(auth.getName()), 404, "NOT_FOUND", "未找到本案例的调用记录");
        return call;
    }

    private ObjectNode inputFor(ObjectNode record) {
        String project = str(record, "project_id");
        ObjectNode input = obj("case_id", str(record, "id"), "input", str(record, "input"));
        if (record.hasNonNull("source_result_id")) {
            ObjectNode result = store.get(str(record, "source_result_id"), "result");
            check(project.equals(str(result, "project_id")), 409, "INVALID_SOURCE", "来源结果与案例项目不一致");
            var original = result.path("case");
            if (original.hasNonNull("case_id")) input.set("case_id", original.get("case_id"));
            for (String field : Set.of("context", "demo_index")) if (original.has(field)) input.set(field, original.get(field));
        }
        return input;
    }

    private ObjectNode queued(ObjectNode record, ObjectNode agent, JsonNode request, String user) {
        var call = obj("failure_case_id", str(record, "id"),
            "agent_id", str(agent, "id"), "agent_name", str(agent, "name"), "created_by", user,
            "source", AgentClient.source(agent), "status", "QUEUED", "purpose", "RETEST");
        if (LocalQwen.isLocal(agent)) call.set("requested_model", agent.get("model"));
        verification.capture(call, record, agent, request);
        return store.insert(KIND, str(record, "project_id"), call);
    }

    ObjectNode start(ObjectNode record, ObjectNode agent, JsonNode request, String user, int port) {
        var input = inputFor(record);
        var call = tx.execute(status -> queued(record, agent, request, user));
        submit(List.of(call), List.of(input), agent, port);
        return call;
    }

    ObjectNode startBatch(List<ObjectNode> records, ObjectNode agent, JsonNode items, String user, int port, String key) {
        String project = str(agent, "project_id");
        String batchId = "batch-" + hash(obj("project", project, "user", user, "key", key));
        List<String> ids = records.stream().map(r -> str(r, "id")).toList();
        String signature = hash(items);
        var previous = store.find(batchId);
        if (previous.isPresent()) {
            ObjectNode batch = previous.get();
            boolean sameItems = batch.hasNonNull("items_hash") ? signature.equals(str(batch, "items_hash"))
                : items.findValues("round_id").stream().allMatch(JsonNode::isNull);
            check(batch.path("case_ids").equals(M.valueToTree(ids)) && batch.path("agent_id").equals(agent.path("id"))
                    && sameItems,
                409, "IDEMPOTENCY_CONFLICT", "本次请求已提交，请查看原批次");
            return batch;
        }
        // Resolve every source before queuing anything. No Agent is called until the transaction commits.
        var inputs = records.stream().map(this::inputFor).toList();
        var calls = new ArrayList<ObjectNode>();
        ObjectNode batch = tx.execute(status -> {
            for (int i = 0; i < records.size(); i++) calls.add(queued(records.get(i), agent, items.get(i), user));
            return store.insert(BATCH, project, obj("id", batchId, "created_by", user,
                "agent_id", str(agent, "id"), "agent_name", str(agent, "name"), "case_ids", ids, "items_hash", signature,
                "call_ids", calls.stream().map(call -> str(call, "id")).toList()));
        });
        submit(calls, inputs, agent, port);
        return batch;
    }

    List<ObjectNode> batches(String project, String user) {
        var batches = store.list(BATCH, project);
        Collections.reverse(batches);
        return batches.stream().filter(b -> user.equals(str(b, "created_by")))
            .map(b -> obj("id", str(b,"id"), "agent_name", str(b,"agent_name"), "created_at", str(b,"created_at"),
                "total", b.path("case_ids").size())).toList();
    }

    ObjectNode batch(ObjectNode batch) {
        var items = batch.putArray("items");
        for (var callId : batch.path("call_ids")) {
            var call = store.get(callId.asText(), KIND);
            store.find(reviewId(call)).ifPresent(review -> call.put("verdict", str(review, "verdict")));
            items.add(call);
        }
        return batch;
    }

    static String reviewId(ObjectNode call) { return "retest-" + str(call, "id"); }

    // One queue slot per batch, regardless of size. A call error is local to its item.
    private void submit(List<ObjectNode> calls, List<ObjectNode> inputs, ObjectNode agent, int port) {
        try {
            pool.execute(() -> {
                for (int i = 0; i < calls.size() && !Thread.currentThread().isInterrupted(); i++) {
                    execute(calls.get(i).deepCopy(), agent, inputs.get(i), port);
                }
            });
        } catch (RejectedExecutionException full) {
            for (var call : calls) {
                fail(call, "BUSY");
                store.save(call.put("finished_at", now()));
            }
            throw new ApiError(503, "BUSY", "复测队列已满，请稍后重试");
        }
    }

    private void execute(ObjectNode call, ObjectNode agent, ObjectNode input, int port) {
        store.save(call.put("status", "RUNNING").put("started_at", now()));
        long start = System.nanoTime();
        try {
            ObjectNode response = client.call(agent, input, str(call, "id"), port);
            attach(call,agent,response);
            String output = str(response, "output");
            if (output.isBlank()) fail(call, "EMPTY_OUTPUT");
            else if (output.length() > 10000) fail(call, "OUTPUT_TOO_LONG");
            else call.put("status", "SUCCEEDED").put("actual_output", output);
        } catch (HttpTimeoutException timeout) { fail(call, "TIMEOUT"); }
        catch (AgentClient.CallFailure failure) { attach(call,agent,failure.metadata); fail(call, failure.code); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); fail(call, "INTERRUPTED"); }
        catch (Exception failure) { fail(call, "CONNECTION_OR_PROTOCOL_ERROR"); }
        AgentUsage.price(call,agent);
        call.put("duration_ms", (System.nanoTime() - start) / 1_000_000).put("finished_at", now());
        store.save(call);
    }

    private static void attach(ObjectNode call, JsonNode agent, JsonNode response) {
        AgentUsage.attach(call,response);
        if (CustomerService.enabled(agent)) {
            call.set("trace",response.get("trace"));
            call.put("trace_complete",response.path("trace_complete").asBoolean());
        }
    }

    private void fail(ObjectNode call, String code) {
        call.put("status", "CALL_ERROR").put("error_code", code).put("advice", AgentClient.advice(code));
    }
}
