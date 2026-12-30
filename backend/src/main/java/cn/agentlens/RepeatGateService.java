package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.agentlens.Json.*;
import static cn.agentlens.RepeatExperiments.*;

@Service
class RepeatGateService {
    static final String GATE="repeat_gate";
    private final RepeatExperiments experiments;
    private final Store store;
    private final Platform platform;
    RepeatGateService(RepeatExperiments experiments) {
        this.experiments=experiments;
        this.store=experiments.store;
        this.platform=experiments.platform;
    }

    private record Input(ObjectNode group,ObjectNode dataset,ObjectNode policy,Map<String,ObjectNode> runs,
                         Map<String,List<ObjectNode>> results,String digest,String scores) {}

    private Input capture(String id,Authentication auth) {
        return capture(id,auth,null);
    }
    private Input capture(String id,Authentication auth,Input previous) {
        var g=platform.access(id,KIND,auth,"ADMIN","DEVELOPER");
        String project=str(g,"project_id");
        var plan=g.get("plan");
        var dataset=experiments.dataset(project,plan);
        boolean drift=false;
        for(String side:SIDES) {
            var agent=experiments.related(project,str(plan.path(side),"agent_id"),"agent");
            drift|=!hash(agent).equals(str(plan,side+"_digest"));
        }
        if(drift) g.put("config_drift",true);
        var policy=experiments.policies.resolve(dataset);
        var runs=new LinkedHashMap<String,ObjectNode>();
        var results=new LinkedHashMap<String,List<ObjectNode>>();
        var identities=arr();
        for(var r:experiments.runs(g)) {
            String run=str(r,"id");
            if(runs.put(run,r)!=null) continue;
            var rows=store.results(project,run);
            for(var row:rows) {
                check(project.equals(str(row,"project_id")),403,"PROJECT_ACCESS","结果归属异常");
                identities.add(obj("run",run,"id",row.get("id"),"score",row.at("/score/id")));
            }
            results.put(run,rows);
        }
        if(previous!=null) {
            check(previous.group.equals(g)&&previous.dataset.equals(dataset)&&previous.policy.equals(policy)
                &&previous.runs.equals(runs)&&previous.results.equals(results),409,"PREVIEW_STALE","轮次或证据已变化，请重新预览");
            return previous;
        }
        var evidence=arr();
        results.values().forEach(rows->rows.forEach(row->evidence.add(hash(row))));
        String digest=hash(obj("group",g,"policy",policy,"runs",runs,"results",evidence));
        return new Input(g,dataset,policy,runs,results,digest,hash(identities));
    }

    private ObjectNode analyze(Input input) {
        var g=input.group;
        var plan=g.path("plan");
        var analysis=new StabilityAnalysis(g,input.dataset,input.policy);
        if(g.path("config_drift").asBoolean()) analysis.trigger(0,"INSUFFICIENT_DATA","当前配置内容与启动快照不符");
        var seen=new HashSet<String>();
        for(int i=1;i<=plan.path("rounds").asInt();i++) {
            var pair=g.path("pairs").path(i-1);
            var a=input.runs.get(str(pair,"baseline_run_id"));
            var b=input.runs.get(str(pair,"candidate_run_id"));
            if(pair.path("round").asInt()!=i || a==null || b==null || !seen.add(str(a,"id")) || !seen.add(str(b,"id"))
                || !matches(g,a,"baseline",i)||!matches(g,b,"candidate",i)) {
                analysis.round(i,null,false,pair);
                continue;
            }
            boolean complete=DONE.contains(str(a,"status")) && DONE.contains(str(b,"status"))
                && !a.path("cancel_requested").asBoolean()&&!b.path("cancel_requested").asBoolean();
            var cmp=platform.compareEvidence(a,b,input.results.get(str(a,"id")),input.results.get(str(b,"id")),true);
            var gate=ReleaseGateCalculator.calculate(cmp,input.dataset,input.policy);
            analysis.round(i,gate,complete,pair);
        }
        var result=analysis.finish();
        result.put("project_id",str(g,"project_id")).put("experiment_id",str(g,"id"))
            .put("score_hash",input.scores).put("evidence_hash",input.digest)
            .put("policy_changed_since_start",!g.at("/initial_policy/binding_revision").equals(input.policy.path("binding_revision")));
        result.set("policy",input.policy);
        result.set("dataset",input.dataset.deepCopy().retain("id","name","content_hash"));
        result.set("usage",Evaluation.metrics(input.results.values().stream().flatMap(Collection::stream).toList())
            .retain("attempt_count","priced_attempts","cost_coverage","costs_by_currency","input_tokens","output_tokens"));
        return result.put("preview_token",hash(result));
    }
    ObjectNode preview(String id,JsonNode body,Authentication auth) {
        fields(body);
        return analyze(capture(id,auth));
    }
    ObjectNode save(String id,JsonNode body,String key,Authentication auth) {
        fields(body,"preview_token");
        String token=required(body,"preview_token");
        String project=str(platform.access(id,KIND,auth,"ADMIN","DEVELOPER"),"project_id");
        String action="REPEAT_GATE_SAVED";
        var old=experiments.replay(project,id,action,body,key,auth);
        if(old!=null) return detail(id,str(old,"id"),auth);
        // Distribution and matrix calculations run outside the global worker monitor.
        var input=capture(id,auth);
        var gate=analyze(input);
        var record=experiments.write(project,id,action,body,key,auth,()->{
            check(token.equals(str(gate,"preview_token")),
                409,"PREVIEW_STALE","评分、轮次或策略已变化，请重新预览");
            capture(id,auth,input);
            check(!ACTIVE.contains(str(input.group,"status"))&&input.runs.values().stream().noneMatch(r->ACTIVE.contains(str(r,"status"))),
                409,"RUNNING","请等待在途批次结束，当前可查看部分结果");
            return store.insert(GATE,project,gate.put("actor",auth.getName()));
        });
        return detail(id,str(record,"id"),auth);
    }
    private String scores(ObjectNode g) {
        var ids=arr();
        var seen=new HashSet<String>();
        for(var run:experiments.runs(g)) {
            String id=str(run,"id");
            if(seen.add(id)) for(var row:store.results(str(g,"project_id"),id))
                ids.add(obj("run",id,"id",row.get("id"),"score",row.at("/score/id")));
        }
        return hash(ids);
    }
    private ObjectNode mark(ObjectNode gate,String current) {
        return gate.put("updated",!current.equals(str(gate,"score_hash")))
            .put("policy_updated",experiments.policies.changed(gate));
    }
    ObjectNode detail(String id,String gateId,Authentication auth) {
        var g=platform.access(id,KIND,auth);
        var gate=experiments.related(str(g,"project_id"),gateId,GATE);
        check(id.equals(str(gate,"experiment_id")),404,"NOT_FOUND","验收记录不属于此实验");
        return mark(gate,scores(g));
    }
    List<ObjectNode> history(String id,Authentication auth) {
        var g=platform.access(id,KIND,auth);
        var out=new ArrayList<ObjectNode>();
        String current=scores(g);
        for(var gate:store.list(GATE,str(g,"project_id"))) if(id.equals(str(gate,"experiment_id")))
            out.add(mark(gate,current).retain("id","actor","created_at","decision","updated","policy_updated","summary"));
        return out.reversed();
    }
}
