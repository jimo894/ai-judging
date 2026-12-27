package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
    "spring.datasource.url=jdbc:h2:mem:failurecases;MODE=MySQL;DB_CLOSE_DELAY=-1", "agentlens.worker-enabled=false", "agentlens.reason.endpoint=", "agentlens.reason.model=", "agentlens.reason.key="})
class FailureCaseIntegrationTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired Platform platform;
    private final HttpClient http = HttpClient.newHttpClient();
    private HttpResponse<String> request(String user, String method, String path, JsonNode body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .header("Content-Type", "application/json");
        if (user != null) builder.header("Authorization", "Basic " + Base64.getEncoder()
            .encodeToString((user + ":Demo2026!").getBytes(StandardCharsets.UTF_8)));
        return http.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() :
            HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
    }
    private ObjectNode example() {
        return obj("project_id", "project-demo", "title", "退款期限错误", "input", "订单问题\n收到商品多久可退货？",
            "actual_answer", "收到商品30天内均可退货。\n无需其他条件。", "failure_reason", "将7天误答为30天", "reference_answer", "示例规则：收到商品7天内且未使用可申请。\n请以实际规则为准。");
    }
    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);
        return parse(response.body());
    }
    private JsonNode stored(String id) {
        return parse(jdbc.queryForObject("SELECT body FROM documents WHERE id=? AND kind='failure_case'", String.class, id));
    }
    @Test void createListDetailEditReallyPersistToDatabase() throws Exception {
        var response = request("admin", "POST", "/failure-cases", example());
        assertThat(response.statusCode()).isEqualTo(201);
        var created = ok(response); String id = str(created, "id");
        assertThat(stored(id)).isEqualTo(created);
        assertThat(str(created, "status")).isEqualTo("CONFIRMED");
        assertThat(str(created, "created_at")).isNotBlank();
        assertThat(response.headers().firstValue("Location")).contains("/api/v1/failure-cases/" + id);
        var list = ok(request("reviewer", "GET", "/failure-cases?project_id=project-demo", null));
        boolean found = false;
        for (JsonNode row : list) if (str(row, "id").equals(id)) {
            found = true; assertThat(str(row, "title")).isEqualTo("退款期限错误");
            assertThat(row.has("input")).isFalse();
        }
        assertThat(found).isTrue();
        assertThat(ok(request("developer", "GET", "/failure-cases/" + id, null))).isEqualTo(created);
        var edits = obj("failure_reason", "修正原因\n遗漏未使用条件", "reference_answer", "人工核对后的参考答案",
            "title", "不能改标题", "input", "不能改输入", "status", "OTHER", "project_id", "project-other");
        var updated = ok(request("reviewer", "PUT", "/failure-cases/" + id, edits));
        assertThat(stored(id)).isEqualTo(updated);
        assertThat(ok(request("admin", "GET", "/failure-cases/" + id, null))).isEqualTo(updated);
        for (String key : List.of("id", "title", "input", "actual_answer", "source_type", "created_at", "project_id", "status"))
            assertThat(updated.path(key)).isEqualTo(created.path(key));
        assertThat(updated.path("failure_reason")).isEqualTo(edits.path("failure_reason"));
        assertThat(updated.path("reference_answer")).isEqualTo(edits.path("reference_answer"));
    }
    @Test void invalidFieldsDoNotCreateOrPartiallyUpdateRows() throws Exception {
        int count = jdbc.queryForObject("SELECT COUNT(*) FROM documents WHERE kind='failure_case'", Integer.class);
        for (String field : List.of("title", "input", "actual_answer", "reference_answer")) {
            for (JsonNode value : List.<JsonNode>of(M.valueToTree(" \n "), M.valueToTree(123), M.nullNode(), M.valueToTree("x".repeat(10001)))) {
                var body = example(); body.set(field, value);
                assertThat(request("admin", "POST", "/failure-cases", body).statusCode()).isEqualTo(400);
            }
        }
        var missingAnswer = example(); missingAnswer.remove("actual_answer");
        assertThat(request("admin", "POST", "/failure-cases", missingAnswer).statusCode()).isEqualTo(400);
        for (JsonNode value : List.<JsonNode>of(M.valueToTree(123), M.valueToTree(false), obj("invalid", "object"), arr(), M.valueToTree("x".repeat(10001)))) {
            var body = example(); body.set("failure_reason", value);
            assertThat(request("admin", "POST", "/failure-cases", body).statusCode()).isEqualTo(400);
        }
        assertThat(request("admin", "POST", "/failure-cases", example().put("title", "x".repeat(201))).statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM documents WHERE kind='failure_case'", Integer.class)).isEqualTo(count);
        var created = ok(request("admin", "POST", "/failure-cases", example())); String id = str(created, "id");
        assertThat(request("admin", "PUT", "/failure-cases/" + id, obj("failure_reason", "合法新原因", "reference_answer", " ")).statusCode()).isEqualTo(400);
        assertThat(stored(id)).isEqualTo(created);
    }
    @Test void criteriaAreOptionalAndIndependentOfOriginalEvidence() throws Exception {
        String criteria = "说明期限和使用条件。\n允许同义表述。";
        var created = ok(request("admin", "POST", "/failure-cases", example().put("pass_criteria", criteria)));
        String id = str(created, "id"), path = "/failure-cases/" + id;
        assertThat(str(stored(id), "pass_criteria")).isEqualTo(criteria);
        var edit = obj("reference_answer", created.get("reference_answer"), "failure_reason", created.get("failure_reason"));
        ok(request("reviewer", "PUT", path, edit));
        assertThat(str(stored(id), "pass_criteria")).isEqualTo(criteria);
        var updated = ok(request("reviewer", "PUT", path, edit.put("pass_criteria", "只核对必要的业务条件")));
        assertThat(str(updated, "pass_criteria")).isEqualTo("只核对必要的业务条件");
        for (String field : List.of("input", "actual_answer", "reference_answer", "failure_reason", "status", "created_at"))
            assertThat(updated.path(field)).isEqualTo(created.path(field));
        assertThat(ok(request("admin", "GET", path, null))).isEqualTo(updated);
        for (var invalid : List.of(edit.deepCopy().put("pass_criteria", 1), edit.deepCopy().put("pass_criteria", "x".repeat(10001)))) {
            assertThat(request("reviewer", "PUT", path, invalid).statusCode()).isEqualTo(400);
            assertThat(stored(id)).isEqualTo(updated);
        }
        ok(request("reviewer", "PUT", path, edit.put("pass_criteria", " \n ")));
        assertThat(stored(id).path("pass_criteria").isNull()).isTrue();
    }

    @Test void optionalFailureReasonsPersistAsNull() throws Exception {
        var missing = example(); missing.remove("failure_reason");
        for (ObjectNode body : List.of(missing, example().putNull("failure_reason"),
                example().put("failure_reason", ""), example().put("failure_reason", " \n\t "))) {
            var response = request("admin", "POST", "/failure-cases", body);
            assertThat(response.statusCode()).isEqualTo(201);
            var created = ok(response); String id = str(created, "id");
            assertThat(created.has("failure_reason")).isTrue();
            assertThat(created.path("failure_reason").isNull()).isTrue();
            assertThat(stored(id)).isEqualTo(created);
            assertThat(stored(id).path("actual_answer")).isEqualTo(body.path("actual_answer"));
            assertThat(ok(request("admin", "GET", "/failure-cases/" + id, null))).isEqualTo(created);
        }
    }
    @Test void editingReferenceAllowsUnknownReasonAndCanClearAnExistingReason() throws Exception {
        var created = ok(request("admin", "POST", "/failure-cases", example().putNull("failure_reason")));
        String id = str(created, "id");
        for (JsonNode reason : List.<JsonNode>of(M.nullNode(), M.valueToTree("已查明原因"), M.valueToTree(" \n "))) {
            var edits = obj("reference_answer", "更新后的参考答案"); edits.set("failure_reason", reason);
            var updated = ok(request("admin", "PUT", "/failure-cases/" + id, edits));
            assertThat(updated.path("failure_reason")).isEqualTo(reason.asText("").isBlank() ? M.nullNode() : reason);
            assertThat(str(updated, "reference_answer")).isEqualTo("更新后的参考答案");
            assertThat(updated.path("actual_answer")).isEqualTo(created.path("actual_answer"));
            assertThat(stored(id)).isEqualTo(updated);
        }
        var before = stored(id);
        assertThat(request("admin", "PUT", "/failure-cases/" + id, obj("failure_reason", 123, "reference_answer", "不应写入")).statusCode()).isEqualTo(400);
        assertThat(stored(id)).isEqualTo(before);
    }

    @Test void serverGeneratesMetadataAndPreservesOriginalAnswer() throws Exception {
        String actual = "  实际回答原文\n包含换行和首尾空格。  ";
        var body = example().put("actual_answer", actual).put("source_type", "EVALUATION_IMPORT")
            .put("id", "client-provided-id").put("created_at", "2000-01-01T00:00:00Z");
        var earliest = java.time.Instant.now();
        var created = ok(request("admin", "POST", "/failure-cases", body));
        var latest = java.time.Instant.now();
        String id = str(created, "id");
        assertThat(id).isNotBlank().isNotEqualTo("client-provided-id");
        assertThat(java.time.Instant.parse(str(created, "created_at"))).isBetween(earliest, latest);
        assertThat(str(created, "source_type")).isEqualTo("MANUAL");
        assertThat(str(created, "actual_answer")).isEqualTo(actual);
        assertThat(created.path("failure_reason")).isEqualTo(body.path("failure_reason"));
        assertThat(stored(id)).isEqualTo(created);
        var second = ok(request("admin", "POST", "/failure-cases", example()));
        assertThat(str(second, "id")).isNotEqualTo(id);
        assertThat(str(second, "source_type")).isEqualTo("MANUAL");
    }
    private ObjectNode failedResult(String reference) {
        var run = platform.store.insert("run", "project-demo", obj("status", "COMPLETED"));
        return platform.store.insert("result", "project-demo", obj("run_id", str(run, "id"),
            "case", obj("input", "如何退款？", "reference", reference), "output", "  错误回答\n第二行  ",
            "status", "SUCCEEDED", "score", Evaluation.verdict("SCORED", false, "遗漏退款条件")));
    }
    private HttpResponse<String> collect(ObjectNode result) throws Exception {
        return request("reviewer", "POST", "/failure-cases/from-result", obj("result_id", str(result, "id")));
    }
    @Test void importUsesStoredEvidenceAndRequiresHumanConfirmation() throws Exception {
        var result = failedResult(null);
        var response = request("developer", "POST", "/failure-cases/from-result", obj("result_id", str(result, "id"),
            "project_id", "other", "actual_answer", "替换", "reference_answer", "替换", "status", "CONFIRMED"));
        assertThat(response.statusCode()).isEqualTo(201);
        var record = ok(response); String id = str(record, "id");
        assertThat(stored(id)).isEqualTo(record);
        assertThat(str(record, "project_id")).isEqualTo("project-demo");
        assertThat(str(record, "source_type")).isEqualTo("EVALUATION_IMPORT");
        assertThat(record.path("source_run_id")).isEqualTo(result.path("run_id"));
        assertThat(record.path("source_result_id")).isEqualTo(result.path("id"));
        assertThat(record.path("actual_answer")).isEqualTo(result.path("output"));
        assertThat(record.path("reference_answer").isNull()).isTrue();
        assertThat(str(record, "status")).isEqualTo("PENDING_CONFIRMATION");
        String path = "/failure-cases/" + id;
        assertThat(request("reviewer", "PUT", path, obj("reference_answer", " ", "confirm_reference", true)).statusCode()).isEqualTo(400);
        assertThat(stored(id)).isEqualTo(record);
        assertThat(record.path("pass_criteria").isNull()).isTrue();
        var draft = ok(request("reviewer", "PUT", path, obj("reference_answer", "候选答案", "status", "CONFIRMED", "pass_criteria", "核对必要条件")));
        assertThat(str(draft, "status")).isEqualTo("PENDING_CONFIRMATION");
        var confirmed = ok(request("reviewer", "PUT", path, obj("reference_answer", "已核对的答案", "confirm_reference", true)));
        assertThat(str(confirmed, "status")).isEqualTo("CONFIRMED");
        assertThat(str(confirmed, "pass_criteria")).isEqualTo("核对必要条件");
        assertThat(collect(result).statusCode()).isEqualTo(409);
        assertThat(stored(id)).isEqualTo(confirmed);
        assertThat(platform.store.get(str(result, "id"), "result")).isEqualTo(result);
        var other = ok(collect(failedResult("原参考答案")));
        assertThat(other.path("input")).isEqualTo(record.path("input"));
        assertThat(str(other, "id")).isNotEqualTo(id);
        assertThat(str(other, "reference_answer")).isEqualTo("原参考答案");
        assertThat(str(other, "status")).isEqualTo("PENDING_CONFIRMATION");
    }
    @Test void concurrentCollectionCreatesOnlyOneCase() throws Exception {
        var result = failedResult(null);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> collect(result));
            var second = pool.submit(() -> collect(result));
            var responses = List.of(first.get(), second.get());
            assertThat(responses).extracting(r -> r.statusCode()).containsExactlyInAnyOrder(201, 409);
            for (var response : responses) if (response.statusCode() == 409)
                assertThat(str(parse(response.body()), "code")).isEqualTo("ALREADY_IMPORTED");
        }
        assertThat(platform.store.list("failure_case", "project-demo"))
            .filteredOn(c -> c.path("source_result_id").equals(result.path("id"))).hasSize(1);
    }
    @Test void onlyProjectWritersCanCollectActualFailedAnswers() throws Exception {
        var result = failedResult("参考答案");
        String path = "/failure-cases/from-result";
        assertThat(request("admin", "POST", path, obj()).statusCode()).isEqualTo(400);
        assertThat(request("admin", "POST", path, obj("result_id", "missing")).statusCode()).isEqualTo(404);
        assertThat(request("outsider", "POST", path, obj("result_id", str(result, "id"))).statusCode()).isEqualTo(403);
        for (var score : List.of(Evaluation.verdict("SCORED", true, "通过"), Evaluation.verdict("UNKNOWN", null, "待判定"),
                Evaluation.verdict("SCORED", null, "缺少判定"))) {
            result.set("score", score); platform.store.save(result);
            assertThat(collect(result).statusCode()).isEqualTo(409);
        }
        result.set("score", Evaluation.verdict("SCORED", false, "失败"));
        result.put("status", "CALL_ERROR"); platform.store.save(result);
        assertThat(collect(result).statusCode()).isEqualTo(409);
        result.put("status", "SUCCEEDED").put("output", " "); platform.store.save(result);
        assertThat(collect(result).statusCode()).isEqualTo(409);
        var otherRun = platform.store.insert("run", "another-project", obj());
        result.put("output", "示例回答").put("run_id", str(otherRun, "id")); platform.store.save(result);
        assertThat(collect(result).statusCode()).isEqualTo(409);
        assertThat(platform.store.list("failure_case", "project-demo"))
            .noneMatch(c -> c.path("source_result_id").equals(result.path("id")));
    }

    private ObjectNode retest(JsonNode record) {
        return obj("case_updated_at", str(record, "updated_at"), "actual_output", "  签收后一周内可以申请。\n前提是商品未使用。  ",
            "verdict", "PASS", "reason", "期限和未使用条件均正确，允许同义表达");
    }

    @Test void retestsKeepOriginalEvidenceAndEachReviewsOwnCriteria() throws Exception {
        var body = example().put("pass_criteria", "说明7天内且未使用，允许同义表述。");
        var record = ok(request("admin", "POST", "/failure-cases", body));
        var other = ok(request("admin", "POST", "/failure-cases", body));
        String id = str(record, "id"), path = "/failure-cases/" + id, history = path + "/retests";
        var input = retest(record).put("project_id", "other").put("failure_case_id", str(other, "id"))
            .put("reference_snapshot", "伪造答案").put("criteria_snapshot", "伪造标准").put("created_by", "admin")
            .put("created_at", "2000-01-01T00:00:00Z").put("id", "custom-id");
        var response = request("reviewer", "POST", history, input);
        assertThat(response.statusCode()).isEqualTo(201);
        var passed = ok(response);
        assertThat(str(passed, "id")).isNotBlank().isNotEqualTo("custom-id");
        assertThat(str(passed, "failure_case_id")).isEqualTo(id);
        assertThat(str(passed, "project_id")).isEqualTo("project-demo");
        assertThat(str(passed, "created_by")).isEqualTo("reviewer");
        assertThat(str(passed, "created_at")).isNotBlank().isNotEqualTo(str(input, "created_at"));
        assertThat(passed.path("reference_snapshot")).isEqualTo(record.path("reference_answer"));
        assertThat(passed.path("criteria_snapshot")).isEqualTo(record.path("pass_criteria"));
        for (String key : List.of("actual_output", "verdict", "reason")) assertThat(passed.path(key)).isEqualTo(input.path(key));
        var failed = ok(request("developer", "POST", history, retest(record).put("actual_output", "30天内都能退。")
            .put("verdict", "FAIL").put("reason", "退货期限错误")));
        assertThat(str(failed, "verdict")).isEqualTo("FAIL");
        assertThat(str(failed, "id")).isNotEqualTo(str(passed, "id"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM documents WHERE kind='failure_case_retest' AND id IN (?,?)",
            Integer.class, str(passed, "id"), str(failed, "id"))).isEqualTo(2);
        assertThat(stored(id)).isEqualTo(record);
        assertThat(ok(request("admin", "GET", "/failure-cases/" + str(other, "id") + "/retests", null))).isEqualTo(arr());
        var expected = arr().add(failed).add(passed);
        assertThat(ok(request("reviewer", "GET", history, null))).isEqualTo(expected);

        var updated = ok(request("admin", "PUT", path, body.put("reference_answer", "更新后的参考答案").put("pass_criteria", "新标准")));
        var stale = request("reviewer", "POST", history, retest(record));
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(str(parse(stale.body()), "code")).isEqualTo("CASE_CHANGED");
        assertThat(ok(request("admin", "GET", history, null))).isEqualTo(expected);
        var fresh = ok(request("reviewer", "POST", history, retest(updated)));
        assertThat(str(fresh, "criteria_snapshot")).isEqualTo("新标准");
        assertThat(str(fresh, "reference_snapshot")).isEqualTo("更新后的参考答案");
    }

    @Test void retestRequiresConfirmationCriteriaAndCompleteHumanDecision() throws Exception {
        var manual = ok(request("admin", "POST", "/failure-cases", example()));
        String noCriteria = "/failure-cases/" + str(manual, "id") + "/retests";
        assertThat(request("admin", "POST", noCriteria, retest(manual)).statusCode()).isEqualTo(409);
        assertThat(ok(request("admin", "GET", noCriteria, null))).isEqualTo(arr());

        var imported = ok(collect(failedResult("待确认的答案")));
        String path = "/failure-cases/" + str(imported, "id"), history = path + "/retests";
        var edit = example().put("pass_criteria", "说明期限和使用条件");
        var draft = ok(request("admin", "PUT", path, edit));
        assertThat(request("admin", "POST", history, retest(draft)).statusCode()).isEqualTo(409);
        var confirmed = ok(request("admin", "PUT", path, edit.put("confirm_reference", true)));
        for (String field : List.of("actual_output", "verdict", "reason", "case_updated_at")) {
            var missing = retest(confirmed); missing.remove(field);
            for (var invalid : List.of(missing, retest(confirmed).put(field, " \n "), retest(confirmed).put(field, true)))
                assertThat(request("admin", "POST", history, invalid).statusCode()).isEqualTo(400);
        }
        assertThat(request("admin", "POST", history, retest(confirmed).put("verdict", "pass")).statusCode()).isEqualTo(400);
        assertThat(ok(request("admin", "GET", history, null))).isEqualTo(arr());
        assertThat(request("admin", "POST", history, retest(confirmed)).statusCode()).isEqualTo(201);
        assertThat(stored(str(imported, "id"))).isEqualTo(confirmed);
    }

    @Test void retestHistoryFollowsCaseProjectPermissions() throws Exception {
        var auth = new UsernamePasswordAuthenticationToken("admin", "unused");
        String pid = str(platform.createProject(obj("name", "复测权限测试"), auth), "id");
        var record = ok(request("admin", "POST", "/failure-cases", example().put("project_id", pid).put("pass_criteria", "核对条件")));
        String history = "/failure-cases/" + str(record, "id") + "/retests";
        var saved = ok(request("admin", "POST", history, retest(record)));
        assertThat(request("outsider", "GET", history, null).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "POST", history, retest(record)).statusCode()).isEqualTo(403);
        platform.member(pid, obj("username", "outsider", "role", "VIEWER"), auth);
        assertThat(request("outsider", "POST", history, retest(record)).statusCode()).isEqualTo(403);
        assertThat(ok(request("outsider", "GET", history, null))).isEqualTo(arr().add(saved));
        assertThat(request("admin", "GET", "/failure-cases/missing/retests", null).statusCode()).isEqualTo(404);
    }

    private JsonNode awaitCall(String path) throws Exception {
        for (int i = 0; i < 40; i++) {
            var call = ok(request("admin", "GET", path, null));
            if (!Set.of("QUEUED", "RUNNING").contains(str(call, "status"))) return call;
            Thread.sleep(100);
        }
        throw new AssertionError("Agent did not finish");
    }

    @Test void answerFetchUsesStoredInputAndRequiresSeparateManualDecision() throws Exception {
        var record = ok(request("admin", "POST", "/failure-cases", example().put("input", "购买后多久可以申请退款？")
            .put("pass_criteria", "说明期限和条件").put("reference_answer", "人工审核专用的参考答案")));
        String path = "/failure-cases/" + str(record, "id"), calls = path + "/retest-calls";
        var input = obj("agent_id", "agent-demo-B", "case_updated_at", record.get("updated_at"), "input", "篡改输入");
        assertThat(request("reviewer", "POST", calls, input).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "POST", calls, input).statusCode()).isEqualTo(403);
        assertThat(request("admin", "POST", calls, input.deepCopy().put("case_updated_at", "old")).statusCode()).isEqualTo(409);
        var auth = new UsernamePasswordAuthenticationToken("admin", "unused");
        var project = platform.createProject(obj("name", "其他项目"), auth);
        var agent = platform.createAgent(obj("name", "其他 Agent", "adapter", "MOCK", "project_id", project.get("id")), auth);
        assertThat(request("admin", "POST", calls, input.deepCopy().put("agent_id", str(agent,"id"))).statusCode()).isEqualTo(403);
        var started = request("admin", "POST", calls, input);
        assertThat(started.statusCode()).isEqualTo(202);
        var queued = ok(started);
        assertThat(str(queued,"status")).isEqualTo("QUEUED");
        String callId = str(queued, "id"), poll = calls + "/" + callId;
        assertThat(request("developer", "GET", poll, null).statusCode()).isEqualTo(404);
        var done = awaitCall(poll);
        assertThat(str(done,"status")).isEqualTo("SUCCEEDED");
        assertThat(str(done,"actual_output")).isEqualTo("购买后7天内且未使用，可以申请退款。");
        assertThat(done.hasNonNull("started_at") && done.hasNonNull("finished_at")).isTrue();
        assertThat(ok(request("admin", "GET", path + "/retests", null))).isEqualTo(arr());
        var review = retest(record).put("call_id", callId);
        assertThat(request("admin", "POST", path + "/retests", review).statusCode()).isEqualTo(400);
        var saved = ok(request("admin", "POST", path + "/retests", review.put("actual_output", str(done, "actual_output"))));
        assertThat(str(saved,"source")).isEqualTo("SIMULATED");
        assertThat(str(saved,"agent_id")).isEqualTo("agent-demo-B");
        assertThat(stored(str(record,"id"))).isEqualTo(record);
    }

    @Test void agentErrorDoesNotCountAsFailedRetest() throws Exception {
        var record = ok(request("admin", "POST", "/failure-cases", example().put("pass_criteria", "订单状态正确")
            .put("input", "查询订单 DEMO-024 的状态。")));
        String path = "/failure-cases/" + str(record, "id"), calls = path + "/retest-calls";
        var queued = ok(request("admin", "POST", calls, obj("agent_id", "agent-demo-A", "case_updated_at", record.get("updated_at"))));
        var failed = awaitCall(calls + "/" + str(queued, "id"));
        assertThat(str(failed,"status")).isEqualTo("CALL_ERROR");
        assertThat(str(failed,"error_code")).isEqualTo("HTTP_503");
        assertThat(failed.has("actual_output")).isFalse();
        assertThat(ok(request("admin", "GET", path + "/retests", null))).isEqualTo(arr());
    }

    private ObjectNode batchItem(JsonNode record) {
        return obj("id", record.get("id"), "case_updated_at", record.get("updated_at"));
    }
    @Test void batchKeepsOrderSurvivesOneErrorAndRequiresIndividualReview() throws Exception {
        var items = arr();
        for (var input : List.of("购买后多久可以申请退款？", "查询订单 DEMO-024 的状态。", "企业版支持多少成员？")) {
            var record = ok(request("admin", "POST", "/failure-cases", example().put("input", input).put("pass_criteria", "核对原始问题")));
            items.add(batchItem(record));
        }
        String path = "/failure-cases/retest-batches";
        var payload = obj("project_id", "project-demo", "agent_id", "agent-demo-B", "request_id", "mixed-results", "cases", items);
        var response = request("admin", "POST", path, payload);
        assertThat(response.statusCode()).isEqualTo(202);
        var batch = ok(response);
        String detail = path + "/" + str(batch,"id");
        assertThat(ok(request("admin", "POST", path, payload))).isEqualTo(batch);
        assertThat(request("admin", "POST", path, payload.deepCopy().put("agent_id", "agent-demo-A")).statusCode()).isEqualTo(409);
        assertThat(request("developer", "GET", detail, null).statusCode()).isEqualTo(404);
        var last = items.get(2);
        awaitCall("/failure-cases/" + str(last,"id") + "/retest-calls/" + batch.path("call_ids").get(2).asText());
        var calls = ok(request("admin", "GET", detail, null)).path("items");
        assertThat(calls.size()).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            assertThat(calls.get(i).path("failure_case_id")).isEqualTo(items.get(i).path("id"));
            assertThat(str(calls.get(i), "status")).isEqualTo(i == 1 ? "CALL_ERROR" : "SUCCEEDED");
            assertThat(ok(request("admin", "GET", "/failure-cases/" + str(items.get(i),"id") + "/retests", null))).isEqualTo(arr());
        }
        assertThat(str(calls.get(1), "error_code")).isEqualTo("HTTP_503");
        String history = "/failure-cases/" + str(last,"id") + "/retests";
        var review = retest(stored(str(last,"id"))).put("call_id", str(calls.get(2),"id"))
            .put("actual_output", str(calls.get(2),"actual_output"));
        ok(request("admin", "POST", history, review));
        assertThat(request("admin", "POST", history, review).statusCode()).isEqualTo(409);
        assertThat(ok(request("admin", "GET", history, null)).size()).isOne();
        assertThat(str(ok(request("admin", "GET", detail, null)).path("items").get(2),"verdict")).isEqualTo("PASS");
    }

    @Test void invalidSelectionDoesNotStartAnyCalls() throws Exception {
        var first = batchItem(ok(request("admin", "POST", "/failure-cases", example().put("pass_criteria", "要点"))));
        var missing = batchItem(ok(request("admin", "POST", "/failure-cases", example())));
        var pending = batchItem(ok(collect(failedResult("示例"))));
        var auth = new UsernamePasswordAuthenticationToken("admin", "unused");
        var other = platform.createProject(obj("name", "跨项目批量复测"), auth);
        var foreign = batchItem(ok(request("admin", "POST", "/failure-cases", example().put("pass_criteria", "要点").put("project_id", str(other,"id")))));
        String path = "/failure-cases/retest-batches";
        int before = platform.store.all("failure_case_call").size();
        var payload = obj("project_id", "project-demo", "agent_id", "agent-demo-B", "request_id", "invalid", "cases", arr().add(first));
        assertThat(request("reviewer", "POST", path, payload).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "GET", path + "?project_id=project-demo", null).statusCode()).isEqualTo(403);
        for (var bad : List.of(missing, pending, foreign, first, missing.deepCopy().put("case_updated_at","old"))) {
            payload.set("cases", arr().add(first).add(bad));
            assertThat(request("admin", "POST", path, payload).statusCode()).isIn(400,403,409);
        }
        payload.set("cases", arr().add(first.deepCopy().put("case_updated_at", "old")));
        assertThat(request("admin", "POST", path, payload).statusCode()).isEqualTo(409);
        for (int n : List.of(0, 21)) {
            payload.set("cases", M.valueToTree(Collections.nCopies(n, first)));
            assertThat(request("admin", "POST", path, payload).statusCode()).isEqualTo(400);
        }
        assertThat(platform.store.all("failure_case_call").size()).isEqualTo(before);
    }

    @Test void draftMustBeReviewedAndCannotReplaceNewerEvidence() throws Exception {
        var record = ok(request("admin", "POST", "/failure-cases", example()));
        String id = str(record,"id"), path = "/failure-cases/" + id, drafts = path + "/reason-drafts";
        var data = obj("case_updated_at",record.get("updated_at"),"actual_answer","篡改内容");
        assertThat(request("outsider", "POST", drafts, data).statusCode()).isEqualTo(403);
        var draft = ok(request("reviewer", "POST", drafts, data));
        assertThat(str(draft,"source")).isEqualTo("DEMO");
        assertThat(str(draft,"draft")).contains("30天", "7天").doesNotContain("篡改内容");
        assertThat(stored(id)).isEqualTo(record);
        String confirm = drafts + "/" + str(draft,"id") + "/confirm";
        var edited = obj("failure_reason","原回答误述期限，并遗漏使用条件。", "reference_answer","不应写入");
        assertThat(request("admin", "POST", confirm, edited).statusCode()).isEqualTo(404);
        assertThat(request("reviewer", "POST", confirm, obj("failure_reason","  ")).statusCode()).isEqualTo(400);
        assertThat(stored(id)).isEqualTo(record);
        var updated = ok(request("reviewer", "POST", confirm, edited));
        assertThat(stored(id)).isEqualTo(updated);
        assertThat(updated.path("failure_reason")).isEqualTo(edited.path("failure_reason"));
        assertThat(updated.at("/reason_review/confirmed_by").asText()).isEqualTo("reviewer");
        assertThat(updated.at("/reason_review/edited").asBoolean()).isTrue();
        for (String field : List.of("actual_answer", "input", "status", "reference_answer", "pass_criteria"))
            assertThat(updated.path(field)).isEqualTo(record.path(field));
        assertThat(request("reviewer", "POST", confirm, edited).statusCode()).isEqualTo(409);
        assertThat(request("admin", "PUT", path, example().put("case_updated_at",str(record,"updated_at"))).statusCode()).isEqualTo(409);
        var next = ok(request("reviewer","POST",drafts,obj("case_updated_at",updated.get("updated_at"))));
        var manual = ok(request("admin","PUT",path,example().put("failure_reason","新的人工判断")));
        assertThat(manual.has("reason_review")).isFalse();
        assertThat(request("reviewer","POST",drafts + "/" + str(next,"id") + "/confirm",edited).statusCode()).isEqualTo(409);
        assertThat(stored(id)).isEqualTo(manual);
        var pending = ok(collect(failedResult(null)));
        assertThat(request("admin","POST","/failure-cases/" + str(pending,"id") + "/reason-drafts",
            obj("case_updated_at",pending.get("updated_at"))).statusCode()).isEqualTo(409);
    }

    @Test void retestAdviceIsBoundToReviewerAnswerAndCriteria(@Autowired RetestCalls calls, @Autowired FailureVerificationService verification,
            @Autowired FailureTrackingService tracking) throws Exception {
        var record = ok(request("admin", "POST", "/failure-cases", example().put("pass_criteria", "核对期限和使用条件")));
        String id = str(record, "id"), path = "/failure-cases/" + id;
        var reviewer = new UsernamePasswordAuthenticationToken("reviewer", "unused");
        var data = obj("case_updated_at", record.get("updated_at"), "actual_output", "已使用也可以退。");
        assertThat(request("outsider", "POST", path + "/retest-suggestions", data).statusCode()).isEqualTo(403);
        assertThat(request("reviewer", "POST", path + "/retest-suggestions", data).statusCode()).isEqualTo(503);
        var assistant = org.mockito.Mockito.mock(FailureReasonAssistant.class);
        org.mockito.Mockito.when(assistant.suggestRetest(record.deepCopy(), str(data, "actual_output")))
            .thenAnswer(invocation -> obj("model", "test", "verdict", "PASS", "reason", "模型初判"));
        var controller = new FailureCaseApi(platform, calls, assistant, verification, tracking);
        var suggestion = controller.suggestRetest(id, data, reviewer).getBody();
        assertThat(ok(request("admin", "GET", path + "/retests", null))).isEmpty();
        data.put("suggestion_id", str(suggestion, "id")).put("verdict", "FAIL").put("reason", "错误承诺可退");
        data.set("ai_suggestion", obj("reason", "伪造的依据"));
        assertThat(request("admin", "POST", path + "/retests", data).statusCode()).isEqualTo(404);
        assertThat(request("reviewer", "POST", path + "/retests", data.deepCopy().put("actual_output", "其他内容")).statusCode()).isEqualTo(400);
        var saved = ok(request("reviewer", "POST", path + "/retests", data));
        assertThat(saved.at("/ai_suggestion/reason").asText()).isEqualTo("模型初判");
        assertThat(saved.at("/ai_suggestion/verdict").asText()).isEqualTo("PASS");
        assertThat(saved.at("/ai_suggestion/edited").asBoolean()).isTrue();
        assertThat(str(saved, "verdict")).isEqualTo("FAIL");
        assertThat(request("reviewer", "POST", path + "/retests", data).statusCode()).isEqualTo(409);
        assertThat(stored(id)).isEqualTo(record);
        var changed = ok(request("admin", "PUT", path, example().put("pass_criteria", "新标准")));
        data.set("case_updated_at", changed.get("updated_at"));
        assertThat(request("reviewer", "POST", path + "/retests", data).statusCode()).isEqualTo(409);
        assertThat(ok(request("reviewer", "GET", path + "/retests", null)).get(0)).isEqualTo(saved);
    }

    @Test void analystReceivesOnlyEvidenceAndRejectsInvalidReplies() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var sent = new java.util.concurrent.atomic.AtomicReference<JsonNode>();
        var result = new java.util.concurrent.atomic.AtomicReference<>(obj("choices",arr().add(obj("message",obj("content","遗漏了未使用条件")))));
        server.createContext("/analyze", exchange -> {
            try (exchange) {
                sent.set(M.readTree(exchange.getRequestBody()));
                byte[] bytes = M.writeValueAsBytes(result.get());
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var ai = new FailureReasonAssistant("http://127.0.0.1:"+server.getAddress().getPort()+"/analyze", "test-analysis", "", true);
            var record = example().put("pass_criteria","说明条件").put("created_by","reviewer");
            var draft = ai.draft(record);
            assertThat(str(draft,"source")).isEqualTo("AI");
            assertThat(str(draft,"draft")).isEqualTo("遗漏了未使用条件");
            var evidence = parse(sent.get().at("/messages/1/content").asText());
            assertThat(evidence).isEqualTo(record.deepCopy().retain("input","actual_answer","reference_answer","pass_criteria"));
            var content = (ObjectNode)result.get().at("/choices/0/message");
            content.put("content", "```json\n" + obj("verdict", "REVIEW", "reason", "需核实时间") + "\n```");
            assertThat(str(ai.suggestRetest(record, "本次新回答"), "verdict")).isEqualTo("REVIEW");
            assertThat(parse(sent.get().at("/messages/1/content").asText())).isEqualTo(record.deepCopy()
                .retain("input", "reference_answer", "pass_criteria").put("actual_output", "本次新回答"));
            for (String invalid : List.of("不是JSON", "{}", obj("verdict", "PASS", "reason", " ").toString(),
                    obj("verdict", "OTHER", "reason", "无效").toString())) {
                content.put("content", invalid);
                assertThatThrownBy(() -> ai.suggestRetest(record, "回答")).isInstanceOf(ApiError.class);
            }
            result.set(obj("choices",arr()));
            assertThatThrownBy(() -> ai.draft(record)).isInstanceOf(ApiError.class).hasMessageContaining("有效的草稿");
            assertThat(new FailureReasonAssistant("","","",false).mode()).isEqualTo("DISABLED");
        } finally { server.stop(0); }
    }

    @Test void checksProjectAndRoleAndMissingRecords() throws Exception {
        var created = ok(request("admin", "POST", "/failure-cases", example())); String id = str(created, "id");
        assertThat(request(null, "GET", "/failure-cases?project_id=project-demo", null).statusCode()).isEqualTo(401);
        assertThat(request("outsider", "GET", "/failure-cases?project_id=project-demo", null).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "GET", "/failure-cases/" + id, null).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "POST", "/failure-cases", example()).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "PUT", "/failure-cases/" + id, example()).statusCode()).isEqualTo(403);
        assertThat(request("admin", "GET", "/failure-cases/missing", null).statusCode()).isEqualTo(404);
        assertThat(request("admin", "PUT", "/failure-cases/missing", example()).statusCode()).isEqualTo(404);
        var auth = new UsernamePasswordAuthenticationToken("admin", "unused");
        var project = platform.createProject(obj("name", "失败案例权限测试"), auth); String pid = str(project, "id");
        platform.member(pid, obj("username", "outsider", "role", "VIEWER"), auth);
        assertThat(ok(request("outsider", "GET", "/failure-cases?project_id=" + pid, null)).size()).isZero();
        var local = ok(request("admin", "POST", "/failure-cases", example().put("project_id", pid)));
        assertThat(request("outsider", "GET", "/failure-cases/" + str(local, "id"), null).statusCode()).isEqualTo(200);
        assertThat(request("outsider", "POST", "/failure-cases", example().put("project_id", pid)).statusCode()).isEqualTo(403);
        assertThat(request("outsider", "PUT", "/failure-cases/" + str(local, "id"), example()).statusCode()).isEqualTo(403);
    }
}
