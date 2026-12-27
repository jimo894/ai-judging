package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.List;
import java.util.Map;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:failureanalytics;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false", "agentlens.password=Demo2026!" })
@AutoConfigureMockMvc
@Transactional
class FailureAnalyticsIntegrationTest {
    private static final String BASE = "/api/v1/failure-cases/analytics";
    private static final String PROJECT = "?project_id=analysis";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final LocalDate today = LocalDate.now(ZONE);
    private final Instant midnight = today.atStartOfDay(ZONE).toInstant();
    @Autowired MockMvc mvc;
    @Autowired Store store;

    private ObjectNode sample(String id, String title, String source, String status, String criteria, Instant created) {
        return store.insert("failure_case", "analysis", obj("id", id, "title", title, "source_type", source,
            "input", "购买后多久可以申请退款？", "actual_answer", "30 天内均可退款", "reference_answer", "7 天内且未使用",
            "pass_criteria", criteria, "status", status, "created_at", created.toString(), "updated_at", now()));
    }

    private ObjectNode retest(String id, String caseId, String verdict, Instant submitted, String criteria) {
        return store.insert("failure_case_retest", "analysis", obj("id", id, "failure_case_id", caseId,
            "reference_snapshot", "7 天内且未使用", "criteria_snapshot", criteria, "created_at", submitted.toString(),
            "verdict", verdict, "created_by", "reviewer", "actual_output", "示例复测输出", "reason", "人工判断"));
    }

    @BeforeEach void sixCases() {
        store.insert("project", "analysis", obj("id", "analysis", "members", obj("reviewer", "VIEWER")));
        sample("pending", "导入后待确认", "EVALUATION_IMPORT", "PENDING_CONFIRMATION", null, midnight.minusSeconds(6 * 86400));
        sample("missing", "尚未填写标准", "MANUAL", "CONFIRMED", "  ", midnight.minusSeconds(4 * 86400));
        sample("untested", "等待首次复测", "MANUAL", "CONFIRMED", "两项", midnight.minusSeconds(2 * 86400));
        sample("pass", "期限和条件均正确", "MANUAL", "CONFIRMED", "两项", midnight.minusSeconds(1));
        sample("fail", "通过后遗漏条件", "MANUAL", "CONFIRMED", "两项", midnight.minusSeconds(3600));
        sample("changed", "更新了验收标准", "EVALUATION_IMPORT", "CONFIRMED", "两项", midnight);
        retest("pass-1", "pass", "PASS", midnight, "两项");
        retest("fail-1", "fail", "PASS", midnight.minusSeconds(60), "两项");
        var latest = retest("fail-2", "fail", "FAIL", midnight, "两项");
        store.save(latest.put("finished_at", midnight.minusSeconds(120).toString())
            .set("ai_suggestion", obj("verdict", "PASS")));
        retest("changed-1", "changed", "PASS", midnight, "只查期限");
    }

    private JsonNode read(String path) throws Exception {
        var response = mvc.perform(get(path).with(httpBasic("reviewer", "Demo2026!")))
            .andExpect(status().isOk()).andReturn().getResponse();
        return parse(response.getContentAsString(StandardCharsets.UTF_8));
    }

    @Test void eachCardFindsItsCaseAndDoesNotExposeAnswers() throws Exception {
        var summary = read(BASE + PROJECT);
        assertThat(summary.get("counts")).isEqualTo(obj("TOTAL", 6, "PENDING_CONFIRMATION", 1, "MISSING_CRITERIA", 1,
            "UNTESTED", 1, "LATEST_PASS", 1, "LATEST_FAIL", 1, "BASIS_CHANGED", 1,
            "UNASSIGNED", 6, "PENDING_VERIFICATION", 0, "VERIFIED", 0, "REOPENED", 0));
        assertThat(summary.get("sources")).isEqualTo(obj("MANUAL", 4, "EVALUATION_IMPORT", 2));
        assertThat(summary.get("trend").size()).isEqualTo(7);
        assertThat(summary.at("/trend/5/count").asInt()).isEqualTo(2);
        assertThat(summary.at("/trend/6")).isEqualTo(obj("date", today.toString(), "count", 1, "verified", 0, "reopened", 0));
        assertThat(read(BASE + "/cases" + PROJECT).get("items").size()).isEqualTo(6);
        var expected = Map.of("PENDING_CONFIRMATION", "pending", "MISSING_CRITERIA", "missing", "UNTESTED", "untested",
            "LATEST_PASS", "pass", "LATEST_FAIL", "fail", "BASIS_CHANGED", "changed");
        for (var entry : expected.entrySet()) {
            var page = read(BASE + "/cases" + PROJECT + "&metric=" + entry.getKey());
            assertThat(page.get("total").asInt()).isOne();
            assertThat(page.at("/items/0/id").asText()).isEqualTo(entry.getValue());
            assertThat(page.toString()).doesNotContain("actual_output", "actual_answer", "reference_snapshot");
            if (entry.getValue().equals("fail")) assertThat(page.at("/items/0/latest_retest/id").asText()).isEqualTo("fail-2");
        }
    }

