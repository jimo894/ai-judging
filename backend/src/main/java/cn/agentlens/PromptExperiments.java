package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static cn.agentlens.Json.*;

/** A matched pair of native runs. Never accept a caller's experiment label or manifest. */
@RestController
@RequestMapping("/api/v1/experiments")
public class PromptExperiments {
    private final Platform platform;
    private final AgentClient client;
    private final TransactionTemplate tx;
    private static final String PROJECT = "project-demo";
    private static final String DATASET = "dataset-demo-v1";
    private static final int COUNT = 25;
    private static final Set<String> FIELDS = Set.of("project_id","dataset_id","baseline_agent_id","candidate_agent_id");
    private static final Set<String> METADATA = Set.of("id","kind","project_id","name","created_at","created_by",
        "series_id","version","change_note","config_hash","parent_id","copied_from_id","restore_from_id","system_prompt");

    public PromptExperiments(Platform platform, AgentClient client, TransactionTemplate tx) {
        this.platform = platform;
        this.client = client;
        this.tx = tx;
    }

    private boolean authorize(JsonNode input, Authentication auth) {
        check(PROJECT.equals(required(input,"project_id")),403,"PROJECT_ACCESS","仅演示项目支持此实验");
        var project = platform.project(PROJECT,auth,"ADMIN","DEVELOPER");
        check(input.isObject() && input.size()==FIELDS.size() && input.properties().stream()
            .allMatch(e -> FIELDS.contains(e.getKey()) && e.getValue().isTextual()),
            400,"VALIDATION","仅接受项目、题集和两份配置快照 ID");
        check(DATASET.equals(required(input,"dataset_id")),422,"DATASET","请选择已发布的 dataset-demo-v1");
        return "ADMIN".equals(str(project.path("members"),auth.getName()));
    }

    private ObjectNode related(String id,String kind) {
        var doc = platform.store.get(id,kind);
        check(PROJECT.equals(str(doc,"project_id")),403,"PROJECT_ACCESS","关联资源必须属于演示项目");
        return doc;
    }

    private ObjectNode snapshot(String id) {
        var agent = related(id,"agent");
        check(LocalQwen.isLocal(agent) && CustomerService.enabled(agent),422,"LOCAL_SERVICE_REQUIRED",
            "请选择两份本地自建客服快照。外部配置未经核实，请在评测批次中运行普通版本对比。");
        client.validate(agent);
        var kb = related(required(agent,"knowledge_id"),"handbook");
        check("PUBLISHED".equals(str(kb,"status")) && kb.path("content").equals(agent.path("knowledge_text"))
            && hash(kb.path("content")).equals(str(kb,"content_hash"))
            && kb.path("content_hash").equals(agent.path("knowledge_hash")),409,"HANDBOOK_INVALID","请核对手册快照及摘要");
        check(DemoOrders.VERSION.equals(str(agent,"tool_version")) && DemoOrders.digest().equals(str(agent,"orders_hash")),
            409,"ORDERS_CHANGED","只读订单版本或内容已变化，无法复现配置");
        check(agent.path("context_limit").asInt()==8192 && !str(agent,"system_prompt").isBlank(),
            409,"LOCAL_PRESET","本地运行环境或提示词无效");
        return agent;
    }

    static List<String> differences(ObjectNode a,ObjectNode b) {
        var fields = new TreeSet<String>();
        a.fieldNames().forEachRemaining(fields::add);
        b.fieldNames().forEachRemaining(fields::add);
        fields.removeAll(METADATA);
        var diff = new ArrayList<String>();
        for (String k : fields) {
            var x = a.path(k);
            var y = b.path(k);
            if (x.isNumber() && y.isNumber() ? x.decimalValue().compareTo(y.decimalValue())==0 : x.equals(y)) continue;
            if (!k.equals("knowledge_text")) diff.add(k);
        }
        if (str(a,"system_prompt").strip().replace("\r\n","\n").equals(str(b,"system_prompt").strip().replace("\r\n","\n")))
            diff.add("identical_prompt");
        return diff;
    }

    private ObjectNode plan(JsonNode input,Authentication auth) {
        boolean admin = authorize(input,auth);
        var dataset = related(DATASET,"dataset");
        check("PUBLISHED".equals(str(dataset,"status")) && dataset.path("cases").size()==COUNT
            && hash(dataset.path("cases")).equals(str(dataset,"content_hash"))
            && hash(Seed.demoCases()).equals(str(dataset,"content_hash")),409,"DATASET_CHANGED","演示题集未发布或与随包的 25 题不同");
        var a = snapshot(required(input,"baseline_agent_id"));
        var b = snapshot(required(input,"candidate_agent_id"));
        var diff = differences(a,b);
        var plan = obj("mode",diff.isEmpty()?"PROMPT_AB":"VERSION_AB","differences",diff,
            "dataset_hash",dataset.get("content_hash"),"evaluator_version",Evaluation.VERSION,
            "max_retries",0,"max_requests",COUNT,"stream",false,"runtime","LOCAL_QWEN_SINGLE_SLOT",
            "baseline",AgentSnapshots.manifest(a),"candidate",AgentSnapshots.manifest(b));
        // Only the built-in public examples can be shown to a developer.
        if (admin || (publicPrompt(a) && publicPrompt(b))) {
            plan.put("baseline_prompt",str(a,"system_prompt")).put("candidate_prompt",str(b,"system_prompt"));
        }
        return plan;
    }

