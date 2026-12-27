package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import static cn.agentlens.Json.*;

/** Manual cases and snapshots of failed evaluation results. */
@RestController
@RequestMapping("/api/v1/failure-cases")
public class FailureCaseApi {
    private static final String KIND = "failure_case";
    private static final String RETEST_KIND = "failure_case_retest";
    private static final String RETEST_SUGGESTION = "retest_suggestion";
    private final Platform platform;
    private final RetestCalls calls;
    private static final String REASON_DRAFT = "failure_reason_draft";
    private final FailureReasonAssistant assistant;
    private final FailureVerificationService verification;
    private final FailureTrackingService tracking;
    public FailureCaseApi(Platform platform, RetestCalls calls, FailureReasonAssistant assistant, FailureVerificationService verification,
            FailureTrackingService tracking) {
        this.platform = platform; this.calls = calls; this.assistant = assistant;
        this.verification = verification;
        this.tracking = tracking;
    }

    @PostMapping
    public ResponseEntity<ObjectNode> create(@RequestBody JsonNode body, Authentication auth) {
        String project = text(body, "project_id", "项目", 100);
        platform.project(project, auth, "ADMIN", "DEVELOPER", "REVIEWER");
        ObjectNode record = obj(
            "title", text(body, "title", "案例标题", 200),
            "input", text(body, "input", "输入内容", 10000),
            "actual_answer", text(body, "actual_answer", "失败时的实际回答", 10000),
            "failure_reason", optionalText(body, "failure_reason", "失败原因", 10000),
            "pass_criteria", optionalText(body, "pass_criteria", "通过标准", 10000),
            "source_type", "MANUAL", "source_run_id", null, "source_result_id", null,
            "reference_answer", text(body, "reference_answer", "参考答案", 10000),
            "status", "CONFIRMED", "created_by", auth.getName(), "updated_at", now());
        platform.store.insert(KIND, project, record);
        return ResponseEntity.created(URI.create("/api/v1/failure-cases/" + str(record, "id"))).body(record);
    }

    @PostMapping("/from-result")
    public ResponseEntity<ObjectNode> fromResult(@RequestBody JsonNode body, Authentication auth) {
        String requestedId = text(body, "result_id", "评测结果 ID", 100);
        ObjectNode result = platform.access(requestedId, "result", auth, "ADMIN", "DEVELOPER", "REVIEWER");
        String project = str(result, "project_id");
        String resultId = str(result, "id");
        ObjectNode run = platform.store.get(str(result, "run_id"), "run");
        check(project.equals(str(run, "project_id")), 409, "INVALID_SOURCE", "评测批次与结果的项目不一致");

        JsonNode score = result.path("score");
        check("SUCCEEDED".equals(str(result, "status")) && "SCORED".equals(str(score, "state"))
                && score.path("passed").isBoolean() && !score.path("passed").booleanValue()
                && result.path("output").isTextual() && !str(result, "output").isBlank(),
            409, "NOT_FAILED", "只能收录已取得回答且判定失败的评测结果");
        JsonNode snapshot = result.path("case");
        String input = text(snapshot, "input", "输入内容", 10000);
        String title = input.strip().replaceAll("\\s+", " ");
        if (title.codePointCount(0, title.length()) > 50) title = title.substring(0, title.offsetByCodePoints(0, 50)) + "…";
        String reference = snapshot.path("reference").textValue();
        String reason = score.path("reason").textValue();
        // The documents primary key enforces one import per project/result even for concurrent requests.
        String caseId = KIND + "-" + hash(obj("project_id", project, "result_id", resultId));
        ObjectNode record = obj("id", caseId, "title", title, "input", input,
            "actual_answer", str(result, "output"), "failure_reason", reason == null || reason.isBlank() ? null : reason,
            "reference_answer", reference == null || reference.isBlank() ? null : reference,
            "pass_criteria", null,
            "source_type", "EVALUATION_IMPORT", "source_run_id", str(run, "id"), "source_result_id", resultId,
            "status", "PENDING_CONFIRMATION", "created_by", auth.getName(), "updated_at", now());
        try {
            platform.store.insert(KIND, project, record);
        } catch (DuplicateKeyException duplicate) {
            throw new ApiError(409, "ALREADY_IMPORTED", "该评测结果已收录，请在失败案例库中查看");
        }
        return ResponseEntity.created(URI.create("/api/v1/failure-cases/" + caseId)).body(record);
    }

