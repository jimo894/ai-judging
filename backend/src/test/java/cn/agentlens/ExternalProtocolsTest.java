package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;

class ExternalProtocolsTest {
    private static final String TOKEN="fixture-private-token";
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> headers = new CopyOnWriteArrayList<>();
    private final JsonNode input = obj("input","查订单 DEMO-022","case_id","case-x","reference","MARK_REF",
        "checks",obj("x","MARK_RULE"),"evidence","MARK_DOC","demo_index",123456,"context",obj("nested",obj("input","MARK_NESTED")));
    private HttpServer server;
    private String origin;
    private AgentClient client;
    private ObjectNode config;
    private volatile String response, messages;
    private volatile int status=200, delay;
    private volatile String poll;

    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        origin="http://127.0.0.1:"+server.getAddress().getPort();
        server.createContext("/",ex -> {
            try (ex) {
                String path=ex.getRequestURI().toString();
                paths.add(path);
                sent.add(new String(ex.getRequestBody().readAllBytes(),UTF_8));
                headers.add(ex.getRequestHeaders().getFirst("Authorization"));
                if (status==302) ex.getResponseHeaders().add("Location",origin+"/redirect");
                byte[] bytes=(path.contains("/message/list")?messages:path.contains("/retrieve")?poll:response).getBytes(UTF_8);
                ex.sendResponseHeaders(status,bytes.length);
                if (delay>0) try {Thread.sleep(delay);} catch (InterruptedException ignored) {Thread.currentThread().interrupt();}
                ex.getResponseBody().write(bytes);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }
    @AfterEach void stop(){server.stop(0);}

    private void setup(String adapter) {
        config=obj("project_id","p","adapter",adapter,"endpoint",origin+("COZE".equals(adapter)?"/v3/chat":"/api"),
            "secret_ref","AGENT_SECRET_PROTOCOL","timeout_seconds",3,"user_id","tester","model","fixture-model",
            "system_prompt","hello","sampling",false,"limit_field","max_completion_tokens","max_tokens",70,
            "region","CN","bot_id","123","inputs",obj("area","demo"),"input_variable","customer",
            "output_path",adapter.equals("DIFY_WORKFLOW")?"custom.0.reply":"answer");
        client=new AgentClient(origin,"",arr().add(config).toString(),key->TOKEN);
        messages=coze(arr().add(obj("role","assistant","type","answer","content_type","text","content","OK")));
    }
    private String coze(JsonNode data){return obj("code",0,"data",data).toString();}
    private ObjectNode state(String status){return obj("id","chat","conversation_id","conversation","status",status);}
    private ObjectNode call() throws Exception {return client.call(config,input,"request",0);}
    private void fails(String error) {
        assertThatThrownBy(this::call).isInstanceOf(AgentClient.CallFailure.class).hasMessage(error);
    }

    @ParameterizedTest @ValueSource(strings={"OPENAI","DIFY_CHAT","DIFY_WORKFLOW","COZE","HTTP"})
    void commonContract(String adapter) throws Exception {
        setup(adapter);
        boolean http=adapter.equals("HTTP");
        response=switch(adapter) {
            case "OPENAI" -> obj("choices",List.of(obj("message",obj("content","OK")))).toString();
            case "DIFY_CHAT" -> obj("answer","OK").toString();
            case "DIFY_WORKFLOW" -> obj("data",obj("status","succeeded","outputs",obj("custom",List.of(obj("reply","OK"))))).toString();
            case "COZE" -> coze(state("completed"));
            default -> obj("output","OK").toString();
        };
        var value=call();
        assertThat(str(value,"output")).isEqualTo("OK");
        assertThat(value.hasNonNull("usage")).isFalse();
        assertThat(value.path("trace_complete").asBoolean()).isFalse();
        assertThat(str(value,"source")).isEqualTo(http?"EXTERNAL":adapter);
        assertThat(sent.getFirst()).contains("查订单 DEMO-022");
        assertThat(sent.toString()).doesNotContain("MARK_","reference","evidence","checks","demo_index","123456","nested");
        if (!http) assertThat(sent.toString()).doesNotContain("case-x","conversation_id");
        assertThat(headers).containsOnly("Bearer "+TOKEN);
        String ok=response;
        if (adapter.equals("COZE")) messages=messages.replace("OK"," ");
        response=ok.replace("OK"," ");
        fails("EMPTY_OUTPUT");
        response=ok.replace("OK",TOKEN);
        if (adapter.equals("COZE")) messages=coze(arr().add(obj("content",TOKEN)));
        fails("INVALID_RESPONSE");
        response="not json private upstream body"; fails("INVALID_RESPONSE");
        status=401; fails(http?"HTTP_401":"AUTH_FAILED");
        status=429; fails(http?"HTTP_429":"RATE_LIMITED");
        status=302; fails("HTTP_302");
        assertThat(paths).doesNotContain("/redirect");
        status=200; config.put("timeout_seconds",1); delay=1800; fails("TIMEOUT");
    }

    @Test void openAiLimitsRefusalsAndTemplate() throws Exception {
        setup("OPENAI");
        config.put("template",CustomerService.TEMPLATE).put("orders_hash",DemoOrders.digest())
            .put("knowledge_text","手册").put("knowledge_hash",hash(M.valueToTree("手册")));
        var msg=obj("content","part");
        response=obj("model","alias","deployment_version","build-x","choices",List.of(obj("message",msg,"finish_reason","length")),
            "usage",obj("prompt_tokens",11,"completion_tokens",5)).toString();
        var answer=call();
        assertThat(str(answer,"actual_version")).isEqualTo("build-x");
        assertThat(answer.path("truncated").asBoolean()).isTrue();
        assertThat(answer.at("/usage/total_tokens").asInt()).isEqualTo(16);
        assertThat(answer.at("/trace/2/args/order_id").asText()).isEqualTo("DEMO-022");
        assertThat(sent.getFirst()).contains("max_completion_tokens","MOCK-2201","手册").doesNotContain("temperature","top_p","MARK_");
        response=obj("choices",List.of(obj("message",msg.put("refusal","declined")))).toString();
        fails("REFUSED");
    }

    @Test void difyVariablesKnowledgeAndFailedWorkflow() throws Exception {
        setup("DIFY_CHAT");
        response=obj("answer","OK","metadata",obj("usage",obj("prompt_tokens",6,"completion_tokens",3),
            "retriever_resources",List.of(obj("dataset_id","ds-1","content","private")))).toString();
        var out=call();
        assertThat(out.toString()).contains("ds-1").doesNotContain("private");
        assertThat(out.at("/usage/total_tokens").asInt()).isEqualTo(9);
        assertThat(parse(sent.getFirst())).isEqualTo(obj("user","tester","query","查订单 DEMO-022",
            "response_mode","blocking","inputs",obj("customer","查订单 DEMO-022","area","demo")));
        setup("DIFY_WORKFLOW");
        var data=obj("status","failed","total_tokens",20,"outputs",obj("custom",List.of(obj("reply","bad"))));
        response=obj("data",data).toString(); fails("WORKFLOW_FAILED");
        response=obj("data",data.put("status","paused")).toString(); fails("REQUIRES_ACTION");
        response=obj("data",data.put("status","succeeded")).toString();
        assertThat(call().path("usage")).isEqualTo(obj("total_tokens",20));
        assertThat(sent.getLast()).doesNotContain("\"query\"");
    }

    @Test void cozeFinalMessagesUsageAndTerminalStates() throws Exception {
        setup("COZE");
        response=coze(state("in_progress"));
        poll=coze(state("completed").set("usage",obj("token_count",5,"input_count",4,"output_count",1)));
        var answer=obj("chat_id","chat","role","assistant","type","answer","content_type","text","content","final");
        var intermediate=answer.deepCopy().put("type","function_call").put("content","intermediate");
        messages=coze(arr().add(intermediate).add(answer).add(answer.deepCopy().put("chat_id","other")).add(intermediate));
        var out=call();
        assertThat(str(out,"output")).isEqualTo("final");
        assertThat(out.at("/usage/total_tokens").asInt()).isEqualTo(5);
        assertThat(paths).containsExactly("/v3/chat","/v3/chat/retrieve?conversation_id=conversation&chat_id=chat",
            "/v3/chat/message/list?conversation_id=conversation&chat_id=chat");
        response=poll; messages=coze(arr().add(intermediate)); fails("EMPTY_OUTPUT");
        response=coze(state("requires_action")); fails("REQUIRES_ACTION");
        response=coze(state("failed")); fails("COZE_FAILED");
        response=coze(state("canceled")); fails("CANCELLED");
        response=coze(state("created").put("id","x&path=1")); fails("INVALID_RESPONSE");
        response=coze(state("created")); poll=coze(state("in_progress")); config.put("timeout_seconds",1); fails("TIMEOUT");
        paths.clear();
        assertThatThrownBy(()->client.callReserved(config,input,"id",0,()->paths.size()>=2)).hasMessage("USER_CANCELLED");
        assertThat(paths).hasSize(2);
    }

    @Test void httpRestrictedMappingAndOldEnvelope() throws Exception {
        setup("HTTP");
        response=obj("output","old","agent_version","v1").toString();
        assertThat(str(call(),"actual_version")).isEqualTo("v1");
        assertThat(parse(sent.getFirst())).isEqualTo(obj("request_id","request","case_id","case-x","session_id","request","input","查订单 DEMO-022","context",obj()));
        config.set("request_map",obj("input","payload.text","request_id","payload.id"));
        config.set("response_map",obj("output","items.0.text","input_tokens","stats.in","output_tokens","stats.out","agent_version","build"));
        response=obj("items",List.of(obj("text","new")),"stats",obj("in",2,"out",4),"build","v2").toString();
        var out=call();
        assertThat(parse(sent.getLast())).isEqualTo(obj("payload",obj("id","request","text","查订单 DEMO-022")));
        assertThat(out.at("/usage/total_tokens").asInt()).isEqualTo(6);
        assertThat(str(out,"actual_version")).isEqualTo("v2");
        for (var map:List.of(obj("reference","text"),obj("input","x","case_id","x.y"),obj("input","x[0]"),obj("input","__proto__.x"),obj("input","data.checks")))
            assertThatThrownBy(()->FieldMapping.configure(obj("request_map",map),obj(),"request_map",FieldMapping.REQUEST)).isInstanceOf(ApiError.class);
    }

    @Test void projectAdapterRegionAndSecretIsolation() {
        setup("COZE");
        assertThat(client.endpoints("other")).isEmpty();
        assertThat(client.verification(config,true)).isEqualTo("PROTOCOL");
        config.put("region","GLOBAL"); fails("SECRET_DENIED");
        config.put("region","CN").put("project_id","other"); fails("SECRET_DENIED");
        config.put("project_id","p").put("adapter","HTTP"); fails("SECRET_DENIED");
        config.put("adapter","COZE").put("secret_ref","PATH"); fails("SECRET_REF");
        assertThat(paths).isEmpty();
    }
}
