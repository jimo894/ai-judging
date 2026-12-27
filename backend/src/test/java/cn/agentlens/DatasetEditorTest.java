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
    "spring.datasource.url=jdbc:h2:mem:dataseteditor;MODE=MySQL;DB_CLOSE_DELAY=-1","agentlens.mock-delay-ms=2"})
class DatasetEditorTest {
    @LocalServerPort int port;
    @Autowired Platform platform;
    private final HttpClient http=HttpClient.newHttpClient();
    private HttpResponse<String> request(String user,String method,String path,JsonNode body)throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1"+path))
            .header("Authorization","Basic "+Base64.getEncoder().encodeToString((user+":Demo2026!").getBytes(StandardCharsets.UTF_8)))
            .header("Content-Type","application/json").header("Idempotency-Key",UUID.randomUUID().toString());
        return http.send(builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body.toString())).build(),HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isBetween(200,299);return parse(response.body());
    }
    private JsonNode example(String id) { return obj("case_id",id,"input","退款条件？","checks",obj("contains",List.of("7天","未使用"))); }
    private String draft()throws Exception {
        return str(ok(request("admin","POST","/datasets/import",obj("project_id","project-demo","name","编辑测试","jsonl",example("ONE").toString()))),"id");
    }
    private JsonNode refreshed(String id)throws Exception {
        for(JsonNode d:ok(request("admin","GET","/datasets?project_id=project-demo",null)))if(str(d,"id").equals(id))return d;
        throw new AssertionError("Missing dataset "+id);
    }
    @Test void addEditDeletePersistAndProduceAudit()throws Exception {
        String id=draft();ArrayNode cases=arr().add(example("ONE")).add(example("TWO"));
        ok(request("reviewer","PUT","/datasets/"+id+"/cases",obj("cases",cases)));
        assertThat(refreshed(id).path("cases")).isEqualTo(cases);
        ((ObjectNode)cases.get(1)).put("input","修改后的问题");cases.remove(0);
        ok(request("developer","PUT","/datasets/"+id+"/cases",obj("cases",cases)));
        assertThat(refreshed(id).path("cases")).isEqualTo(cases);
        assertThat(refreshed(id).path("cases").get(0).path("checks")).isEqualTo(parse("{\"contains\":[\"7天\",\"未使用\"]}"));
        assertThat(platform.store.list("audit","project-demo")).anySatisfy(a->{assertThat(str(a,"action")).isEqualTo("DATASET_EDITED");assertThat(str(a,"target")).isEqualTo(id);});
    }
    @Test void publishedIsImmutableAndForkHasIndependentCases()throws Exception {
        ObjectNode original=platform.store.get("dataset-demo-v1","dataset").deepCopy();
        var denied=request("admin","PUT","/datasets/dataset-demo-v1/cases",obj("cases",arr().add(example("REPLACED"))));
        assertThat(denied.statusCode()).isEqualTo(409);assertThat(str(parse(denied.body()),"code")).isEqualTo("IMMUTABLE");
        JsonNode fork=ok(request("admin","POST","/datasets/dataset-demo-v1/fork",null));String id=str(fork,"id");
        assertThat(id).isNotEqualTo("dataset-demo-v1");assertThat(str(fork,"status")).isEqualTo("DRAFT");
        assertThat(str(fork,"name")).isEqualTo(str(original,"name")+" · 副本");
        assertThat(fork.has("content_hash")).isFalse();assertThat(fork.has("published_at")).isFalse();
        assertThat(fork.path("cases").size()).isEqualTo(25);assertThat(fork.path("cases")).isEqualTo(original.path("cases"));
        ArrayNode edited=fork.path("cases").deepCopy();((ObjectNode)edited.get(0)).put("input","只修改副本");
        ok(request("admin","PUT","/datasets/"+id+"/cases",obj("cases",edited)));
        assertThat(refreshed("dataset-demo-v1")).isEqualTo(original);
        assertThat(platform.store.list("audit","project-demo")).anySatisfy(a->{assertThat(str(a,"action")).isEqualTo("DATASET_FORKED");assertThat(str(a,"target")).isEqualTo(id);});
        // A draft may also be forked, without sharing the returned mutable tree.
        var auth=new UsernamePasswordAuthenticationToken("admin","unused");var copy=platform.forkDataset(id,auth);
        ((ObjectNode)copy.path("cases").get(0)).put("input","本地树修改");
        assertThat(refreshed(id).path("cases")).isEqualTo(edited);
    }
    @Test void collectsErrorsAcrossFieldsAndRowsWithoutPartialSave()throws Exception {
        String id=draft();JsonNode before=refreshed(id);
        ArrayNode cases=arr().add(example("DUP")).add(obj("case_id","DUP","input","", "tags",List.of(1),"checks",obj("regex",".*","contains",arr(),"equals",1,"manual","yes","tool_args",arr())))
            .add(obj("case_id","THREE","input","valid","checks",obj("not_contains",List.of(""))));
        var response=request("admin","PUT","/datasets/"+id+"/cases",obj("cases",cases));
        assertThat(response.statusCode()).isEqualTo(400);JsonNode errors=parse(response.body()).path("details");
        assertThat(errors.size()).isGreaterThanOrEqualTo(8);
        for(JsonNode error:errors){assertThat(error.path("line").asInt()).isIn(2,3);assertThat(str(error,"message")).isNotBlank();}
        assertThat(refreshed(id)).isEqualTo(before);
        var imported=request("admin","POST","/datasets/import",obj("project_id","project-demo","name","invalid","jsonl",example("DUP")+"\n\n"+cases.get(1)+"\n"+cases.get(2)));
        assertThat(imported.statusCode()).isEqualTo(400);
        JsonNode importErrors=parse(imported.body()).path("details");assertThat(importErrors.size()).isEqualTo(errors.size());
        assertThat(importErrors.get(0).path("line").asInt()).isEqualTo(3);
        assertThat(importErrors.get(importErrors.size()-1).path("line").asInt()).isEqualTo(4);
    }
    @Test void enforcesCountTypesAndProjectPermissions()throws Exception {
        String id=draft();
        for(JsonNode cases:List.of(arr(),obj("bad","shape"),arr().add(obj("case_id","x".repeat(81),"input","q")),arr().add(obj("case_id",123,"input",false))))
            assertThat(request("admin","PUT","/datasets/"+id+"/cases",obj("cases",cases)).statusCode()).isEqualTo(400);
        ArrayNode maximum=arr();for(int i=0;i<1000;i++)maximum.add(example("CASE-"+i));
        ok(request("admin","PUT","/datasets/"+id+"/cases",obj("cases",maximum)));
        maximum.add(example("TOO-MANY"));assertThat(request("admin","PUT","/datasets/"+id+"/cases",obj("cases",maximum)).statusCode()).isEqualTo(400);
        assertThat(request("outsider","PUT","/datasets/"+id+"/cases",obj("cases",arr().add(example("x")))).statusCode()).isEqualTo(403);
        assertThat(request("outsider","POST","/datasets/"+id+"/fork",null).statusCode()).isEqualTo(403);
        // VIEWER within the same project must also be denied, not just outsiders.
        var auth=new UsernamePasswordAuthenticationToken("admin","unused");
        var project=platform.createProject(obj("name","权限测试"),auth);
        platform.member(str(project,"id"),obj("username","outsider","role","VIEWER"),auth);
        var restricted=platform.importDataset(obj("project_id",str(project,"id"),"name","view only","jsonl",example("x").toString()),auth);
        assertThat(request("outsider","POST","/datasets/"+str(restricted,"id")+"/fork",null).statusCode()).isEqualTo(403);
    }
    private JsonNode awaitRun(String id)throws Exception {
        for(int i=0;i<150;i++){var run=ok(request("admin","GET","/runs/"+id,null));if(!Set.of("QUEUED","RUNNING").contains(str(run,"status")))return run;Thread.sleep(100);}
        throw new AssertionError("Run timed out");
    }
    @Test void demoComparisonRemainsSixOneFifteenThree()throws Exception {
        JsonNode original=refreshed("dataset-demo-v1");
        var input=obj("project_id","project-demo","dataset_id","dataset-demo-v1","agent_id","agent-demo-A","max_requests",50);
        String a=str(ok(request("admin","POST","/runs",input)),"id");input.put("agent_id","agent-demo-B");
        String b=str(ok(request("admin","POST","/runs",input)),"id");awaitRun(a);awaitRun(b);
        var compared=ok(request("admin","GET","/comparisons?baseline_run_id="+a+"&candidate_run_id="+b,null));
        assertThat(compared.path("improved").asInt()).isEqualTo(6);assertThat(compared.path("regressed").asInt()).isEqualTo(1);
        assertThat(compared.path("unchanged").asInt()).isEqualTo(15);assertThat(compared.path("incomparable").asInt()).isEqualTo(3);
        assertThat(refreshed("dataset-demo-v1")).isEqualTo(original);
    }
}
