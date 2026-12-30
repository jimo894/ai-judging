package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.core.Authentication;
import java.util.*;
import static cn.agentlens.Json.*;

@Service
public class Platform {
    public final Store store;
    private final TransactionTemplate tx;
    final AgentSnapshots snapshots;
    private final Accounts accounts;
    public Platform(Store store,TransactionTemplate tx,AgentSnapshots snapshots,Accounts accounts){this.store=store;this.tx=tx;this.snapshots=snapshots;this.accounts=accounts;}
    public ObjectNode project(String project,Authentication auth,String... roles) {
        ObjectNode p=store.get(project,"project");
        String role=p.path("members").path(auth.getName()).asText();
        check(!role.isEmpty(),403,"PROJECT_ACCESS","你没有此项目的访问权限");
        if(roles.length>0)check(Arrays.asList(roles).contains(role),403,"ROLE_ACCESS","当前角色无权执行此操作");
        return p;
    }
    public ObjectNode access(String id,String kind,Authentication auth,String... roles) {
        ObjectNode n=store.get(id,kind);project(str(n,"project_id"),auth,roles);return n;
    }
    public List<ObjectNode> projects(Authentication auth){return store.all("project").stream().filter(p->p.path("members").has(auth.getName())).toList();}
    public synchronized ObjectNode createProject(JsonNode input,Authentication auth) {
        String id=id("project");return store.insert("project",id,obj("id",id,"name",required(input,"name"),"members",obj(auth.getName(),"ADMIN")));
    }
    public synchronized ObjectNode member(String id,JsonNode input,Authentication auth) {
        ObjectNode p=project(id,auth,"ADMIN");String user=accounts.normalize(required(input,"username")),role=required(input,"role");
        check(accounts.exists(user),400,"USER","账号不存在，请先注册或由平台管理员创建");
        check(Set.of("ADMIN","DEVELOPER","REVIEWER","VIEWER").contains(role),400,"ROLE","角色无效");
        check(!user.equals(auth.getName())||role.equals("ADMIN"),409,"LAST_ADMIN","不能修改自己的管理员权限");
        ((ObjectNode)p.path("members")).put(user,role);store.save(p);audit(id,auth.getName(),"MEMBER_UPDATED",user);return p;
    }
    /** 演示环境：新注册账号自动进入演示项目，避免注册成功后看到空白工作区。
     *  生产环境应改为邀请制或管理员审核后入组。 */
    public synchronized void enrollDemoProject(String username,String role) {
        store.find("project-demo").ifPresent(p->{
            ((ObjectNode)p.path("members")).put(accounts.normalize(username),role);
            store.save(p);
        });
    }
    public synchronized ObjectNode removeMember(String id,String username,Authentication auth) {
        ObjectNode p=project(id,auth,"ADMIN");String user=accounts.normalize(username);
        check(!user.equals(auth.getName()),409,"LAST_ADMIN","不能移除自己，请由其他管理员操作");
        check(p.path("members").has(user),404,"MEMBER","该账号不是项目成员");
        ((ObjectNode)p.path("members")).remove(user);store.save(p);audit(id,auth.getName(),"MEMBER_REMOVED",user);return p;
    }
    public synchronized ObjectNode importDataset(JsonNode input,Authentication auth) {
        String project=required(input,"project_id");project(project,auth,"ADMIN","DEVELOPER","REVIEWER");
        String text=str(input,"jsonl");check(!text.isBlank()&&text.length()<=500000,400,"SIZE","导入内容不能为空且不能超过 500 KB");
        ArrayNode errors=arr(),cases=arr();Set<String> seen=new HashSet<>();String[] lines=text.split("\\R");
        for(int i=0;i<lines.length;i++) {
            if(lines[i].isBlank())continue;
            try {
                JsonNode c=parse(lines[i]);validateCase(c,seen,errors,i+1);
                cases.add(c);
            }catch(ApiError e){errors.add(obj("line",i+1,"message",e.getMessage()));}
        }
        check(cases.size()<=1000,400,"SIZE","单个数据集最多 1000 条");
        if(!errors.isEmpty())throw new ApiError(400,"IMPORT_ERRORS","请修正导入错误后重新提交",errors);
        check(!cases.isEmpty(),400,"EMPTY","问题集不能为空");
        ObjectNode d=store.insert("dataset",project,obj("name",required(input,"name"),"status","DRAFT","cases",cases,"source",input.path("source").asText("用户导入，来源待审核")));
        audit(project,auth.getName(),"DATASET_IMPORTED",str(d,"id"));return d;
    }
    private boolean isTextArray(JsonNode n){for(JsonNode v:n)if(!v.isTextual()||v.asText().isBlank())return false;return true;}
    private void fieldError(boolean valid,ArrayNode errors,int line,String message) {
        if(!valid)errors.add(obj("line",line,"message",message));
    }
    private void validateChecks(JsonNode checks,ArrayNode errors,int line) {
        if(!checks.isObject()){fieldError(false,errors,line,"checks 必须是对象");return;}
        for(String key:List.of("contains","not_contains"))if(checks.has(key))
            fieldError(checks.path(key).isArray()&&!checks.path(key).isEmpty()&&isTextArray(checks.path(key)),errors,line,key+" 必须是非空字符串数组");
        if(checks.has("equals"))fieldError(checks.path("equals").isTextual(),errors,line,"equals 必须是文本");
        if(checks.has("manual"))fieldError(checks.path("manual").isBoolean(),errors,line,"manual 必须为布尔值");
        if(checks.has("tool"))fieldError(checks.path("tool").isTextual()&&!str(checks,"tool").isBlank(),errors,line,"tool 必须为非空文本");
        Set<String> keys=Set.of("contains","not_contains","equals","manual","tool","tool_args");
        checks.fieldNames().forEachRemaining(k->fieldError(keys.contains(k),errors,line,"不支持的规则："+k));
        if(checks.has("tool_args"))fieldError(checks.path("tool_args").isObject()&&checks.path("tool").isTextual()&&!str(checks,"tool").isBlank(),errors,line,"工具参数必须配合 tool 规则，且为 JSON 对象");
    }
    private void validateCase(JsonNode c,Set<String> seen,ArrayNode errors,int line) {
        if(!c.isObject()){fieldError(false,errors,line,"每条用例必须是 JSON 对象");return;}
        String cid=str(c,"case_id").trim();
        fieldError(c.path("case_id").isTextual()&&!cid.isEmpty()&&str(c,"case_id").length()<=80,errors,line,"case_id 必填且不能超过 80 字符");
        if(!cid.isEmpty())fieldError(seen.add(cid),errors,line,"case_id 重复："+cid);
        fieldError(c.path("input").isTextual()&&!str(c,"input").isBlank()&&str(c,"input").length()<=10000,errors,line,"input 必填且不能超过 10000 字符");
        if(c.has("tags")) {
            boolean strings=c.path("tags").isArray();
            for(JsonNode tag:c.path("tags"))strings&=tag.isTextual();
            fieldError(strings,errors,line,"tags 必须是字符串数组");
        }
        if(c.has("checks"))validateChecks(c.path("checks"),errors,line);
    }
    public synchronized ObjectNode saveDatasetCases(String id,JsonNode input,Authentication auth) {
        ObjectNode d=access(id,"dataset",auth,"ADMIN","DEVELOPER","REVIEWER");
        check(str(d,"status").equals("DRAFT"),409,"IMMUTABLE","已发布版本不可原地修改，请复制为新草稿");
        JsonNode cases=input.path("cases");ArrayNode errors=arr();Set<String> seen=new HashSet<>();
        fieldError(cases.isArray()&&cases.size()>=1&&cases.size()<=1000,errors,1,"用例必须为 1–1000 条的数组");
        if(cases.isArray())for(int i=0;i<cases.size();i++)validateCase(cases.get(i),seen,errors,i+1);
        if(!errors.isEmpty())throw new ApiError(400,"CASE_ERRORS","请修正用例错误后重新保存",errors);
        d.set("cases",cases.deepCopy());store.save(d);
        audit(str(d,"project_id"),auth.getName(),"DATASET_EDITED",id);return d;
    }
    public synchronized ObjectNode forkDataset(String id,Authentication auth) {
        ObjectNode source=access(id,"dataset",auth,"ADMIN","DEVELOPER","REVIEWER");String project=str(source,"project_id");
        ObjectNode draft=store.insert("dataset",project,obj("name",str(source,"name")+" · 副本","status","DRAFT",
            "cases",source.path("cases").deepCopy(),"source",source.path("source")));
        audit(project,auth.getName(),"DATASET_FORKED",str(draft,"id"));return draft;
    }
    public synchronized ObjectNode publish(String id,Authentication auth) {
        ObjectNode d=access(id,"dataset",auth,"ADMIN","DEVELOPER","REVIEWER");
        check(str(d,"status").equals("DRAFT"),409,"IMMUTABLE","已发布版本不可原地修改，请重新导入新版本");
        d.put("status","PUBLISHED").put("content_hash",hash(d.path("cases"))).put("published_at",now());store.save(d);audit(str(d,"project_id"),auth.getName(),"DATASET_PUBLISHED",id);return d;
    }
    public synchronized ObjectNode createAgent(JsonNode input,Authentication auth) {
        String project=required(input,"project_id");project(project,auth,"ADMIN");
        return snapshots.save(input,project,auth);
    }
    public synchronized ObjectNode createRun(JsonNode input,String key,Authentication auth) {
        return createRun(input,key,auth,null);
    }
    synchronized ObjectNode createRun(JsonNode input,String key,Authentication auth,ObjectNode experiment) {
        String project=required(input,"project_id");project(project,auth,"ADMIN","DEVELOPER");
        check(key!=null&&!key.isBlank()&&key.length()<=100,400,"IDEMPOTENCY","请提供有效 Idempotency-Key");
        String fingerprint=hash(input);
        for(ObjectNode run:store.list("run",project))if(str(run,"idempotency_key").equals(key)) {check(str(run,"request_hash").equals(fingerprint),409,"IDEMPOTENCY_CONFLICT","相同幂等键的请求内容不一致");return run;}
        ObjectNode dataset=access(required(input,"dataset_id"),"dataset",auth),agent=access(required(input,"agent_id"),"agent",auth);
        check(str(dataset,"project_id").equals(project)&&str(agent,"project_id").equals(project),403,"PROJECT_ACCESS","数据集、Agent 与批次必须属于同一项目");
        check(str(dataset,"status").equals("PUBLISHED"),409,"UNPUBLISHED","请先发布问题集版本");
        int budget=input.path("max_requests").asInt(dataset.path("cases").size()*2);check(budget>=1&&budget<=2000,400,"BUDGET","请求预算应在 1–2000 次之间");
        int retries=input.path("max_retries").asInt(0);check(retries>=0&&retries<=1,400,"RETRIES","首版最多重试 1 次");
        ObjectNode manifest = AgentSnapshots.manifest(agent)
            .put("dataset_id",str(dataset,"id")).put("dataset_hash",str(dataset,"content_hash"))
            .put("evaluator_version",Evaluation.VERSION).put("max_requests",budget).put("max_retries",retries);
        if (experiment!=null) manifest.set("experiment",experiment);
        return tx.execute(status->{
            ObjectNode run=store.insert("run",project,obj("name",input.path("name").asText(str(agent,"name")+" · 评测"),"dataset_id",str(dataset,"id"),"agent_id",str(agent,"id"),"status","QUEUED","manifest",manifest,"manifest_hash",hash(manifest),"idempotency_key",key,"request_hash",fingerprint,"requested_by",auth.getName(),"max_requests",budget,"max_retries",retries,"request_count",0,"cancel_requested",false));
            for(JsonNode c:dataset.path("cases"))store.insert("result",project,obj("run_id",str(run,"id"),"case_id",str(c,"case_id"),"case",c,"status","PENDING","attempts",arr(),"score",Evaluation.verdict("PENDING",null,"等待执行"),"score_history",arr()));
            audit(project,auth.getName(),"RUN_CREATED",str(run,"id"));return run;
        });
    }
    public List<ObjectNode> results(String runId) {
        var run=store.get(runId,"run");
        return store.results(str(run,"project_id"),runId);
    }
    private static ObjectNode metrics(ObjectNode run, List<ObjectNode> results) {
        return Evaluation.metrics(results).put("currency",run.at("/manifest/currency").asText("CNY"));
    }
    public synchronized ObjectNode runView(String id,Authentication auth) {
        ObjectNode r=access(id,"run",auth);List<ObjectNode> results=results(id);r.set("metrics",metrics(r,results));r.set("results",M.valueToTree(results));return r;
    }
    public synchronized List<ObjectNode> runs(String project,Authentication auth) {
        project(project,auth);
        List<ObjectNode> runs=store.list("run",project);
        Map<String,List<ObjectNode>> grouped=new HashMap<>();
        for (var result : store.list("result",project))
            grouped.computeIfAbsent(str(result,"run_id"),k->new ArrayList<>()).add(result);
        for (var r:runs) r.set("metrics",metrics(r,grouped.getOrDefault(str(r,"id"),List.of())));
        Collections.reverse(runs);
        return runs;
    }
    public synchronized ObjectNode cancel(String id,Authentication auth) {
        ObjectNode r=access(id,"run",auth,"ADMIN","DEVELOPER");check(Set.of("QUEUED","RUNNING").contains(str(r,"status")),409,"STATE","此批次已结束");
        r.put("cancel_requested",true);store.save(r);audit(str(r,"project_id"),auth.getName(),"RUN_CANCEL_REQUESTED",id);return r;
    }
    public synchronized ObjectNode review(String id,JsonNode input,Authentication auth) {
        ObjectNode r=access(id,"result",auth,"ADMIN","REVIEWER");check(str(r,"status").equals("SUCCEEDED"),409,"STATE","仅已成功取得回答的案例可以复核");
        String verdict=required(input,"verdict"),reason=required(input,"reason");check(Set.of("PASS","FAIL","UNKNOWN").contains(verdict),400,"VERDICT","判定无效");
        ObjectNode score=Evaluation.verdict(verdict.equals("UNKNOWN")?"UNKNOWN":"SCORED",verdict.equals("UNKNOWN")?null:verdict.equals("PASS"),reason);
        score.put("evaluator_version",r.at("/score/evaluator_version").asText(Evaluation.VERSION));
        score.put("source","HUMAN").put("reviewer",auth.getName()).put("supersedes_id",r.path("score").path("id").asText());
        ((ArrayNode)r.path("score_history")).add(r.path("score"));r.set("score",score);store.save(r);audit(str(r,"project_id"),auth.getName(),"RESULT_REVIEWED",id);return r;
    }
    public synchronized ObjectNode comparison(String baseline,String candidate,Authentication auth) {
        return comparison(baseline,candidate,auth,false);
    }
    synchronized ObjectNode comparison(String baseline,String candidate,Authentication auth,boolean forGate) {
        check(!baseline.equals(candidate),422,"NOT_COMPARABLE","请选择两个不同的评测批次");
        ObjectNode a=access(baseline,"run",auth),b=access(candidate,"run",auth);
        check(str(a,"project_id").equals(str(b,"project_id")),422,"NOT_COMPARABLE","不能比较不同项目的运行");
        check(a.path("manifest").path("dataset_hash").equals(b.path("manifest").path("dataset_hash"))&&a.path("manifest").path("evaluator_version").equals(b.path("manifest").path("evaluator_version")),422,"NOT_COMPARABLE","数据集内容或评分版本不同，不能生成正式差值");
        check(!Set.of("QUEUED","RUNNING").contains(str(a,"status"))&&!Set.of("QUEUED","RUNNING").contains(str(b,"status")),409,"RUNNING","请等待两个批次结束再比较");
        return compareEvidence(a,b,results(baseline),results(candidate),forGate);
    }
    ObjectNode compareEvidence(ObjectNode a,ObjectNode b,List<ObjectNode> ar,List<ObjectNode> br,boolean forGate) {
        Map<String,ObjectNode> bm=new HashMap<>();br.forEach(r->bm.put(str(r,"case_id"),r));
        ArrayNode rows=arr();int improved=0,regressed=0,same=0,incomparable=0,ap=0,bp=0;
        int bothPass=0, bothFail=0;
        var experiment = a.at("/manifest/experiment");
        boolean matched = experiment.hasNonNull("id") && experiment.path("id").equals(b.at("/manifest/experiment/id"));
        boolean service = CustomerService.enabled(a.path("manifest")) && CustomerService.enabled(b.path("manifest"));
        var flagged = arr();
        for(ObjectNode left:ar) {
            ObjectNode right=bm.get(str(left,"case_id"));String change="INCOMPARABLE",reason="至少一版尚未完成有效判定";
            String stable = null;
            if(right!=null && judged(left) && judged(right)) {
                boolean av=left.path("score").path("passed").asBoolean(),bv=right.path("score").path("passed").asBoolean();
                if(av)ap++;if(bv)bp++;reason="同问题集、同规则版本，双方均已判定";
                if(!av&&bv){change="IMPROVED";improved++;}else if(av&&!bv){change="REGRESSED";regressed++;}else{
                    change="UNCHANGED";same++;
                    if (av) { bothPass++; stable="BOTH_PASS"; } else { bothFail++; stable="BOTH_FAIL"; }
                }
            }else incomparable++;
            var warnings = arr();
            if (service && right!=null) {
                if (!left.hasNonNull("context_hash") || !right.hasNonNull("context_hash")) warnings.add("业务上下文证据不足");
                else if (!left.get("context_hash").equals(right.get("context_hash"))) warnings.add("业务上下文不同");
                if (!left.hasNonNull("returned_model") || !right.hasNonNull("returned_model")) warnings.add("返回模型证据不足");
                else if (!left.get("returned_model").equals(right.get("returned_model"))) warnings.add("返回模型不同");
                if (!left.path("actual_version").equals(right.path("actual_version"))) warnings.add("部署版本信息不一致");
                if (left.path("truncated").asBoolean() || right.path("truncated").asBoolean()) warnings.add("回答截断");
            }
            if (!warnings.isEmpty()) flagged.add(str(left,"case_id"));
            rows.add(obj("case_id",str(left,"case_id"),"input",left.path("case").path("input"),"change",change,"reason",reason,"baseline",left,"candidate",right,
                "stable",stable,"warnings",warnings,
                "regression_cause",change.equals("REGRESSED")?right.path("score").get("reason"):null));
        }
        int pairs=improved+regressed+same;
        var comparison=obj("baseline",a,"candidate",b,"baseline_metrics",metrics(a,ar),"candidate_metrics",metrics(b,br),
            "experiment_id",matched?experiment.get("id"):null,"mode",matched?str(experiment,"mode"):"VERSION_AB",
            "both_pass",bothPass,"both_fail",bothFail,"flagged_cases",flagged,
            "improved",improved,"regressed",regressed,"unchanged",same,"incomparable",incomparable,"paired",pairs,
            "baseline_paired_rate",Evaluation.ratio(ap,pairs),"candidate_paired_rate",Evaluation.ratio(bp,pairs),
            "delta",pairs==0?null:(double)(improved-regressed)/pairs,"rows",rows,"tags",comparisonTags(rows));
        // The ordinary left join hides duplicate and candidate-only records.
        if(forGate) {
            comparison.putArray("baseline_results").addAll(ar);
            comparison.putArray("candidate_results").addAll(br);
        }
        return comparison;
    }
    private static boolean judged(JsonNode result) {
        return "SCORED".equals(result.at("/score/state").asText()) && result.at("/score/passed").isBoolean();
    }
    private List<ObjectNode> comparisonTags(ArrayNode rows) {
        // Use the already-authorized row payloads. One multi-tag case contributes to each tag.
        Map<String,int[]> groups=new LinkedHashMap<>();
        for(JsonNode row:rows) {
            Set<String> labels=new LinkedHashSet<>();JsonNode tags=row.path("baseline").path("case").path("tags");
            if(tags.isArray())for(JsonNode tag:tags)if(tag.isTextual()&&!tag.asText().isBlank())labels.add(tag.asText());
            if(labels.isEmpty())labels.add("未分类");
            for(String tag:labels) {
                // total, improved, regressed, unchanged, incomparable, baseline pass, candidate pass
                int[] counts=groups.computeIfAbsent(tag,k->new int[7]);counts[0]++;
                int category=switch(str(row,"change")){case "IMPROVED"->1;case "REGRESSED"->2;case "UNCHANGED"->3;default->4;};
                counts[category]++;
                if(category!=4) {
                    if(row.path("baseline").path("score").path("passed").asBoolean())counts[5]++;
                    if(row.path("candidate").path("score").path("passed").asBoolean())counts[6]++;
                }
            }
        }
        List<ObjectNode> summaries=new ArrayList<>();
        groups.forEach((tag,c)->{int paired=c[1]+c[2]+c[3];summaries.add(obj("tag",tag,"total",c[0],"improved",c[1],"regressed",c[2],
            "unchanged",c[3],"incomparable",c[4],"baseline_pass_rate",Evaluation.ratio(c[5],paired),"candidate_pass_rate",Evaluation.ratio(c[6],paired)));});
        // List.sort is stable; ties retain the first occurrence order from LinkedHashMap.
        summaries.sort(Comparator.<ObjectNode>comparingInt(n->n.path("regressed").asInt()).reversed()
            .thenComparing(Comparator.<ObjectNode>comparingInt(n->n.path("total").asInt()).reversed()));
        return summaries;
    }
    public synchronized ObjectNode acceptTrace(JsonNode input,Authentication auth) {
        String resultId=required(input,"result_id");ObjectNode r=access(resultId,"result",auth,"ADMIN","DEVELOPER");
        if (r.hasNonNull("run_id"))
            check(!CustomerService.enabled(store.get(str(r,"run_id"),"run").path("manifest")),
                409,"TRACE_IMMUTABLE","自建客服的程序链路由服务端记录，不能外部追加");
        check(input.path("steps").isArray()&&input.path("steps").size()<=100,400,"TRACE","steps 必须是最多 100 条的数组");
        ArrayNode current=(ArrayNode)r.withArray("trace");ArrayNode feedback=arr();
        for(JsonNode step:input.path("steps")) {
            try {
                String span=required(step,"span_id");required(step,"name");check(Set.of("agent","model","retrieval","tool").contains(str(step,"type")),400,"TRACE_TYPE","步骤类型无效");
                check(step.path("duration_ms").isNumber()&&step.path("duration_ms").asDouble()>=0,400,"TRACE_DURATION","步骤耗时无效");
                check(step.toString().length()<=20000,400,"TRACE_SIZE","步骤内容过大");
                JsonNode old=null;for(JsonNode v:current)if(str(v,"span_id").equals(span))old=v;
                if(old!=null)check(old.equals(step),409,"SPAN_CONFLICT","同 span_id 内容冲突");else current.add(step);
                feedback.add(obj("span_id",span,"status",old==null?"ACCEPTED":"DUPLICATE"));
            }catch(ApiError e){feedback.add(obj("span_id",str(step,"span_id"),"status","REJECTED","reason",e.getMessage()));}
        }
        Set<String> ids=new HashSet<>();current.forEach(v->ids.add(str(v,"span_id")));boolean complete=!current.isEmpty();
        for(JsonNode s:current)if(s.hasNonNull("parent_span_id")&&!ids.contains(str(s,"parent_span_id")))complete=false;
        r.put("trace_complete",complete);store.save(r);audit(str(r,"project_id"),auth.getName(),"TRACE_RECEIVED",resultId);return obj("results",feedback,"complete",complete);
    }
    public void audit(String project,String actor,String action,String target){store.insert("audit",project,obj("actor",actor,"action",action,"target",target));}
}
