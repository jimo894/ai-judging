package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.Locale;
import java.util.regex.Pattern;
import static cn.agentlens.AgentClient.CallFailure;
import static cn.agentlens.Json.*;

/** Business orchestration sees the user utterance only. Each invocation builds a fresh conversation. */
final class CustomerService {
    static final String TEMPLATE = "CUSTOMER_SERVICE_V1";
    private static final Pattern ORDER = Pattern.compile("(?i)(?<![a-z0-9-])[a-z]{2,12}-[0-9]{1,16}(?![a-z0-9-])");
    private static final Pattern LOOKUP = Pattern.compile("物流|快递|运单|包裹|查.{0,10}(订单|单号|发票|售后)|订单.{0,10}(状态|进度|在哪|到哪|发货|付款)");
    private static final Pattern ORDER_TOPIC = Pattern.compile("订单|单号|查询|查查|付款|支付|发货|发票|售后|进度|状态|到哪|收货|签收|退款|物流|包裹|快递|运单|寄出");
    private static final Pattern OTHERS = Pattern.compile("他人|别人|其他(客户|用户|人|公司)|别的(客户|用户|公司)|同事|朋友|非本人");

    @FunctionalInterface
    interface Chat {
        ObjectNode generate(JsonNode agent, String system, String question, Runnable onRequest) throws CallFailure, InterruptedException;
    }

    static boolean enabled(JsonNode config) { return TEMPLATE.equals(str(config,"template")); }

    private static ObjectNode span(ArrayNode trace, String type, String name, String source) {
        var step = obj("span_id",type,"parent_span_id",trace.isEmpty() ? null : "agent",
            "type",type,"name",name,"source",source);
        trace.add(step);
        return step;
    }

    private static void finish(ObjectNode step, long start, String status) {
        step.put("duration_ms",(System.nanoTime()-start)/1e6).put("status",status);
    }

    private static ObjectNode lookup(String question, JsonNode agent, ArrayNode trace) {
        var match = ORDER.matcher(question);
        boolean other = OTHERS.matcher(question).find();
        if (!match.find()) {
            if (other && question.contains("订单")) return obj("outcome","DENIED");
            return LOOKUP.matcher(question).find() ? obj("outcome","MISSING_ID") : null;
        }
        String id = match.group().toUpperCase(Locale.ROOT);
        if (!id.startsWith("DEMO-") && !ORDER_TOPIC.matcher(question).find()) return null;
        if (match.find()) return obj("outcome","MULTIPLE_IDS");
        long start = System.nanoTime();
        var step = span(trace,"tool","query_order","客服程序调用工具");
        var result = DemoOrders.query(id,DemoOrders.TEST_ACCOUNT,other,str(agent,"orders_hash"));
        String outcome = str(result,"outcome");
        String safeId = id.matches("(DEMO|TRY|OTHER)-[0-9]{3}") ? id : "***";
        step.set("args",obj("order_id",safeId));
        step.put("tool_version",DemoOrders.VERSION).put("outcome",outcome);
        finish(step,start,"FOUND".equals(outcome) ? "OK" : "ERROR");
        return result;
    }

    private static String context(String handbook, ObjectNode query) {
        String text = "\n\n【业务手册】\n" + handbook;
        if (query == null) return text;
        String value = switch (str(query,"outcome")) {
            case "FOUND" -> "本人授权查询成功\n" + query.get("facts");
            case "MISSING_ID" -> "缺少订单编号，未查询";
            case "MULTIPLE_IDS" -> "多个编号，请确认一个订单编号，未查询";
            case "DENIED" -> "无权查询，不可披露订单信息";
            case "NOT_FOUND" -> "未找到该订单";
            default -> "订单工具暂不可用，状态未知";
        };
        return text + "\n\n【本次查询结果】\n" + value;
    }

    static ObjectNode answer(JsonNode agent, String question, Chat chat) throws CallFailure, InterruptedException {
        long start = System.nanoTime();
        var trace = arr();
        var root = span(trace,"agent","自建客服 Agent","客服程序");
        var meta = obj("trace_complete",false,"template",TEMPLATE);
        meta.set("trace",trace);
        long load = System.nanoTime();
        var book = span(trace,"retrieval","加载业务手册","已发布手册快照");
        String handbook = str(agent,"knowledge_text");
        book.set("args",obj("knowledge_id",agent.get("knowledge_id")));
        if (handbook.isBlank() || !hash(agent.path("knowledge_text")).equals(str(agent,"knowledge_hash"))) {
            finish(book,load,"ERROR");
            finish(root,start,"ERROR");
            throw new CallFailure("HANDBOOK_INVALID",false,meta);
        }
        finish(book,load,"OK");
        var query = lookup(question,agent,trace);
        if (query != null) root.put("outcome",str(query,"outcome"));
        String suffix = context(handbook,query);
        meta.put("context_hash",hash(arr().add(obj("role","system","content",suffix))
            .add(obj("role","user","content",question))));
        String system = str(agent,"system_prompt") + suffix;
        var generation = new ModelStep(trace,agent);
        try {
            var result = chat.generate(agent,system,question,generation::start);
            generation.end(null);
            finish(root,start,query != null && "UNAVAILABLE".equals(str(query,"outcome")) ? "DEGRADED" : "OK");
            meta.put("trace_complete",generation.step != null);
            result.setAll(meta);
            return result;
        } catch (CallFailure e) {
            generation.end(e.code);
            finish(root,start,"ERROR");
            e.metadata.setAll(meta);
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            generation.end("INTERRUPTED");
            finish(root,start,"ERROR");
            throw new CallFailure("INTERRUPTED",false,meta);
        }
    }

    // Only the model adapter knows whether preflight passed and a request was attempted.
    private static final class ModelStep {
        final ArrayNode trace;
        final JsonNode agent;
        ObjectNode step;
        long started;

        ModelStep(ArrayNode trace, JsonNode agent) {
            this.trace = trace;
            this.agent = agent;
        }

        void start() {
            started = System.nanoTime();
            step = span(trace,"model",str(agent,"model"),str(agent,"adapter"));
        }

        void end(String error) {
            if (step == null) return;
            if (error != null) step.put("error_code",error);
            finish(step,started,error == null ? "OK" : "ERROR");
        }
    }
}
