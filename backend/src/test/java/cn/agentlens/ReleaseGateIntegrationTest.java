package cn.agentlens;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import java.util.*;
import java.util.concurrent.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:gates;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false","agentlens.password=Demo2026!","agentlens.demo=true"})
@AutoConfigureMockMvc
class ReleaseGateIntegrationTest {
    @Autowired Platform platform;
    @Autowired Store store;
    @Autowired ReleaseGateService gates;
    @Autowired MockMvc mvc;
    final String project="project-demo", url="/api/v1/release-gates";
    final UsernamePasswordAuthenticationToken admin=new UsernamePasswordAuthenticationToken("admin","unused");
    ObjectNode body;
    String result;
    @BeforeEach void init() {
        body=obj("decision","BLOCK","candidate_paired_rate",0);
        for(String side:List.of("baseline","candidate")) {
            var run=platform.createRun(obj("project_id",project,"dataset_id","dataset-demo-v1","agent_id",
                side.equals("baseline")?"agent-demo-A":"agent-demo-B"),id("key"),admin);
            String runId=str(run,"id");
            body.put(side+"_run_id",runId);
            int i=0;
            for(var r:platform.results(runId)) {
                var data=ReleaseGateTest.result(r.path("case"),i++>=(side.equals("baseline")?2:1));
                data.remove("id");
                r.setAll(data);
                if(str(r,"case_id").equals("CS-016")) result=str(r,"id");
                store.save(r);
            }
            store.save(run.put("status","COMPLETED"));
        }
    }
    @Test void snapshotWithoutStatisticsIsNotRewritten() {
        var legacy=gates.preview(body,admin);
        legacy.remove("statistics");
        store.insert("release_gate",project,legacy);
        var loaded=gates.get(str(legacy,"id"),admin);
        assertThat(loaded.has("statistics")).isFalse();
        assertThat(loaded.path("updated").asBoolean()).isFalse();
        assertThat(store.get(str(legacy,"id"),"release_gate")).isEqualTo(parse(legacy.toString()));
    }
    @Test void roleChecksAndReadOnlyPreview() throws Exception {
        int before=store.list("release_gate",project).size();
        var preview=post(url+"/preview").contentType("application/json").content(body.toString());
        mvc.perform(preview.with(user("developer"))).andExpect(status().isForbidden());
        for(String user:List.of("outsider","reviewer"))
            mvc.perform(post(url+"/preview").contentType("application/json").content(body.toString())
                .with(httpBasic(user,"Demo2026!"))).andExpect(status().isForbidden());
        var response=mvc.perform(post(url+"/preview").with(httpBasic("developer","Demo2026!"))
            .contentType("application/json").content(body.toString())).andExpect(status().isOk()).andReturn();
        var gate=parse(response.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(str(gate,"decision")).isEqualTo("PASS");
        assertThat(store.list("release_gate",project)).hasSize(before);
        body.put("preview_token",str(gate,"preview_token"));
        var saved=gates.save(body,id("k"),admin);
        for(String path:List.of(url+"?project_id="+project,url+"/"+str(saved,"id"))) {
            mvc.perform(get(path).with(httpBasic("reviewer","Demo2026!"))).andExpect(status().isOk());
            mvc.perform(get(path).with(httpBasic("outsider","Demo2026!"))).andExpect(status().isForbidden());
        }
        mvc.perform(post(url).contentType("application/json").content(body.toString())
            .header("Idempotency-Key","x").with(httpBasic("reviewer","Demo2026!"))).andExpect(status().isForbidden());
    }
    @Test void concurrentSaveStaleReviewAndFrozenSnapshot() throws Exception {
        body.put("preview_token",str(gates.preview(body,admin),"preview_token"));
        String key=id("k"), saved;
        try(var pool=Executors.newFixedThreadPool(4)) {
            var jobs=new ArrayList<Callable<String>>();
            for(int i=0;i<4;i++) jobs.add(()->str(gates.save(body,key,admin),"id"));
            var ids=new HashSet<String>();
            for(var future:pool.invokeAll(jobs)) ids.add(future.get());
            assertThat(ids).hasSize(1);
            saved=ids.iterator().next();
        }
        assertThat(store.list("audit",project).stream().filter(r->saved.equals(str(r,"target"))).count()).isOne();
        assertThatThrownBy(()->gates.save(body.deepCopy().put("preview_token","different"),key,admin))
            .isInstanceOf(ApiError.class).hasMessageContaining("幂等键");
        var original=gates.get(saved,admin);
        platform.review(result,obj("verdict","FAIL","reason","人工确认测试违规"),admin);
        assertThatThrownBy(()->gates.save(body,id("k"),admin)).isInstanceOf(ApiError.class).hasMessageContaining("重新预览");
        assertThat(gates.get(saved,admin)).isEqualTo(original.put("updated",true));
        assertThat(gates.save(body,key,admin)).isEqualTo(original);
        assertThat(gates.list(project,admin).stream().anyMatch(g->saved.equals(str(g,"id"))&&g.get("updated").asBoolean())).isTrue();
        var latest=gates.preview(body,admin);
        assertThat(str(latest,"decision")).isEqualTo("BLOCK");
        assertThat(latest.at("/original/candidate_pass").asInt()).isEqualTo(24);
        assertThat(latest.at("/summary/candidate_pass").asInt()).isEqualTo(23);
    }
    @Test void authorizedViewerCanOnlyRead() {
        String viewer=id("viewer");
        var p=store.get(project,"project");
        ((ObjectNode)p.get("members")).put(viewer,"VIEWER");
        store.save(p);
        var reader=new UsernamePasswordAuthenticationToken(viewer,"unused");
        body.put("preview_token",str(gates.preview(body,admin),"preview_token"));
        var saved=gates.save(body,id("k"),admin);
        String id=str(saved,"id");
        assertThat(gates.get(id,reader).at("/summary/candidate_pass").asInt()).isEqualTo(24);
        assertThat(gates.list(project,reader)).anyMatch(r->id.equals(str(r,"id"))&&!r.has("rows"));
        assertThatThrownBy(()->gates.preview(body,reader)).isInstanceOf(ApiError.class).hasMessageContaining("无权");
        assertThatThrownBy(()->gates.save(body,id("k"),reader)).isInstanceOf(ApiError.class).hasMessageContaining("无权");
    }
    @Test void rejectInvalidPairs() {
        var r=store.get(str(body,"candidate_run_id"),"run");
        for(String state:List.of("RUNNING","CANCELLED","QUEUED")) {
            store.save(r.put("status",state));
            assertThatThrownBy(()->gates.preview(body,admin)).isInstanceOf(ApiError.class);
        }
        r.put("status","COMPLETED");
        var manifest=(ObjectNode)r.get("manifest");
        for(String field:List.of("dataset_hash","evaluator_version")) {
            String old=str(manifest,field);
            manifest.put(field,"changed");
            store.save(r);
            assertThatThrownBy(()->gates.preview(body,admin)).isInstanceOf(ApiError.class);
            manifest.put(field,old);
        }
        body.put("candidate_run_id",str(body,"baseline_run_id"));
        assertThatThrownBy(()->gates.preview(body,admin)).isInstanceOf(ApiError.class);
    }
}
