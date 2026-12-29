package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import static cn.agentlens.Json.*;

/** Only insert documents. A series starts at its first snapshot ID, including pre-versioning data. */
@Service
public class AgentSnapshots {
    private final Store store;
    private final AgentClient client;

    public AgentSnapshots(Store store, AgentClient client) {
        this.store = store;
        this.client = client;
    }

    static String series(JsonNode n) { return n.path("series_id").asText(str(n, "id")); }
    static int version(JsonNode n) { return n.path("version").asInt(1); }

    static ObjectNode detail(ObjectNode n) {
        return n.deepCopy().put("series_id", series(n)).put("version", version(n));
    }

    static ObjectNode summary(ObjectNode n) {
        return detail(n).retain("id", "project_id", "series_id", "version", "parent_id", "adapter", "name",
            "variant", "model", "timeout_seconds", "temperature", "top_p", "max_tokens", "capability",
            "idempotent", "config_hash", "created_at", "created_by", "knowledge_id", "template");
    }

    private static void fields(JsonNode in, Set<String> allowed) {
        check(in.isObject(), 400, "VALIDATION", "请提供配置对象");
        in.fieldNames().forEachRemaining(k -> check(allowed.contains(k), 400, "UNSUPPORTED_FIELD",
            "包含当前接入方式不支持的字段，请检查配置"));
    }

    private static String text(JsonNode in, String key, int limit) {
        check(in.path(key).isTextual() && str(in,key).length() <= limit, 400, "VALIDATION", "字段无效或过长：" + key);
        return required(in,key);
    }

    private ObjectNode related(String id, String kind, String project) {
        var n = store.get(id,kind);
        check(project.equals(str(n,"project_id")),403,"PROJECT_ACCESS","关联版本必须属于当前项目");
        return n;
    }

    // The locking read is the first DB read in the publishing transaction, including under MySQL REPEATABLE READ.
    private ObjectNode parent(JsonNode in, String kind, String project) {
        if (!in.has("parent_id")) return null;
        var n = store.getForUpdate(text(in,"parent_id",100),kind);
        check(project.equals(str(n,"project_id")),403,"PROJECT_ACCESS","父版本必须属于当前项目");
        check(store.list(kind,project).stream().noneMatch(row -> series(row).equals(series(n)) && version(row)>version(n)),
            409,"VERSION_CONFLICT","已有更新版本。草稿已保留，请复制修改内容并核对最新版本。");
        return n;
    }

    private ObjectNode append(String kind, String project, ObjectNode data, ObjectNode parent, String user, String action) {
        return append(kind,project,data,parent,user,action,id(kind));
    }

    private ObjectNode append(String kind, String project, ObjectNode data, ObjectNode parent, String user, String action, String id) {
        data.put("id",id).put("series_id",parent == null ? id : series(parent))
            .put("version",parent == null ? 1 : version(parent)+1).put("created_by",user);
        data.set("parent_id",parent == null ? null : parent.get("id"));
        store.insert(kind,project,data);
        store.insert("audit",project,obj("actor",user,"action",action,"target",id));
        return data;
    }

    @Transactional
    public ObjectNode servicePair(String project, Authentication auth) {
        check("project-demo".equals(project),403,"PROJECT_ACCESS","仅演示项目可创建预设客服");
        store.getForUpdate(project,"project");
        var dataset = related("dataset-demo-v1","dataset",project);
        check("PUBLISHED".equals(str(dataset,"status")) && dataset.path("cases").size()==25
            && hash(dataset.path("cases")).equals(str(dataset,"content_hash")),409,"DATASET_CHANGED","请检查已发布的 25 题演示集");
        String content = DemoOrders.resource("service-kb-v1.txt");
        var book = preset("handbook","service-kb-v1",project,auth.getName(),
            obj("name","星云科技业务手册 · service-kb-v1","content",content,
                "content_hash",hash(M.valueToTree(content)),"status","PUBLISHED"));
        var out = obj("knowledge_id",book.get("id"),"dataset_id",dataset.get("id"));
        for (String side : List.of("A","B")) {
            var input = obj("project_id",project,"name","本地客服 "+side+("A".equals(side) ? " · 基线" : " · 候选"),
                "adapter",LocalQwen.ADAPTER,"template",CustomerService.TEMPLATE,"model",LocalQwen.MODEL,
                "system_prompt",DemoOrders.resource("prompt-"+side.toLowerCase(Locale.ROOT)+".txt"),
                "knowledge_id",book.get("id"),"tool_version",DemoOrders.VERSION,
                "temperature",0,"top_p",1,"max_tokens",192,"timeout_seconds",60,
                "input_price",0,"output_price",0,"price_version","local-api-only");
            var config = configuration(input,project);
            client.validate(config);
            config.put("config_hash",hash(config)).put("change_note","首次创建");
            out.set(side,summary(preset("agent","agent-local-service-"+side+"-v1",project,auth.getName(),config)));
        }
        return out;
    }

