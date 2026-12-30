package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static cn.agentlens.Json.*;
import static cn.agentlens.RepeatExperiments.*;

/** Only complete, distinct cases enter the descriptive paired comparison. */
final class StabilityAnalysis {
    private static final List<String> SEVERITY=List.of("PASS","REVIEW","INSUFFICIENT_DATA","BLOCK");
    private String decision="PASS";
    private final ArrayNode triggers=arr(), rounds=arr();
    private final Map<String,ObjectNode> matrix=new LinkedHashMap<>();
    private final Map<String,String> versions=new HashMap<>();
    private final Set<String> warnings=new LinkedHashSet<>();
    private final int k;

    StabilityAnalysis(JsonNode group,JsonNode dataset,JsonNode policy) {
        k=group.at("/plan/rounds").asInt();
        if(!DONE.contains(str(group,"status")) || group.path("pairs").size()!=k)
            trigger(0,"INSUFFICIENT_DATA","实验未完整结束或已取消");
        for(var c:dataset.path("cases")) {
            String id=str(c,"case_id");
            matrix.put(id,obj("case_id",id,"level",policy.path("scope").path("levels").path(id).get("level"),
                "baseline",obj("cells",arr()),"candidate",obj("cells",arr())));
        }
    }
    void trigger(int round,String state,String reason) {
        if(SEVERITY.indexOf(state)>SEVERITY.indexOf(decision)) decision=state;
        triggers.add(obj("round",round,"status",state,"reason",reason));
    }

    void round(int index,ObjectNode gate,boolean complete,JsonNode pair) {
        var evidence=obj("round",index,"complete",complete,"baseline_run_id",pair.get("baseline_run_id"),
            "candidate_run_id",pair.get("candidate_run_id"));
        rounds.add(evidence);
        if(!complete) trigger(index,"INSUFFICIENT_DATA","轮次缺失、身份异常、取消或尚未结束");
        if(gate==null) {
            evidence.put("decision","INSUFFICIENT_DATA");
            for(var entry:matrix.values()) for(String side:SIDES)
                entry.withObject(side).withArray("cells").add(obj("state","MISSING","reason","轮次缺失或身份异常"));
            return;
        }
        for(String key:List.of("statistics","rules","summary","defects","baseline_metrics","candidate_metrics"))
            evidence.set(key,gate.get(key));
        String state=complete?str(gate,"decision"):"INSUFFICIENT_DATA";
        for(var rule:gate.path("rules")) {
            if("critical_failure".equals(str(rule,"id"))&&"BLOCK".equals(str(rule,"status"))) state="BLOCK";
        }
        evidence.put("decision",state);
        if(!"PASS".equals(state)) {
            for(var rule:gate.path("rules")) if(state.equals(str(rule,"status")))
                trigger(index,state,str(rule,"name")+" · "+str(rule,"reason"));
        }
        for(var row:gate.path("rows")) {
            String id=str(row,"case_id");
            for(String side:SIDES) {
                var r=row.path(side);
                boolean replay=r.path("cache_hit").asBoolean();
                boolean valid=row.path(side+"_valid").asBoolean()&&!replay;
                String result=valid?(r.at("/score/passed").asBoolean()?"PASS":"FAIL"):
                    switch(str(r,"status")) {
                        case "SUCCEEDED" -> "UNKNOWN";
                        case "CALL_ERROR","NEEDS_REVIEW","PLATFORM_ERROR" -> "CALL_ERROR";
                        default -> "MISSING";
                    };
                var cell=obj("state",result,"result_id",r.get("id"),"score_id",r.path("score").get("id"),
                    "source",r.path("score").get("source"),"attempts",r.path("attempts").size(),
                    "change",row.get("change"),"warnings",row.get("warnings"));
                if(!valid) cell.put("reason",!str(r,"error_code").isBlank()?str(r,"error_code"):
                    !str(row,"reason").isBlank()?str(row,"reason"):str(r.path("score"),"reason"));
                if(replay) {
                    cell.put("state","MISSING").put("reason","返回标记为缓存命中，无法确认重新生成");
                    trigger(index,"INSUFFICIENT_DATA",id+" 命中回答缓存，未计入跨轮有效次数");
                }
                matrix.get(id).withObject(side).withArray("cells").add(cell);
                if("SUCCEEDED".equals(str(r,"status"))) observe(index,id,side,r);
            }
        }
    }
    private void observe(int round,String id,String side,JsonNode r) {
        String label=side.equals("baseline")?"A":"B";
        if(r.path("cached_tokens").asInt()>0)
            warnings.add(label+" 检测到缓存信号，前缀缓存不等于回答重放。");
        for(String key:List.of("actual_version","returned_model","context_hash","retrieval_dataset_ids")) {
            String name=label+"/"+id+"/"+key, value=r.path(key).toString();
            var previous=versions.putIfAbsent(name,value);
            if(previous!=null&&!previous.equals(value))
                trigger(round,"INSUFFICIENT_DATA",label+" "+id+" 跨轮 "+key+" 变化，需核实运行条件");
        }
    }
    private static class Counts {
        int complete,pass,fail,mixed;
        void add(ObjectNode side,int k) {
            int s=0,f=0;
            for(var cell:side.path("cells")) {
                if("PASS".equals(str(cell,"state"))) s++;
                if("FAIL".equals(str(cell,"state"))) f++;
            }
            int v=s+f;
            String status="INCOMPLETE";
            if(v==k) {
                complete++;
                if(s==k) { pass++;status="ALL_PASS"; }
                else if(f==k) { fail++;status="ALL_FAIL"; }
                else { mixed++;status="FLUCTUATING"; }
            }
            side.put("planned",k).put("valid",v).put("passed",s).put("failed",f).put("status",status)
                .put("fluctuated",s>0&&f>0);
        }
        ObjectNode summary(int total) {
            return obj("complete",complete,"completion_rate",Evaluation.ratio(complete,total),
                "all_pass",pass,"all_fail",fail,"fluctuating",mixed,
                "all_pass_rate",Evaluation.ratio(pass,complete),"all_fail_rate",Evaluation.ratio(fail,complete),
                "fluctuation_rate",Evaluation.ratio(mixed,complete));
        }
    }
    ObjectNode finish() {
        var left=new Counts();
        var right=new Counts();
        int n=0,am=0,bm=0,net=0;
        for(var row:matrix.values()) {
            var a=row.withObject("baseline");
            var b=row.withObject("candidate");
            left.add(a,k);
            right.add(b,k);
            if(a.path("valid").asInt()!=k||b.path("valid").asInt()!=k) continue;
            n++;
            if(a.path("fluctuated").asBoolean()) am++;
            if(b.path("fluctuated").asBoolean()) bm++;
            int diff=b.path("passed").asInt()-a.path("passed").asInt();
            net+=diff;
            row.put("delta_pp",100d*diff/k);
        }
        int total=matrix.size();
        // Same K per complete case, hence sum_i ((Sbi-Sai)/K) / n = net/(K*n).
        var summary=obj("total",total,"baseline",left.summary(total),"candidate",right.summary(total),
            "paired",n,"baseline_fluctuation",Evaluation.ratio(am,n),"candidate_fluctuation",Evaluation.ratio(bm,n),
            "delta_pp",Evaluation.ratio(100*net,k*n));
        return obj("algorithm","stability-v1","decision",decision,"summary",summary,"rounds",rounds,
            "matrix",matrix.values(),"triggers",triggers,"warnings",warnings);
    }
}
