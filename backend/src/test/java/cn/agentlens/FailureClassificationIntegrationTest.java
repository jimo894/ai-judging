package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static cn.agentlens.Json.*;
import static cn.agentlens.FailureTrackingService.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:classification;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false", "agentlens.password=Demo2026!", "agentlens.reason.model=review-test",
    "agentlens.reason.key=" })
@AutoConfigureMockMvc
class FailureClassificationIntegrationTest {
    private static HttpServer server;
    private static volatile String response;
    private static volatile JsonNode sent;
    private static final String BASE = "/api/v1/failure-cases/";
    private final String project = id("project"), caseId = id("case"), path = BASE + caseId;
    private final String stats = BASE + "analytics?project_id=" + project;
    private final String rows = BASE + "analytics/cases?project_id=" + project;
    private final UsernamePasswordAuthenticationToken reviewer = new UsernamePasswordAuthenticationToken("reviewer", "unused");
    @Autowired MockMvc mvc;
    @Autowired FailureCaseApi api;
    @Autowired FailureTrackingService tracking;
    @MockitoSpyBean Store store;

    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                sent = parse(M.readTree(exchange.getRequestBody()).at("/messages/1/content").asText());
                byte[] bytes = M.writeValueAsBytes(obj("choices", List.of(obj("message", obj("content", response)))));
                exchange.sendResponseHeaders(response == null ? 503 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        registry.add("agentlens.reason.endpoint", () -> "http://127.0.0.1:" + server.getAddress().getPort());
    }
    @AfterAll static void stopServer() { server.stop(0); }