    private ObjectNode preset(String kind, String id, String project, String user, ObjectNode data) {
        var found = store.find(id);
        if (found.isEmpty()) return append(kind,project,data,null,user,
            kind.equals("agent") ? "AGENT_CREATED" : "HANDBOOK_PUBLISHED",id);
        var existing = found.get();
        check(kind.equals(str(existing,"kind")) && project.equals(str(existing,"project_id"))
            && data.properties().stream().allMatch(e -> e.getValue().equals(existing.get(e.getKey()))),
            409,"PRESET_CONFLICT","已有同编号资源与预设不同，已保留原数据");
        return existing;
    }

    @Transactional
    public ObjectNode publish(JsonNode in, String project, Authentication auth) {
        fields(in,Set.of("project_id","name","content","parent_id"));
        var parent = parent(in,"handbook",project);
        text(in,"content",10000);
        String content = str(in,"content");
        check(LocalQwen.fits(LocalQwen.PROMPT,content,"",1),400,"CONTEXT_LIMIT","手册超出本机上下文预算，请缩短后发布");
        var data = obj("name",text(in,"name",100),"content",content,"content_hash",hash(in.get("content")),"status","PUBLISHED");
        return append("handbook",project,data,parent,auth.getName(),"HANDBOOK_PUBLISHED");
    }

    @Transactional
    public ObjectNode save(JsonNode in, String project, Authentication auth) {
        var parent = parent(in,"agent",project);
        String note = in.has("change_note") ? text(in,"change_note",500) : "首次创建";
        check(parent == null || in.has("change_note"),400,"CHANGE_NOTE","请说明本次修改");
        if (in.has("restore_from_id")) {
            fields(in, Set.of("project_id","parent_id","restore_from_id","change_note"));
            var source = related(text(in,"restore_from_id",100),"agent",project);
            check(parent != null && series(source).equals(series(parent)) && version(source)<version(parent),
                400,"INVALID_RESTORE","仅可从本系列更早的快照恢复");
            client.validate(source);
            source.remove(List.of("created_at","copied_from_id"));
            source.put("restore_from_id",str(source,"id")).put("change_note",note);
            return append("agent",project,source,parent,auth.getName(),"AGENT_RESTORED");
        }
        if (in.has("copied_from_id")) {
            check(parent == null,400,"INVALID_COPY","复制配置应创建独立系列");
            related(text(in,"copied_from_id",100),"agent",project);
        }
        var data = configuration(in,project);
        client.validate(data);
        data.put("config_hash",hash(data)).put("change_note",note);
        if (in.has("copied_from_id")) data.set("copied_from_id",in.get("copied_from_id"));
        return append("agent",project,data,parent,auth.getName(),parent == null ? "AGENT_CREATED" : "AGENT_VERSION_CREATED");
    }

    static int integer(JsonNode in, String k, int fallback, int max) {
        if (!in.has(k)) return fallback;
        var n = in.path(k);
        check(n.isIntegralNumber() && n.canConvertToInt() && n.asInt()>=1 && n.asInt()<=max,
            400,"VALIDATION",k+" 必须为 1 到 "+max+" 的整数");
        return n.asInt();
    }

