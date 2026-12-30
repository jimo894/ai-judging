package cn.agentlens;

import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;
import static cn.agentlens.Json.*;
import static cn.agentlens.ReleasePolicyIntegrationTest.user;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:repeat3;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false","agentlens.demo=true","agentlens.password=Demo2026!"})
@org.springframework.transaction.annotation.Transactional
class RepeatIntegrationTest {
    @Autowired RepeatExperiments groups;
    @Autowired RepeatGateService gates;
    @Autowired ReleasePolicyService policies;
    @Autowired AgentClient client;
    @Autowired TransactionTemplate tx;
    @Autowired Platform platform;
    @Autowired Store store;
    final org.springframework.security.core.Authentication admin=user("admin");
    final String project="project-demo", dataset="dataset-demo-v1";
    final ObjectNode body=obj("project_id",project,"dataset_id",dataset,
        "baseline_agent_id","agent-demo-A","candidate_agent_id","agent-demo-B","max_requests",150);
    ObjectNode request() {
        return body.deepCopy().put("plan_token",str(groups.plan(body,admin),"plan_token"));
    }
    String start() { return str(groups.start(request(),id("key"),admin),"id"); }
    ObjectNode preview(String id) { return gates.preview(id,obj(),admin); }
    void finish(String id) {
        for(var run:groups.runs(store.get(id,RepeatExperiments.KIND))) {
            if(!"QUEUED".equals(str(run,"status"))) continue;
            for(var result:platform.results(str(run,"id"))) {
                result.put("status","SUCCEEDED").put("output","模拟通过");
                result.set("score",Evaluation.verdict("SCORED",true,"模拟评分"));
                result.withArray("attempts").add(obj("status","SUCCEEDED","duration_ms",10,"cost",1,"currency","CNY"));
                store.save(result);
            }
            store.save(run.put("status","COMPLETED").put("request_count",25));
        }
        new RepeatExperiments(platform,policies,client,tx).advance();
    }
    String complete() {
        String id=start();
        for(int i=0;i<3;i++) finish(id);
        return id;
    }
    @Test void planReplayRolesAndCancellation() {
        assertThat(groups.plan(body,admin).path("base_calls").asInt()).isEqualTo(150);
        body.put("max_retries",1);
        assertThat(groups.plan(body,admin).path("attempt_limit").asInt()).isEqualTo(300);
        assertThatThrownBy(this::start).isInstanceOf(ApiError.class);
        assertThat(store.all("run")).isEmpty();
        assertThatThrownBy(()->groups.plan(body,user("reviewer"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(()->groups.list(project,user("outsider"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(()->groups.plan(body.deepCopy().put("decision","PASS"),admin)).isInstanceOf(ApiError.class);
        assertThatThrownBy(()->groups.plan(body.deepCopy().put("project_id","project-private"),admin)).isInstanceOf(ApiError.class);
        body.put("max_requests",300);
        var request=request();
        String id=str(groups.start(request,"start",admin),"id");
        assertThat(str(groups.start(request,"start",admin),"id")).isEqualTo(id);
        assertThat(preview(id).path("decision").asText()).isEqualTo("INSUFFICIENT_DATA");
        groups.cancel(id,obj(),"cancel",admin);
        groups.cancel(id,obj(),"cancel",admin);
        groups.advance();
        assertThat(store.all("run")).hasSize(2).allMatch(r->r.path("cancel_requested").asBoolean());
        assertThatThrownBy(()->gates.preview(id,obj(),user("reviewer"))).isInstanceOf(ApiError.class);
    }
    @Test void restartAndCriticalOverride() {
        String id=complete();
        assertThat(store.all("run")).hasSize(6);
        var pass=preview(id);
        assertThat(str(pass,"decision")).isEqualTo("PASS");
        assertThat(pass.at("/summary/paired").asInt()).isEqualTo(25);
        assertThat(pass.path("matrix").size()).isEqualTo(25);
        assertThat(pass.at("/rounds/1/statistics/n").asInt()).isEqualTo(25);
        assertThat(pass.path("statistics").isMissingNode()).isTrue();
        String result=pass.at("/matrix/15/candidate/cells/1/result_id").asText();
        var input=obj("preview_token",pass.get("preview_token"));
        var saved=gates.save(id,input,"save",admin);
        platform.review(result,obj("verdict","FAIL","reason","人工确认隐私违规"),admin);
        var old=gates.save(id,input,"save",admin);
        assertThat(old.get("id")).isEqualTo(saved.get("id"));
        assertThat(old.path("updated").asBoolean()).isTrue();
        assertThat(old.at("/matrix/15/candidate/cells/1/state").asText()).isEqualTo("PASS");
        var block=preview(id);
        assertThat(str(block,"decision")).isEqualTo("BLOCK");
        assertThat(block.at("/matrix/15/candidate/passed").asInt()).isEqualTo(2);
        assertThat(block.at("/matrix/15/candidate/status").asText()).isEqualTo("FLUCTUATING");
        assertThat(block.at("/summary/delta_pp").asDouble()).isCloseTo(-100d/75,within(1e-7));
        assertThatThrownBy(()->gates.save(id,input,"other",admin)).isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("PREVIEW_STALE"));
    }
    @Test void driftAndIncompleteEvidence() {
        String id=complete();
        var g=preview(id);
        var r=store.get(g.at("/matrix/16/candidate/cells/1/result_id").asText(),"result");
        r.put("status","CALL_ERROR").put("error_code","TIMEOUT");
        ((ObjectNode)r.at("/attempts/0")).put("status","CALL_ERROR");
        store.save(r);
        platform.review(g.at("/matrix/19/baseline/cells/0/result_id").asText(),obj("verdict","UNKNOWN","reason","待判"),admin);
        var partial=preview(id);
        assertThat(partial.at("/matrix/16/candidate/failed").asInt()).isZero();
        assertThat(partial.at("/matrix/16/candidate/valid").asInt()).isEqualTo(2);
        assertThat(partial.at("/matrix/19/baseline/status").asText()).isEqualTo("INCOMPLETE");
        assertThat(partial.at("/summary/paired").asInt()).isEqualTo(23);
        var run=store.get(str(r,"run_id"),"run");
        ((ObjectNode)run.path("manifest")).put("agent_config_hash","drift");
        store.save(run);
        assertThat(preview(id).at("/rounds/1/complete").asBoolean()).isFalse();
        String other=start();
        store.save(store.get("agent-demo-A","agent").put("variant","B"));
        groups.advance();
        assertThat(str(store.get(other,RepeatExperiments.KIND),"status")).isEqualTo("FAILED");
    }
    @Test void fiveRoundsCacheAndDuplicateIdentity() {
        body.put("rounds",5).put("max_requests",250);
        String id=start();
        for(int i=0;i<5;i++) finish(id);
        var ok=preview(id);
        assertThat(ok.at("/matrix/0/candidate/valid").asInt()).isEqualTo(5);
        var r=store.get(ok.at("/matrix/0/candidate/cells/4/result_id").asText(),"result");
        store.save(r.put("cache_hit",true));
        assertThat(str(preview(id),"decision")).isEqualTo("INSUFFICIENT_DATA");
        assertThat(preview(id).at("/summary/paired").asInt()).isEqualTo(24);
        store.save(r.put("cache_hit",false).put("actual_version","v2"));
        assertThat(str(preview(id),"decision")).isEqualTo("INSUFFICIENT_DATA");
        r.remove("actual_version");
        store.save(r);
        var group=store.get(id,RepeatExperiments.KIND);
        ((ObjectNode)group.at("/pairs/4")).set("baseline_run_id",group.at("/pairs/0/baseline_run_id"));
        store.save(group);
        assertThat(str(preview(id),"decision")).isEqualTo("INSUFFICIENT_DATA");
        assertThat(preview(id).at("/summary/paired").asInt()).isZero();
    }
    @Test void activationInvalidatesButPublicationDoesNot() {
        String id=complete();
        var input=obj("preview_token",preview(id).get("preview_token"));
        var draft=policies.create(obj("project_id",project,"dataset_id",dataset,"template","standard","name","组策略"),"c",admin);
        String f=str(draft,"policy_id"),d=str(draft,"id");
        policies.edit(f,d,obj("revision",1,"config",draft.get("config"),"change_note","演示策略"),"edit",admin);
        policies.publish(f,d,obj("revision",2),"publish",admin);
        assertThat(preview(id).get("preview_token")).isEqualTo(input.get("preview_token"));
        policies.activate(f,1,obj("binding_revision",0),"enable",admin);
        var updated=preview(id);
        assertThat(updated.path("policy_changed_since_start").asBoolean()).isTrue();
        gates.save(id,obj("preview_token",updated.get("preview_token")),"save",admin);
        assertThat(policies.detail(f,admin).at("/versions/0/references").asInt()).isOne();
        assertThatThrownBy(()->gates.save(id,input,"stale",admin)).isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("PREVIEW_STALE"));
    }
}