    private ObjectNode suggestion() {
        return obj("draft", "回答没有提到未使用条件。", "category", "MISSING_CONDITION",
            "evidence", List.of(obj("field","actual_answer","quote","7 天内可退"), obj("field","reference_answer","quote","未使用")),
            "checks", List.of("复查退货条件是否齐全"), "scenario_tags", List.of("售后","退款"));
    }
    @BeforeEach void setup() {
        response = suggestion().toString();
        store.insert("project", project, obj("id", project, "members", obj("admin", "ADMIN", "reviewer", "REVIEWER", "outsider", "VIEWER")));
        sample(caseId);
    }
    private void sample(String id) {
        store.insert("failure_case", project, obj("id", id, "title", "退款", "status", "CONFIRMED", "source_type", "MANUAL",
            "input", "可以退吗", "actual_answer", "7 天内可退", "reference_answer", "7 天内且未使用",
            "failure_reason", "待复核", "pass_criteria", "两项齐全", "updated_at", now()));
    }
    private ObjectNode record() { return store.get(caseId, "failure_case"); }
    private JsonNode read(String url) throws Exception {
        return parse(mvc.perform(get(url).with(httpBasic("outsider", "Demo2026!"))).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
    private JsonNode write(String url, ObjectNode body, int code) throws Exception {
        return parse(mvc.perform(post(url).contentType("application/json").content(body.toString())
            .with(httpBasic("reviewer", "Demo2026!"))).andExpect(status().is(code))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
    private JsonNode draft(int code) throws Exception {
        return write(path + "/reason-drafts", obj("case_updated_at", record().get("updated_at"), "trace","forged"), code);
    }
    private String confirm(JsonNode draft) { return path + "/reason-drafts/" + str(draft,"id") + "/confirm"; }
    private JsonNode group(JsonNode summary, String key) {
        for (var row : summary.path("category_ranking")) if (key.equals(str(row,"category"))) return row;
        throw new AssertionError(key);
    }

    @Test void proposalHasNoEffectUntilConfirmedAndReclassificationMovesExactlyOneCase() throws Exception {
        var before = read(stats);
        var draft = draft(201);
        assertThat(sent).isEqualTo(record().retain("input", "actual_answer", "reference_answer", "pass_criteria"));
        assertThat(draft.get("evidence")).isEqualTo(suggestion().get("evidence"));
        assertThat(read(stats)).isEqualTo(before);
        assertThat(store.list(KIND, project)).isEmpty();
        assertThat(store.list(EVENT, project)).isEmpty();
        var body = obj("failure_reason", "退款限制遗漏", "category", "FALSE_PROMISE",
            "scenario_tags", List.of("售后", "售后", "电商"), "model","forged", "evidence", List.of("forged"));
        var reviewed = write(confirm(draft), body, 200).path("reason_review");
        assertThat(str(reviewed,"source")).isEqualTo("AI");
        assertThat(str(reviewed,"model")).isEqualTo("review-test");
        assertThat(str(reviewed,"suggested_category")).isEqualTo("MISSING_CONDITION");
        assertThat(str(reviewed,"confirmed_category")).isEqualTo("FALSE_PROMISE");
        assertThat(reviewed.path("evidence")).isEqualTo(draft.get("evidence"));
        assertThat(reviewed.path("confirmed_tags")).isEqualTo(arr().add("售后").add("电商"));
        for (var key : List.of("edited","category_edited","tags_edited")) assertThat(reviewed.path(key).asBoolean()).isTrue();
        assertThat(read(path + "/tracking").at("/events/0/after/category").asText()).isEqualTo("FALSE_PROMISE");
        assertThat(group(read(stats),"FALSE_PROMISE").path("total").asInt()).isOne();
        write(confirm(draft), body, 409);
        write(path + "/tracking/actions", obj("action","CLASSIFY","revision",1,"category","FACT_ERROR"), 200);
        var after = read(stats);
        assertThat(after.at("/counts/TOTAL").asInt()).isOne();
        assertThat(group(after,"FALSE_PROMISE").path("total").asInt()).isZero();
        assertThat(group(after,"FACT_ERROR").path("total").asInt()).isOne();
        assertThat(group(after,"UNCLASSIFIED").path("total").asInt()).isZero();
        assertThat(read(rows + "&category=FACT_ERROR").at("/items/0/tracking/scenario_tags")).isEqualTo(reviewed.get("confirmed_tags"));
        assertThat(store.list(EVENT, project)).hasSize(2);
    }

    @Test void rankingDrillAndSummaryUseSameScopeIncludingLegacyAndUnknownTypes() throws Exception {
        for (int i = 0; i < 4; i++) {
            String id = id("tracked");
            sample(id);
            store.insert(KIND, project, obj("failure_case_id", id, "category", i == 3 ? "retired" : "FACT_ERROR",
                "assignee_id", i < 2 ? "admin" : "reviewer", "priority", i == 2 ? "P2" : "P0",
                "repair_status", i == 0 ? "VERIFIED" : "REOPENED"));
        }
        store.insert(KIND, id("other"), obj("failure_case_id",caseId,"category","OTHER","assignee_id","private"));
        var all = read(stats);
        assertThat(all.path("assignees").toString()).doesNotContain("private");
        assertThat(all.at("/category_ranking/0/category").asText()).isEqualTo("FACT_ERROR");
        assertThat(group(all,"FACT_ERROR")).isEqualTo(obj("category","FACT_ERROR","total",3,"unresolved",2));
        assertThat(group(all,"UNCLASSIFIED").path("total").asInt()).isEqualTo(2);
        assertThat(read(rows + "&category=UNCLASSIFIED").path("total").asInt()).isEqualTo(2);
        String filter = "&priority=P0&assignee_id=admin";
        var scope = read(stats + filter);
        assertThat(scope.at("/counts/TOTAL").asInt()).isEqualTo(2);
        assertThat(scope.get("verified_ratio").asDouble()).isEqualTo(0.5);
        assertThat(group(scope, "FACT_ERROR").path("unresolved").asInt()).isOne();
        assertThat(read(rows + filter + "&category=FACT_ERROR&unresolved=true").path("total").asInt()).isOne();
        assertThat(read(rows + "&priority=UNSET&assignee_id=@unassigned").at("/items/0/id").asText()).isEqualTo(caseId);
        for (String query : List.of("&category=invalid", "&priority=P9", "&unresolved=maybe"))
            mvc.perform(get(stats + query).with(httpBasic("admin","Demo2026!"))).andExpect(status().isBadRequest());
    }

    @Test void oldReasonOnlyConfirmationNeverReplacesAnExistingCategory() throws Exception {
        write(path + "/tracking/actions", obj("action","CLASSIFY","revision",0,"category","OTHER",
            "scenario_tags",List.of("售后")), 200);
        var draft = draft(201);
        var original = tracking.current(record());
        var body = obj("failure_reason","确认原因");
        mvc.perform(post(confirm(draft)).contentType("application/json").content(body.toString())
            .with(httpBasic("outsider","Demo2026!"))).andExpect(status().isForbidden());
        mvc.perform(post(confirm(draft)).contentType("application/json").content(body.toString())
            .with(httpBasic("admin","Demo2026!"))).andExpect(status().isNotFound());
        write(confirm(draft), body, 200);
        assertThat(tracking.current(record())).isEqualTo(original);
        assertThat(store.list(EVENT, project)).hasSize(1);
        assertThat(group(read(stats),"OTHER").path("total").asInt()).isOne();
    }

    @Test void faultyOutputIsRejectedAndUserCanClassifyWithoutAssistant() throws Exception {
        var ungrounded = suggestion();
        ((ObjectNode)ungrounded.at("/evidence/0")).put("quote","杜撰的错误");
        for (var invalid : List.of("{bad json", "{}", "[]", ungrounded.toString(),
                suggestion().put("category","TOOL_ERROR").toString(), suggestion().put("draft","检索服务发生故障").toString(),
                suggestion().put("checks","invalid").toString(), suggestion() + " trailing")) {
            response = invalid;
            assertThat(str(draft(502),"code")).isEqualTo("MODEL_ERROR");
        }
        response = null;
        draft(502);
        assertThat(store.list("failure_reason_draft", project)).isEmpty();
        assertThat(str(record(),"failure_reason")).isEqualTo("待复核");
        response = suggestion().put("category","FUTURE_TYPE").toString();
        assertThat(draft(201).get("category").isNull()).isTrue();
        write(path + "/tracking/actions", obj("action","CLASSIFY","revision",0,"category","OTHER","scenario_tags",List.of("售后")), 200);
        assertThat(group(read(stats),"OTHER").path("total").asInt()).isOne();
    }

    @Test void staleConfirmationCannotOverwriteTrackingAndEventFailureRollsEverythingBack() throws Exception {
        var draft = draft(201);
        write(path + "/tracking/actions", obj("action","CLASSIFY","revision",0,"category","OTHER"), 200);
        var body = obj("failure_reason","确认原因","category","MISSING_CONDITION");
        assertThat(str(write(confirm(draft), body, 409),"code")).isEqualTo("TRACKING_CONFLICT");
        assertThat(str(record(),"failure_reason")).isEqualTo("待复核");
        write(confirm(draft), body.put("revision",1).put("scenario_tags","bad"), 400);
        body.remove("scenario_tags");
        doThrow(new DataIntegrityViolationException("rollback")).when(store).insert(eq(EVENT),eq(project),any());
        assertThatThrownBy(() -> api.confirmReason(caseId, str(draft,"id"), body, reviewer)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(str(tracking.current(record()),"category")).isEqualTo("OTHER");
        assertThat(str(record(),"failure_reason")).isEqualTo("待复核");
        assertThat(store.get(str(draft,"id"),"failure_reason_draft").has("confirmation")).isFalse();
    }

    @Test void onlyAnAuthorizedCompleteTraceMaySupplyToolFailureEvidence() throws Exception {
        var result = store.insert("result", project, obj("trace_complete", false, "trace", List.of(obj(
            "type","tool", "status","ERROR", "args",obj("private","do not send")))));
        store.save(record().put("source_result_id",str(result,"id")));
        var tool = suggestion().put("category","TOOL_ERROR").put("draft","工具调用出现异常，需核实回答。");
        tool.withArray("evidence").add(obj("field","trace","quote","tool ERROR"));
        response = tool.toString();
        draft(502);
        assertThat(sent.has("trace")).isFalse();
        store.save(result.put("trace_complete", true));
        var valid = draft(201);
        assertThat(str(valid,"category")).isEqualTo("TOOL_ERROR");
        assertThat(str(sent,"trace")).isEqualTo("tool ERROR");
        assertThat(sent.toString()).doesNotContain("private","do not send");
        store.save(result.put("project_id",id("other")));
        draft(502);
        assertThat(sent.has("trace")).isFalse();
    }
}
