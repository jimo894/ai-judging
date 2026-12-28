package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import static cn.agentlens.Json.*;

@Component
public class AgentClient {
    private final Set<String> allowed = new HashSet<>();
    private final JsonNode bindings;
    private final AgentTransport transport = new AgentTransport();
    private final LocalQwen local;
    private final Semaphore localSlot = new Semaphore(1, true);

    public AgentClient(String origins) { this(origins, "", "[]"); }

    @Autowired
    public AgentClient(@Value("${agentlens.allowed-origins}") String origins,
                       @Value("${agentlens.local-qwen.endpoint:}") String endpoint,
                       @Value("${agentlens.http-bindings:[]}") String bindings) {
        for (String s : origins.split(",")) if (!s.isBlank()) allowed.add(s.trim());
        this.local = new LocalQwen(endpoint.strip(), transport);
        this.bindings = parse(bindings);
        if (!this.bindings.isArray()) throw new IllegalArgumentException("AGENT_HTTP_BINDINGS 必须是 JSON 数组");
    }

    static String source(JsonNode agent) {
        return switch (str(agent, "adapter")) {
            case "MOCK" -> "SIMULATED";
            case LocalQwen.ADAPTER -> LocalQwen.ADAPTER;
            case "HTTP" -> "EXTERNAL";
            default -> throw new ApiError(400, "ADAPTER", "接入类型无效");
        };
    }