    @GetMapping
    public List<ObjectNode> list(@RequestParam("project_id") String project, Authentication auth) {
        platform.project(project, auth);
        List<ObjectNode> records = platform.store.list(KIND, project);
        var targets = verification.targets(project);
        Collections.reverse(records);
        return records.stream().map(record -> obj("id", str(record, "id"), "title", str(record, "title"),
            "created_at", str(record, "created_at"), "status", str(record, "status"),
            "updated_at", record.get("updated_at"), "retest_blocker", retestBlocker(record),
            "source_type", record.get("source_type"), "verification_target", targets.get(str(record, "id")))).toList();
    }

    @GetMapping("/{id}")
    public ObjectNode detail(@PathVariable String id, Authentication auth) {
        return platform.access(id, KIND, auth);
    }

    @GetMapping("/{id}/reason-assistant")
    public ObjectNode reasonMode(@PathVariable String id, Authentication auth) {
        platform.access(id, KIND, auth, "ADMIN", "DEVELOPER", "REVIEWER");
        return obj("mode", assistant.mode());
    }

    @PostMapping("/{id}/reason-drafts")
    public ResponseEntity<ObjectNode> draftReason(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
        ObjectNode record = platform.access(id, KIND, auth, "ADMIN", "DEVELOPER", "REVIEWER");
        requireCurrentCase(record, body);
        check("CONFIRMED".equals(str(record, "status")) && !str(record, "reference_answer").isBlank(),
            409, "REFERENCE_UNCONFIRMED", "请先确认参考答案");
        check(!str(record, "actual_answer").isBlank(), 409, "MISSING_OUTPUT", "缺少原始回答，无法起草失败原因");
        // The model may take seconds. Do not hold the case-edit lock across this request.
        var state = tracking.current(record);
        var input = record.deepCopy();
        if ("AI".equals(assistant.mode())) addTraceSummary(input);
        ObjectNode draft = assistant.draft(input).put("created_by", auth.getName())
            .put("tracking_revision", state.path("revision").asLong());
        draft.set("current_category", state.get("category"));
        draft.set("current_tags", state.get("scenario_tags"));
        requireCurrentCase(platform.access(id, KIND, auth, "ADMIN", "DEVELOPER", "REVIEWER"), draft);
        platform.store.insert(REASON_DRAFT, str(record, "project_id"), draft);
        return ResponseEntity.status(201).body(draft);
    }

    // A trace belongs to the imported result only. Never forward arguments, outputs or credentials.
    private void addTraceSummary(ObjectNode input) {
        if (!input.hasNonNull("source_result_id")) return;
        var result = platform.store.find(str(input, "source_result_id")).orElse(null);
        if (result == null || !"result".equals(str(result, "kind")) || !input.get("project_id").equals(result.get("project_id"))
                || !result.path("trace_complete").asBoolean() || !result.path("trace").isArray()) return;
        var failures = new ArrayList<String>();
        for (var step : result.path("trace")) {
            String type = str(step, "type"), status = str(step, "status").toUpperCase(Locale.ROOT);
            if (Set.of("tool", "retrieval").contains(type) && Set.of("ERROR", "FAIL", "FAILED", "TIMEOUT").contains(status))
                failures.add(type + " " + status);
            if (failures.size() == 6) break;
        }
        if (!failures.isEmpty()) input.put("trace", String.join("\n", failures));
    }

