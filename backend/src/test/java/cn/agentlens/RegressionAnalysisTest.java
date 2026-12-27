package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:regression;MODE=MySQL;DB_CLOSE_DELAY=-1","agentlens.mock-delay-ms=2"})
class RegressionAnalysisTest {
    @LocalServerPort int port;
    @Autowired Platform platform;
    private final HttpClient http=HttpClient.newHttpClient();
    private int fixtureOrder;
    private final UsernamePasswordAuthenticationToken auth=new UsernamePasswordAuthenticationToken("admin","unused");
    private HttpResponse<String> request(String method,String path,JsonNode body)throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1"+path))
            .header("Authorization","Basic "+Base64.getEncoder().encodeToString("admin:Demo2026!".getBytes(StandardCharsets.UTF_8)))
            .header("Content-Type","application/json").header("Idempotency-Key",UUID.randomUUID().toString());
        return http.send(builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body.toString())).build(),HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode ok(HttpResponse<String> response){assertThat(response.statusCode()).as(response.body()).isBetween(200,299);return parse(response.body());}
    private ObjectNode run(String project,String hash,String evaluator) {
        return platform.store.insert("run",project,obj("name","test","status","COMPLETED","manifest",obj("dataset_hash",hash,"evaluator_version",evaluator)));
    }
    private void result(ObjectNode run,String cid,JsonNode tags,Boolean pass,String reason,String output) {
        ObjectNode c=obj("case_id",cid,"input","测试问题","reference","参考答案");if(tags!=null)c.set("tags",tags);
        platform.store.insert("result",str(run,"project_id"),obj("created_at",String.format("2026-01-01T00:00:%02dZ",fixtureOrder++),"run_id",str(run,"id"),"case_id",cid,"case",c,"status","SUCCEEDED",
            "output",output,"attempts",arr(),"score",Evaluation.verdict(pass==null?"UNKNOWN":"SCORED",pass,reason),"score_history",arr()));
    }
    private JsonNode tag(JsonNode comparison,String label) {
        for(JsonNode t:comparison.path("tags"))if(str(t,"tag").equals(label))return t;throw new AssertionError("Missing tag "+label);
    }
    @Test void multiTagCountsPairedDenominatorsAndStableSort() {
        var a=run("project-demo","tags-hash","v1");var b=run("project-demo","tags-hash","v1");
        result(a,"r",arr().add("售后").add("工具"),true,"A通过","A answer");result(b,"r",arr().add("不采用候选标签"),false,"缺少退款条件","B answer");
        result(a,"i",arr().add("售后"),false,"失败","A");result(b,"i",null,true,"通过","B");
        result(a,"s",arr().add("售后"),true,"通过","A");result(b,"s",null,true,"通过","B");
        result(a,"u",arr().add("售后").add("未知组"),true,"通过","A");result(b,"u",null,null,"工具轨迹不完整","B");
        result(a,"missing",null,false,"失败","A");
        result(a,"tie1",arr().add("并列一"),false,"失败","A");result(b,"tie1",null,false,"失败","B");
        result(a,"tie2",arr().add("并列二"),false,"失败","A");result(b,"tie2",null,false,"失败","B");
        var comparison=platform.comparison(str(a,"id"),str(b,"id"),auth);
        for(JsonNode t:comparison.path("tags"))assertThat(t.path("improved").asInt()+t.path("regressed").asInt()+t.path("unchanged").asInt()+t.path("incomparable").asInt()).isEqualTo(t.path("total").asInt());
        assertThat(tag(comparison,"售后").path("total").asInt()).isEqualTo(4);
        assertThat(tag(comparison,"售后").path("baseline_pass_rate").asDouble()).isEqualTo(2.0/3);
        assertThat(tag(comparison,"售后").path("candidate_pass_rate").asDouble()).isEqualTo(2.0/3);
        assertThat(tag(comparison,"工具").path("baseline_pass_rate").asDouble()).isEqualTo(1);
        assertThat(tag(comparison,"工具").path("candidate_pass_rate").asDouble()).isZero();
        assertThat(tag(comparison,"未知组").path("baseline_pass_rate").isNull()).isTrue();
        assertThat(tag(comparison,"未分类").path("candidate_pass_rate").isNull()).isTrue();
        List<String> labels=new ArrayList<>();int regressions=0;
        for(JsonNode t:comparison.path("tags")){labels.add(str(t,"tag"));regressions+=t.path("regressed").asInt();}
        assertThat(labels).containsExactly("售后","工具","未知组","未分类","并列一","并列二");
        assertThat(comparison.path("regressed").asInt()).isEqualTo(1);assertThat(regressions).isEqualTo(2);
        assertThat(platform.comparison(str(a,"id"),str(b,"id"),auth).path("tags")).isEqualTo(comparison.path("tags"));
        for(JsonNode row:comparison.path("rows")) {
            assertThat(row.has("regression_cause")).isTrue();
            if(str(row,"change").equals("REGRESSED")) {
                assertThat(str(row,"regression_cause")).isEqualTo("缺少退款条件");
                assertThat(str(row,"reason")).isEqualTo("同问题集、同规则版本，双方均已判定");
                assertThat(row.path("baseline").path("output")).isNotEqualTo(row.path("candidate").path("output"));
            }else assertThat(row.path("regression_cause").isNull()).isTrue();
            if(str(row,"case_id").equals("missing")) {
                assertThat(row.path("candidate").isNull()).isTrue();assertThat(str(row,"reason")).isEqualTo("至少一版尚未完成有效判定");
            }
        }
    }
    @Test void legacyEmptyTagsMissingReasonAndEmptyComparisonUseDefaults() {
        var a=run("project-demo","legacy","v1");var b=run("project-demo","legacy","v1");
        assertThat(platform.comparison(str(a,"id"),str(b,"id"),auth).path("tags").isEmpty()).isTrue();
        result(a,"old",arr(),true,"pass","old");result(b,"old",null,false,"temporary","new");
        ObjectNode result=platform.results(str(b,"id")).get(0);((ObjectNode)result.path("score")).remove("reason");platform.store.save(result);
        var compared=platform.comparison(str(a,"id"),str(b,"id"),auth);
        assertThat(tag(compared,"未分类").path("regressed").asInt()).isEqualTo(1);
        assertThat(compared.path("rows").get(0).path("regression_cause").isNull()).isTrue();
    }
    @Test void comparisonGatesStillReturn422()throws Exception {
        var a=run("project-demo","same","v1");
        var differentData=run("project-demo","different","v1");var differentRule=run("project-demo","same","v2");
        var otherProject=platform.createProject(obj("name","另一个有权限的项目"),auth);
        var differentProject=run(str(otherProject,"id"),"same","v1");
        for(ObjectNode b:List.of(differentData,differentRule,differentProject)) {
            var denied=request("GET","/comparisons?baseline_run_id="+str(a,"id")+"&candidate_run_id="+str(b,"id"),null);
            assertThat(denied.statusCode()).isEqualTo(422);assertThat(str(parse(denied.body()),"code")).isEqualTo("NOT_COMPARABLE");
        }
    }
    private void awaitRun(String id)throws Exception {
        for(int i=0;i<150;i++){var run=ok(request("GET","/runs/"+id,null));if(!Set.of("QUEUED","RUNNING").contains(str(run,"status")))return;Thread.sleep(100);}
        throw new AssertionError("Run timed out");
    }
    @Test void realDemoCountsSingleTagTotalsAndHtmlReportRemainCompatible()throws Exception {
        var input=obj("project_id","project-demo","dataset_id","dataset-demo-v1","agent_id","agent-demo-A","max_requests",50);
        String a=str(ok(request("POST","/runs",input)),"id");input.put("agent_id","agent-demo-B");String b=str(ok(request("POST","/runs",input)),"id");awaitRun(a);awaitRun(b);
        var compared=ok(request("GET","/comparisons?baseline_run_id="+a+"&candidate_run_id="+b,null));
        assertThat(compared.path("improved").asInt()).isEqualTo(6);assertThat(compared.path("regressed").asInt()).isEqualTo(1);
        assertThat(compared.path("unchanged").asInt()).isEqualTo(15);assertThat(compared.path("incomparable").asInt()).isEqualTo(3);
        int expected=0;for(JsonNode row:compared.path("rows"))if(str(row,"change").equals("REGRESSED"))expected+=Math.max(1,row.path("baseline").path("case").path("tags").size());
        int actual=0;for(JsonNode t:compared.path("tags"))actual+=t.path("regressed").asInt();assertThat(actual).isEqualTo(expected);
        assertThat(actual).isEqualTo(compared.path("regressed").asInt());
        var report=ok(request("POST","/reports",obj("baseline_run_id",a,"candidate_run_id",b,"mode","internal")));
        var html=request("GET","/reports/"+str(report,"id")+"/html",null);
        assertThat(html.statusCode()).isEqualTo(200);assertThat(html.body()).contains("Agent 版本验收报告","改善 6 · 退化 1 · 维持 15 · 不可比 3");
    }
}