    private ObjectNode configuration(JsonNode in, String project) {
        var allowed = new HashSet<>(Set.of("project_id","parent_id","copied_from_id","change_note","name","adapter",
            "timeout_seconds","input_price","output_price","currency","price_version"));
        String adapter = required(in,"adapter");
        int timeout = integer(in,"timeout_seconds",60,60);
        String name = text(in,"name",100);
        ObjectNode data = obj("name",name,"adapter",adapter,"timeout_seconds",timeout);
        switch (adapter) {
            case LocalQwen.ADAPTER, "OPENAI" -> {
                allowed.addAll(Set.of("model","temperature","top_p","max_tokens","system_prompt","knowledge_id"));
                String content = "";
                if (in.has("knowledge_id")) {
                    var kb = related(text(in,"knowledge_id",100),"handbook",project);
                    check("PUBLISHED".equals(str(kb,"status")),409,"UNPUBLISHED","请选择已发布的业务手册");
                    content = str(kb,"content");
                    data.put("knowledge_id",str(kb,"id")).put("knowledge_hash",str(kb,"content_hash"))
                        .put("knowledge_text",content);
                }
                if (in.has("system_prompt")) text(in,"system_prompt",10000);
                if (LocalQwen.isLocal(in)) data.setAll(LocalQwen.preset(in,timeout));
                else {
                    connection(in,data,allowed);
                    allowed.addAll(Set.of("limit_field","sampling"));
                    String limit = in.path("limit_field").asText("max_tokens");
                    check(Set.of("max_tokens","max_completion_tokens").contains(limit),400,"DECODE","输出上限字段无效");
                    check(!in.has("sampling") || in.path("sampling").isBoolean(),400,"DECODE","采样开关无效");
                    boolean sampling = in.path("sampling").asBoolean(true);
                    check(sampling || (!in.has("temperature") && !in.has("top_p")),400,"DECODE","关闭采样参数后请勿提交温度或 top_p");
                    data.put("model",text(in,"model",200)).put("system_prompt",in.path("system_prompt").asText(LocalQwen.PROMPT))
                        .put("limit_field",limit).put("sampling",sampling).put("max_tokens",integer(in,"max_tokens",192,131072));
                    if (sampling) {
                        data.set("temperature",LocalQwen.parameter(in,"temperature",0,2));
                        data.set("top_p",LocalQwen.parameter(in,"top_p",1,1));
                    }
                }
                if (in.has("template")) {
                    allowed.addAll(Set.of("template","tool_version"));
                    check(CustomerService.enabled(in) && DemoOrders.VERSION.equals(str(in,"tool_version")),
                        400,"SERVICE_TEMPLATE","请选择自建客服模板和受支持的只读订单版本");
                    check(!content.isBlank(),400,"HANDBOOK_REQUIRED","自建客服需要已发布的业务手册");
                    data.put("template",CustomerService.TEMPLATE).put("tool_version",DemoOrders.VERSION)
                        .put("orders_hash",DemoOrders.digest()).put("capability","instrumented");
                }
                if (LocalQwen.isLocal(in)) check(LocalQwen.fits(str(data,"system_prompt"),content,"",data.path("max_tokens").asInt()),
                    400,"CONTEXT_LIMIT","提示词、手册和输出上限超出上下文预算，请缩短后保存");
            }
            case "MOCK" -> {
                allowed.add("variant");
                data.put("variant",in.path("variant").asText("B")).put("capability","instrumented").put("idempotent",true);
            }
            case "DIFY_CHAT", "DIFY_WORKFLOW", "COZE" -> {
                connection(in,data,allowed);
                allowed.add("user_id");
                data.put("user_id",text(in,"user_id",128));
                if ("COZE".equals(adapter)) {
                    allowed.addAll(Set.of("bot_id","region"));
                    String region = text(in,"region",16);
                    check(Set.of("CN","GLOBAL").contains(region),400,"REGION","请选择部署区域");
                    String bot = text(in,"bot_id",64);
                    check(bot.matches("[0-9]+"),400,"BOT_ID","智能体 ID 应为数字字符串");
                    data.put("region",region).put("bot_id",bot);
                } else {
                    allowed.addAll(Set.of("input_variable","inputs","output_path"));
                    boolean workflow = adapter.equals("DIFY_WORKFLOW");
                    if (workflow || in.has("input_variable")) {
                        String key = text(in,"input_variable",64);
                        check(!key.contains("."),400,"VARIABLE","输入变量须为单个字段");
                        data.put("input_variable",FieldMapping.path(key,false));
                    }
                    if (in.has("inputs")) {
                        var inputs = in.get("inputs");
                        check(inputs.isObject() && inputs.size()<=20,400,"VARIABLE","请填写最多 20 个固定业务变量");
                        for (var e:inputs.properties()) {
                            var v = e.getValue();
                            check(!e.getKey().contains(".") && !FieldMapping.path(e.getKey(),false).equals(str(data,"input_variable"))
                                && (v.isNumber() || v.isBoolean() || v.isTextual() && v.asText().length()<=500),
                                400,"VARIABLE","固定业务变量仅支持短文本、数值和布尔，不能与问题变量重复");
                        }
                        data.set("inputs",canonical(inputs));
                    }
                    String path = in.has("output_path") ? text(in,"output_path",200) : workflow ? "text" : "answer";
                    data.put("output_path",FieldMapping.path(path,true));
                }
                externalVersions(in,data,allowed);
            }
            case "HTTP" -> {
                allowed.addAll(Set.of("request_map","response_map"));
                FieldMapping.configure(in,data,"request_map",FieldMapping.REQUEST);
                FieldMapping.configure(in,data,"response_map",FieldMapping.RESPONSE);
                allowed.addAll(Set.of("endpoint","secret_ref","capability","idempotent"));
                check(!in.has("idempotent") || in.get("idempotent").isBoolean(),400,"VALIDATION","幂等声明无效");
                String capability = in.path("capability").asText("black_box");
                check(Set.of("instrumented","black_box").contains(capability),400,"VALIDATION","观测能力无效");
                check(!in.has("secret_ref") || in.path("secret_ref").isTextual(),400,"SECRET_REF","密钥引用格式无效");
                data.put("endpoint",text(in,"endpoint",2000)).put("secret_ref",str(in,"secret_ref"))
                    .put("capability",capability).put("idempotent",in.path("idempotent").asBoolean());
                externalVersions(in,data,allowed);
            }
            default -> throw new ApiError(400,"ADAPTER","接入类型无效");
        }
        fields(in,allowed);
        for (String key : List.of("input_price","output_price")) {
            var price = in.path(key);
            if (in.hasNonNull(key)) {
                check(price.isNumber() && Double.isFinite(price.asDouble()) && price.asDouble()>=0 && price.asDouble()<=1e12,
                    400,"PRICE","单价必须是 0 至 10¹² 的数字");
                data.set(key,price);
            }
        }
        String currency = in.path("currency").asText("CNY");
        check(Set.of("CNY","USD","EUR").contains(currency),400,"CURRENCY","请选择支持的币种");
        return data.put("currency",currency).put("price_version",in.has("price_version") ? text(in,"price_version",100) : "unknown")
            .put("project_id",project);
    }

