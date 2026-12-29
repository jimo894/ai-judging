package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import java.util.*;
import static cn.agentlens.Json.*;

@RestController
@RequestMapping("/api/v1")
public class Api {
    private final Platform p;private final ReportService reports;private final AgentClient client;private int port;
    private final Accounts accounts;
    public Api(Platform p,ReportService reports,AgentClient client,Accounts accounts){this.p=p;this.reports=reports;this.client=client;this.accounts=accounts;}
    @EventListener public void server(WebServerInitializedEvent event){port=event.getWebServer().getPort();}
    @GetMapping("/health")ObjectNode health(){return obj("status","UP","version","0.1.0");}
    @GetMapping("/me")ObjectNode me(Authentication a){return obj("username",a.getName(),"system_role",accounts.get(a.getName()).path("system_role"),"projects",p.projects(a));}
    @GetMapping("/projects")List<ObjectNode> projects(Authentication a){return p.projects(a);}
    @PostMapping("/projects")ObjectNode project(@RequestBody JsonNode b,Authentication a){return p.createProject(b,a);}
    @PostMapping("/projects/{id}/members")ObjectNode member(@PathVariable String id,@RequestBody JsonNode b,Authentication a){return p.member(id,b,a);}
    @DeleteMapping("/projects/{id}/members/{username}")ObjectNode removeMember(@PathVariable String id,@PathVariable String username,Authentication a){return p.removeMember(id,username,a);}
    @GetMapping("/datasets")List<ObjectNode> datasets(@RequestParam String project_id,Authentication a){p.project(project_id,a);return p.store.list("dataset",project_id);}
    @PostMapping("/datasets/import")ObjectNode importData(@RequestBody JsonNode b,Authentication a){return p.importDataset(b,a);}
    @PostMapping("/datasets/{id}/publish")ObjectNode publish(@PathVariable String id,Authentication a){return p.publish(id,a);}
    @PutMapping("/datasets/{id}/cases")ObjectNode saveCases(@PathVariable String id,@RequestBody JsonNode b,Authentication a){return p.saveDatasetCases(id,b,a);}
    @PostMapping("/datasets/{id}/fork")ObjectNode forkDataset(@PathVariable String id,Authentication a){return p.forkDataset(id,a);}
    @GetMapping("/agents")
    List<ObjectNode> agents(@RequestParam String project_id,Authentication a) {
        p.project(project_id,a);
        var latest = new HashMap<String,ObjectNode>();
        for (var test:p.store.list("agent_test",project_id)) latest.put(str(test,"agent_id"),test);
        return p.store.list("agent",project_id).stream().map(agent -> {
            var row = AgentSnapshots.summary(agent);
            var test = latest.get(str(agent,"id"));
            if (test != null) {
                row.set("verified_at",test.get("created_at"));
                row.put("verification",test.path("verification").asText(test.path("ok").asBoolean() ? "PROTOCOL" : "ERROR"));
            }
            return row;
        }).toList();
    }
    @GetMapping("/agent-endpoints")
    List<ObjectNode> endpoints(@RequestParam String project_id, Authentication a) {
        p.project(project_id,a,"ADMIN");
        return client.endpoints(project_id);
    }
    @GetMapping("/agents/{id}")
    ObjectNode snapshot(@PathVariable String id, Authentication a) {
        return AgentSnapshots.detail(p.access(id,"agent",a,"ADMIN"));
    }
    @GetMapping("/handbooks")
    List<ObjectNode> handbooks(@RequestParam String project_id, Authentication a) {
        p.project(project_id,a,"ADMIN");
        return p.store.list("handbook",project_id).stream().map(n -> n.retain("id","name","series_id","version",
            "parent_id","content_hash","created_at","created_by","status")).toList();
    }
    @GetMapping("/handbooks/{id}")
    ObjectNode handbook(@PathVariable String id, Authentication a) { return p.access(id,"handbook",a,"ADMIN"); }
    @PostMapping("/handbooks")
    ObjectNode publishHandbook(@RequestBody JsonNode body, Authentication a) {
        String project = required(body,"project_id");
        p.project(project,a,"ADMIN");
        return p.snapshots.publish(body,project,a);
    }
    @PostMapping("/agents")ObjectNode agent(@RequestBody JsonNode b,Authentication a){return p.createAgent(b,a);}
    @PostMapping("/agents/local-service-pair")
    ObjectNode servicePair(@RequestBody JsonNode body, Authentication a) {
        String project = required(body,"project_id");
        check(body.size()==1,400,"VALIDATION","预设只接受项目编号");
        p.project(project,a,"ADMIN");
        return p.snapshots.servicePair(project,a);
    }
    @GetMapping("/agents/{id}/health")
    ObjectNode agentHealth(@PathVariable String id, Authentication a) throws InterruptedException {
        var agent = p.access(id, "agent", a, "ADMIN", "DEVELOPER");
        check(LocalQwen.isLocal(agent), 400, "ADAPTER", "仅本地千问支持独立健康检查");
        try {
            client.localHealth();
            return obj("ok", true, "status", "READY", "generated", false);
        } catch (AgentClient.CallFailure e) {
            throw new ApiError(422, e.code, AgentClient.advice(e.code));
        }
    }