    @Test void beijingDayFiltersCasesOnlyAndBothEndpointsAgree() throws Exception {
        String day = today.minusDays(1).toString();
        String query = PROJECT + "&source_type=MANUAL&status=CONFIRMED&date_from=" + day + "&date_to=" + day;
        var summary = read(BASE + query + "&days=30");
        assertThat(summary.get("timezone").asText()).isEqualTo("Asia/Shanghai");
        assertThat(summary.get("trend").size()).isEqualTo(30);
        assertThat(summary.at("/trend/28/count").asInt()).isEqualTo(2);
        assertThat(summary.at("/trend/29/count").asInt()).isZero();
        assertThat(summary.at("/counts/TOTAL").asInt()).isEqualTo(2);
        assertThat(summary.at("/counts/LATEST_FAIL").asInt()).isOne();
        assertThat(summary.at("/counts/LATEST_PASS").asInt()).isOne();
        var page = read(BASE + "/cases" + query + "&page_size=1&page=2");
        assertThat(page.get("total").asInt()).isEqualTo(2);
        assertThat(page.get("items").size()).isOne();
        assertThat(page.at("/items/0/id").asText()).isEqualTo("fail");
        assertThat(read(BASE + PROJECT + "&source_type=MANUAL&status=PENDING_CONFIRMATION").at("/counts/TOTAL").asInt()).isZero();
        assertThat(read(BASE + "/cases" + PROJECT + "&page=2147483647").get("items").size()).isZero();
    }

    @Test void submissionTiesMatchHistoryAndChangedEvidenceIsNeverCurrent() throws Exception {
        retest("a-first", "fail", "PASS", midnight, "两项");
        var history = read("/api/v1/failure-cases/fail/retests");
        var page = read(BASE + "/cases" + PROJECT + "&metric=LATEST_PASS");
        assertThat(page.get("total").asInt()).isEqualTo(2);
        assertThat(page.at("/items/1/latest_retest/id")).isEqualTo(history.at("/0/id"));
        store.save(store.get("pass", "failure_case").put("reference_answer", "修订后的参考答案"));
        store.save(store.get("fail", "failure_case").putNull("pass_criteria"));
        var counts = read(BASE + PROJECT).get("counts");
        assertThat(counts.get("BASIS_CHANGED").asInt()).isEqualTo(3);
        assertThat(counts.get("MISSING_CRITERIA").asInt()).isEqualTo(2);
        assertThat(counts.get("LATEST_PASS").asInt()).isZero();
        assertThat(counts.get("LATEST_FAIL").asInt()).isZero();
    }

    @Test void onlyAuthorizedProjectAndManualEvidenceContribute() throws Exception {
        store.insert("failure_case", "project-private", obj("title", "其他项目"));
        store.insert("failure_case_retest", "project-private", obj("failure_case_id", "untested", "verdict", "FAIL"));
        store.insert("retest_suggestion", "analysis", obj("failure_case_id", "untested", "verdict", "PASS"));
        store.insert("failure_case_retest", "analysis", obj("failure_case_id", "untested", "verdict", "REVIEW"));
        store.save(store.get("untested", "failure_case").putNull("source_type"));
        assertThat(read(BASE + PROJECT).at("/counts/TOTAL").asInt()).isEqualTo(6);
        assertThat(read(BASE + PROJECT + "&source_type=UNKNOWN").at("/counts/UNTESTED").asInt()).isOne();
        for (String endpoint : List.of(BASE, BASE + "/cases")) {
            mvc.perform(get(endpoint + PROJECT)).andExpect(status().isUnauthorized());
            mvc.perform(get(endpoint + "?project_id=project-private").with(httpBasic("reviewer", "Demo2026!")))
                .andExpect(status().isForbidden());
        }
    }

    @Test void invalidFiltersAndPaginationReturnBadRequest() throws Exception {
        for (String query : List.of("?days=7", PROJECT + "&days=9", PROJECT + "&date_from=2026-02-29",
                PROJECT + "&date_from=2026-02-01&date_to=2026-01-31", PROJECT + "&status=FAIL",
                "/cases" + PROJECT + "&source_type=other", "/cases" + PROJECT + "&metric=FIXED",
                "/cases" + PROJECT + "&page_size=101", "/cases" + PROJECT + "&page=abc")) {
            mvc.perform(get(BASE + query).with(httpBasic("reviewer", "Demo2026!"))).andExpect(status().isBadRequest());
        }
    }
}
