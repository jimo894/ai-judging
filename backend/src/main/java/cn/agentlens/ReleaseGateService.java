package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static cn.agentlens.Json.*;

@Service
public class ReleaseGateService {
    private static final String KIND="release_gate";
    private final Platform platform;
    private final Store store;
    private final TransactionTemplate tx;
    private final ReleasePolicyService policies;
    public ReleaseGateService(Platform platform,TransactionTemplate tx,ReleasePolicyService policies) {
        this.policies=policies;
        this.platform=platform;
        this.store=platform.store;
        this.tx=tx;
    }

    private String authorize(JsonNode body,Authentication auth) {
        var a=platform.access(required(body,"baseline_run_id"),"run",auth,"ADMIN","DEVELOPER");
        var b=platform.access(required(body,"candidate_run_id"),"run",auth,"ADMIN","DEVELOPER");
        check(a.path("project_id").equals(b.path("project_id")),422,"NOT_COMPARABLE","不能跨项目验收");
        return str(a,"project_id");
    }
    private ObjectNode dataset(JsonNode run,String project) {
        check(Set.of("COMPLETED","COMPLETED_WITH_ERRORS").contains(str(run,"status")) && !run.path("cancel_requested").asBoolean(),
            409,"GATE_RUN_STATE","仅支持已结束且未取消的批次");
        var d=store.get(str(run,"dataset_id"),"dataset");
        var manifest=run.path("manifest");
        check(project.equals(str(d,"project_id")) && "PUBLISHED".equals(str(d,"status"))
            && d.path("cases").isArray() && !d.path("cases").isEmpty()
            && hash(d.path("cases")).equals(str(d,"content_hash"))
            && str(d,"content_hash").equals(str(manifest,"dataset_hash"))
            && !str(manifest,"evaluator_version").isBlank(),422,"GATE_DATASET","题集未发布、快照不一致或缺少评分版本");
        return d;
    }

    private record Evidence(ObjectNode comparison,ObjectNode dataset,ObjectNode policy) {}
    private Evidence evidence(JsonNode body,String project,Authentication auth) {
        String a=required(body,"baseline_run_id"), b=required(body,"candidate_run_id");
        var cmp=platform.comparison(a,b,auth,true);
        var dataset=dataset(cmp.get("baseline"),project);
        dataset(cmp.get("candidate"),project);
        return new Evidence(cmp,dataset,policies.resolve(dataset));
    }
    ObjectNode simulate(String id,String draftId,JsonNode body,Authentication auth) {
        synchronized(platform) {
            PolicyValidator.fields(body,"revision","baseline_run_id","candidate_run_id");
            var draft=policies.validateDraft(id,draftId,obj("revision",body.get("revision")),auth);
            PolicyScope.publishable(draft.path("scope"));
            String project=authorize(body,auth);
            check(project.equals(str(draft,"project_id")),403,"PROJECT_ACCESS","不能跨项目试算");
            var e=evidence(body,project,auth);
            check(str(draft,"dataset_hash").equals(str(e.dataset,"content_hash")),422,"POLICY_DATASET","批次与草稿题集内容不一致");
            var before=ReleaseGateCalculator.calculate(e.comparison,e.dataset,e.policy);
            var after=ReleaseGateCalculator.calculate(e.comparison,e.dataset,draft,before.get("statistics"));
            for(var side:List.of(before,after)) side.retain("decision","rules","summary","policy","statistics");
            return obj("simulation",true,"before",before,"after",after);
        }
    }
    private ObjectNode compute(JsonNode body,String project,Authentication auth) {
        String a=required(body,"baseline_run_id"), b=required(body,"candidate_run_id");
        var e=evidence(body,project,auth);
        var cmp=e.comparison;
        var dataset=e.dataset;
        var gate=ReleaseGateCalculator.calculate(cmp,dataset,e.policy);
        gate.put("project_id",project).put("baseline_run_id",a).put("candidate_run_id",b);
        gate.set("dataset",dataset);
        for(String side:List.of("baseline","candidate")) {
            var run=(ObjectNode)cmp.get(side);
            run.remove(List.of("request_hash","idempotency_key"));
            gate.set(side,run);
        }
        gate.put("score_hash",scoreHash(a,b,cmp.get("baseline_results"),cmp.get("candidate_results")));
        gate.put("preview_token",hash(gate));
        return gate;
    }

