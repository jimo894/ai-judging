package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.function.Supplier;
import static cn.agentlens.Json.*;

@Service
class RepeatExperiments {
    static final String KIND="repeat_experiment";
    static final List<String> SIDES=List.of("baseline","candidate");
    static final Set<String> ACTIVE=Set.of("QUEUED","RUNNING");
    static final Set<String> DONE=Set.of("COMPLETED","COMPLETED_WITH_ERRORS");
    final Platform platform;
    final Store store;
    final ReleasePolicyService policies;
    private final AgentClient client;
    private final TransactionTemplate tx;

    RepeatExperiments(Platform platform,ReleasePolicyService policies,AgentClient client,TransactionTemplate tx) {
        this.platform=platform;
        this.store=platform.store;
        this.policies=policies;
        this.client=client;
        this.tx=tx;
    }

    ObjectNode related(String project,String id,String kind) {
        var doc=store.get(id,kind);
        check(project.equals(str(doc,"project_id")),403,"PROJECT_ACCESS","关联资源不属于当前项目");
        return doc;
    }
    ObjectNode dataset(String project,JsonNode plan) {
        var d=related(project,required(plan,"dataset_id"),"dataset");
        check("PUBLISHED".equals(str(d,"status")) && d.path("cases").isArray() && !d.path("cases").isEmpty()
            && d.path("cases").size()<=1000 && hash(d.get("cases")).equals(str(d,"content_hash"))
            && (!plan.has("dataset_hash")||plan.path("dataset_hash").equals(d.get("content_hash"))),
            409,"DATASET_CHANGED","请核对已发布题集和内容哈希");
        return d;
    }
    private ObjectNode snapshot(String project,String id) {
        var a=related(project,id,"agent");
        client.validate(a);
        check(!str(a,"config_hash").isBlank(),409,"CONFIG_HASH","缺少配置摘要");
        if(a.hasNonNull("knowledge_id")) {
            var kb=related(project,required(a,"knowledge_id"),"handbook");
            check("PUBLISHED".equals(str(kb,"status")) && kb.path("content").equals(a.path("knowledge_text"))
                && hash(kb.path("content")).equals(str(kb,"content_hash"))
                && kb.path("content_hash").equals(a.path("knowledge_hash")),409,"HANDBOOK_INVALID","手册内容或版本不符");
        }
        if(CustomerService.enabled(a)) check(DemoOrders.VERSION.equals(str(a,"tool_version"))
            && DemoOrders.digest().equals(str(a,"orders_hash")),409,"ORDERS_CHANGED","订单工具已变化");
        return a;
    }