    @PostMapping("/{id}/reason-drafts/{draftId}/confirm")
    @Transactional
    public synchronized ObjectNode confirmReason(@PathVariable String id, @PathVariable String draftId,
            @RequestBody JsonNode body, Authentication auth) {
        ObjectNode record = lockedCase(id, auth);
        ObjectNode draft = platform.store.get(draftId, REASON_DRAFT);
        check(str(record,"id").equals(str(draft,"failure_case_id")) && str(record,"project_id").equals(str(draft,"project_id"))
            && auth.getName().equals(str(draft,"created_by")), 404, "NOT_FOUND", "未找到本案例的草稿");
        requireCurrentCase(record, draft);
        String reason = text(body, "failure_reason", "确认后的失败原因", 10000);
        String confirmed = now();
        var review = obj("draft_id", str(draft,"id"), "source", draft.get("source"), "model", draft.get("model"),
            "edited", !reason.equals(str(draft,"draft")), "confirmed_by", auth.getName(), "confirmed_at", confirmed,
            "original_draft", draft.get("draft"), "suggested_category", draft.get("category"), "suggested_tags", draft.get("scenario_tags"),
            "evidence", draft.get("evidence"), "checks", draft.get("checks"));
        tracking.confirmClassification(record, draft, body, review, auth.getName());
        record.put("failure_reason", reason).put("updated_at", confirmed);
        record.set("reason_review", review);
        // Retain this review even when a later manual edit supersedes the visible reason.
        draft.set("confirmation", obj("failure_reason", reason, "confirmed_by", auth.getName(), "confirmed_at", confirmed,
            "category", review.get("confirmed_category"), "scenario_tags", review.get("confirmed_tags"),
            "classification_reviewed", body.has("category")));
        platform.store.save(draft);
        platform.store.save(record);
        return record;
    }

    private static void requireCurrentCase(ObjectNode record, JsonNode body) {
        String version = text(body, "case_updated_at", "案例更新时间", 100);
        check(version.equals(str(record, "updated_at")), 409, "CASE_CHANGED", "案例已更新，请重新打开详情并核对后再操作");
    }

    private ObjectNode lockedCase(String id, Authentication auth) {
        var record = platform.store.getForUpdate(id, KIND);
        platform.project(str(record, "project_id"), auth, "ADMIN", "DEVELOPER", "REVIEWER");
        return record;
    }

    @PutMapping("/{id}")
    @Transactional
    public synchronized ObjectNode update(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
        ObjectNode record = lockedCase(id, auth);
        var previous = record.deepCopy();
        if (body.has("case_updated_at")) requireCurrentCase(record, body);
        String reason = optionalText(body, "failure_reason", "失败原因", 10000);
        if (!Objects.equals(reason, record.path("failure_reason").textValue())) record.remove("reason_review");
        String reference = text(body, "reference_answer", "参考答案", 10000);
        // Older clients omit this field. Only an explicit blank or null clears it.
        if (body.has("pass_criteria")) {
            record.put("pass_criteria", optionalText(body, "pass_criteria", "通过标准", 10000));
        }
        if ("PENDING_CONFIRMATION".equals(str(record, "status")) && body.path("confirm_reference").isBoolean()
                && body.path("confirm_reference").booleanValue()) {
            record.put("status", "CONFIRMED");
        }
        record.put("failure_reason", reason).put("reference_answer", reference).put("updated_at", now());
        platform.store.save(record);
        verification.onEdit(record, previous, auth.getName());
        return record;
    }

    private ObjectNode validatedCall(ObjectNode record, JsonNode body, Authentication auth, String output) {
        if (!body.hasNonNull("call_id")) return null;
        var call = calls.get(record, text(body, "call_id", "调用编号", 100), auth);
        check("SUCCEEDED".equals(str(call, "status")) && str(call, "actual_output").equals(output),
            400, "OUTPUT_MISMATCH", "请核对自动获取的原始回答");
        check(platform.store.find(RetestCalls.reviewId(call)).isEmpty(), 409, "ALREADY_REVIEWED", "这条回答已判定，请查看复测历史");
        return call;
    }

    private static String answerHash(String output, ObjectNode call) {
        return hash(obj("actual_output", output, "call_id", call == null ? null : call.get("id")));
    }

    @PostMapping("/{id}/retest-suggestions")
    public ResponseEntity<ObjectNode> suggestRetest(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
        var record = platform.access(id, KIND, auth, "ADMIN", "DEVELOPER", "REVIEWER");
        validateRetest(record, body);
        String output = text(body, "actual_output", "本次实际输出", 10000);
        var call = validatedCall(record, body, auth, output);
        // Inference runs outside the edit lock. Recheck the evidence before returning a suggestion.
        var suggestion = assistant.suggestRetest(record, output);
        synchronized (this) {
            var current = platform.access(id, KIND, auth, "ADMIN", "DEVELOPER", "REVIEWER");
            requireCurrentCase(current, body);
            if (call != null) validatedCall(current, body, auth, output);
            suggestion.put("failure_case_id", id).put("case_updated_at", str(record, "updated_at"))
                .put("created_by", auth.getName()).put("answer_hash", answerHash(output, call));
            if (body.hasNonNull("round_id")) suggestion.set("round_id", body.get("round_id"));
            platform.store.insert(RETEST_SUGGESTION, str(record, "project_id"), suggestion);
        }
        return ResponseEntity.status(201).body(suggestion.retain("id", "model", "verdict", "reason", "created_at"));
    }

