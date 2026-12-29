package cn.agentlens;

import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.util.*;
import java.util.concurrent.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:policies;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "agentlens.worker-enabled=false","agentlens.password=Demo2026!","agentlens.demo=true"})
class ReleasePolicyIntegrationTest {
    @Autowired ReleasePolicyService service;
    @Autowired ReleaseGateService gates;
    @Autowired Platform platform;
    @MockitoSpyBean Store store;
    final UsernamePasswordAuthenticationToken admin=user("admin");
    final String project=id("test"), ds=id("dataset");
    final ObjectNode input=obj("project_id",project,"dataset_id",ds,"name","自定义","template","standard");
    String family,draft;
    ObjectNode config;

    static UsernamePasswordAuthenticationToken user(String name) { return new UsernamePasswordAuthenticationToken(name,"unused"); }
    static String key() { return id("test"); }
    @BeforeEach void init() {
        store.insert("project",project,obj("id",project,"members",obj("admin","ADMIN","developer","DEVELOPER","viewer","VIEWER","reviewer","REVIEWER")));
        var cases=Seed.demoCases();
        store.insert("dataset",project,obj("id",ds,"cases",cases,"status","PUBLISHED","content_hash",hash(cases)));
        var created=service.create(input,key(),admin);
        family=str(created,"policy_id");
        draft=str(created,"id");
        config=(ObjectNode)created.get("config");
        assertThat(config.get("cases").isEmpty()).isTrue();
        config.withArray("cases").add(obj("case_id","CS-016","level","P0"));
    }
    ObjectNode editBody() { return obj("config",config,"revision",1,"change_note","独立模拟样本"); }
    ObjectNode saveVersion() {
        service.edit(family,draft,editBody(),key(),admin);
        return service.publish(family,draft,obj("revision",2),key(),admin);
    }
    ObjectNode pair() {
        var body=obj();
        for(String side:List.of("baseline","candidate")) {
            var run=store.insert("run",project,obj("dataset_id",ds,"status","COMPLETED","manifest",
                obj("dataset_hash",hash(Seed.demoCases()),"evaluator_version",Evaluation.VERSION)));
            body.put(side+"_run_id",str(run,"id"));
            int i=0;
            for(var c:Seed.demoCases()) store.insert("result",project,
                ReleaseGateTest.result(c,i++>=(side.equals("baseline")?2:1)).put("run_id",str(run,"id")));
        }
        return body;
    }
    @Test void lifecycleAndStaleToken() {
        var body=pair();
        assertThat(str(gates.preview(body,admin),"decision")).isEqualTo("INSUFFICIENT_DATA");
        var v1=saveVersion();
        var binding=obj("binding_revision",0);
        service.activate(family,1,binding,key(),admin);
        var before=gates.preview(body,admin);
        assertThat(str(before,"decision")).isEqualTo("PASS");
        body.put("preview_token",str(before,"preview_token"));
        String k=key();
        var saved=gates.save(body,k,admin);
        draft=str(service.restore(family,obj("source_version",1),key(),admin),"id");
        config.put("pass_rate",.98);
        service.edit(family,draft,editBody(),key(),admin);
        var sim=gates.simulate(family,draft,pairFields(body).put("revision",2),admin);
        assertThat(sim.toString()).doesNotContain("preview_token");
        assertThat(sim.at("/before/decision").asText()).isEqualTo("PASS");
        assertThat(sim.at("/after/decision").asText()).isEqualTo("BLOCK");
        assertThat(gates.list(project,admin)).hasSize(1);
        service.publish(family,draft,obj("revision",2),key(),admin);
        assertThat(gates.preview(body,admin)).isEqualTo(before);
        service.activate(family,2,binding.put("binding_revision",1),key(),admin);
        assertThatThrownBy(()->gates.save(body,key(),admin)).isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("PREVIEW_STALE"));
        var old=gates.save(body,k,admin);
        assertThat(old.get("id")).isEqualTo(saved.get("id"));
        assertThat(old.path("updated").asBoolean()).isFalse();
        assertThat(old.path("policy_updated").asBoolean()).isTrue();
        assertThat(str(old,"decision")).isEqualTo("PASS");
        body.put("policy_id",family).put("version",1).put("pass_rate",0);
        assertThat(str(gates.preview(body,user("developer")),"decision")).isEqualTo("BLOCK");
        draft=str(service.restore(family,obj("source_version",1),key(),admin),"id");
        config=(ObjectNode)v1.get("config");
        var v3=saveVersion();
        assertThat(v3.get("version").asInt()).isEqualTo(3);
        assertThat(service.version(family,1,admin)).isEqualTo(v1);
        assertThat(service.effective(project,ds,admin).get("version").asInt()).isEqualTo(2);
    }
    static ObjectNode pairFields(ObjectNode body) { return body.deepCopy().retain("baseline_run_id","candidate_run_id"); }
    @Test void rolesAndIsolation() {
        saveVersion();
        var d=service.restore(family,obj("source_version",1),key(),admin);
        for(String name:List.of("viewer","reviewer","developer")) {
            var actor=user(name);
            assertThat(service.detail(family,actor).toString()).doesNotContain(str(d,"id"));
            assertThat(service.list(project,actor).getFirst().has("draft_id")).isFalse();
            assertThat(service.version(family,1,actor).get("version").asInt()).isOne();
            assertThatThrownBy(()->service.create(input,key(),actor)).isInstanceOf(ApiError.class);
            assertThatThrownBy(()->service.activate(family,1,obj("binding_revision",0),key(),actor)).isInstanceOf(ApiError.class);
            assertThatThrownBy(()->gates.simulate(family,str(d,"id"),obj("revision",1),actor)).isInstanceOf(ApiError.class);
        }
        assertThatThrownBy(()->service.detail(family,user("outsider"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(()->service.effective("project-demo",ds,admin)).isInstanceOf(ApiError.class);
        var copy=obj("name","复制","project_id","project-demo","dataset_id","dataset-demo-v1","source_id",family,"source_version",1);
        assertThatThrownBy(()->service.create(copy,key(),admin)).isInstanceOf(ApiError.class);
        assertThat(str(service.create(copy.put("project_id",project).put("dataset_id",ds),key(),admin),"policy_id")).isNotEqualTo(family);
    }
    @Test void draftResourceAndCrossProjectOperations() {
        var other=service.create(obj("project_id","project-demo","dataset_id","dataset-demo-v1",
            "name","隔离策略","template","service"),key(),admin);
        String otherFamily=str(other,"policy_id"), otherDraft=str(other,"id");
        assertThatThrownBy(()->service.edit(otherFamily,draft,editBody(),key(),admin)).isInstanceOf(ApiError.class);
        assertThatThrownBy(()->service.publish(family,otherDraft,obj("revision",1),key(),admin)).isInstanceOf(ApiError.class);
        assertThatThrownBy(()->gates.simulate(otherFamily,otherDraft,pair().put("revision",1),admin))
            .isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("PROJECT_ACCESS"));
        var who=user("outsider");
        assertThatThrownBy(()->service.publish(otherFamily,otherDraft,obj("revision",1),key(),who))
            .isInstanceOfSatisfying(ApiError.class,e->assertThat(e.status).isEqualTo(403));
        assertThatThrownBy(()->service.activate(otherFamily,1,obj("binding_revision",0),key(),who))
            .isInstanceOfSatisfying(ApiError.class,e->assertThat(e.status).isEqualTo(403));
        assertThatThrownBy(()->service.validateDraft(family,draft,obj("revision",1,"policy_id",otherFamily),admin))
            .isInstanceOfSatisfying(ApiError.class,e->assertThat(e.status).isEqualTo(400));
    }
    @Test void publicationAndBindingReplayAreExactlyOnce() {
        var saved=service.edit(family,draft,editBody(),key(),admin);
        var body=obj("revision",saved.get("revision"));
        String publishKey=key(), activateKey=key();
        var published=service.publish(family,draft,body,publishKey,admin);
        assertThat(service.publish(family,draft,body,publishKey,admin)).isEqualTo(published);
        var binding=obj("binding_revision",0);
        var active=service.activate(family,1,binding,activateKey,admin);
        assertThat(service.activate(family,1,binding,activateKey,admin)).isEqualTo(active);
        assertThat(store.list("audit",project).stream().map(r->str(r,"action")))
            .containsExactlyInAnyOrder("RELEASE_POLICY_CREATED","RELEASE_POLICY_EDITED","RELEASE_POLICY_PUBLISHED","RELEASE_POLICY_ACTIVATED");
        assertThatThrownBy(()->service.activate(family,1,binding,publishKey,admin))
            .isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("IDEMPOTENCY_CONFLICT"));
    }
    @Test void sameContentAndBrokenBinding() {
        saveVersion();
        service.activate(family,1,obj("binding_revision",0),key(),admin);
        var other=store.get(ds,"dataset").put("id",id("ds"));
        store.insert("dataset",project,other);
        assertThat(service.effective(project,str(other,"id"),admin).get("version").asInt()).isOne();
        var changed=other.deepCopy().put("id",id("ds"));
        ((ObjectNode)changed.at("/cases/0")).put("input","changed");
        store.insert("dataset",project,changed.put("content_hash",hash(changed.get("cases"))));
        assertThat(service.effective(project,str(changed,"id"),admin).get("critical_cases").isEmpty()).isTrue();
        store.save(store.list("policy_binding",project).getFirst().put("version",88));
        assertThatThrownBy(()->service.effective(project,ds,admin)).isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("POLICY_BINDING"));
    }
    void race(Callable<ObjectNode> op) throws Exception {
        try(var pool=Executors.newFixedThreadPool(3)) {
            var statuses=new ArrayList<Integer>();
            Callable<Integer> task=()->{try {op.call(); return 200;} catch(ApiError e) {return e.status;}};
            for(var future:pool.invokeAll(Collections.nCopies(3,task))) statuses.add(future.get());
            assertThat(statuses).containsExactlyInAnyOrder(200,409,409);
        }
    }
    @Test void simultaneousWriters() throws Exception {
        race(()->service.edit(family,draft,editBody(),key(),admin));
        race(()->service.publish(family,draft,obj("revision",2),key(),admin));
        race(()->service.activate(family,1,obj("binding_revision",0),key(),admin));
        assertThat(store.list("policy_version",project)).hasSize(1);
        assertThat(store.list("policy_binding",project)).hasSize(1);
    }
    @Test void retryRollbackAndInvalidScope() {
        String k=key();
        var edited=service.edit(family,draft,editBody(),k,admin);
        assertThat(service.edit(family,draft,editBody(),k,admin)).isEqualTo(edited);
        assertThatThrownBy(()->service.edit(family,draft,editBody().put("change_note","其他请求"),k,admin))
            .isInstanceOfSatisfying(ApiError.class,e->assertThat(e.code).isEqualTo("IDEMPOTENCY_CONFLICT"));
        var bad=editBody().put("revision",2);
        ((ObjectNode)bad.get("config")).put("min_attempts",26);
        service.edit(family,draft,bad,key(),admin);
        assertThatThrownBy(()->service.publish(family,draft,obj("revision",3),key(),admin)).isInstanceOf(ApiError.class);
        service.edit(family,draft,editBody().put("revision",3),key(),admin);
        doThrow(new IllegalStateException("rollback")).when(store).insert(eq("audit"),eq(project),any());
        assertThatThrownBy(()->service.publish(family,draft,obj("revision",4),key(),admin)).hasMessage("rollback");
        assertThat(store.list("policy_version",project)).isEmpty();
        assertThat(service.detail(family,admin).has("draft")).isTrue();
    }
    @Test void legacySnapshotUntouched() {
        var body=pair();
        var legacy=gates.preview(body,admin);
        legacy.set("policy",obj("version","demo-v1","example",true));
        store.insert("release_gate",project,legacy);
        var stored=store.get(str(legacy,"id"),"release_gate");
        saveVersion();
        service.activate(family,1,obj("binding_revision",0),key(),admin);
        var read=gates.get(str(legacy,"id"),admin);
        assertThat(read.get("policy_updated").asBoolean()).isTrue();
        assertThat(read.get("policy")).isEqualTo(legacy.get("policy"));
        assertThat(store.get(str(legacy,"id"),"release_gate")).isEqualTo(stored);
    }
}
