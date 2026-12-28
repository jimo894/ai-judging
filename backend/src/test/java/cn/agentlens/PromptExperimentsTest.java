package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:promptab;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false"})
@AutoConfigureMockMvc
class PromptExperimentsTest {
    @Autowired Platform p;
    @Autowired PromptExperiments experiments;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ReportService reports;
    @Autowired Worker worker;
    static HttpServer server;
    static volatile String model;
    final String project="project-demo";
    final UsernamePasswordAuthenticationToken admin=new UsernamePasswordAuthenticationToken("admin","unused");
    ObjectNode body;

    @DynamicPropertySource static void endpoint(DynamicPropertyRegistry reg) throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try (exchange) {
                var response=switch(exchange.getRequestURI().getPath()) {
                    case "/health" -> obj("status","ok");
                    case "/props" -> obj("default_generation_settings",obj("n_ctx",8192));
                    case "/v1/models" -> obj("data",List.of(obj("id",model)));
                    default -> throw new AssertionError("预检不应生成");
                };
                var bytes=response.toString().getBytes(UTF_8);
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        reg.add("agentlens.local-qwen.endpoint",()->"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/chat/completions");
    }
    @AfterAll static void shutdown(){server.stop(0);}
    @BeforeEach void prepare() {
        model=LocalQwen.MODEL;
        var pair=p.snapshots.servicePair(project,admin);
        body=obj("project_id",project,"dataset_id",pair.get("dataset_id"),
            "baseline_agent_id",pair.at("/A/id"),"candidate_agent_id",pair.at("/B/id"));
    }
    JsonNode request(String path,String user,String key,int status) throws Exception {
        var req=post("/api/v1/experiments/"+path).contentType("application/json").content(body.toString())
            .with(httpBasic(user,"Demo2026!"));
        if(key!=null)req.header("Idempotency-Key",key);
        return parse(mvc.perform(req).andExpect(status().is(status)).andReturn().getResponse().getContentAsString(UTF_8));
    }
    @Test void pairedRunIsAtomicAndIdempotentUnderConcurrency() throws Exception {
        String key=id("click");
        int before=p.store.list("run",project).size();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            Callable<ObjectNode> start=()->experiments.start(body,key,admin).getBody();
            var futures=pool.invokeAll(List.of(start,start));
            var a=futures.get(0).get();
            assertThat(futures.get(1).get()).isEqualTo(a);
            assertThat(p.store.list("run",project)).hasSize(before+2);
            for (String side : List.of("baseline","candidate")) {
                String runId=str(a,side+"_run_id");
                var r=p.store.get(runId,"run");
                assertThat(r.at("/manifest/experiment/id")).isEqualTo(a.get("id"));
                assertThat(r.at("/manifest/max_requests").asInt()).isEqualTo(25);
                assertThat(r.at("/manifest/max_retries").asInt()).isZero();
                assertThat(p.results(runId)).hasSize(25);
            }
            model="other-model";
            assertThat(request("prompt-ab","admin",key,202)).isEqualTo(a);
            assertThat(str(request("prompt-ab","admin",id("click"),422),"code")).isEqualTo("MODEL_UNVERIFIED");
            body.set("candidate_agent_id",body.get("baseline_agent_id"));
            request("prompt-ab","admin",key,409);
        }
    }
    @Test void rollbackLeavesNoFirstRunIfSecondWriteFails() {
        int before=p.store.all("run").size(), count=p.store.all("result").size(), pairs=p.store.all("experiment").size();
        db.execute("ALTER TABLE documents ADD CONSTRAINT test_candidate CHECK (kind <> 'run' OR body NOT LIKE '%\"side\":\"B\"%') NOCHECK");
        try {
            assertThatThrownBy(()->experiments.start(body,id("click"),admin))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally { db.execute("ALTER TABLE documents DROP CONSTRAINT test_candidate"); }
        assertThat(p.store.all("run")).hasSize(before);
        assertThat(p.store.all("result")).hasSize(count);
        assertThat(p.store.all("experiment")).hasSize(pairs);
    }
    @Test void onlyPromptMayChangeAndCustomTextIsProtected() throws Exception {
        var config=obj("project_id",project,"name","独立快照","adapter",LocalQwen.ADAPTER,"model",LocalQwen.MODEL,
            "template",CustomerService.TEMPLATE,"knowledge_id","service-kb-v1","tool_version",DemoOrders.VERSION,
            "temperature",0.2,"system_prompt","PRIVATE-TEXT","input_price",0,"output_price",0,"price_version","local-api-only");
        body.set("candidate_agent_id",p.createAgent(config,admin).get("id"));
        var preview=request("prompt-ab/preview","developer",null,200);
        assertThat(preview.toString()).doesNotContain("PRIVATE-TEXT","knowledge_text","127.0.0.1");
        assertThat(preview.path("differences").toString()).isEqualTo("[\"temperature\"]");
        assertThat(str(request("prompt-ab","developer",id("key"),422),"code")).isEqualTo("PROMPT_MISMATCH");
        assertThat(str(request("version-ab","developer",id("key"),202),"mode")).isEqualTo("VERSION_AB");
        config.put("temperature",0.0);
        body.set("candidate_agent_id",p.createAgent(config,admin).get("id"));
        assertThat(str(request("prompt-ab","developer",id("key"),202),"mode")).isEqualTo("PROMPT_AB");
        body.set("candidate_agent_id",body.get("baseline_agent_id"));
        assertThat(request("prompt-ab","admin",id("key"),422).toString()).contains("identical_prompt");
    }
    @Test void permissionAndDatasetChecks() throws Exception {
        request("prompt-ab","reviewer",id("key"),403);
        request("prompt-ab/preview","outsider",null,403);
        request("prompt-ab","admin",null,400);
        body.put("max_retries",1);
        request("prompt-ab","developer",id("key"),400);
        body.remove("max_retries");
        var dataset=p.store.get("dataset-demo-v1","dataset");
        var changed=dataset.deepCopy();
        ((ObjectNode)changed.at("/cases/0")).put("input","已被修改");
        p.store.save(changed.put("content_hash",hash(changed.get("cases"))));
        try { request("prompt-ab","admin",id("key"),409); } finally { p.store.save(dataset); }
        var other=p.createProject(obj("name","隔离项目"),admin);
        var foreign=p.createAgent(obj("project_id",other.get("id"),"adapter","MOCK","name","其他项目"),admin);
        body.set("candidate_agent_id",foreign.get("id"));
        request("prompt-ab","admin",id("key"),403);
    }
    @Test void syntheticDenominatorsWarningsAndImmutableHumanHistory() throws Exception {
        var exp=experiments.start(body,id("test"),admin).getBody();
        String a=str(exp,"baseline_run_id"),b=str(exp,"candidate_run_id");
        for (String id:List.of(a,b)) {
            var run=p.store.get(id,"run");
            p.store.save(run.put("status","COMPLETED"));
            for (var r:p.results(id)) {
                r.put("status","SUCCEEDED").put("output","SENSITIVE_OUTPUT").put("returned_model","qwen").put("context_hash","same");
                r.set("score",Evaluation.verdict("UNKNOWN",null,"留给人工"));
                p.store.save(r);
            }
        }
        var empty=p.comparison(a,b,admin);
        assertThat(empty.get("delta").isNull()).isTrue();
        assertThat(empty.get("incomparable").asInt()).isEqualTo(25);
        var plan=obj("baseline_run_id",a,"candidate_run_id",b,"mode","redacted");
        var html=reports.create(plan,admin);
        String old=str(p.store.get(str(html,"id"),"report"),"html");
        assertThat(old).contains("暂无可比样本").doesNotContain("SENSITIVE_OUTPUT","127.0.0.1","secret_ref");
        String revised=null;
        for(var row:empty.path("rows")) {
            int i=Integer.parseInt(str(row,"case_id").substring(3));
            if(i>5)continue;
            for(String side:List.of("baseline","candidate")) {
                var result=(ObjectNode)row.path(side);
                boolean pass=side.equals("baseline") ? i==1||i==2||i==5 : i==2||i==3;
                result.set("score",Evaluation.verdict("SCORED",pass,"rule"));
                if(i==1 && side.equals("candidate")) {
                    result.put("context_hash","changed").put("returned_model","other");
                    revised=str(result,"id");
                }
                p.store.save(result);
            }
        }
        var c=p.comparison(a,b,admin);
        assertThat(c.get("delta").asDouble()).isEqualTo(-0.2);
        assertThat(c.get("paired").asInt()).isEqualTo(5);
        assertThat(c.get("both_pass").asInt()).isOne();
        assertThat(c.get("both_fail").asInt()).isOne();
        assertThat(c.get("flagged_cases").toString()).isEqualTo("[\"CS-001\"]");
        p.review(revised,obj("verdict","PASS","reason","PRIVATE-REVIEW"),admin);
        assertThat(p.comparison(a,b,admin).get("delta").asDouble()).isZero();
        assertThat(str(p.store.get(str(html,"id"),"report"),"html")).isEqualTo(old);
        var fresh=reports.create(plan,admin);
        assertThat(str(p.store.get(str(fresh,"id"),"report"),"html")).contains("人工修订","业务上下文不同","返回模型不同")
            .doesNotContain("PRIVATE-REVIEW","SENSITIVE_OUTPUT","你是星云科技");
    }
    @Test void expiredLeaseDoesNotRegenerateOrInventTokens() throws Exception {
        var exp=experiments.start(body,id("test"),admin).getBody();
        var run=p.store.get(str(exp,"baseline_run_id"),"run");
        var r=p.results(str(run,"id")).getFirst();
        r.put("status","RUNNING").put("lease_token","expired").put("lease_until","2025-01-01T00:00:00Z");
        r.withArray("attempts").add(obj("number",1,"purpose","EVALUATION","status","RUNNING"));
        p.store.save(r);
        p.store.save(run.put("status","RUNNING").put("request_count",1));
        worker.recover(run);
        var saved=p.store.get(str(r,"id"),"result");
        assertThat(str(saved,"status")).isEqualTo("NEEDS_REVIEW");
        assertThat(saved.path("attempts").size()).isOne();
        assertThat(saved.at("/attempts/0/status").asText()).isEqualTo("INTERRUPTED");
        assertThat(saved.has("lease_token")).isFalse();
        assertThat(saved.at("/score/passed").isNull()).isTrue();
        assertThat(Evaluation.metrics(List.of(saved)).get("known_cost").isNull()).isTrue();
    }
    @Test void attemptsOnlyAndNoImplicitZeroOrCurrencyMixing() {
        var attempt=obj("status","SUCCEEDED","duration_ms",200,"usage",obj("input_tokens",100,"output_tokens",50,"total_tokens",150));
        AgentUsage.price(attempt,obj("currency","USD","input_price",2,"output_price",4));
        var error=obj("status","CALL_ERROR","usage",obj("input_tokens",30));
        var result=obj("status","SUCCEEDED","usage",attempt.get("usage"),"attempts",List.of(attempt,error,
            attempt.deepCopy().put("purpose","ASSISTANCE"),attempt.deepCopy().put("purpose","RETEST")));
        var m=Evaluation.metrics(List.of(result));
        assertThat(m.get("attempt_count").asInt()).isEqualTo(2);
        assertThat(m.get("input_tokens").asInt()).isEqualTo(130);
        assertThat(m.get("total_tokens").asInt()).isEqualTo(150);
        assertThat(m.get("total_tokens_samples").asInt()).isOne();
        assertThat(m.get("cost_coverage").asDouble()).isEqualTo(0.5);
        assertThat(m.get("known_cost").asDouble()).isEqualTo(0.0004);
        var extra=obj("attempts",List.of(attempt.deepCopy().put("currency","CNY")));
        m=Evaluation.metrics(List.of(result,extra));
        assertThat(m.get("known_cost").isNull()).isTrue();
        assertThat(m.get("costs_by_currency").size()).isEqualTo(2);
        assertThat(Evaluation.metrics(List.of(obj("attempts",List.of(error)))).get("total_tokens").isNull()).isTrue();
    }
}