    // Share the case edit lock so the saved snapshots match the version the reviewer saw.
    @PostMapping("/{id}/retests")
    @Transactional
    public synchronized ResponseEntity<ObjectNode> addRetest(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
        ObjectNode record = lockedCase(id, auth);
        ObjectNode retest = obj("failure_case_id", id, "created_by", auth.getName());
        var saved = verification.replayOrIdentify(record, body, retest);
        if (saved != null) return ResponseEntity.ok(saved);
        validateRetest(record, body);
        String verdict = text(body, "verdict", "复测结果", 4);
        check("PASS".equals(verdict) || "FAIL".equals(verdict), 400, "VALIDATION", "复测结果只能是 PASS 或 FAIL");
        retest.put("verdict", verdict).put("reason", text(body, "reason", "判断原因", 10000))
            .put("actual_output", text(body, "actual_output", "本次实际输出", 10000))
            .put("reference_snapshot", str(record, "reference_answer")).put("criteria_snapshot", str(record, "pass_criteria"));
        ObjectNode call = validatedCall(record, body, auth, str(retest, "actual_output"));
        if (call != null) {
            for (String key : List.of("agent_id", "agent_name", "source", "duration_ms", "finished_at", "actual_version", "requested_model", "returned_model")) retest.set(key, call.get(key));
            AgentUsage.attach(retest, call);
            retest.put("call_id", str(call, "id")).put("id", RetestCalls.reviewId(call));
        }
        if (body.hasNonNull("suggestion_id")) {
            var suggestion = platform.store.get(text(body, "suggestion_id", "建议编号", 100), RETEST_SUGGESTION);
            check(id.equals(str(suggestion, "failure_case_id")) && auth.getName().equals(str(suggestion, "created_by"))
                && str(record, "project_id").equals(str(suggestion, "project_id")), 404, "NOT_FOUND", "未找到本次复测的建议");
            requireCurrentCase(record, suggestion);
            check(!body.hasNonNull("round_id") || body.get("round_id").equals(suggestion.get("round_id")),
                409, "TARGET_CHANGED", "建议不属于本轮验证，请重新分析");
            check(str(suggestion, "answer_hash").equals(answerHash(str(retest, "actual_output"), call)),
                400, "OUTPUT_MISMATCH", "本次回答已变化，请重新分析");
            if (call == null) {
                retest.put("id", "review-" + str(suggestion, "id"));
                check(platform.store.find(str(retest, "id")).isEmpty(), 409, "ALREADY_REVIEWED", "该建议已确认，请查看复测历史");
            }
            var snapshot = suggestion.deepCopy().retain("id", "model", "verdict", "reason", "created_at");
            snapshot.put("edited", !verdict.equals(str(suggestion, "verdict")) || !retest.get("reason").equals(suggestion.get("reason")));
            retest.set("ai_suggestion", snapshot);
        }
        verification.save(record, body, call, retest);
        return ResponseEntity.status(201).body(retest);
    }

    @PostMapping("/{id}/retest-calls")
    public synchronized ResponseEntity<ObjectNode> startCall(@PathVariable String id, @RequestBody JsonNode body,
            Authentication auth, jakarta.servlet.http.HttpServletRequest request) {
        ObjectNode record = platform.access(id, KIND, auth, "ADMIN", "DEVELOPER");
        validateRetest(record, body);
        ObjectNode agent = platform.access(text(body, "agent_id", "Agent", 100), "agent", auth, "ADMIN", "DEVELOPER");
        check(str(record, "project_id").equals(str(agent, "project_id")), 403, "PROJECT_ACCESS", "请选择本项目的 Agent");
        return ResponseEntity.accepted().body(calls.start(record, agent, body, auth.getName(), request.getLocalPort()));
    }

    @GetMapping("/{id}/retest-calls/{callId}")
    public ObjectNode callStatus(@PathVariable String id, @PathVariable String callId, Authentication auth) {
        return calls.get(platform.access(id, KIND, auth, "ADMIN", "DEVELOPER"), callId, auth);
    }