    static void fields(JsonNode n,String... keys) {
        var allowed=Set.of(keys);
        check(n.isObject()&&n.properties().stream().allMatch(e->allowed.contains(e.getKey())),400,"VALIDATION","请求含无效参数");
    }
    private static int number(JsonNode n,String key,int fallback) {
        if(!n.has(key)) return fallback;
        var v=n.path(key);
        check(v.isIntegralNumber()&&v.canConvertToInt(),400,"VALIDATION",key+" 须为整数");
        return v.intValue();
    }
    private void permissions(String project,Authentication auth) {
        platform.project(project,auth,"ADMIN","DEVELOPER");
    }
    ObjectNode plan(JsonNode body,Authentication auth) {
        fields(body,"project_id","dataset_id","baseline_agent_id","candidate_agent_id","rounds","max_retries","max_requests");
        String project=required(body,"project_id");
        permissions(project,auth);
        var d=dataset(project,body);
        int n=d.path("cases").size(), k=number(body,"rounds",3), retries=number(body,"max_retries",0);
        check((k==3||k==5)&&(retries==0||retries==1),400,"VALIDATION","请选择 3 或 5 轮，最多重试一次");
        int base=2*n*k, limit=base*(1+retries), budget=number(body,"max_requests",limit);
        check(budget>=0 && budget<=20000,400,"BUDGET","总预算须在 0 至 20000 次之间");
        var plan=obj("project_id",project,"dataset_id",d.get("id"),"dataset_name",d.get("name"),
            "dataset_hash",d.get("content_hash"),"evaluator_version",Evaluation.VERSION,"cases",n,
            "rounds",k,"base_calls",base,"attempt_limit",limit,"max_requests",budget,"max_retries",retries,
            "ready",budget>=limit,"per_run",n*(1+retries));
        boolean local=false,zero=true;
        var notes=plan.putArray("limitations");
        for(String side:SIDES) {
            var a=snapshot(project,required(body,side+"_agent_id"));
            var m=AgentSnapshots.manifest(a);
            plan.set(side,m);
            plan.put(side+"_digest",hash(a));
            local|=LocalQwen.isLocal(a);
            zero&=a.path("input_price").asDouble(-1)==0 && a.path("output_price").asDouble(-1)==0;
            String label=side.equals("baseline")?"A":"B";
            if("MOCK".equals(str(a,"adapter"))) notes.add(label+" 为模拟返回，价格也为模拟数据。");
            else if(!LocalQwen.isLocal(a)) notes.add(label+" 的外部部署、缓存与上下文无法完全核实。");
            if(a.path("temperature").asDouble(-1)==0) notes.add(label+" 温度为 0，重复结果可能高度一致。");
            if(retries>0&&!a.path("idempotent").asBoolean()&&!"MOCK".equals(str(a,"adapter")))
                notes.add(label+" 未声明幂等，执行时不会自动重试。");
        }
        if(local) {
            try { plan.put("runtime_hash",client.checkLocalModel()); }
            catch(AgentClient.CallFailure e) { throw new ApiError(422,e.code,AgentClient.advice(e.code)); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new ApiError(503,"INTERRUPTED","本地环境核验中断"); }
        }
        plan.put("cost_estimate",zero?"快照 API 单价为零，不含算力和电费":"费用未知，取决于实际用量和单价");
        notes.add("预算按评测尝试计数。环境检查、工具请求和供应商轮询另计。重复请求不保证相互独立。");
        return plan.put("plan_token",hash(plan));
    }

    // Receipts contain a reference only. Neither private configuration nor full results are copied.
    private String receipt(String project,String key) {
        check(key!=null&&!key.isBlank()&&key.length()<=100,400,"IDEMPOTENCY","请提供有效 Idempotency-Key");
        return "repeat-key-"+hash(obj("project",project,"key",key));
    }
    ObjectNode replay(String project,String target,String action,JsonNode body,String key,Authentication auth) {
        permissions(project,auth);
        var prev=store.find(receipt(project,key));
        if(prev.isEmpty()) return null;
        check(hash(obj("actor",auth.getName(),"target",target,"action",action,"body",body)).equals(str(prev.get(),"fingerprint")),
            409,"IDEMPOTENCY_CONFLICT","幂等键已用于其他多轮请求");
        return related(project,str(prev.get(),"record_id"),action.equals("REPEAT_GATE_SAVED")?"repeat_gate":KIND);
    }
    ObjectNode write(String project,String target,String action,JsonNode body,String key,Authentication auth,Supplier<ObjectNode> operation) {
        synchronized(platform) {
            return tx.execute(status->{
                store.getForUpdate(project,"project");
                var old=replay(project,target,action,body,key,auth);
                if(old!=null) return old;
                var doc=operation.get();
                store.insert("repeat_receipt",project,obj("id",receipt(project,key),"record_id",doc.get("id"),
                    "fingerprint",hash(obj("actor",auth.getName(),"target",target,"action",action,"body",body))));
                platform.audit(project,auth.getName(),action,str(doc,"id"));
                return doc;
            });
        }
    }
    ObjectNode start(JsonNode body,String key,Authentication auth) {
        String project=required(body,"project_id"), token=required(body,"plan_token");
        String action="REPEAT_STARTED";
        var old=replay(project,project,action,body,key,auth);
        if(old!=null) return old;
        var input=(ObjectNode)body.deepCopy();
        input.remove("plan_token");
        var plan=plan(input,auth);
        check(token.equals(str(plan,"plan_token")),409,"PLAN_CHANGED","计划或运行环境已改变，请重新规划");
        check(plan.path("ready").asBoolean(),422,"BUDGET","总预算不足以覆盖含重试的尝试上限");
        return write(project,project,action,body,key,auth,()->{
            var policy=policies.resolve(dataset(project,plan));
            var group=obj("id",id("repeat"),"actor",auth.getName(),"plan",plan,"status","RUNNING","pairs",arr(),
                "initial_policy",policy.retain("policy_id","version","binding_revision","config_hash","name"));
            store.insert(KIND,project,group);
            enqueue(group,auth);
            return group;
        });
    }
    private void verify(ObjectNode g) {
        String project=str(g,"project_id");
        var p=g.path("plan");
        dataset(project,p);
        check(Evaluation.VERSION.equals(str(p,"evaluator_version")),409,"PLAN_CHANGED","评分版本已变化");
        for(String side:SIDES) {
            var agent=snapshot(project,required(p.path(side),"agent_id"));
            check(hash(agent).equals(str(p,side+"_digest")),409,"PLAN_CHANGED","配置快照已变化");
        }
    }
    private void enqueue(ObjectNode g,Authentication auth) {
        verify(g);
        String id=str(g,"id"),project=str(g,"project_id");
        var p=g.path("plan");
        var pairs=g.withArray("pairs");
        int round=pairs.size()+1;
        var pair=obj("round",round);
        for(String side:round%2==1?SIDES:SIDES.reversed()) {
            String label=side.equals("baseline")?"A":"B";
            var body=obj("project_id",project,"dataset_id",p.get("dataset_id"),"agent_id",p.path(side).get("agent_id"),
                "name","多轮 "+id+" · 第 "+round+" 轮 "+label,"max_requests",p.get("per_run"),"max_retries",p.get("max_retries"));
            var link=obj("id",id+"-"+round,"group_id",id,"round",round,"side",label,"mode","REPEAT",
                "plan_token",p.get("plan_token"),"rounds",p.get("rounds"));
            if(LocalQwen.isLocal(p.path(side))) link.set("runtime_hash",p.get("runtime_hash"));
            var run=platform.createRun(body,id+"-"+round+"-"+label,auth,link);
            pair.put(side+"_run_id",str(run,"id"));
            check(matches(g,run,side,round),409,"PLAN_CHANGED","批次清单与计划不符");
        }
        pairs.add(pair);
        store.save(g);
    }

