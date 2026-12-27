package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import static cn.agentlens.AgentClient.CallFailure;
import static cn.agentlens.Json.*;

/** Server-owned offline preset. No analyst configuration, case metadata or chat history. */
final class LocalQwen {
    static final String ADAPTER = "LOCAL_QWEN";
    static final String MODEL = "qwen2.5-1.5b-instruct";
    static final String PROMPT = "你是在线客服。请用简洁、礼貌的中文直接回答客户的问题。信息不足时请说明并追问必要信息，不编造业务政策、订单状态或承诺。";
    private final URI endpoint;
    private final AgentTransport transport;
    private final ChatCompletions chat;

    LocalQwen(String address, AgentTransport transport) {
        if (!address.isBlank() && !address.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/v1/chat/completions"))
            throw new IllegalArgumentException("本地千问仅允许服务端指定本机 IPv4 聊天地址");
        endpoint = address.isBlank() ? null : URI.create(address);
        if (endpoint != null && (endpoint.getPort() <= 0 || endpoint.getPort() > 65535))
            throw new IllegalArgumentException("本地千问端口无效");
        this.transport = transport;
        this.chat = new ChatCompletions(transport);
    }

    static boolean isLocal(JsonNode agent) { return ADAPTER.equals(str(agent, "adapter")); }

    static ObjectNode preset(JsonNode input, int timeout) {
        check(MODEL.equals(str(input, "model")), 400, "MODEL", "请选择本机已支持的千问模型");
        return obj("name", required(input, "name"), "adapter", ADAPTER, "model", MODEL, "context_limit", 8192,
            "system_prompt", input.path("system_prompt").asText(PROMPT),
            "temperature", parameter(input,"temperature",0,2), "top_p", parameter(input,"top_p",1,1),
            "max_tokens", AgentSnapshots.integer(input,"max_tokens",192,8192),
            "timeout_seconds", timeout, "capability", "black_box", "idempotent", false,
            "price_version", "unknown", "currency", "CNY");
    }

    private static JsonNode parameter(JsonNode input, String key, int fallback, int max) {
        if (!input.has(key)) return M.valueToTree(fallback);
        var value = input.path(key);
        check(value.isNumber() && value.asDouble() >= 0 && value.asDouble() <= max
                && (!key.equals("top_p") || value.asDouble()>0),400,"DECODE","温度范围为 0–2，top_p 须大于 0 且不超过 1");
        return value;
    }

    private static String system(String prompt, String handbook) {
        return handbook.isEmpty() ? prompt : prompt + "\n\n【业务手册】\n" + handbook;
    }

    // Conservative byte upper bound for byte-level BPE plus chat template overhead.
    static boolean fits(String prompt, String handbook, String input, int output) {
        return system(prompt,handbook).getBytes(StandardCharsets.UTF_8).length
            + input.getBytes(StandardCharsets.UTF_8).length + output + 128 <= 8192;
    }

    private void requireEnabled() throws CallFailure {
        if (endpoint == null) throw new CallFailure("LOCAL_DISABLED", false);
    }

    ObjectNode generate(JsonNode agent, String question) throws CallFailure, InterruptedException {
        requireEnabled();
        String prompt = str(agent,"system_prompt"), handbook = str(agent,"knowledge_text");
        if (!fits(prompt,handbook,question,agent.path("max_tokens").asInt())) throw new CallFailure("CONTEXT_LIMIT",false);
        var messages = arr().add(obj("role", "system", "content", system(prompt,handbook)))
            .add(obj("role", "user", "content", question));
        return chat.generate(endpoint, agent, messages).put("source", ADAPTER);
    }

    void health() throws CallFailure, InterruptedException {
        requireEnabled();
        var reply = transport.send(HttpRequest.newBuilder(endpoint.resolve("/health")).GET()
            .timeout(Duration.ofSeconds(3)).build());
        if (reply.status() == 401 || reply.status() == 403) throw new CallFailure("AUTH_FAILED", false);
        if (reply.status() == 429) throw new CallFailure("RATE_LIMITED", true);
        if (!reply.ok() || !"ok".equals(str(reply.json(), "status"))) throw new CallFailure("OFFLINE", false);
    }
}
