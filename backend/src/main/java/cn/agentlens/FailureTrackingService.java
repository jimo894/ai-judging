package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import static cn.agentlens.Json.*;

@Service
public class FailureTrackingService {
    static final String KIND = "failure_case_tracking";
    static final String EVENT = "failure_case_event";
    static final Set<String> STATUSES = Set.of("PENDING", "IN_PROGRESS", "PENDING_VERIFICATION", "VERIFIED", "REOPENED");
    static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2");
    static final Set<String> CATEGORIES = Set.of("FACT_ERROR", "MISSING_CONDITION", "FALSE_PROMISE",
        "IMPROPER_REFUSAL", "TOOL_ERROR", "OTHER");
    private static final List<String> FIELDS = List.of("assignee_id", "priority", "category", "scenario_tags", "repair_status",
        "fix_note", "target_agent_id", "target_version", "round_id", "verified_retest_id",
        "last_tested_at", "last_retest_id", "basis_changed", "round_started_at");

    private final Platform platform;
    private final Store store;
    private final Accounts accounts;

    public FailureTrackingService(Platform platform, Accounts accounts) {
        this.platform = platform;
        this.store = platform.store;
        this.accounts = accounts;
    }

    private enum Action {
        ASSIGN("assignee_id"), SET_PRIORITY("priority"), CLASSIFY("category", "scenario_tags"), START("assignee_id"),
        SUBMIT_FIX("fix_note", "target_agent_id", "target_version"), REOPEN("reason");

        final Set<String> fields;
        Action(String... fields) { this.fields = Set.of(fields); }

        boolean permitted(String role) {
            return "ADMIN".equals(role) || "DEVELOPER".equals(role)
                || ("REVIEWER".equals(role) && (this == CLASSIFY || this == REOPEN));
        }

        boolean available(String status) {
            return switch (this) {
                case START -> "PENDING".equals(status) || "REOPENED".equals(status);
                case SUBMIT_FIX -> "IN_PROGRESS".equals(status) || "PENDING_VERIFICATION".equals(status);
                case REOPEN -> "VERIFIED".equals(status);
                default -> true;
            };
        }
    }

    private static String trackingId(String project, String caseId) {
        return "tracking-" + hash(obj("project_id", project, "failure_case_id", caseId));
    }

    static ObjectNode defaults() {
        return obj("repair_status", "PENDING", "priority", null, "category", null, "scenario_tags", arr(), "assignee_id", null,
            "fix_note", null, "target_agent_id", null, "target_version", null, "round_id", null,
            "verified_retest_id", null, "revision", 0, "updated_at", null);
    }

    ObjectNode current(ObjectNode record) {
        String project = str(record, "project_id"), caseId = str(record, "id");
        String key = trackingId(project, caseId);
        var saved = store.find(key);
        if (saved.isEmpty()) return defaults().put("id", key).put("project_id", project).put("failure_case_id", caseId);
        var state = saved.get();
        if (!state.hasNonNull("scenario_tags")) state.putArray("scenario_tags");
        check(KIND.equals(str(state, "kind")) && project.equals(str(state, "project_id"))
            && caseId.equals(str(state, "failure_case_id")), 409, "INVALID_TRACKING", "跟踪记录与案例不一致");
        // Earlier releases recorded the start time on the submission event only.
        if (state.hasNonNull("round_id") && !state.hasNonNull("round_started_at")) {
            var submission = store.list(EVENT, project).stream()
                .filter(e -> caseId.equals(str(e, "failure_case_id")) && state.get("round_id").equals(e.get("round_id"))
                    && "SUBMIT_FIX".equals(str(e, "action"))).findFirst();
            state.set("round_started_at", submission.orElse(state).get(submission.isPresent() ? "created_at" : "updated_at"));
        }
        return state;
    }

    private ObjectNode authorize(ObjectNode record, String requested, Authentication auth) {
        String project = str(record, "project_id");
        check(requested == null || project.equals(requested), 403, "PROJECT_ACCESS", "案例不属于当前项目");
        return platform.project(project, auth);
    }

    @Transactional(readOnly = true)
    public ObjectNode detail(String id, String project, Authentication auth) {
        var record = store.get(id, "failure_case");
        var members = authorize(record, project, auth).path("members");
        return view(current(record), members, auth.getName());
    }

    private ObjectNode view(ObjectNode state, JsonNode members, String user) {
        String caseId = str(state, "failure_case_id");
        var events = store.list(EVENT, str(state, "project_id")).stream()
            .filter(event -> caseId.equals(str(event, "failure_case_id"))
                && event.path("revision").asLong() <= state.path("revision").asLong())
            .sorted(Comparator.comparingLong((ObjectNode event) -> event.path("revision").asLong()).reversed())
            .toList();
        var allowed = Arrays.stream(Action.values()).filter(action -> action.permitted(str(members, user))
            && action.available(str(state, "repair_status"))).toList();
        var assignees = new ArrayList<String>();
        members.fieldNames().forEachRemaining(assignees::add);
        return obj("tracking", state, "events", events, "allowed_actions", allowed, "assignees", assignees);
    }

