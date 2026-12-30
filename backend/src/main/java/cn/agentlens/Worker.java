package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static cn.agentlens.Json.*;

@Component
public class Worker {
    private final Platform platform;private final Store store;private final AgentClient client;private final TransactionTemplate tx;
    private final ExecutorService pool=Executors.newFixedThreadPool(2);private final AtomicInteger active=new AtomicInteger();
    private final boolean enabled;private volatile int port;
    private final RepeatExperiments repeats;
    public Worker(Platform p,AgentClient c,TransactionTemplate tx,@Value("${agentlens.worker-enabled}")boolean enabled,RepeatExperiments repeats){platform=p;store=p.store;client=c;this.tx=tx;this.enabled=enabled;this.repeats=repeats;}
    @EventListener public void server(WebServerInitializedEvent e){port=e.getWebServer().getPort();}
    @PreDestroy public void close(){pool.shutdownNow();}
    @Scheduled(fixedDelay=250)
    public void tick(){
        if(!enabled||port==0)return;
        synchronized(platform){
            repeats.advance();
            for(ObjectNode run:store.all("run")) {
                if(!Set.of("QUEUED","RUNNING").contains(str(run,"status")))continue;
                recover(run);List<ObjectNode> results=platform.results(str(run,"id"));
                for(ObjectNode r:results) {
                    if(!str(r,"status").equals("PENDING"))continue;
                    if(r.has("retry_after")&&Instant.parse(str(r,"retry_after")).isAfter(Instant.now())&&!run.path("cancel_requested").asBoolean())continue;
                    if(run.path("cancel_requested").asBoolean()||run.path("request_count").asInt()>=run.path("max_requests").asInt()) {
                        r.put("status","CANCELLED").put("error_code",run.path("cancel_requested").asBoolean()?"USER_CANCELLED":"REQUEST_BUDGET");
                        r.set("score",verdict(run,"UNKNOWN","未发起调用：取消或请求预算耗尽"));store.save(r);continue;
                    }
                    if(active.get()>=2)break;
                    ObjectNode agent=store.get(str(run,"agent_id"),"agent");String lease=id("lease");
                    if (!client.tryReserve(agent)) break;
                    active.incrementAndGet();
                    try {
                        tx.executeWithoutResult(s -> {
                            r.put("status","RUNNING").put("lease_token",lease)
                                .put("lease_until",Instant.now().plusSeconds(agent.path("timeout_seconds").asInt(60)+15).toString());
                            var attempt = obj("number",r.path("attempts").size()+1,"started_at",now(),"status","RUNNING",
                                "request_id",str(r,"id"),"purpose","EVALUATION","source",AgentClient.source(agent));
                            if (agent.has("model")) attempt.set("requested_model", agent.get("model"));
                            AgentUsage.attach(r,attempt);
                            AgentUsage.price(attempt,agent);
                            ((ArrayNode)r.path("attempts")).add(attempt);
                            store.save(r);
                            if(!run.has("started_at")) run.set("started_at",attempt.get("started_at"));
                            run.put("status","RUNNING").put("request_count",run.path("request_count").asInt()+1);
                            store.save(run);
                        });
                        pool.submit(() -> {
                            try { execute(str(r,"id"),str(run,"id"),lease,agent,r.path("case"),run.at("/manifest/experiment/runtime_hash").asText("")); }
                            finally { client.release(agent); active.decrementAndGet(); }
                        });
                    } catch (RuntimeException failure) {
                        client.release(agent);
                        active.decrementAndGet();
                        throw failure;
                    }
                }
                finish(run);
            }
        }
    }
    void recover(ObjectNode run){
        for(ObjectNode r:platform.results(str(run,"id")))if(str(r,"status").equals("RUNNING")&&Instant.parse(str(r,"lease_until")).isBefore(Instant.now())){
            ObjectNode agent=store.get(str(run,"agent_id"),"agent");
            ArrayNode attempts=(ArrayNode)r.path("attempts");if(!attempts.isEmpty())((ObjectNode)attempts.get(attempts.size()-1)).put("status","INTERRUPTED").put("finished_at",now());
            boolean safe=agent.path("idempotent").asBoolean()||str(agent,"adapter").equals("MOCK");
            boolean retry=safe&&attempts.size()<=run.path("max_retries").asInt()&&run.path("request_count").asInt()<run.path("max_requests").asInt();
            r.put("status",retry?"PENDING":"NEEDS_REVIEW").put("error_code","INTERRUPTED");
            r.remove(List.of("lease_token","lease_until"));
            r.set("score",verdict(run,retry?"PENDING":"UNKNOWN",retry?"中断后按幂等策略恢复":"调用中断，外部执行情况待核对"));store.save(r);
        }
    }
    private static String evaluator(JsonNode run) {
        return run.at("/manifest/evaluator_version").asText(Evaluation.LEGACY);
    }
    private static ObjectNode verdict(JsonNode run,String state,String reason) {
        return Evaluation.verdict(state,null,reason).put("evaluator_version",evaluator(run));
    }
    private void execute(String resultId,String runId,String lease,JsonNode agent,JsonNode input,String runtime){
        long start=System.nanoTime();ObjectNode response=null;String error=null;boolean retryable=false;
        try {
            if (!runtime.isEmpty() && !runtime.equals(client.checkLocalModel()))
                throw new AgentClient.CallFailure("MODEL_UNVERIFIED",false);
            response=client.callReserved(agent,input,resultId,port,()->store.get(runId,"run").path("cancel_requested").asBoolean());
        } catch(AgentClient.CallFailure e){error=e.code;retryable=e.retryable;response=e.metadata;}
        catch(java.net.http.HttpTimeoutException e){error="TIMEOUT";retryable=true;}
        catch(Exception e){error="CONNECTION_OR_PROTOCOL_ERROR";retryable=e instanceof java.io.IOException;}
        double duration=(System.nanoTime()-start)/1_000_000.0;
        synchronized(platform){
            ObjectNode r=store.get(resultId,"result");if(!str(r,"lease_token").equals(lease)||!str(r,"status").equals("RUNNING"))return;
            ObjectNode run=store.get(str(r,"run_id"),"run");ArrayNode attempts=(ArrayNode)r.path("attempts");ObjectNode a=(ObjectNode)attempts.get(attempts.size()-1);
            a.put("finished_at",now()).put("duration_ms",duration).put("status",error==null?"SUCCEEDED":"CALL_ERROR");
            r.put("duration_ms",duration).put("source",AgentClient.source(agent));
            if (response != null) {
                AgentUsage.attach(r,response);
                AgentUsage.attach(a,response);
                AgentUsage.price(a,agent);
                if (response.has("trace")) r.set("trace",response.get("trace"));
                r.put("trace_complete",response.path("trace_complete").asBoolean());
            }
            if(error==null){
                r.remove("error_code");
                r.put("status","SUCCEEDED").put("output",str(response,"output")).put("duration_ms",duration).put("source",str(response,"source"));
                try{r.set("score",Evaluation.score(input,response,evaluator(run)));}catch(Exception e){r.set("score",verdict(run,"ERROR","规则执行异常，请人工核查"));}
            } else if ("USER_CANCELLED".equals(error) || "CANCELLED".equals(error)) {
                a.put("status","CANCELLED").put("error_code",error);
                r.put("status","CANCELLED").put("error_code",error).put("advice",AgentClient.advice(error));
                r.set("score",verdict(run,"UNKNOWN","调用已取消"));
            } else {
                a.put("error_code",error);
                r.put("advice", AgentClient.advice(error));
                boolean safe=agent.path("idempotent").asBoolean()||str(agent,"adapter").equals("MOCK");
                boolean retry=retryable&&safe&&attempts.size()<=run.path("max_retries").asInt()&&!run.path("cancel_requested").asBoolean()&&run.path("request_count").asInt()<run.path("max_requests").asInt();
                r.put("status",retry?"PENDING":"CALL_ERROR").put("error_code",error);r.set("score",verdict(run,retry?"PENDING":"UNKNOWN",retry?"暂时性调用错误，等待有限重试":"Agent 调用错误，未取得可判定回答"));
                if(retry)r.put("retry_after",Instant.now().plusSeconds(1).toString());
            }
            r.remove("lease_token");r.remove("lease_until");store.save(r);finish(run);
        }
    }
    private void finish(ObjectNode run){
        List<ObjectNode> rs=platform.results(str(run,"id"));
        if(rs.stream().anyMatch(r->Set.of("PENDING","RUNNING").contains(str(r,"status"))))return;
        boolean errors=rs.stream().anyMatch(r->!str(r,"status").equals("SUCCEEDED"));
        run.put("status",run.path("cancel_requested").asBoolean()?"CANCELLED":errors?"COMPLETED_WITH_ERRORS":"COMPLETED").put("finished_at",now());store.save(run);
    }
}