    private static void connection(JsonNode in, ObjectNode data, Set<String> allowed) {
        allowed.addAll(Set.of("endpoint","secret_ref"));
        data.put("endpoint",text(in,"endpoint",2000)).put("secret_ref",text(in,"secret_ref",128))
            .put("capability","black_box").put("idempotent",false);
    }

    private static void externalVersions(JsonNode in, ObjectNode data, Set<String> allowed) {
        allowed.addAll(Set.of("knowledge_version","knowledge_source","tool_version"));
        if (in.has("knowledge_version") || in.has("knowledge_source"))
            data.put("knowledge_version",text(in,"knowledge_version",100)).put("knowledge_source",text(in,"knowledge_source",200));
        if (in.has("tool_version")) data.put("tool_version",text(in,"tool_version",100));
    }

    static ObjectNode manifest(JsonNode a) {
        var m = obj("agent_id",a.get("id"),"agent_name",a.get("name"),"agent_config_hash",a.get("config_hash"),
            "series_id",series(a),"agent_version",version(a),"source",AgentClient.source(a),"adapter",a.get("adapter"),
            "model_version","unknown","prompt_version","unknown","knowledge_version","unknown","tool_version","unknown",
            "currency",a.path("currency").asText("CNY"),"price_version",a.path("price_version").asText("unknown"));
        for (String k : List.of("timeout_seconds","capability","idempotent","input_price","output_price"))
            m.set(k,a.get(k));
        if (LocalQwen.isLocal(a) || "OPENAI".equals(str(a,"adapter"))) {
            for (String k : List.of("model","temperature","top_p","max_tokens","context_limit","knowledge_hash","limit_field","sampling"))
                if (a.has(k)) m.set(k,a.get(k));
            String promptHash = hash(a.get("system_prompt"));
            m.put("requested_model",str(a,"model")).put("prompt_version",promptHash).put("prompt_hash",promptHash)
                .put("knowledge_version",a.path("knowledge_id").asText("none")).put("tool_version","none")
                .put("context_mode",a.has("knowledge_id") ? "FULL_TEXT_V1" : "PROMPT_ONLY")
                .put("limitations","平台控制提示词与解码参数。模型别名无法核实部署版本，未接入订单工具。");
            if (CustomerService.enabled(a)) {
                for (String k : List.of("template","tool_version","orders_hash")) m.set(k,a.get(k));
                m.put("context_mode",CustomerService.TEMPLATE)
                    .put("limitations",(LocalQwen.isLocal(a) ? "本地千问" : "OpenAI 兼容模型")+"生成，模拟业务数据，客服程序调用只读订单工具。模型别名无法核实部署版本。");
            }
        } else if ("MOCK".equals(str(a,"adapter"))) {
            m.set("variant",a.get("variant"));
            m.put("limitations","模拟客服与业务数据，仅用于演示。");
        } else {
            for (String k : List.of("tool_version","knowledge_version","region")) if (a.has(k)) m.set(k,a.get(k));
            m.put("limitations","模型、提示词、知识库及工具由外部应用管理，登记版本未经平台核实。");
        }
        return m;
    }
}