    private boolean publicPrompt(ObjectNode agent) {
        for (String side : List.of("a","b"))
            if (DemoOrders.resource("prompt-"+side+".txt").equals(str(agent,"system_prompt"))) return true;
        return false;
    }

    private String checkRuntime() throws InterruptedException {
        try { return client.checkLocalModel(); }
        catch (AgentClient.CallFailure e) { throw new ApiError(422,e.code,AgentClient.advice(e.code)); }
    }

    @PostMapping("/prompt-ab/preview")
    ObjectNode preview(@RequestBody JsonNode input,Authentication auth) throws InterruptedException {
        var plan = plan(input,auth);
        try { return plan.put("runtime_hash",checkRuntime()).put("ready",true); }
        catch (ApiError e) { return plan.put("ready",false).put("error_code",e.code).put("message",e.getMessage()); }
    }

    @PostMapping("/prompt-ab")
    ResponseEntity<ObjectNode> start(@RequestBody JsonNode input,
            @RequestHeader(value="Idempotency-Key",required=false) String key,Authentication auth) throws InterruptedException {
        return create(input,key,auth,"PROMPT_AB");
    }

    @PostMapping("/version-ab")
    ResponseEntity<ObjectNode> ordinary(@RequestBody JsonNode input,
            @RequestHeader(value="Idempotency-Key",required=false) String key,Authentication auth) throws InterruptedException {
        return create(input,key,auth,"VERSION_AB");
    }

    private ObjectNode existing(String keyHash,String fingerprint) {
        for (var experiment : platform.store.list("experiment",PROJECT)) {
            if (!keyHash.equals(str(experiment,"key_hash"))) continue;
            check(fingerprint.equals(str(experiment,"request_hash")),409,"IDEMPOTENCY_CONFLICT","幂等键已用于不同的实验请求");
            return experiment;
        }
        return null;
    }

    private ResponseEntity<ObjectNode> create(JsonNode input,String key,Authentication auth,String mode) throws InterruptedException {
        authorize(input,auth);
        check(key!=null && !key.isBlank() && key.length()<=100,400,"IDEMPOTENCY","请提供有效 Idempotency-Key");
        String keyHash = hash(M.valueToTree(key)), fingerprint = hash(obj("mode",mode,"body",input));
        var prior = existing(keyHash,fingerprint);
        if (prior!=null) return ResponseEntity.accepted().body(receipt(prior));
        // Do not hold the Worker lock or a database transaction across loopback I/O.
        String runtime = checkRuntime();
        synchronized (platform) {
            var experiment = tx.execute(status -> {
                platform.store.getForUpdate(PROJECT,"project");
                var plan = plan(input,auth);
                var replay = existing(keyHash,fingerprint);
                if (replay!=null) return replay;
                if ("PROMPT_AB".equals(mode) && !mode.equals(str(plan,"mode")))
                    throw new ApiError(422,"PROMPT_MISMATCH","条件不符，请改用普通版本对比",obj("differences",plan.get("differences")));
                String id = id("experiment");
                var doc = obj("id",id,"mode",mode,"key_hash",keyHash,"request_hash",fingerprint,
                    "requested_by",auth.getName(),"differences",plan.get("differences"));
                for (String side : List.of("baseline","candidate")) {
                    String label = side.equals("baseline") ? "A" : "B";
                    String name = ("PROMPT_AB".equals(mode) ? "提示词实验 " : "普通版本对比 ")+label+" · "+id.substring(11,19);
                    var body = obj("project_id",PROJECT,"dataset_id",DATASET,"agent_id",plan.path(side).get("agent_id"),
                        "name",name,"max_requests",COUNT,"max_retries",0);
                    var link = obj("id",id,"mode",mode,"side",label,"differences",plan.get("differences"),
                        "runtime",plan.get("runtime"),"runtime_hash",runtime,"stream",false);
                    var run = platform.createRun(body,id+"-"+label,auth,link);
                    check(run.at("/manifest/dataset_hash").equals(plan.path("dataset_hash"))
                        && run.at("/manifest/evaluator_version").equals(plan.path("evaluator_version"))
                        && run.at("/manifest/agent_config_hash").equals(plan.path(side).path("agent_config_hash")),
                        409,"PLAN_CHANGED","实验条件已变化，请重新检查");
                    doc.put(side+"_run_id",str(run,"id"));
                }
                platform.audit(PROJECT,auth.getName(),"EXPERIMENT_CREATED",id);
                return platform.store.insert("experiment",PROJECT,doc);
            });
            return ResponseEntity.accepted().body(receipt(experiment));
        }
    }

    private static ObjectNode receipt(ObjectNode experiment) {
        return experiment.deepCopy().retain("id","project_id","mode","differences","baseline_run_id","candidate_run_id","created_at");
    }
}
