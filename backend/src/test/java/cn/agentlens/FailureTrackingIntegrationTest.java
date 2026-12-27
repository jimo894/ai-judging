package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;
import static cn.agentlens.FailureTrackingService.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:tracking;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false", "agentlens.password=Demo2026!" })
@AutoConfigureMockMvc
class FailureTrackingIntegrationTest {
    private static final String BASE = "/api/v1/failure-cases/";
    private final String project = id("project");
    private final String caseId = id("case");
    private final String agent = id("agent");
    private final String path = BASE + caseId + "/tracking";
    private final String list = BASE + "analytics/cases?project_id=" + project + "&sort=repair";
    private final UsernamePasswordAuthenticationToken admin = new UsernamePasswordAuthenticationToken("admin", "unused");
    @Autowired MockMvc mvc;
    @Autowired FailureTrackingService service;
    @MockitoSpyBean Store store;

    @BeforeEach void setup() {
        store.insert("project", project, obj("id", project, "members", obj("admin", "ADMIN", "developer", "DEVELOPER",
            "reviewer", "REVIEWER", "outsider", "VIEWER")));
        store.insert("agent", project, obj("id", agent, "name", "模拟 B"));
        sample(caseId);
    }

    private ObjectNode sample(String id) {
        return store.insert("failure_case", project, obj("id", id, "title", "退款期限", "status", "CONFIRMED",
            "input", "能退款吗", "actual_answer", "随时可退", "reference_answer", "7 天内且未使用",
            "pass_criteria", "两项齐全", "updated_at", now()));
    }

