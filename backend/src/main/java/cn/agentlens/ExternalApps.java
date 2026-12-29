package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Set;
import java.util.function.BooleanSupplier;
import static cn.agentlens.AgentClient.CallFailure;
import static cn.agentlens.Json.*;

/** One invocation per question. No conversation, counters or deadlines shared between attempts. */
final class ExternalApps {
    private final AgentTransport transport;
    private final JsonNode config;
    private final String secret;
    private final BooleanSupplier cancelled;
    private final long deadline;
    private final ObjectNode meta;

    ExternalApps(AgentTransport transport, JsonNode config, String secret, BooleanSupplier cancelled) {
        this.transport = transport;
        this.config = config;
        this.secret = secret;
        this.cancelled = cancelled;
        this.deadline = System.nanoTime()+Duration.ofSeconds(config.path("timeout_seconds").asInt(60)).toNanos();
        this.meta = obj("source",AgentClient.source(config),"trace",arr(),"trace_complete",false);
    }

    private long remaining() throws CallFailure {
        if (cancelled.getAsBoolean()) throw new CallFailure("USER_CANCELLED",false);
        long left = deadline-System.nanoTime();
        if (left<=0) throw new CallFailure("TIMEOUT",false);
        return left;
    }

    private JsonNode exchange(String suffix, ObjectNode body) throws CallFailure, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create(str(config,"endpoint")+suffix))
            .timeout(Duration.ofNanos(remaining())).header("Authorization","Bearer "+secret);
        if (body != null) builder.header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        var reply = transport.send(builder.build(),cancelled);
        if (!reply.ok()) throw ChatCompletions.failure(reply);
        return reply.checked(secret);
    }

    ObjectNode answer(String question) throws CallFailure, InterruptedException {
        try {
            JsonNode text = "COZE".equals(str(config,"adapter")) ? coze(question) : dify(question);
            remaining();
            if (text == null || text.isNull() || text.isMissingNode() || text.isTextual() && text.asText().isBlank())
                throw new CallFailure("EMPTY_OUTPUT",false);
            if (!text.isTextual()) throw new CallFailure("INVALID_RESPONSE",false);
            return meta.put("output",text.textValue());
        } catch (CallFailure e) {
            e.metadata.setAll(meta);
            throw e;
        }
    }

    private JsonNode dify(String question) throws CallFailure, InterruptedException {
        boolean workflow = "DIFY_WORKFLOW".equals(str(config,"adapter"));
        var inputs = obj();
        if (config.has("inputs")) inputs.setAll((ObjectNode)config.get("inputs"));
        if (config.has("input_variable")) inputs.put(str(config,"input_variable"),question);
        var body = obj("user",config.get("user_id"),"response_mode","blocking","inputs",inputs);
        if (!workflow) body.put("query",question);
        var root = exchange("",body);
        if ("error".equals(str(root,"event")) || root.hasNonNull("error") || root.hasNonNull("code"))
            throw new CallFailure("DIFY_ERROR",false);
        var data = workflow ? root.path("data") : root;
        var metadata = data.path("metadata");
        var usage = AgentUsage.tokens(metadata.path("usage"),"prompt_tokens","completion_tokens");
        if (workflow) {
            var totals = AgentUsage.tokens(data,"input_tokens","output_tokens");
            if (usage == null) usage = totals;
            else if (totals != null) usage.setAll(totals);
        }
        meta.set("usage",usage);
        var resources = metadata.path("retriever_resources");
        if (resources.isArray()) {
            var ids = arr();
            var seen = new java.util.HashSet<String>();
            for (var resource:resources) {
                String id = str(resource,"dataset_id");
                if (id.matches("[A-Za-z0-9_-]{1,100}") && seen.add(id) && ids.size()<20) ids.add(id);
            }
            meta.put("retrieval_count",resources.size()).set("retrieval_dataset_ids",ids);
        }
        if (workflow) {
            String status = str(data,"status");
            if (status.isEmpty()) throw new CallFailure("INVALID_RESPONSE",false);
            if (!"succeeded".equals(status) || (data.hasNonNull("error")
                    && (!data.path("error").isTextual() || !str(data,"error").isBlank())))
                throw new CallFailure(switch (status) {
                    case "paused" -> "REQUIRES_ACTION";
                    case "stopped","cancelled" -> "CANCELLED";
                    default -> "WORKFLOW_FAILED";
                },false);
            data = data.path("outputs");
        }
        return FieldMapping.get(data,str(config,"output_path"));
    }

    private JsonNode cozeData(String suffix, ObjectNode body) throws CallFailure, InterruptedException {
        var root = exchange(suffix,body);
        var code = root.path("code");
        if (!code.isIntegralNumber()) throw new CallFailure("INVALID_RESPONSE",false);
        if (!"0".equals(code.asText())) throw new CallFailure("COZE_ERROR",false);
        return root.path("data");
    }

    private String identifier(JsonNode data,String field) throws CallFailure {
        String id = str(data,field);
        if (!id.matches("[a-zA-Z0-9_-]{1,100}")) throw new CallFailure("INVALID_RESPONSE",false);
        return id;
    }

    private JsonNode coze(String question) throws CallFailure, InterruptedException {
        var msg = obj("role","user","content_type","text","content",question);
        var data = cozeData("",obj("bot_id",config.get("bot_id"),"user_id",config.get("user_id"),
            "stream",false,"auto_save_history",true,"additional_messages",arr().add(msg)));
        String chat = identifier(data,"id"), conversation = identifier(data,"conversation_id");
        String query = "?conversation_id="+conversation+"&chat_id="+chat;
        meta.put("provider_request_id",chat).put("poll_count",0);
        int polls = 0;
        while (true) {
            if (!data.isObject() || (data.has("id") && !chat.equals(str(data,"id")))
                || (data.has("conversation_id") && !conversation.equals(str(data,"conversation_id")))
                || (data.has("bot_id") && !str(config,"bot_id").equals(str(data,"bot_id"))))
                throw new CallFailure("INVALID_RESPONSE",false);
            String status = str(data,"status");
            if (!Set.of("created","queued","in_progress").contains(status)) {
                var counts = data.path("usage");
                meta.set("usage",AgentUsage.tokens(obj("total_tokens",counts.get("token_count"),
                    "input",counts.get("input_count"),"output",counts.get("output_count")),"input","output"));
                if ("completed".equals(status)) break;
                throw new CallFailure(switch (status) {
                    case "requires_action" -> "REQUIRES_ACTION";
                    case "canceled","cancelled" -> "CANCELLED";
                    case "failed" -> "COZE_FAILED";
                    case "expired" -> "TIMEOUT";
                    default -> "INVALID_RESPONSE";
                },false);
            }
            if (polls>=60) throw new CallFailure("POLL_LIMIT",false);
            long waitUntil = System.nanoTime()+Math.min(remaining(),Math.min(1000,250L*(polls+1))*1_000_000L);
            while (System.nanoTime()<waitUntil) {
                remaining();
                Thread.sleep(Duration.ofNanos(Math.max(0,Math.min(100_000_000L,waitUntil-System.nanoTime()))));
            }
            remaining();
            meta.put("poll_count",++polls);
            data = cozeData("/retrieve"+query,null);
        }
        var messages = cozeData("/message/list"+query,null);
        if (!messages.isArray()) throw new CallFailure("INVALID_RESPONSE",false);
        JsonNode answer = null;
        for (var m:messages) {
            if ("assistant".equals(str(m,"role")) && "answer".equals(str(m,"type"))
                    && "text".equals(str(m,"content_type"))
                    && (!m.has("chat_id") || chat.equals(str(m,"chat_id")))
                    && (!m.has("conversation_id") || conversation.equals(str(m,"conversation_id"))))
                answer = m.get("content");
        }
        return answer;
    }
}