    @PostMapping("/agents/{id}/test")
    ResponseEntity<ObjectNode> test(@PathVariable String id, @RequestBody(required=false) JsonNode body, Authentication a) {
        var agent = p.access(id, "agent", a, "ADMIN", "DEVELOPER");
        if (body != null) check(body.isObject() && body.size() == 1 && body.path("input").isTextual()
                && !str(body, "input").isBlank() && str(body, "input").length() <= 10000,
            400, "VALIDATION", "请提供一条 1 至 10000 字的问题");
        var input = obj("case_id", "connection-test", "input", body == null ? "连接测试" : str(body, "input"));
        if ("MOCK".equals(str(agent, "adapter"))) input.put("reference", "模拟连接测试成功");
        var record = obj("id", Json.id("test"), "purpose", "CONNECTION_TEST", "agent_id", id,
            "created_by", a.getName(), "source", AgentClient.source(agent), "started_at", now());
        if (agent.has("model")) record.set("requested_model", agent.get("model"));
        long start = System.nanoTime();
        ObjectNode response = null;
        String error = null;
        try {
            response = client.call(agent, input, str(record, "id"), port);
            AgentUsage.attach(record, response);
            record.put("has_trace", !response.path("trace").isEmpty()).put("has_usage", response.path("usage").isObject());
        } catch (AgentClient.CallFailure e) {
            error = e.code;
            response = e.metadata;
            AgentUsage.attach(record, e.metadata);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "INTERRUPTED";
        } catch (Exception e) { error = "CONNECTION_OR_PROTOCOL_ERROR"; }
        AgentUsage.price(record,agent);
        record.put("duration_ms", (System.nanoTime() - start) / 1e6).put("ok", error == null)
            .put("status",error == null ? "SUCCEEDED" : "CALL_ERROR");
        if (error != null) record.put("error_code", error);
        record.put("verification",client.verification(agent,error==null)).put("version",AgentSnapshots.version(agent));
        // Keep only isolated test metadata. No trial text, score, run or retest is persisted.
        p.store.insert("agent_test", str(agent, "project_id"), record);
        var result = record.deepCopy().put("request_id", str(record, "id"));
        if (response != null && response.has("trace")) {
            result.set("trace",response.get("trace"));
            result.put("trace_complete",response.path("trace_complete").asBoolean());
            result.put("has_trace",!response.path("trace").isEmpty());
        }
        if (error != null) return ResponseEntity.unprocessableEntity().body(result
            .put("code", "CONNECTION_FAILED").put("message", AgentClient.advice(error)));
        return ResponseEntity.ok(result.put("output", str(response, "output")));
    }
    @GetMapping("/runs")List<ObjectNode> runs(@RequestParam String project_id,Authentication a){return p.runs(project_id,a);}
    @PostMapping("/runs")ResponseEntity<ObjectNode> run(@RequestBody JsonNode b,@RequestHeader(value="Idempotency-Key",required=false)String key,Authentication a){return ResponseEntity.accepted().body(p.createRun(b,key,a));}
    @GetMapping("/runs/{id}")ObjectNode run(@PathVariable String id,Authentication a){return p.runView(id,a);}
    @PostMapping("/runs/{id}/cancel")ObjectNode cancel(@PathVariable String id,Authentication a){return p.cancel(id,a);}
    @GetMapping("/results/{id}")ObjectNode result(@PathVariable String id,Authentication a){return p.access(id,"result",a);}
    @PostMapping("/results/{id}/reviews")ObjectNode review(@PathVariable String id,@RequestBody JsonNode b,Authentication a){return p.review(id,b,a);}
    @GetMapping("/comparisons")ObjectNode comparison(@RequestParam String baseline_run_id,@RequestParam String candidate_run_id,Authentication a){return p.comparison(baseline_run_id,candidate_run_id,a);}
    @PostMapping("/traces/batch")ObjectNode traces(@RequestBody JsonNode b,Authentication a){return p.acceptTrace(b,a);}
    @PostMapping("/reports")ObjectNode report(@RequestBody JsonNode b,Authentication a){return reports.create(b,a);}
    @GetMapping("/reports")List<ObjectNode> reports(@RequestParam String project_id,Authentication a){p.project(project_id,a);return p.store.list("report",project_id).stream().map(r->{r.remove("html");return r;}).toList();}
    @GetMapping(value="/reports/{id}/html",produces="text/html;charset=UTF-8")ResponseEntity<String> reportHtml(@PathVariable String id,Authentication a){ObjectNode r=p.access(id,"report",a);return ResponseEntity.ok().header("Content-Disposition","attachment; filename=agentlens-"+id+".html").body(str(r,"html"));}
    @GetMapping("/audit")List<ObjectNode> audit(@RequestParam String project_id,Authentication a){p.project(project_id,a,"ADMIN");List<ObjectNode> records=p.store.list("audit",project_id);Collections.reverse(records);return records;}
}
