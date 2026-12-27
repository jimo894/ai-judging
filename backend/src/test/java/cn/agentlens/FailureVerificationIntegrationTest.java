package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.*;
import static cn.agentlens.FailureTrackingService.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:verification;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false", "agentlens.password=Demo2026!" })
@AutoConfigureMockMvc
class FailureVerificationIntegrationTest {
    private final String project = id("project"), caseId = id("case"), agent = id("agent");
    private final String base = "/api/v1/failure-cases/", path = base + caseId;
    private final UsernamePasswordAuthenticationToken admin = new UsernamePasswordAuthenticationToken("admin", "unused");
    @Autowired MockMvc mvc;
    @Autowired FailureCaseApi api;
    @Autowired FailureTrackingService tracking;
    @MockitoSpyBean Store store;
    @MockitoSpyBean AgentClient client;

    @BeforeEach void setup() {
        store.insert("project", project, obj("id", project, "members", obj("admin", "ADMIN", "reviewer", "REVIEWER")));
        store.insert("agent", project, obj("id", agent, "name", "客服 B", "adapter", "MOCK", "variant", "B"));
        sample(caseId, "MANUAL");
        action("START", "assignee_id", "admin");
        fix("首轮修复");
    }

    private void sample(String id, String source) {
        store.insert("failure_case", project, obj("id", id, "title", "退款", "status", "CONFIRMED", "source_type", source,
            "input", "能退款吗", "actual_answer", "随时可退", "reference_answer", "7 天内且未使用",
            "pass_criteria", "两项齐全", "updated_at", now()));
    }
    private ObjectNode record() { return store.get(caseId, "failure_case"); }
    private ObjectNode state() { return tracking.current(record()); }
    private void action(String action, Object... values) {
        tracking.act(caseId, project, obj(values).put("action", action).put("revision", state().path("revision").asLong()), admin);
    }
    private void fix(String note) {
        action("SUBMIT_FIX", "target_agent_id", agent, "target_version", "B", "fix_note", note);
    }
    private ObjectNode target() {
        return state().retain("round_id", "target_agent_id", "target_version").put("case_updated_at", str(record(), "updated_at"));
    }
    private ObjectNode manual(String verdict) {
        return target().put("manual_confirmed", true).put("actual_version", "B").put("tested_at", now())
            .put("request_id", id("key")).put("actual_output", "7 天内").put("reason", "人工核对").put("verdict", verdict);
    }
    private JsonNode postJson(String suffix, ObjectNode body, int expected) throws Exception {
        return parse(mvc.perform(post(path + suffix).contentType("application/json").content(body.toString())
            .with(httpBasic("admin", "Demo2026!"))).andExpect(status().is(expected))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
    private JsonNode review(ObjectNode body, int expected) throws Exception { return postJson("/retests", body, expected); }
    private JsonNode stats(String query) throws Exception {
        return parse(mvc.perform(get(base + "analytics?project_id=" + project + query).with(httpBasic("admin","Demo2026!")))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
    private int total(JsonNode stats, String field) {
        int sum = 0;
        for (var day : stats.path("trend")) sum += day.path(field).asInt();
        return sum;
    }
    private void progress(String expected) { assertThat(str(state(), "repair_status")).isEqualTo(expected); }
    private ObjectNode fetch(ObjectNode request) throws Exception {
        var result = postJson("/retest-calls", request.put("agent_id", agent), 202);
        for (int i = 0; i < 200; i++) {
            var call = store.get(str(result, "id"), "failure_case_call");
            if (call.hasNonNull("finished_at")) return call;
            Thread.sleep(10);
        }
        throw new AssertionError("调用未完成");
    }
    private ObjectNode judge(ObjectNode call, String verdict) {
        return target().put("call_id", str(call,"id")).put("actual_output", "自动回答")
            .put("verdict", verdict).put("reason", "人工判定");
    }

    @Test void humanDecisionOverridesSuggestionAndRegressionReopensOnlyOnce() throws Exception {
        sample(id("other"), "EVALUATION_IMPORT");
        var first = manual("FAIL");
        var suggestion = store.insert("retest_suggestion", project, obj("created_by", "admin", "failure_case_id", caseId,
            "case_updated_at", first.get("case_updated_at"), "round_id", first.get("round_id"),
            "answer_hash", hash(obj("actual_output", first.get("actual_output"), "call_id", null)),
            "model", "test", "verdict", "PASS", "reason", "建议通过"));
        progress("PENDING_VERIFICATION");
        first.put("suggestion_id", str(suggestion, "id"));
        var failure = review(first, 201);
        assertThat(failure.at("/ai_suggestion/verdict").asText()).isEqualTo("PASS");
        assertThat(failure.at("/ai_suggestion/edited").asBoolean()).isTrue();
        progress("IN_PROGRESS");
        assertThat(review(first, 200)).isEqualTo(failure);
        assertThat(str(tracking.detail(caseId, project, admin).at("/events/0"), "reason")).isEqualTo("人工核对");
        fix("首轮修复");
        assertThat(state().get("round_id")).isNotEqualTo(first.get("round_id"));
        var early = manual("FAIL");
        var success = review(manual("PASS"), 201);
        progress("VERIFIED");
        assertThat(success.path("version_source").asText()).isEqualTo("DECLARED");
        assertThat(str(review(early, 201), "verification_effect")).isEqualTo("LATE");
        assertThat(state().get("verified_retest_id")).isEqualTo(success.get("id"));
        assertThat(stats("").path("verified_ratio").asDouble()).isEqualTo(0.5);
        assertThat(stats("&source_type=MANUAL").path("verified_ratio").asDouble()).isOne();
        assertThat(stats("&status=PENDING_CONFIRMATION").path("verified_ratio").isNull()).isTrue();
        review(manual("PASS"), 201);
        var regression = manual("FAIL");
        var reopened = review(regression, 201);
        assertThat(review(regression, 200)).isEqualTo(reopened);
        progress("REOPENED");
        assertThat(state().hasNonNull("verified_retest_id")).isFalse();
        assertThat(tracking.detail(caseId, project, admin).at("/events/0/retest_id")).isEqualTo(reopened.get("id"));
        var summary = stats("");
        assertThat(summary.at("/counts/UNASSIGNED").asInt()).isOne();
        assertThat(summary.at("/counts/REOPENED").asInt()).isOne();
        assertThat(summary.at("/counts/VERIFIED").asInt()).isZero();
        assertThat(summary.path("verified_ratio").asDouble()).isZero();
        assertThat(total(summary, "verified")).isEqualTo(2);
        assertThat(total(summary, "reopened")).isOne();
        assertThat(total(stats("&source_type=EVALUATION_IMPORT"), "verified")).isZero();
    }

    @Test void ordinaryHistoryAndInvalidDeclarationsCannotCloseTheRound() throws Exception {
        var ordinary = manual("PASS");
        ordinary.remove("round_id");
        review(ordinary, 201);
        review(manual("PASS").put("manual_confirmed", false), 400);
        review(manual("PASS").put("actual_version", "A"), 400);
        review(manual("PASS").put("tested_at", Instant.EPOCH.toString()), 400);
        review(manual("PASS").put("tested_at", Instant.now().plusSeconds(60).toString()), 400);
        review(manual("PASS").put("target_agent_id", "other"), 409);
        review(manual("PASS").put("target_version", "A"), 409);
        progress("PENDING_VERIFICATION");
        assertThat(store.list("failure_case_retest", project)).hasSize(1);
        assertThat(stats("").at("/counts/PENDING_VERIFICATION").asInt()).isOne();
    }

    @Test void basisUpdatesStartNewRoundsWhileMetadataKeepsEvidence() throws Exception {
        var request = manual("PASS");
        var verified = review(request, 201);
        var update = obj("reference_answer", "7 天内且未使用", "pass_criteria", "两项齐全", "failure_reason", "原因更新");
        api.update(caseId, update, admin);
        action("ASSIGN", "assignee_id", "reviewer");
        action("SET_PRIORITY", "priority", "P0");
        progress("VERIFIED");
        assertThat(state().get("verified_retest_id")).isEqualTo(verified.get("id"));
        api.update(caseId, update.put("reference_answer", "必须在 7 天内且未使用"), admin);
        progress("PENDING_VERIFICATION");
        assertThat(state().path("basis_changed").asBoolean()).isTrue();
        assertThat(state().hasNonNull("last_tested_at")).isFalse();
        assertThat(state().get("round_id")).isNotEqualTo(request.get("round_id"));
        var newRound = state().get("round_id");
        api.update(caseId, update.put("pass_criteria", ""), admin);
        assertThat(state().get("round_id")).isNotEqualTo(newRound);
        assertThat(str(review(manual("PASS"), 409), "code")).isEqualTo("MISSING_CRITERIA");
        assertThat(review(request, 200)).isEqualTo(verified);
        assertThat(store.list("failure_case_retest", project)).hasSize(1);
        progress("PENDING_VERIFICATION");
    }

    @Test void snapshotRejectsOldOrdinarySwitchedAndReconfiguredCalls() throws Exception {
        doReturn(obj("output", "自动回答", "actual_version", "B")).when(client).call(any(), any(), anyString(), anyInt());
        var other = store.insert("agent", project, obj("name", "客服 A", "variant", "A", "adapter", "MOCK"));
        postJson("/retest-calls", target().put("agent_id", str(other, "id")), 409);
        var plain = fetch(obj("case_updated_at", record().get("updated_at")));
        review(judge(plain, "PASS"), 409);
        var old = fetch(target());
        assertThat(old.at("/config_snapshot/config_hash").asText()).isNotBlank();
        fix("重新提交");
        review(judge(old, "PASS"), 409);
        var call = fetch(target());
        store.save(store.get(agent, "agent").put("variant", "A"));
        assertThat(str(review(judge(call, "PASS"), 409), "code")).isEqualTo("STALE_CALL");
        progress("PENDING_VERIFICATION");
    }

    @Test void aModelAliasOrConfigHashCannotVerifyAnAutomaticFix() throws Exception {
        doReturn(obj("output","自动回答","returned_model","B","actual_version","B"))
            .when(client).call(any(),any(),anyString(),anyInt());
        assertThat(str(review(judge(fetch(target()),"PASS"),201),"verification_effect")).isEqualTo("UNVERIFIED_VERSION");
        store.save(store.get(agent,"agent").put("config_hash","B"));
        assertThat(str(review(manual("PASS"),201),"verification_effect")).isEqualTo("UNVERIFIED_VERSION");
        progress("PENDING_VERIFICATION");
    }

    @Test void missingVersionMismatchTimeoutAndLateAutomaticResultsNeverOverrideNewerEvidence() throws Exception {
        var valid = obj("output", "自动回答", "actual_version", "B");
        doReturn(obj("output", "自动回答"), obj("output", "自动回答", "actual_version", "A"), valid, valid)
            .doThrow(new HttpTimeoutException("timeout")).when(client).call(any(), any(), anyString(), anyInt());
        var missing = judge(fetch(target()), "PASS").put("actual_version", "B");
        assertThat(str(review(missing, 201), "verification_effect")).isEqualTo("UNVERIFIED_VERSION");
        assertThat(str(review(judge(fetch(target()), "PASS"), 201), "verification_effect")).isEqualTo("VERSION_MISMATCH");
        var early = fetch(target());
        var latest = fetch(target());
        progress("PENDING_VERIFICATION");
        var pass = judge(latest, "PASS");
        var evidence = review(pass, 201);
        assertThat(review(pass, 200)).isEqualTo(evidence);
        assertThat(str(review(judge(early, "FAIL"), 201), "verification_effect")).isEqualTo("LATE");
        assertThat(state().get("last_tested_at")).isEqualTo(latest.get("finished_at"));
        var timeout = fetch(target());
        assertThat(str(timeout, "error_code")).isEqualTo("TIMEOUT");
        review(judge(timeout, "FAIL"), 400);
        progress("VERIFIED");
        action("REOPEN", "reason", "新增失败样例");
        assertThat(total(stats(""), "reopened")).isOne();
        progress("REOPENED");
    }

    @Test void concurrentRepeatCommitsExactlyOneRetestAndEvent() throws Exception {
        var request = manual("PASS");
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<JsonNode> save = () -> api.addRetest(caseId, request, admin).getBody();
            var a = pool.submit(save);
            var b = pool.submit(save);
            assertThat(a.get(5, TimeUnit.SECONDS).get("id")).isEqualTo(b.get(5, TimeUnit.SECONDS).get("id"));
        }
        assertThat(store.list("failure_case_retest", project)).hasSize(1);
        assertThat(store.list(EVENT, project)).hasSize(3);
        review(request.put("verdict", "FAIL"), 409);
        progress("VERIFIED");
    }

    @Test void externalVersionComesFromResponseOnly() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = "http://127.0.0.1:" + server.getAddress().getPort();
        var adapter = new AgentClient(origin);
        var config = obj("adapter", "HTTP", "endpoint", origin, "variant", "B", "model_version", "B");
        var input = obj("input", "测试", "case_id", caseId);
        server.createContext("/", exchange -> {
            var version = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            var response = obj("output", "自动回答", "model", "B");
            if (!"none".equals(version)) response.put(version, "B");
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            assertThat(adapter.call(config, input, "none", 0).hasNonNull("actual_version")).isFalse();
            assertThat(str(adapter.call(config, input, "model_version", 0), "actual_version")).isEqualTo("B");
            assertThat(str(adapter.call(config, input, "agent_version", 0), "actual_version")).isEqualTo("B");
        } finally { server.stop(0); }
    }

    @Test void eventDatesAreIndependentOfCaseCreationAndUseBeijingMidnight() throws Exception {
        var zone = ZoneId.of("Asia/Shanghai");
        var yesterday = LocalDate.now(zone).minusDays(1);
        var midnight = yesterday.atStartOfDay(zone).toInstant();
        store.save(record().put("created_at", midnight.minusSeconds(86400 * 15).toString()));
        store.insert(EVENT, project, obj("failure_case_id", caseId, "action", "VERIFICATION_PASS",
            "created_at", midnight.minusNanos(1).toString()));
        store.insert(EVENT, project, obj("failure_case_id", caseId, "action", "REGRESSION_FAIL",
            "created_at", midnight.toString()));
        store.insert(EVENT, id("other"), obj("failure_case_id", caseId, "action", "VERIFICATION_PASS",
            "created_at", midnight.toString()));
        var summary = stats("&days=7");
        assertThat(total(summary, "count")).isZero();
        assertThat(total(summary, "verified")).isOne();
        assertThat(summary.at("/trend/4/verified").asInt()).isOne();
        assertThat(summary.at("/trend/5/reopened").asInt()).isOne();
        assertThat(total(stats("&date_from=" + yesterday), "verified")).isZero();
    }

    @Test void eventFailureRollsBackReviewAndProgressAndCaseEdit() {
        var request = manual("PASS");
        doThrow(new DataIntegrityViolationException("simulated failure")).when(store).insert(eq(EVENT), eq(project), any());
        assertThatThrownBy(() -> api.addRetest(caseId, request, admin)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> api.update(caseId, obj("reference_answer", "另一份参考答案"), admin))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(str(record(),"reference_answer")).isEqualTo("7 天内且未使用");
        assertThat(store.list("failure_case_retest", project)).isEmpty();
        assertThat(store.list(EVENT, project)).hasSize(2);
        progress("PENDING_VERIFICATION");
    }
}