    @Transactional
    public ObjectNode act(String id, String project, JsonNode body, Authentication auth) {
        // The case exists even on the very first assignment. Lock it before reading revision
        // so concurrent first writes and later edits follow the same compare-and-write path.
        var record = store.getForUpdate(id, "failure_case");
        var members = authorize(record, project, auth).path("members");
        check(!body.has("project_id") || str(record, "project_id").equals(str(body, "project_id")),
            403, "PROJECT_ACCESS", "案例不属于当前项目");
        Action action;
        try {
            action = Action.valueOf(str(body, "action"));
        } catch (IllegalArgumentException e) {
            throw new ApiError(400, "VALIDATION", "未知的跟踪操作");
        }
        check(action.permitted(str(members, auth.getName())), 403, "ROLE_ACCESS", "当前角色无权执行此操作");
        body.fieldNames().forEachRemaining(field -> check(action.fields.contains(field)
            || Set.of("project_id", "action", "revision").contains(field), 400, "VALIDATION", "本次操作不接受字段 " + field));
        var version = body.path("revision");
        check(version.isIntegralNumber() && version.canConvertToLong() && version.asLong() >= 0,
            400, "VALIDATION", "请提供有效的跟踪修订号");
        var state = current(record);
        long revision = state.path("revision").asLong();
        check(version.asLong() == revision, 409, "TRACKING_CONFLICT", "其他成员已更新跟踪记录，请加载最新进度并核对后再提交");
        check(action.available(str(state, "repair_status")), 409, "INVALID_TRANSITION", "当前修复进度不支持该操作");
        var next = state.deepCopy();
        String reason = null;
        switch (action) {
            case ASSIGN -> {
                check(body.has("assignee_id"), 400, "VALIDATION", "请选择负责人或明确取消分派");
                if (body.get("assignee_id").isNull()) next.putNull("assignee_id");
                else next.put("assignee_id", assignee(body, members));
            }
            case SET_PRIORITY -> setOption(next, body, "priority", PRIORITIES);
            case CLASSIFY -> classify(next, body);
            case START -> next.put("assignee_id", assignee(body.has("assignee_id") ? body : state, members))
                .put("repair_status", "IN_PROGRESS");
            case SUBMIT_FIX -> submit(next, body, record, members);
            case REOPEN -> {
                reason = text(body, "reason", "重开理由", 2000);
                next.put("repair_status", "REOPENED").putNull("verified_retest_id");
            }
        }
        saveChange(state, next, action.name(), auth.getName(), reason,
            action == Action.REOPEN ? state.get("verified_retest_id") : null);
        return view(next, members, auth.getName());
    }

    static String category(JsonNode state) {
        String value = str(state, "category");
        return CATEGORIES.contains(value) ? value : "UNCLASSIFIED";
    }

    static List<String> scenarioTags(JsonNode value, boolean fromModel) {
        int status = fromModel ? 502 : 400;
        String code = fromModel ? "MODEL_ERROR" : "VALIDATION";
        check(value.isArray() && value.size() <= 8, status, code, "业务场景标签须为不超过 8 项的列表");
        var tags = new LinkedHashSet<String>();
        for (var tag : value) {
            String text = tag.asText("").strip();
            check(tag.isTextual() && !text.isBlank() && text.length() <= 32 && !text.matches(".*[,，].*")
                && text.chars().noneMatch(Character::isISOControl), status, code, "每个场景标签限 1 至 32 字，不能包含逗号或换行");
            tags.add(text);
        }
        return List.copyOf(tags);
    }

    private static void classify(ObjectNode next, JsonNode body) {
        setOption(next, body, "category", CATEGORIES);
        if (body.has("scenario_tags")) next.set("scenario_tags", M.valueToTree(scenarioTags(body.get("scenario_tags"), false)));
    }

    // The caller holds the case lock. Old text-only confirmations leave the tracking record untouched.
    void confirmClassification(ObjectNode record, JsonNode draft, JsonNode body, ObjectNode review, String actor) {
        if (!body.has("category")) {
            check(!body.has("scenario_tags"), 400, "VALIDATION", "确认场景标签时请一并选择主类型或未分类");
            return;
        }
        var state = current(record);
        var revision = body.has("revision") ? body.get("revision") : draft.path("tracking_revision");
        check(revision.isIntegralNumber() && revision.canConvertToLong() && revision.asLong() == state.path("revision").asLong(),
            409, "TRACKING_CONFLICT", "跟踪记录已变化，请加载最新分类并核对后继续");
        var next = state.deepCopy();
        classify(next, body);
        review.set("confirmed_category", next.get("category"));
        review.set("confirmed_tags", next.get("scenario_tags"));
        review.put("category_edited", !Objects.equals(next.get("category"), draft.get("category")));
        review.put("tags_edited", !Objects.equals(next.get("scenario_tags"), draft.get("scenario_tags")));
        if (next.equals(state)) return;
        String origin = "AI".equals(str(draft, "source")) ? "AI 草稿 · " + str(draft, "model") : "规则演示草稿";
        saveChange(state, next, "CLASSIFY", actor, origin + (review.path("category_edited").asBoolean() ? " · 人工调整主类型" : " · 人工确认"), null);
    }