    public ObjectNode preview(JsonNode body,Authentication auth) {
        synchronized(platform) {
            return compute(body,authorize(body,auth),auth);
        }
    }

    public ObjectNode save(JsonNode body,String key,Authentication auth) {
        check(key!=null&&!key.isBlank()&&key.length()<=100,400,"IDEMPOTENCY","请提供有效 Idempotency-Key");
        // Same monitor as Platform.review and the worker, held through commit.
        synchronized(platform) {
            String project=authorize(body,auth);
            String token=required(body,"preview_token");
            String fingerprint=hash(obj("actor",auth.getName(),"body",body));
            return tx.execute(status->{
                store.getForUpdate(project,"project");
                for(var record:store.list(KIND,project)) if(key.equals(str(record,"idempotency_key"))) {
                    check(fingerprint.equals(str(record,"request_hash")),409,"IDEMPOTENCY_CONFLICT","幂等键已用于不同的验收请求");
                    return detail(record,currentScores(project));
                }
                var gate=compute(body,project,auth);
                check(token.equals(str(gate,"preview_token")),409,"PREVIEW_STALE","策略、评分或证据已变化，请重新预览");
                gate.put("actor",auth.getName()).put("idempotency_key",key).put("request_hash",fingerprint);
                store.insert(KIND,project,gate);
                platform.audit(project,auth.getName(),"RELEASE_GATE_SAVED",str(gate,"id"));
                return publicRecord(gate).put("updated",false).put("policy_updated",false);
            });
        }
    }

    private static String scoreHash(String a,String b,Iterable<? extends JsonNode> left,Iterable<? extends JsonNode> right) {
        var ids=obj();
        for(var r:left) ids.put(a+"/"+str(r,"id"),r.at("/score/id").asText());
        for(var r:right) ids.put(b+"/"+str(r,"id"),r.at("/score/id").asText());
        return hash(ids);
    }
    private Map<String,List<ObjectNode>> currentScores(String project) {
        Map<String,List<ObjectNode>> scores=new HashMap<>();
        for(var r:store.list("result",project))
            scores.computeIfAbsent(str(r,"run_id"),k->new ArrayList<>()).add(r);
        return scores;
    }
    private ObjectNode publicRecord(ObjectNode record) {
        record.remove(List.of("idempotency_key","request_hash"));
        return record;
    }
    private ObjectNode detail(ObjectNode record,Map<String,List<ObjectNode>> scores) {
        String a=str(record,"baseline_run_id"), b=str(record,"candidate_run_id");
        String current=scoreHash(a,b,scores.getOrDefault(a,List.of()),scores.getOrDefault(b,List.of()));
        return publicRecord(record).put("policy_updated",policies.changed(record)).put("updated",!current.equals(str(record,"score_hash")));
    }
    public ObjectNode get(String id,Authentication auth) {
        synchronized(platform) {
            var record=platform.access(id,KIND,auth);
            return detail(record,currentScores(str(record,"project_id")));
        }
    }
    public List<ObjectNode> list(String project,Authentication auth) {
        synchronized(platform) {
            platform.project(project,auth);
            var records=store.list(KIND,project);
            if(records.isEmpty()) return records;
            var scores=currentScores(project);
            for(var record:records) {
                detail(record,scores).retain("id","project_id","baseline_run_id","candidate_run_id","summary",
                    "policy","decision","actor","created_at","updated","policy_updated");
            }
            Collections.reverse(records);
            return records;
        }
    }
}