    private JsonNode read(String url, String user) throws Exception {
        return parse(mvc.perform(get(url).with(httpBasic(user, "Demo2026!"))).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode postAction(String user, int expected, int revision, String action, Object... fields) throws Exception {
        var body = obj(fields).put("action", action).put("revision", revision);
        return parse(mvc.perform(post(path + "/actions").contentType("application/json").content(body.toString())
            .with(httpBasic(user, "Demo2026!"))).andExpect(status().is(expected))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode submit(int revision, String version) throws Exception {
        return postAction("developer", 200, revision, "SUBMIT_FIX", "target_agent_id", agent,
            "target_version", version, "fix_note", "补充退款条件");
    }

    @Test void defaultsAreVirtualAndHistoryDoesNotCloseARepair() throws Exception {
        store.insert("failure_case_retest", project, obj("failure_case_id", caseId, "verdict", "PASS",
            "reference_snapshot", "7 天内且未使用", "criteria_snapshot", "两项齐全"));
        var initial = read(path, "outsider");
        assertThat(initial.path("allowed_actions").isEmpty()).isTrue();
        assertThat(initial.at("/tracking/revision").asInt()).isZero();
        var page = read(list + "&repair_status=PENDING", "reviewer");
        assertThat(page.at("/items/0/tracking/repair_status").asText()).isEqualTo("PENDING");
        for (String field : List.of("assignee_id", "category", "priority"))
            assertThat(page.at("/items/0/tracking/" + field).isNull()).isTrue();
        assertThat(page.at("/items/0/latest_retest/verdict").asText()).isEqualTo("PASS");
        assertThat(store.list(KIND, project)).isEmpty();
        assertThat(store.list(EVENT, project)).isEmpty();
    }

    @Test void assignmentPriorityClassificationFixAndResubmissionPreserveOriginalAndDeltas() throws Exception {
        var original = store.get(caseId, "failure_case");
        postAction("admin", 200, 0, "ASSIGN", "assignee_id", "developer");
        postAction("developer", 200, 1, "SET_PRIORITY", "priority", "P0");
        var classified = postAction("reviewer", 200, 2, "CLASSIFY", "category", "MISSING_CONDITION");
        assertThat(classified.at("/tracking/repair_status").asText()).isEqualTo("PENDING");
        postAction("developer", 200, 3, "START");
        var first = submit(4, "B-1");
        assertThat(first.at("/tracking/repair_status").asText()).isEqualTo("PENDING_VERIFICATION");
        String round = first.at("/tracking/round_id").asText();
        assertThat(round).isNotBlank();
        var reassigned = postAction("admin", 200, 5, "ASSIGN", "assignee_id", "admin");
        assertThat(reassigned.at("/tracking/round_id").asText()).isEqualTo(round);
        submit(6, "B-2");
        var refreshed = read(path + "?project_id=" + project, "outsider");
        assertThat(refreshed.at("/tracking/round_id").asText()).isNotEqualTo(round);
        assertThat(refreshed.at("/tracking/revision").asInt()).isEqualTo(7);
        assertThat(refreshed.at("/events/0/before/target_version").asText()).isEqualTo("B-1");
        assertThat(refreshed.at("/events/0/after/target_version").asText()).isEqualTo("B-2");
        assertThat(refreshed.at("/events/0/after").has("fix_note")).isFalse();
        assertThat(refreshed.at("/events/2/after/fix_note").asText()).isEqualTo("补充退款条件");
        assertThat(refreshed.at("/events/4/actor").asText()).isEqualTo("reviewer");
        assertThat(refreshed.at("/events/5/after")).isEqualTo(obj("priority", "P0"));
        assertThat(refreshed.at("/events/6/after")).isEqualTo(obj("assignee_id", "developer"));
        assertThat(refreshed.path("events").toString()).doesNotContain("actual_answer", "reference_answer", "pass_criteria");
        assertThat(store.list(KIND, project)).hasSize(1);
        assertThat(store.list(EVENT, project)).hasSize(7);
        assertThat(store.get(caseId, "failure_case")).isEqualTo(original);
        assertThat(read(list + "&repair_status=PENDING_VERIFICATION", "developer").at("/items/0/tracking/priority").asText()).isEqualTo("P0");
        // An ordinary review started before the assignment is still accepted and leaves the round alone.
        mvc.perform(post(BASE + caseId + "/retests").with(httpBasic("reviewer", "Demo2026!")).contentType("application/json")
            .content(obj("case_updated_at", original.get("updated_at"), "verdict", "PASS", "actual_output", "7 天内且未使用",
                "reason", "符合条件").toString())).andExpect(status().isCreated());
        assertThat(read(path, "outsider")).isEqualTo(refreshed);
    }

    @Test void rolesMembershipAndInputsAreEnforcedOnTheServer() throws Exception {
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "?project_id=project-demo").with(httpBasic("admin", "Demo2026!"))).andExpect(status().isForbidden());
        var foreign = store.insert("failure_case", "project-private", obj("title", "其他项目"));
        mvc.perform(get(BASE + str(foreign, "id") + "/tracking").with(httpBasic("admin", "Demo2026!"))).andExpect(status().isForbidden());
        postAction("outsider", 403, 0, "CLASSIFY", "category", "OTHER");
        for (String action : List.of("ASSIGN", "SET_PRIORITY", "START", "SUBMIT_FIX"))
            postAction("reviewer", 403, 0, action);
        postAction("reviewer", 400, 0, "CLASSIFY", "category", "OTHER", "priority", "P0");
        postAction("admin", 403, 0, "ASSIGN", "project_id", "project-demo", "assignee_id", "developer");
        postAction("admin", 403, 0, "START", "assignee_id", "unknown");
        var scope = store.get(project, "project");
        ((ObjectNode) scope.get("members")).remove("outsider");
        store.save(scope);
        postAction("admin", 403, 0, "ASSIGN", "assignee_id", "outsider");
        postAction("admin", 400, 0, "START");
        postAction("admin", 400, 0, "SET_PRIORITY", "priority", "P3");
        postAction("admin", 400, 0, "CLASSIFY", "category", "unrecognized");
        postAction("admin", 400, 0, "VERIFY");
        postAction("admin", 409, 0, "SUBMIT_FIX");
        postAction("admin", 409, 0, "REOPEN", "reason", "尚未验证");
        assertThat(store.list(KIND, project)).isEmpty();
        postAction("developer", 200, 0, "START", "assignee_id", "developer");
        postAction("admin", 403, 1, "SUBMIT_FIX", "fix_note", "修复", "target_agent_id", "agent-demo-A", "target_version", "v1");
        postAction("admin", 400, 1, "SUBMIT_FIX", "fix_note", "修复", "target_agent_id", agent, "target_version", "  ");
        postAction("admin", 400, 1, "SUBMIT_FIX", "fix_note", " ", "target_agent_id", agent, "target_version", "v2");
        var record = store.get(caseId, "failure_case");
        store.save(record.put("status", "PENDING_CONFIRMATION"));
        assertThat(postAction("admin", 409, 1, "SUBMIT_FIX").path("code").asText()).isEqualTo("REFERENCE_UNCONFIRMED");
        store.save(record.put("status", "CONFIRMED").putNull("pass_criteria"));
        assertThat(postAction("admin", 409, 1, "SUBMIT_FIX").path("code").asText()).isEqualTo("MISSING_CRITERIA");
        assertThat(store.list(EVENT, project)).hasSize(1);
    }

    @Test void verifiedFixtureRequiresReasonAndReopenedCasesSortFirst() throws Exception {
        postAction("admin", 200, 0, "START", "assignee_id", "developer");
        submit(1, "v1");
        var verified = store.list(KIND, project).getFirst();
        store.save(verified.put("repair_status", "VERIFIED").put("verified_retest_id", "review-42"));
        postAction("admin", 200, 2, "SET_PRIORITY", "priority", "P2");
        postAction("reviewer", 400, 3, "REOPEN", "reason", " ");
        var reopened = postAction("reviewer", 200, 3, "REOPEN", "reason", "同版本出现回归");
        assertThat(reopened.at("/events/0/retest_id").asText()).isEqualTo("review-42");
        assertThat(reopened.at("/events/0/reason").asText()).isEqualTo("同版本出现回归");
        assertThat(reopened.at("/tracking/verified_retest_id").isNull()).isTrue();
        String urgent = id("case");
        sample(urgent);
        service.act(urgent, project, obj("action", "SET_PRIORITY", "priority", "P0", "revision", 0), admin);
        sample(id("case"));
        var items = read(list, "reviewer").get("items");
        assertThat(items.size()).isEqualTo(3);
        assertThat(items.at("/0/id").asText()).isEqualTo(caseId);
        assertThat(items.at("/1/id").asText()).isEqualTo(urgent);
        assertThat(read(list + "&repair_status=REOPENED", "admin").get("total").asInt()).isOne();
        postAction("admin", 200, 4, "START");
    }

    @Test void concurrentFirstWritesAndStaleEditsCannotOverwrite() throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> write = () -> {
                gate.await();
                try {
                    service.act(caseId, project, obj("action", "ASSIGN", "assignee_id", "developer", "revision", 0), admin);
                    return 200;
                } catch (ApiError ex) { return ex.status; }
            };
            var one = pool.submit(write);
            var two = pool.submit(write);
            gate.countDown();
            assertThat(List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        }
        postAction("admin", 200, 1, "SET_PRIORITY", "priority", "P0");
        var stale = postAction("developer", 409, 1, "SET_PRIORITY", "priority", "P2");
        assertThat(str(stale, "code")).isEqualTo("TRACKING_CONFLICT");
        assertThat(store.list(EVENT, project)).hasSize(2);
        assertThat(store.list(KIND, project)).singleElement().satisfies(row -> assertThat(str(row, "priority")).isEqualTo("P0"));
    }

    @Test void eventInsertFailureRollsBackState() {
        doThrow(new DataIntegrityViolationException("test event rollback")).when(store).insert(eq(EVENT), eq(project), any());
        assertThatThrownBy(() -> service.act(caseId, project,
            obj("action", "START", "revision", 0, "assignee_id", "admin"), admin)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.list(KIND, project)).isEmpty();
        assertThat(store.list(EVENT, project)).isEmpty();
    }
}