    static boolean matches(JsonNode g,JsonNode run,String side,int round) {
        var p=g.path("plan");
        var m=run.path("manifest");
        var link=m.path("experiment");
        if(!m.isObject()) return false;
        var expected=(ObjectNode)p.path(side).deepCopy();
        expected.set("dataset_hash",p.get("dataset_hash"));
        expected.set("dataset_id",p.get("dataset_id"));
        expected.set("evaluator_version",p.get("evaluator_version"));
        expected.set("max_requests",p.get("per_run"));
        expected.set("max_retries",p.get("max_retries"));
        return str(g,"project_id").equals(str(run,"project_id")) && str(g,"id").equals(str(link,"group_id"))
            && (str(g,"id")+"-"+round).equals(str(link,"id")) && "REPEAT".equals(str(link,"mode"))
            && round==link.path("round").asInt() && (side.equals("baseline")?"A":"B").equals(str(link,"side"))
            && p.path("plan_token").equals(link.path("plan_token")) && p.path("rounds").equals(link.path("rounds"))
            && (!LocalQwen.isLocal(expected)||link.path("runtime_hash").equals(p.path("runtime_hash")))
            && expected.path("agent_id").equals(run.path("agent_id")) && p.path("dataset_id").equals(run.path("dataset_id"))
            && p.path("per_run").equals(run.path("max_requests")) && p.path("max_retries").equals(run.path("max_retries"))
            && expected.equals(((ObjectNode)m).deepCopy().without("experiment")) && hash(m).equals(str(run,"manifest_hash"));
    }

