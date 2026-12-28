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

    @Test void servicePairIsIdempotentAndOnlyPromptDiffers() throws Exception {
        String path = "/agents/local-service-pair";
        var demo = obj("project_id","project-demo");
        var before = platform.store.get("agent-demo-A","agent");
        write(path,"developer",demo,403);
        write(path,"reviewer",demo,403);
        write(path,"admin",obj("project_id",project),403);
        var pair = write(path,"admin",demo,200);
        assertThat(write(path,"admin",demo,200)).isEqualTo(pair);
        assertThat(platform.store.get("agent-demo-A","agent")).isEqualTo(before);
        assertThat(pair.toString()).doesNotContain("system_prompt","knowledge_text");
        var a = platform.store.get(pair.at("/A/id").asText(),"agent");
        var b = platform.store.get(pair.at("/B/id").asText(),"agent");
        assertThat(str(a,"system_prompt")).isNotEqualTo(str(b,"system_prompt"));
        assertThat(str(a,"knowledge_id")).isEqualTo("service-kb-v1");
        assertThat(str(a,"tool_version")).isEqualTo("orders-v1");
        var input = poisoned().put("input","帮忙看看 demo-022 发出了没？");
        var first = client.call(a,input,"one",0);
        var second = client.call(b,input,"two",0);
        assertThat(first.get("context_hash")).isEqualTo(second.get("context_hash"));
        assertThat(first.at("/trace/2/args/order_id").asText()).isEqualTo("DEMO-022");
        assertThat(first.at("/trace/2/status").asText()).isEqualTo("OK");
        assertThat(sent).hasSize(2);
        String suffix = "\n\n【业务手册】\n"+str(a,"knowledge_text")
            +"\n\n【本次查询结果】\n本人授权查询成功\n"+obj("order_id","DEMO-022","status","已发货","tracking_no","MOCK-2201");
        for (var config : List.of(a,b)) {
            var request = sent.get(config==a ? 0 : 1);
            assertThat(request).isEqualTo(obj("model",LocalQwen.MODEL,"temperature",0,"top_p",1,"max_tokens",192,
                "stream",false,"messages",List.of(obj("role","system","content",str(config,"system_prompt")+suffix),
                    obj("role","user","content",input.get("input")))));
            assertThat(request.toString()).doesNotContain("MARK_","912345","DEMO-021",DemoOrders.TEST_ACCOUNT,"收到");
        }
        var dataset = platform.store.get("dataset-demo-v1","dataset");
        for (var c : dataset.path("cases")) {
            var out = client.call(a,c,"q",0);
            assertThat(out.path("trace_complete").asBoolean()).isTrue();
            if (c.at("/checks/manual").asBoolean()) assertThat(str(Evaluation.score(c,out),"state")).isEqualTo("UNKNOWN");
            if (c.path("checks").has("tool")) {
                assertThat(out.at("/trace/2/args")).isEqualTo(c.at("/checks/tool_args"));
                assertThat(out.at("/trace/2/status").asText()).isEqualTo("OK");
            } else assertThat(out.path("trace")).hasSize(3);
        }
    }

    @Test void serviceToolDeniesOtherOwnersAndNeverSharesPreviousFacts() throws Exception {
        var book = write("/handbooks","admin",obj("project_id",project,"name","客服","content","仅查询本人订单"),200);
        var input = config().put("template",CustomerService.TEMPLATE).put("tool_version",DemoOrders.VERSION);
        write("/agents","admin",input,400);
        input.put("knowledge_id",str(book,"id"));
        write("/agents","admin",input.deepCopy().put("tool_version","orders-v2"),400);
        write("/agents","admin",input.deepCopy().put("account","other"),400);
        agent = platform.createAgent(input,admin);
        assertThat(str(DemoOrders.query("DEMO-022","someone-else",false,DemoOrders.digest()),"outcome")).isEqualTo("DENIED");
        for (var row : List.of(
                List.of("订单 DEMO-022 的物流呢？","FOUND"),
                List.of("查同事的订单 DEMO-022","DENIED"),
                List.of("查订单 OTHER-001","DENIED"),
                List.of("麻烦看一下订单 TRY-830 的售后情况。","NOT_FOUND"),
                List.of("我想查快递，但记不得单号了。","MISSING_ID"),
                List.of("订单 DEMO-022 和 DEMO-023 呢","MULTIPLE_IDS"))) {
            var out = write(testPath(),"developer",obj("input",row.getFirst()),200);
            assertThat(out.at("/trace/0/outcome").asText()).isEqualTo(row.getLast());
            if (!"FOUND".equals(row.getLast())) assertThat(sent.getLast().toString()).doesNotContain("MOCK-2201","已发货");
            if (Set.of("MISSING_ID","MULTIPLE_IDS").contains(row.getLast())) assertThat(out.path("trace")).hasSize(3);
            else assertThat(out.at("/trace/2/name").asText()).isEqualTo("query_order");
        }
        var question = obj("input","查订单 DEMO-022");
        var failed = client.call(agent.deepCopy().put("orders_hash","wrong"),question,"test",0);
        assertThat(failed.at("/trace/2/status").asText()).isEqualTo("ERROR");
        assertThat(failed.at("/trace/2/outcome").asText()).isEqualTo("UNAVAILABLE");
        assertThat(sent.getLast().toString()).doesNotContain("MOCK-2201");
        int before = sent.size();
        var tooLong = write(testPath(),"developer",obj("input","长".repeat(3000)),422);
        assertThat(tooLong.path("trace")).hasSize(2);
        assertThat(tooLong.path("trace_complete").asBoolean()).isFalse();
        assertThat(sent).hasSize(before);
        statusCode = 503;
        var offline = write(testPath(),"developer",question,422);
        assertThat(offline.at("/trace/3/status").asText()).isEqualTo("ERROR");
        assertThat(offline.path("trace_complete").asBoolean()).isFalse();
        assertThat(offline.has("output")).isFalse();
        assertThat(platform.store.list("agent_test",project).toString()).doesNotContain("DEMO-022","MOCK-2201");
    }

    @Test void presetPermissionsHealthAndTrialIsolation() throws Exception {
        write("/agents","developer",config(),403);
        write("/agents","admin",config().put("endpoint",origin),400);
        write("/agents","admin",config().put("secret_ref","AGENT_SECRET_X"),400);
        write("/agents","admin",config().put("model","other"),400);
        write("/agents","admin",config().put("system_prompt"," "),400);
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
    private JsonNode read(String path, String user, int statusCode) throws Exception {
        return parse(mvc.perform(get("/api/v1"+path).with(httpBasic(user,"Demo2026!")))
            .andExpect(status().is(statusCode)).andReturn().getResponse().getContentAsString(UTF_8));
    }

    @Test void immutableHandbookSnapshotPermissionsAndExactMessages() throws Exception {
        var manual = obj("project_id",project,"name","运费","content","运费为十元。");
        var book = write("/handbooks","admin",manual,200);
        String kb = str(book,"id");
        write("/handbooks","developer",manual,403);
        read("/handbooks/"+kb,"reviewer",403);
        var nextBook = write("/handbooks","admin",manual.put("parent_id",kb).put("content","修订后为十二元。"),200);
        write("/handbooks","admin",manual,409);
        assertThat(str(read("/handbooks/"+kb,"admin",200),"content")).isEqualTo("运费为十元。");
        var input = config().put("system_prompt","客服指令").put("knowledge_id",kb)
            .put("temperature",0.4).put("top_p",0.8).put("max_tokens",72)
            .put("input_price",1).put("output_price",2).put("currency","USD").put("price_version","p1");
        agent = platform.createAgent(input,admin);
        String first = str(agent,"id");
        read("/agents/"+first,"developer",403);
        read("/agents/"+first,"outsider",403);
        assertThat(str(read("/agents/"+first,"admin",200),"system_prompt")).isEqualTo("客服指令");
        for (String url : List.of("/agents?project_id=","/audit?project_id=","/handbooks?project_id="))
            assertThat(read(url+project,"admin",200).toString()).doesNotContain("客服指令","运费为十元","secret_ref","endpoint");
        var other = input.deepCopy().put("project_id","project-demo");
        write("/agents","admin",other,403);
        write("/agents","admin",other.put("parent_id",first),403);
        write("/agents","admin",input.deepCopy().put("knowledge_text","伪造"),400);
        write("/agents","admin",input.deepCopy().put("tool_version","not-available"),400);
        write("/agents","admin",input.deepCopy().put("top_p",0),400);
        write("/agents","admin",input.deepCopy().put("temperature",2.1),400);
        write("/agents","admin",input.deepCopy().put("max_tokens",1.2),400);
        write("/agents","admin",input.deepCopy().put("system_prompt","长".repeat(3000)),400);
        write("/agents","admin",input.deepCopy().put("output_price",-1),400);
        var over = write(testPath(),"developer",obj("input","长".repeat(3000)),422);
        assertThat(str(over,"error_code")).isEqualTo("CONTEXT_LIMIT");
        assertThat(sent).isEmpty();

        var run = run();
        var change = input.deepCopy().put("parent_id",first).put("change_note","更新手册和解码")
            .put("system_prompt","新指令").put("temperature",1).put("knowledge_id",str(nextBook,"id"));
        write("/agents","developer",change,403);
        var second = write("/agents","admin",change,200);
        var restore = obj("project_id",project,"parent_id",second.get("id"),"restore_from_id",first,"change_note","恢复");
        write("/agents","admin",restore.deepCopy().put("restore_from_id","agent-demo-A"),403);
        var third = write("/agents","admin",restore,200);
        assertThat(third.path("version").asInt()).isEqualTo(3);
        assertThat(third.get("parent_id")).isEqualTo(second.get("id"));
        assertThat(third.get("config_hash")).isEqualTo(agent.get("config_hash"));
        var copy = write("/agents","admin",input.deepCopy().put("copied_from_id",first).put("name","副本"),200);
        assertThat(copy.get("series_id")).isNotEqualTo(agent.get("series_id"));
        assertThat(copy.path("version").asInt()).isEqualTo(1);
        var m = completed(str(run,"id"),"run").path("manifest");
        assertThat(m.path("agent_id").asText()).isEqualTo(first);
        assertThat(m.get("knowledge_hash")).isEqualTo(book.get("content_hash"));
        assertThat(m.get("prompt_hash").asText()).isEqualTo(hash(input.get("system_prompt")));
        assertThat(m.path("currency").asText()).isEqualTo("USD");
        assertThat(m.toString()).doesNotContain("客服指令","运费为十元","secret_ref","endpoint");
        assertThat(sent).hasSize(1);
        var body = sent.getFirst();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("客服指令\n\n【业务手册】\n运费为十元。");
        assertThat(body.at("/messages/1/content").asText()).isEqualTo("查订单");
        assertThat(body.toString()).doesNotContain("MARK_","新指令","十二元");
        for (String key : List.of("top_p","temperature","max_tokens")) assertThat(body.get(key)).isEqualTo(input.get(key));
        assertThat(platform.results(str(run,"id")).getFirst().at("/attempts/0/cost").asDouble()).isEqualTo(0.000026);
    }

    @Test void competingEditsCannotForkTheHeadAndLegacySnapshotsRemainReadable() throws Exception {
        var legacy = read("/agents/agent-demo-A","admin",200);
        assertThat(str(legacy,"series_id")).isEqualTo("agent-demo-A");
        assertThat(legacy.path("version").asInt()).isEqualTo(1);
        var in = config().put("parent_id",str(agent,"id")).put("change_note","修改");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<Integer> task = () -> {
                try { platform.createAgent(in,admin); return 200; }
                catch (ApiError e) { return e.status; }
            };
            var pair = pool.invokeAll(List.of(task,task));
            assertThat(List.of(pair.getFirst().get(),pair.getLast().get())).containsExactlyInAnyOrder(200,409);
        }
        write("/agents","admin",in,409);
        assertThat(platform.store.list("agent",project)).hasSize(2);
    }

    @Test void onlyExplicitDeploymentEvidenceCounts() throws Exception {
        answer = reply("收到","stop").put("deployment_version","returned-alias").toString();
        assertEvidence(write(testPath(),"developer",null,200));
        answer = reply("收到","stop").put("deployment_version","build-42").toString();
        assertThat(str(write(testPath(),"developer",null,200),"actual_version")).isEqualTo("build-42");
    }

    @Test void noHttpConnectionOrSecretReferenceInSummaries() throws Exception {
        var http = obj("project_id",project,"name","业务系统","adapter","HTTP","endpoint",origin,
            "secret_ref","AGENT_SECRET_TEST","knowledge_version","kb-3","knowledge_source","发布记录","tool_version","tool-3");
        var isolated = new AgentSnapshots(platform.store,new AgentClient(origin,"",arr().add(http).toString()));
        var saved = isolated.save(http,project,admin);
        var manifest = AgentSnapshots.manifest(saved);
        assertThat(str(manifest,"tool_version")).isEqualTo("tool-3");
        assertThat(str(manifest,"knowledge_version")).isEqualTo("kb-3");
        assertThat(manifest.toString()).doesNotContain(origin,"AGENT_SECRET_TEST","发布记录");
        assertThat(read("/agents?project_id="+project,"developer",200).toString()).doesNotContain(origin,"AGENT_SECRET_TEST","发布记录");
        assertThatThrownBy(() -> isolated.save(http.put("temperature",1),project,admin))
            .isInstanceOf(ApiError.class).hasMessageContaining("不支持");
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

    @Test void serviceWorkerAndRetestsPreserveEvidenceWithoutSharingCaseFields() throws Exception {
        var kb = write("/handbooks","admin",obj("project_id",project,"name","业务","content","仅供本人查询"),200);
        agent = platform.createAgent(config().put("template",CustomerService.TEMPLATE)
            .put("tool_version",DemoOrders.VERSION).put("knowledge_id",str(kb,"id")),admin);
        String question = "查订单 DEMO-023 的发票";
        var manual = poisoned().put("input",question);
        manual.set("checks",obj("manual",true));
        var dataset = platform.importDataset(obj("name","人工题","project_id",project,"jsonl",manual.toString()),admin);
        platform.publish(str(dataset,"id"),admin);
        var run = platform.createRun(obj("project_id",project,"dataset_id",dataset.get("id"),"agent_id",agent.get("id")),id("key"),admin);
        assertThat(run.at("/manifest/orders_hash")).isEqualTo(agent.get("orders_hash"));
        completed(str(run,"id"),"run");
        var result = platform.results(str(run,"id")).getFirst();
        assertThat(result.at("/score/state").asText()).isEqualTo("UNKNOWN");
        assertThat(result.at("/trace/2/args/order_id").asText()).isEqualTo("DEMO-023");
        write("/traces/batch","developer",obj("result_id",result.get("id"),"steps",arr()),409);
        var reviewed = write("/results/"+str(result,"id")+"/reviews","reviewer",obj("verdict","FAIL","reason","未说明发票状态"),200);
        assertThat(reviewed.at("/score_history/0")).isEqualTo(result.get("score"));
        assertThat(reviewed.at("/score/supersedes_id")).isEqualTo(result.at("/score/id"));
        var record = platform.store.insert("failure_case",project,obj("source_result_id",result.get("id"),"input",question,
            "actual_answer","MARK_OLD","reference_answer","MARK_ANSWER","pass_criteria","MARK_CRITERIA",
            "status","CONFIRMED","updated_at",now()));
        var single = write("/failure-cases/"+str(record,"id")+"/retest-calls","developer",
            obj("agent_id",agent.get("id"),"case_updated_at",record.get("updated_at")),202);
        var batch = write("/failure-cases/retest-batches","developer",obj("project_id",project,"agent_id",agent.get("id"),
            "request_id",id("key"),"cases",List.of(obj("id",record.get("id"),"case_updated_at",record.get("updated_at")))),202);
        for (String id : List.of(str(single,"id"),batch.at("/call_ids/0").asText())) {
            var call = completed(id,"failure_case_call");
            assertThat(call.get("context_hash")).isEqualTo(result.get("context_hash"));
            assertThat(call.at("/trace/2/args/order_id").asText()).isEqualTo("DEMO-023");
            assertThat(call.path("trace_complete").asBoolean()).isTrue();
        }
        assertThat(sent).hasSize(3).containsOnly(sent.getFirst());
        assertThat(sent.toString()).contains("已开具").doesNotContain("MARK_","912345","未说明发票状态","收到");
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