    public void validate(JsonNode config) {
        if (LocalQwen.isLocal(config)) {
            check(LocalQwen.MODEL.equals(str(config, "model")) && !config.has("endpoint") && !config.has("secret_ref"),
                400, "LOCAL_PRESET", "本地模型和地址由服务端固定");
            return;
        }
        if ("MOCK".equals(str(config, "adapter"))) {
            check(Set.of("A","B").contains(str(config,"variant")),400,"VARIANT","模拟版本必须为 A 或 B");
            return;
        }
        check("HTTP".equals(str(config,"adapter")),400,"ADAPTER","接入类型无效");
        URI uri;
        try {uri=URI.create(required(config,"endpoint"));}catch(IllegalArgumentException e){throw new ApiError(400,"ENDPOINT","接口地址无效");}
        check(("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))&&uri.getHost()!=null&&uri.getUserInfo()==null&&uri.getFragment()==null&&uri.getQuery()==null,400,"ENDPOINT","仅支持无凭据、无查询参数的 HTTP(S) 地址");
        String origin=uri.getScheme()+"://"+uri.getHost()+(uri.getPort()<0?"":":"+uri.getPort());
        check(allowed.contains(origin),400,"ENDPOINT_DENIED","接口来源未加入服务器 AGENT_ALLOWED_ORIGINS 允许列表");
        // Literal IPs prevent DNS rebinding in this minimal adapter. Domain endpoints need an approved egress proxy.
        check(uri.getHost().matches("[0-9.]+"),400,"ENDPOINT_IP_REQUIRED","首版企业接入使用固定 IPv4 或固定出口代理地址");
        check(!uri.getHost().startsWith("169.254.")&&!uri.getHost().equals("0.0.0.0"),400,"ENDPOINT_DENIED","禁止访问链路本地与元数据地址");
        String ref=str(config,"secret_ref");check(ref.isEmpty()||ref.matches("AGENT_SECRET_[A-Z0-9_]+"),400,"SECRET_REF","密钥只允许引用 AGENT_SECRET_ 前缀的环境变量");
        if (!ref.isEmpty()) {
            for (var entry : bindings) {
                if (ref.equals(str(entry, "secret_ref")) && !str(config, "project_id").isBlank()
                        && str(config, "project_id").equals(str(entry, "project_id"))
                        && str(config, "endpoint").equals(str(entry, "endpoint"))) return;
            }
            throw new ApiError(400, "SECRET_DENIED", "密钥引用未授权给此项目和目标接口，请检查服务端绑定");
        }
    }

    // The worker reserves capacity before starting a lease. Other callers wait outside platform locks.
    boolean tryReserve(JsonNode agent) {
        if (!LocalQwen.isLocal(agent)) return true;
        try { return localSlot.tryAcquire(0, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    void release(JsonNode agent) { if (LocalQwen.isLocal(agent)) localSlot.release(); }

    public ObjectNode call(JsonNode config, JsonNode input, String requestId, int port) throws Exception {
        if (LocalQwen.isLocal(config) && !localSlot.tryAcquire(config.path("timeout_seconds").asInt(60), TimeUnit.SECONDS))
            throw new CallFailure("BUSY", false);
        try { return callReserved(config, input, requestId, port); }
        finally { release(config); }
    }

    ObjectNode callReserved(JsonNode config, JsonNode input, String requestId, int port) throws Exception {
        try { validate(config); }
        catch (ApiError e) { throw new CallFailure(e.code, false); }
        return switch (str(config, "adapter")) {
            case LocalQwen.ADAPTER -> CustomerService.enabled(config)
                ? CustomerService.answer(config, str(input,"input"), local::generate)
                : local.generate(config, str(input, "input"));
            case "HTTP", "MOCK" -> http(config, input, requestId, port);
            default -> throw new CallFailure("ADAPTER", false);
        };
    }

    void localHealth() throws CallFailure, InterruptedException { local.health(); }
    String checkLocalModel() throws CallFailure, InterruptedException { return local.checkModel(); }

    private ObjectNode http(JsonNode config, JsonNode input, String requestId, int port) throws Exception {
        boolean mock = "MOCK".equals(str(config, "adapter"));
        String endpoint = mock ? "http://127.0.0.1:" + port + "/mock/" + str(config,"variant") : str(config,"endpoint");
        // No enterprise context fields have been approved yet. Never forward an arbitrary nested case.
        var body = obj("request_id", requestId, "case_id", str(input, "case_id"), "input", str(input, "input"),
            "session_id", requestId, "context", obj());
        if (mock) body.set("demo_case", input);
        var builder = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(config.path("timeout_seconds").asInt(60)))
            .header("Content-Type", "application/json").header("Idempotency-Key", requestId)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        String ref = str(config, "secret_ref");
        String secret = null;
        if (!mock && !ref.isEmpty()) {
            secret = System.getenv(ref);
            if (secret == null || secret.isBlank()) throw new CallFailure("SECRET_MISSING", false);
            builder.header("Authorization", "Bearer " + secret);
        }
        var reply = transport.send(builder.build());
        if (!reply.ok()) throw new CallFailure("HTTP_" + reply.status(), reply.status() == 429 || reply.status() >= 500);
        var n = reply.json();
        if (!n.path("output").isTextual() || (secret != null && n.toString().contains(secret)))
            throw new CallFailure("INVALID_RESPONSE", false);
        if (str(n, "output").isBlank()) throw new CallFailure("EMPTY_OUTPUT", false);
        var out = obj("output", n.get("output"), "usage", AgentUsage.tokens(n.path("usage"), "input_tokens", "output_tokens"),
            "trace", n.path("trace").isArray() ? n.get("trace") : arr(), "trace_complete", n.path("trace_complete").asBoolean(),
            "source", source(config));
        if (n.path("model").isTextual() && !str(n,"model").isBlank() && str(n,"model").length()<=200)
            out.put("returned_model",str(n,"model").strip());
        for (String field : List.of("agent_version", "model_version")) {
            if (n.path(field).isTextual() && !str(n, field).isBlank() && str(n, field).length() <= 200) {
                out.put("actual_version", str(n, field).strip());
                break;
            }
        }
        return out;
    }

    static String advice(String code) {
        return switch (code) {
            case "MODEL_UNVERIFIED" -> "无法核对本机模型清单，请检查千问别名和本地启动方式。";
            case "LOCAL_DISABLED" -> "被测千问未启用，请用 start-local-ai.cmd 启动本地 AI 版。";
            case "OFFLINE" -> "服务离线或尚未就绪，请检查服务进程和健康状态。";
            case "AUTH_FAILED", "HTTP_401", "HTTP_403" -> "鉴权失败，请检查服务端访问授权。";
            case "RATE_LIMITED", "HTTP_429", "BUSY" -> "服务繁忙或限流，请稍后再试。";
            case "TIMEOUT" -> "调用超时，请缩短输入或检查服务负载。";
            case "CONTEXT_LIMIT" -> "超出上下文预算，请缩短问题、提示词或业务手册后重试。";
            case "HANDBOOK_INVALID" -> "手册快照缺失或摘要不一致，请核对已发布的版本。";
            case "EMPTY_OUTPUT" -> "服务没有返回有效回答，请检查模型和输入。";
            case "SECRET_MISSING" -> "服务端缺少已绑定的密钥，请联系管理员配置。";
            case "SECRET_DENIED" -> "项目或接口未获密钥授权，请联系管理员检查绑定。";
            case "RESPONSE_TOO_LARGE" -> "响应超过 1 MiB，请缩短输出。";
            case "INVALID_RESPONSE" -> "响应格式异常，请核对服务协议与模型。";
            default -> "连接失败，请检查接口允许列表、服务状态与返回协议。";
        };
    }

    public static class CallFailure extends Exception {
        public final String code;
        public final boolean retryable;
        final ObjectNode metadata;
        CallFailure(String code, boolean retryable) { this(code, retryable, obj()); }
        CallFailure(String code, boolean retryable, ObjectNode metadata) {
            super(code); this.code = code; this.retryable = retryable; this.metadata = metadata;
        }
    }
}