    @PostMapping("/retest-batches")
    public synchronized ResponseEntity<ObjectNode> startBatch(@RequestBody JsonNode body, Authentication auth,
            jakarta.servlet.http.HttpServletRequest request) {
        String project = text(body, "project_id", "项目", 100);
        platform.project(project, auth, "ADMIN", "DEVELOPER");
        String key = text(body, "request_id", "请求编号", 100);
        ObjectNode agent = platform.access(text(body, "agent_id", "Agent", 100), "agent", auth, "ADMIN", "DEVELOPER");
        check(project.equals(str(agent, "project_id")), 403, "PROJECT_ACCESS", "请选择本项目的 Agent");
        JsonNode items = body.path("cases");
        check(items.isArray() && !items.isEmpty() && items.size() <= 20, 400, "VALIDATION", "每批请选择 1 至 20 条案例");
        var records = new LinkedHashMap<String, ObjectNode>();
        for (var item : items) {
            var record = platform.access(text(item, "id", "案例编号", 100), KIND, auth, "ADMIN", "DEVELOPER");
            check(project.equals(str(record, "project_id")), 403, "PROJECT_ACCESS", "只能复测当前项目的案例");
            check(records.put(str(record, "id"), record) == null, 400, "DUPLICATE_CASE", "同一批次不能重复选择案例");
            validateRetest(record, item);
        }
        return ResponseEntity.accepted().body(calls.startBatch(List.copyOf(records.values()), agent, items,
            auth.getName(), request.getLocalPort(), key));
    }

    @GetMapping("/retest-batches")
    public List<ObjectNode> batches(@RequestParam("project_id") String project, Authentication auth) {
        platform.project(project, auth, "ADMIN", "DEVELOPER");
        return calls.batches(project, auth.getName());
    }

    @GetMapping("/retest-batches/{id}")
    public ObjectNode batch(@PathVariable String id, Authentication auth) {
        var batch = platform.access(id, RetestCalls.BATCH, auth, "ADMIN", "DEVELOPER");
        check(auth.getName().equals(str(batch, "created_by")), 404, "NOT_FOUND", "未找到复测批次");
        return calls.batch(batch);
    }

    private static String retestBlocker(ObjectNode record) {
        if (!"CONFIRMED".equals(str(record, "status")) || str(record, "reference_answer").isBlank()) return "待确认参考答案";
        if (str(record, "pass_criteria").isBlank()) return "待补充通过标准";
        return null;
    }

    private static void validateRetest(ObjectNode record, JsonNode body) {
        check("CONFIRMED".equals(str(record, "status")) && !str(record, "reference_answer").isBlank(),
            409, "REFERENCE_UNCONFIRMED", "请先确认参考答案再复测");
        check(!str(record, "pass_criteria").isBlank(), 409, "MISSING_CRITERIA", "请先补充通过标准再复测");
        String version = text(body, "case_updated_at", "案例更新时间", 100);
        check(version.equals(str(record, "updated_at")), 409, "CASE_CHANGED", "案例已更新，请重新核对参考答案和通过标准后提交");
    }

    @GetMapping("/{id}/retests")
    public List<ObjectNode> retests(@PathVariable String id, Authentication auth) {
        ObjectNode record = platform.access(id, KIND, auth);
        String caseId = str(record, "id");
        return platform.store.list(RETEST_KIND, str(record, "project_id")).stream()
            .filter(retest -> caseId.equals(str(retest, "failure_case_id")))
            .sorted(Comparator.comparing((ObjectNode retest) -> Instant.parse(str(retest, "created_at"))).reversed())
            .toList();
    }

    /** Missing, null and whitespace-only optional fields have one storage representation: JSON null. */
    private static String optionalText(JsonNode body, String field, String label, int max) {
        JsonNode value = body.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        check(value.isTextual(), 400, "VALIDATION", label + "必须是文本");
        check(value.asText().length() <= max, 400, "VALIDATION", label + "不能超过 " + max + " 个字符");
        return value.asText().isBlank() ? null : value.asText();
    }
    private static String text(JsonNode body, String field, String label, int max) {
        JsonNode value = body.path(field);
        check(value.isTextual() && !value.asText().isBlank(), 400, "VALIDATION", label + "不能为空且必须是文本");
        check(value.asText().length() <= max, 400, "VALIDATION", label + "不能超过 " + max + " 个字符");
        return value.asText();
    }
}
