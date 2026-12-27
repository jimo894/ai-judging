package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import static cn.agentlens.Json.*;

/** The round, the tested target and the human decision must all refer to the same evidence. */
@Service
public class FailureVerificationService {
    private final Store store;
    private final FailureTrackingService tracking;
    private static final List<String> TARGET = List.of("round_id", "target_agent_id", "target_version");

    public FailureVerificationService(Store store, FailureTrackingService tracking) {
        this.store = store;
        this.tracking = tracking;
    }

    Map<String, ObjectNode> targets(String project) {
        var targets = new HashMap<String, ObjectNode>();
        for (var state : store.list(FailureTrackingService.KIND, project)) {
            if (FailureTrackingService.verifiable(state)) {
                targets.put(str(state, "failure_case_id"), state.retain(TARGET));
            }
        }
        return targets;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void onEdit(ObjectNode record, ObjectNode previous, String actor) {
        if (!Objects.equals(record.get("reference_answer"), previous.get("reference_answer"))
                || !Objects.equals(record.path("pass_criteria").textValue(), previous.path("pass_criteria").textValue())) {
            tracking.basisEdited(record, actor);
        }
    }

    private static void requireTarget(JsonNode state, JsonNode source) {
        for (String key : TARGET) {
            check(source.path(key).isTextual() && !str(source, key).isBlank() && source.get(key).equals(state.get(key)),
                409, "TARGET_CHANGED", "验证轮次、目标 Agent 或版本已变化，请重新发起验证");
        }
    }

    private static ObjectNode legacyConfig(ObjectNode agent) {
        return obj("agent_id", agent.get("id"), "agent_name", agent.get("name"), "adapter", agent.get("adapter"),
            "variant", agent.get("variant"), "config_hash", hash(agent));
    }

    private static ObjectNode config(ObjectNode agent) {
        var snapshot = legacyConfig(agent);
        snapshot.set("document_hash",snapshot.get("config_hash"));
        snapshot.put("config_hash",agent.path("config_hash").asText(hash(agent)))
            .put("series_id",AgentSnapshots.series(agent)).put("version",AgentSnapshots.version(agent));
        return snapshot;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void capture(ObjectNode call, ObjectNode record, ObjectNode agent, JsonNode request) {
        if (!request.hasNonNull("round_id")) return;
        var locked = store.getForUpdate(str(record, "id"), "failure_case");
        check(str(locked, "updated_at").equals(str(request, "case_updated_at")), 409, "CASE_CHANGED", "案例已更新，请重新核对");
        var state = tracking.current(locked);
        requireTarget(state, request);
        check(FailureTrackingService.verifiable(state) && str(state, "target_agent_id").equals(str(agent, "id")),
            409, "TARGET_CHANGED", "请选择本轮修复的目标 Agent，并核对当前进度");
        for (String key : TARGET) call.set(key, state.get(key));
        call.set("config_snapshot", config(agent));
        call.put("basis_hash", basis(locked));
    }

    private static String basis(ObjectNode record) {
        return hash(obj("reference", record.get("reference_answer"), "criteria", record.get("pass_criteria")));
    }

    private static Instant instant(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeParseException e) { throw new ApiError(400, "INVALID_TIME", "请确认实际测试时间和时区"); }
    }

    // A call or an AI suggestion can be reviewed only once. Plain manual retries use a stable
    // submission key (or an exact payload match for callers without a request_id).
    ObjectNode replayOrIdentify(ObjectNode record, JsonNode body, ObjectNode retest) {
        if (!body.hasNonNull("round_id")) return null;
        String fingerprint = hash(body);
        String id;
        if (body.hasNonNull("call_id")) id = "retest-" + str(body, "call_id");
        else if (body.hasNonNull("suggestion_id")) id = "review-" + str(body, "suggestion_id");
        else {
            String key = body.hasNonNull("request_id") ? str(body, "request_id") : fingerprint;
            check(!key.isBlank() && key.length() <= 100, 400, "VALIDATION", "提交编号无效");
            id = "verification-" + hash(obj("case", record.get("id"), "user", retest.get("created_by"), "request", key));
        }
        retest.put("id", id).put("submission_hash", fingerprint);
        var previous = store.find(id);
        if (previous.isEmpty()) return null;
        var saved = previous.get();
        check("failure_case_retest".equals(str(saved, "kind")) && record.get("project_id").equals(saved.get("project_id"))
            && record.get("id").equals(saved.get("failure_case_id")) && retest.get("created_by").equals(saved.get("created_by"))
            && fingerprint.equals(str(saved, "submission_hash")), 409, "ALREADY_REVIEWED", "该请求已判定，请查看复测历史");
        return saved;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void save(ObjectNode record, JsonNode body, ObjectNode call, ObjectNode retest) {
        String project = str(record, "project_id");
        if (!body.hasNonNull("round_id")) {
            store.insert("failure_case_retest", project, retest);
            return;
        }
        var state = tracking.current(record);
        requireTarget(state, body);
        var agent = store.get(str(state, "target_agent_id"), "agent");
        check(project.equals(str(agent, "project_id")), 403, "PROJECT_ACCESS", "目标 Agent 不属于当前项目");
        for (String key : TARGET) retest.set(key, state.get(key));
        retest.set("agent_id", agent.get("id"));
        retest.set("agent_name", agent.get("name"));
        Instant start = instant(str(state, "round_started_at"));
        Instant tested;
        if (call != null) {
            requireTarget(state, call);
            check(agent.get("id").equals(call.get("agent_id")) && (config(agent).equals(call.get("config_snapshot"))
                || legacyConfig(agent).equals(call.get("config_snapshot")))
                && basis(record).equals(str(call, "basis_hash")) && !instant(str(call, "created_at")).isBefore(start),
                409, "STALE_CALL", "调用目标、配置或判断依据不一致，请重新获取回答");
            tested = instant(str(call, "finished_at"));
            retest.set("config_snapshot", call.get("config_snapshot"));
            retest.set("actual_version", call.get("actual_version"));
            retest.put("version_source", call.hasNonNull("actual_version") ? "REPORTED" : "UNVERIFIED");
        } else {
            check(body.path("manual_confirmed").isBoolean() && body.path("manual_confirmed").asBoolean()
                    && body.path("actual_version").isTextual() && state.get("target_version").equals(body.get("actual_version")),
                400, "MANUAL_CONFIRMATION", "请确认实际测试的 Agent、版本与本轮目标一致");
            tested = instant(str(body, "tested_at"));
            retest.put("source", "MANUAL").put("version_source", "DECLARED").put("manual_confirmed", true)
                .put("actual_version", str(body, "actual_version"));
        }
        check(!tested.isBefore(start) && !tested.isAfter(Instant.now()), 400, "INVALID_TIME", "测试时间必须在本轮开始后且不晚于当前时间");
        retest.put("tested_at", tested.toString());
        String ignored = null;
        String actual = str(retest,"actual_version");
        boolean identifier = actual.isBlank() || actual.equals(str(agent,"config_hash")) || actual.equals(hash(agent))
            || actual.equals(str(agent,"model")) || (call != null && (actual.equals(str(call,"requested_model"))
                || actual.equals(str(call,"returned_model"))));
        if (identifier) ignored = "UNVERIFIED_VERSION";
        else if (!state.get("target_version").equals(retest.get("actual_version"))) ignored = "VERSION_MISMATCH";
        else if (state.hasNonNull("last_tested_at") && !tested.isAfter(instant(str(state, "last_tested_at")))) ignored = "LATE";
        if (ignored != null) {
            store.insert("failure_case_retest", project, retest.put("verification_effect", ignored));
            return;
        }
        check(FailureTrackingService.verifiable(state), 409, "ROUND_CLOSED", "本轮已结束，请核对进度并重新提交修复");
        boolean pass = "PASS".equals(str(retest, "verdict"));
        boolean regression = "VERIFIED".equals(str(state, "repair_status"));
        String action = pass ? "VERIFICATION_PASS" : regression ? "REGRESSION_FAIL" : "VERIFICATION_FAIL";
        String status = pass ? "VERIFIED" : regression ? "REOPENED" : "IN_PROGRESS";
        store.insert("failure_case_retest", project, retest.put("verification_effect", action));
        var next = state.deepCopy().put("repair_status", status).put("basis_changed", false)
            .put("last_tested_at", tested.toString()).put("last_retest_id", str(retest, "id"));
        next.set("verified_retest_id", pass ? retest.get("id") : null);
        tracking.saveChange(state, next, action, str(retest, "created_by"), pass ? null : str(retest, "reason"), retest.get("id"));
    }
}
