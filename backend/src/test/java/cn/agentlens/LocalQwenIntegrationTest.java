package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:targetchat;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.reason.model=MARK_REVIEW_MODEL", "agentlens.reason.key=MARK_ANALYST_SECRET",
    "agentlens.worker-enabled=true", "agentlens.http-bindings=[]" })
@AutoConfigureMockMvc
class LocalQwenIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired Platform platform;
    @Autowired AgentClient client;
    private static HttpServer server;
    private static String origin;
    private static final List<JsonNode> sent = new CopyOnWriteArrayList<>();
    private static final List<String> auth = new CopyOnWriteArrayList<>();
    private static volatile int statusCode;
    private static volatile String answer;
    private static volatile int lag;
    private final String project = id("project");
    private final UsernamePasswordAuthenticationToken admin = new UsernamePasswordAuthenticationToken("admin", "unused");
    private ObjectNode agent;

    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/health", exchange -> {
            try (exchange) {
                byte[] data = obj("status","ok").toString().getBytes(UTF_8);
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                sent.add(M.readTree(exchange.getRequestBody()));
                auth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                byte[] data = answer.getBytes(UTF_8);
                if (statusCode == 302) exchange.getResponseHeaders().add("Location", origin + "/redirected");
                exchange.sendResponseHeaders(statusCode, data.length);
                if (lag > 0) {
                    exchange.getResponseBody().flush();
                    try { Thread.sleep(lag); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                exchange.getResponseBody().write(data);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        registry.add("agentlens.local-qwen.endpoint", () -> origin + "/v1/chat/completions");
        registry.add("agentlens.reason.endpoint", () -> origin + "/analyst");
    }
    @AfterAll static void stop() { server.stop(0); }

    private ObjectNode config() {
        return obj("project_id",project,"name","测试客服","adapter","LOCAL_QWEN","model",LocalQwen.MODEL,"timeout_seconds",3);
    }
    private ObjectNode reply(String text, String finish) {
        return obj("id","completion-1","model","returned-alias",
            "choices",List.of(obj("message",obj("content",text),"finish_reason",finish)),
            "usage",obj("prompt_tokens",20,"completion_tokens",3,"total_tokens",23));
    }
    @BeforeEach void setup() {
        statusCode = 200; lag = 0; answer = reply("收到","stop").toString(); sent.clear(); auth.clear();
        platform.store.insert("project", project, obj("id",project,"members",obj("admin","ADMIN","developer","DEVELOPER","reviewer","REVIEWER")));
        agent = platform.createAgent(config(), admin);
    }

    private JsonNode write(String path, String user, ObjectNode body, int code) throws Exception {
        var req = post("/api/v1" + path).with(httpBasic(user,"Demo2026!")).contentType("application/json");
        if (body != null) req.content(body.toString());
        return parse(mvc.perform(req).andExpect(status().is(code)).andReturn().getResponse().getContentAsString(UTF_8));
    }
    private String testPath() { return "/agents/" + str(agent,"id") + "/test"; }

    @Test void presetPermissionsHealthAndTrialIsolation() throws Exception {
        write("/agents","developer",config(),403);
        write("/agents","admin",config().put("endpoint",origin),400);
        write("/agents","admin",config().put("secret_ref","AGENT_SECRET_X"),400);
        write("/agents","admin",config().put("model","other"),400);
        write("/agents","admin",config().put("system_prompt","MARK_LEAK"),400);
        write(testPath(),"outsider",null,403);
        write(testPath(),"reviewer",null,403);
        write(testPath(),"developer",obj("input"," "),400);
        write(testPath(),"developer",obj("input","x","context",obj("ref","MARK_LEAK")),400);
        String health = "/api/v1/agents/" + str(agent,"id") + "/health";
        mvc.perform(get(health).with(httpBasic("reviewer","Demo2026!"))).andExpect(status().isForbidden());
        mvc.perform(get(health).with(httpBasic("developer","Demo2026!"))).andExpect(status().isOk());
        assertThat(sent).isEmpty();
        var first = write(testPath(),"developer",obj("input","问题一"),200);
        assertThat(first.path("ok").asBoolean()).isTrue();
        assertThat(first.path("has_usage").asBoolean()).isTrue();
        assertThat(first.path("duration_ms").isNumber()).isTrue();
        assertThat(str(first,"output")).isEqualTo("收到");
        assertThat(str(first,"purpose")).isEqualTo("CONNECTION_TEST");
        assertEvidence(first);
        assertThat(str(write(testPath(),"admin",null,200),"output")).isEqualTo("收到");
        assertThat(sent).hasSize(2);
        assertRequest(sent.get(0),"问题一");
        assertRequest(sent.get(1),"连接测试");
        var trials = platform.store.list("agent_test",project);
        assertThat(trials).hasSize(2);
        assertThat(trials.toString()).doesNotContain("问题一","收到");
        for (String kind : List.of("run","result","failure_case_retest","failure_case_call"))
            assertThat(platform.store.list(kind,project)).isEmpty();
    }

    private static void assertRequest(JsonNode body, String question) {
        assertThat(body).isEqualTo(obj("model",LocalQwen.MODEL,"temperature",0,"top_p",1,"max_tokens",192,
            "stream",false,"messages",List.of(obj("role","system","content",LocalQwen.PROMPT),obj("role","user","content",question))));
        assertThat(body.toString()).doesNotContain("MARK_","reference","checks","evidence","demo_index","case_id","context");
        assertThat(auth).containsOnly("null");
    }
    private static void assertEvidence(JsonNode item) {
        assertThat(str(item,"source")).isEqualTo("LOCAL_QWEN");
        assertThat(str(item,"requested_model")).isEqualTo(LocalQwen.MODEL);
        assertThat(str(item,"returned_model")).isEqualTo("returned-alias");
        assertThat(str(item,"finish_reason")).isEqualTo("stop");
        assertThat(item.hasNonNull("actual_version")).isFalse();
        assertThat(item.path("usage")).isEqualTo(obj("input_tokens",20,"output_tokens",3,"total_tokens",23));
    }
    private ObjectNode poisoned() {
        return obj("case_id","MARK_ID","input","查订单","demo_index",912345,"checks",obj("contains",List.of("MARK_CHECK")),
            "evidence",List.of("MARK_EVIDENCE"),"reference","MARK_REFERENCE","actual_answer","MARK_HISTORY",
            "context",obj("tenant",obj("payload",List.of(obj("review","MARK_NESTED"))),"reference","MARK_CONTEXT"));
    }
    private ObjectNode run() {
        var draft = platform.importDataset(obj("name","试题","project_id",project,"jsonl",poisoned().toString()),admin);
        platform.publish(str(draft,"id"),admin);
        return platform.createRun(obj("project_id",project,"dataset_id",draft.get("id"),"agent_id",agent.get("id")),id("key"),admin);
    }
    private ObjectNode completed(String id, String kind) {
        await().atMost(8,TimeUnit.SECONDS).until(() -> !Set.of("QUEUED","RUNNING","PENDING").contains(str(platform.store.get(id,kind),"status")));
        return platform.store.get(id,kind);
    }

    @Test void sameSafeMessagesForEvaluationSingleAndBatchRetests() throws Exception {
        var run = run();
        assertThat(str(run.path("manifest"),"source")).isEqualTo("LOCAL_QWEN");
        assertThat(str(completed(str(run,"id"),"run"),"status")).isEqualTo("COMPLETED");
        var result = platform.results(str(run,"id")).getFirst();
        assertEvidence(result);
        assertEvidence(result.at("/attempts/0"));
        assertThat(result.at("/score/passed").booleanValue()).isFalse();
        assertThat(result.path("trace_complete").asBoolean()).isFalse();
        var record = platform.store.insert("failure_case",project,obj("source_result_id",result.get("id"),"input","查订单",
            "actual_answer","MARK_OLD","reference_answer","MARK_ANSWER","pass_criteria","MARK_CRITERIA",
            "status","CONFIRMED","updated_at",now()));
        var single = write("/failure-cases/"+str(record,"id")+"/retest-calls","developer",
            obj("agent_id",agent.get("id"),"case_updated_at",record.get("updated_at")),202);
        var batch = write("/failure-cases/retest-batches","developer",obj("project_id",project,"agent_id",agent.get("id"),
            "request_id",id("key"),"cases",List.of(obj("id",record.get("id"),"case_updated_at",record.get("updated_at")))),202);
        for (String id : List.of(str(single,"id"),batch.at("/call_ids/0").asText())) {
            var call = completed(id,"failure_case_call");
            assertThat(str(call,"actual_output")).isEqualTo("收到");
            assertEvidence(call);
        }
        assertThat(platform.store.list("failure_case_retest",project)).isEmpty();
        assertThat(sent).hasSize(3);
        sent.forEach(body -> assertRequest(body,"查订单"));
    }

    @Test void queuedRunConsumesNoLeaseOrBudgetAndCanBeCancelled() {
        assertThat(client.tryReserve(agent)).isTrue();
        try {
            var run = run();
            String id = str(run,"id");
            await().pollDelay(600,TimeUnit.MILLISECONDS).until(() -> str(platform.results(id).getFirst(),"status").equals("PENDING"));
            assertThat(platform.results(id).getFirst().has("lease_until")).isFalse();
            platform.cancel(id,admin);
            var cancelled = completed(id,"run");
            assertThat(str(cancelled,"status")).isEqualTo("CANCELLED");
            assertThat(cancelled.get("request_count").asInt()).isZero();
            assertThat(sent).isEmpty();
        } finally { client.release(agent); }
    }

    @Test void errorCodesTruncationAndUnknownUsage() throws Exception {
        answer = reply("不完整","length").without("usage").toString();
        var partial = write(testPath(),"admin",null,200);
        assertThat(partial.get("truncated").asBoolean()).isTrue();
        assertThat(partial.get("usage").isNull()).isTrue();
        assertThat(partial.get("has_usage").asBoolean()).isFalse();
        answer = reply("  ","stop").toString();
        var empty = write(testPath(),"admin",null,422);
        assertThat(str(empty,"error_code")).isEqualTo("EMPTY_OUTPUT");
        assertThat(empty.at("/usage/total_tokens").asInt()).isEqualTo(23);
        answer = "invalid MARK_ERROR";
        failure("INVALID_RESPONSE");
        answer = obj("error",obj("message","MARK_ERROR","type","exceed_context_size_error")).toString();
        statusCode = 400; failure("CONTEXT_LIMIT");
        statusCode = 401; failure("AUTH_FAILED");
        statusCode = 429; failure("RATE_LIMITED");
        statusCode = 503; failure("OFFLINE");
        statusCode = 302; int start = sent.size(); failure("HTTP_302");
        assertThat(sent).hasSize(start + 1);
        statusCode = 200; answer = "z".repeat(1048577); failure("RESPONSE_TOO_LARGE");
        lag = 1600; answer = reply("过期","stop").toString();
        agent = platform.createAgent(config().put("timeout_seconds",1),admin);
        failure("TIMEOUT");
    }
    private void failure(String expected) throws Exception {
        var failed = write(testPath(),"admin",null,422);
        assertThat(str(failed,"code")).isEqualTo("CONNECTION_FAILED");
        assertThat(str(failed,"error_code")).isEqualTo(expected);
        assertThat(failed.has("output")).isFalse();
        assertThat(failed.toString()).doesNotContain("MARK_ERROR","MARK_ANALYST_SECRET","Authorization");
    }

    @Test void disabledAndRefusedConnectionsCannotFallBack() throws Exception {
        var disabled = new AgentClient(origin);
        assertThatThrownBy(() -> disabled.call(agent,poisoned(),"request",0)).hasMessage("LOCAL_DISABLED");
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        var down = new AgentClient("", "http://127.0.0.1:" + port + "/v1/chat/completions","[]");
        assertThatThrownBy(() -> down.call(agent,poisoned(),"request",0)).hasMessage("OFFLINE");
        assertThatThrownBy(() -> new AgentClient("", "https://example.invalid/v1/chat/completions","[]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(sent).isEmpty();
    }

    @Test void httpOnlyForwardsAllowedFieldsAndRequiresBoundSecrets() throws Exception {
        answer = obj("output","外部回答","agent_version","actual").toString();
        var http = obj("adapter","HTTP","project_id",project,"endpoint",origin+"/business");
        var client = new AgentClient(origin);
        var result = client.call(http,poisoned(),"supported",0);
        assertThat(str(result,"actual_version")).isEqualTo("actual");
        assertThat(sent.getFirst()).isEqualTo(obj("input","查订单","case_id","MARK_ID","request_id","supported",
            "session_id","supported","context",obj()));
        http.put("secret_ref","AGENT_SECRET_UNSET_PHASE_ONE_TEST");
        assertThatThrownBy(() -> client.call(http,poisoned(),"q",0)).hasMessage("SECRET_DENIED");
        var bound = new AgentClient(origin,"",arr().add(http).toString());
        assertThatThrownBy(() -> bound.call(http,poisoned(),"q",0)).hasMessage("SECRET_MISSING");
        assertThatThrownBy(() -> bound.call(http.deepCopy().put("project_id","other"),poisoned(),"q",0)).hasMessage("SECRET_DENIED");
        assertThatThrownBy(() -> bound.call(http.deepCopy().put("endpoint",origin+"/else"),poisoned(),"q",0)).hasMessage("SECRET_DENIED");
        assertThat(sent).hasSize(1);
    }
}