    List<ObjectNode> runs(ObjectNode group) {
        var list=new ArrayList<ObjectNode>();
        for(var pair:group.path("pairs")) for(String side:SIDES) {
            var found=store.find(str(pair,side+"_run_id"));
            if(found.isEmpty()) continue;
            var run=found.get();
            check("run".equals(str(run,"kind")) && group.path("project_id").equals(run.path("project_id")),
                403,"PROJECT_ACCESS","批次归属不符");
            list.add(run);
        }
        return list;
    }
    private void stop(ObjectNode g,String reason,boolean failure) {
        for(var pair:g.path("pairs")) for(String side:SIDES) {
            var found=store.find(str(pair,side+"_run_id"));
            if(found.isEmpty()) continue;
            var run=found.get();
            if("run".equals(str(run,"kind")) && g.path("project_id").equals(run.path("project_id"))
                && g.path("id").equals(run.at("/manifest/experiment/group_id")) && ACTIVE.contains(str(run,"status")))
                store.save(run.put("cancel_requested",true));
        }
        g.put("status",failure?"FAILED":"CANCELLED").put("reason",reason).put("finished_at",now());
        store.save(g);
    }
    ObjectNode cancel(String id,JsonNode body,String key,Authentication auth) {
        fields(body);
        var g=platform.access(id,KIND,auth,"ADMIN","DEVELOPER");
        return write(str(g,"project_id"),id,"REPEAT_CANCELLED",body,key,auth,()->{
            var current=store.get(id,KIND);
            if("RUNNING".equals(str(current,"status"))) stop(current,"用户取消，已请求停止在途批次，供应商端执行与计费未知",false);
            return current;
        });
    }

    // Called by the native worker under the same monitor as createRun/cancel.
    void advance() {
        synchronized(platform) {
            for(var g:store.all(KIND)) {
                if(!"RUNNING".equals(str(g,"status"))) continue;
                String project=str(g,"project_id");
                try {
                    var auth=new UsernamePasswordAuthenticationToken(str(g,"actor"),null);
                    permissions(project,auth);
                    verify(g);
                    var pairs=g.path("pairs");
                    int k=g.at("/plan/rounds").asInt();
                    check(!pairs.isEmpty()&&pairs.size()<=k,409,"ROUND_INVALID","计划轮次缺失");
                    boolean waiting=false,errors=false,cancelled=false;
                    int index=0;
                    for(var pair:pairs) {
                        index++;
                        for(String side:SIDES) {
                            var run=related(project,str(pair,side+"_run_id"),"run");
                            check(pair.path("round").asInt()==index && matches(g,run,side,index),409,"ROUND_INVALID","批次身份或配置不符");
                            String state=str(run,"status");
                            cancelled|=run.path("cancel_requested").asBoolean()||"CANCELLED".equals(state);
                            waiting|=ACTIVE.contains(state);
                            errors|="COMPLETED_WITH_ERRORS".equals(state);
                            check(cancelled||ACTIVE.contains(state)||DONE.contains(state),409,"ROUND_INVALID","批次状态异常");
                        }
                    }
                    if(cancelled) tx.executeWithoutResult(s->stop(g,"子批次取消，供应商端执行与计费未知",false));
                    else if(!waiting) {
                        if(index==k) store.save(g.put("status",errors?"COMPLETED_WITH_ERRORS":"COMPLETED").put("finished_at",now()));
                        else tx.executeWithoutResult(s->{store.getForUpdate(project,"project");enqueue(g,auth);});
                    }
                } catch(ApiError e) {
                    tx.executeWithoutResult(s->stop(store.get(str(g,"id"),KIND),e.code+" · "+e.getMessage(),true));
                }
            }
        }
    }
    ObjectNode detail(ObjectNode g) {
        var out=g.deepCopy();
        var progress=out.putArray("runs");
        int used=0,done=0;
        for(var run:runs(g)) {
            used+=run.path("request_count").asInt();
            if(DONE.contains(str(run,"status"))) done++;
            progress.add(run.retain("id","name","status","request_count","max_requests","started_at","finished_at","cancel_requested"));
        }
        return out.put("attempts",used).put("finished_runs",done);
    }
    List<ObjectNode> list(String project,Authentication auth) {
        platform.project(project,auth);
        var groups=store.list(KIND,project);
        for(var g:groups) {
            var p=g.path("plan");
            g.put("dataset_name",str(p,"dataset_name")).put("rounds",p.path("rounds").asInt())
                .retain("project_id","id","actor","status","created_at","dataset_name","rounds");
        }
        return groups.reversed();
    }
}