    // All writers hold the parent case lock until both the state and its event are committed.
    void saveChange(ObjectNode state, ObjectNode next, String action, String actor, String reason, JsonNode retestId) {
        long revision = state.path("revision").asLong();
        var before = obj();
        var after = obj();
        for (String field : FIELDS) {
            if (Objects.equals(state.get(field), next.get(field))) continue;
            before.set(field, state.get(field));
            after.set(field, next.get(field));
        }
        check(!after.isEmpty(), 400, "NO_CHANGE", "本次操作没有修改任何内容");
        String time = now();
        next.put("updated_at", time).put("revision", revision + 1);
        String projectId = str(state, "project_id");
        if (state.has("kind")) store.save(next);
        else store.insert(KIND, projectId, next.put("created_at", time));
        store.insert(EVENT, projectId, obj("failure_case_id", state.get("failure_case_id"), "round_id", next.get("round_id"),
            "revision", revision + 1, "action", action, "before", before, "after", after, "actor", actor,
            "created_at", time, "reason", reason, "retest_id", retestId));
    }

    private void submit(ObjectNode next, JsonNode body, ObjectNode record, JsonNode members) {
        check("CONFIRMED".equals(str(record, "status")) && !str(record, "reference_answer").isBlank(),
            409, "REFERENCE_UNCONFIRMED", "请先确认参考答案");
        check(!str(record, "pass_criteria").isBlank(), 409, "MISSING_CRITERIA", "请先补充通过标准");
        assignee(next, members);
        String note = text(body, "fix_note", "修复说明", 10000);
        String agent = text(body, "target_agent_id", "目标 Agent", 100);
        String version = text(body, "target_version", "目标版本", 200);
        check(store.find(agent).filter(a -> "agent".equals(str(a, "kind")) && agent.equals(str(a, "id"))
            && str(record, "project_id").equals(str(a, "project_id"))).isPresent(),
            403, "PROJECT_ACCESS", "请选择当前项目的目标 Agent");
        check(!"PENDING_VERIFICATION".equals(str(next, "repair_status")) || !note.equals(str(next, "fix_note"))
            || !agent.equals(str(next, "target_agent_id")) || !version.equals(str(next, "target_version")),
            400, "NO_CHANGE", "修复说明和目标均未变化，无需重复提交");
        next.put("fix_note", note).put("target_agent_id", agent).put("target_version", version);
        startRound(next, false);
    }

    private static void startRound(ObjectNode next, boolean changed) {
        next.put("round_id", id("round")).put("round_started_at", now()).put("basis_changed", changed)
            .putNull("verified_retest_id").putNull("last_retest_id").putNull("last_tested_at")
            .put("repair_status", "PENDING_VERIFICATION");
    }

    static boolean verifiable(JsonNode state) {
        return state.hasNonNull("round_id") && Set.of("PENDING_VERIFICATION", "VERIFIED").contains(str(state, "repair_status"));
    }

    void basisEdited(ObjectNode record, String actor) {
        var state = current(record);
        if (!verifiable(state)) return;
        var next = state.deepCopy();
        startRound(next, true);
        saveChange(state, next, "BASIS_CHANGED", actor, "参考答案或通过标准已变化，请核对新依据并重新验证", state.get("verified_retest_id"));
    }

    private String assignee(JsonNode body, JsonNode members) {
        String name = text(body, "assignee_id", "负责人", 100);
        check(members.has(name) && accounts.exists(name), 403, "INVALID_ASSIGNEE", "负责人必须是当前项目的有效成员");
        return name;
    }

    private static void setOption(ObjectNode state, JsonNode body, String field, Set<String> values) {
        var value = body.path(field);
        check(value.isNull() || (value.isTextual() && values.contains(value.asText())), 400, "VALIDATION", "无效的选项 " + field);
        state.set(field, value);
    }

    private static String text(JsonNode body, String field, String label, int limit) {
        var value = body.path(field);
        check(value.isTextual() && !value.asText().isBlank() && value.asText().length() <= limit,
            400, "VALIDATION", label + "不能为空且不能超过 " + limit + " 个字符");
        return value.asText().strip();
    }
}
