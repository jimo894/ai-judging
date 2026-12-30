package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Locale;
import static cn.agentlens.AgentClient.CallFailure;
import static cn.agentlens.Json.*;

/** Non-streaming Chat Completions protocol. Receives explicitly composed messages only. */
final class ChatCompletions {
    private final AgentTransport transport;
    ChatCompletions(AgentTransport transport) { this.transport = transport; }

    ObjectNode generate(URI endpoint, JsonNode config, ArrayNode messages) throws CallFailure, InterruptedException {
        return generate(endpoint,config,messages,null);
    }

    ObjectNode generate(URI endpoint, JsonNode config, ArrayNode messages, String secret) throws CallFailure, InterruptedException {
        var body = obj("model",config.get("model"),"messages",messages,"stream",false,
            config.path("limit_field").asText("max_tokens"),config.get("max_tokens"));
        if (config.path("sampling").asBoolean(true)) {
            body.set("temperature",config.get("temperature"));
            body.set("top_p",config.get("top_p"));
        }
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(config.get("timeout_seconds").asInt()))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (secret != null) request.header("Authorization","Bearer "+secret);
        var reply = transport.send(request.build());
        if (!reply.ok()) throw failure(reply);
        var root = reply.checked(secret);
        JsonNode choice = root.at("/choices/0");
        if (!root.path("choices").isArray() || !choice.path("message").isObject())
            throw new CallFailure("INVALID_RESPONSE", false);
        var finish = label(choice, "finish_reason");
        var result = obj("requested_model", config.get("model"), "returned_model", label(root, "model"),
            "provider_request_id", label(root, "id"), "finish_reason", finish,
            "truncated", "length".equals(finish), "trace", arr(), "trace_complete", false,
            "usage", AgentUsage.tokens(root.path("usage"), "prompt_tokens", "completion_tokens"));
        // Model names and completion IDs are evidence of the reply, never a deployment version.
        var cached=root.at("/usage/prompt_tokens_details/cached_tokens");
        if(cached.isIntegralNumber()&&cached.canConvertToInt()&&cached.asInt()>=0) result.set("cached_tokens",cached);
        String deployment = label(root,"deployment_version");
        if (deployment != null && !deployment.strip().equals(str(result,"returned_model"))
                && !deployment.strip().equals(str(config,"model")) && !deployment.strip().equals(str(config,"config_hash")))
            result.put("actual_version",deployment.strip());
        if ("content_filter".equals(finish) || !str(choice.path("message"),"refusal").isBlank())
            throw new CallFailure("REFUSED",false,result);
        if ("tool_calls".equals(finish) || "function_call".equals(finish))
            throw new CallFailure("REQUIRES_ACTION",false,result);
        var content = choice.at("/message/content");
        if (content.isNull() || (content.isTextual() && content.asText().isBlank()))
            throw new CallFailure("EMPTY_OUTPUT", false, result);
        if (!content.isTextual()) throw new CallFailure("INVALID_RESPONSE", false, result);
        return result.put("output", content.textValue());
    }

    private static String label(JsonNode node, String field) {
        String value = node.path(field).textValue();
        return value != null && !value.isBlank() && value.length() <= 200 ? value : null;
    }

    static CallFailure failure(AgentTransport.Reply reply) {
        int status = reply.status();
        if (status == 400 || status == 413 || status == 422) {
            try {
                JsonNode error = reply.json().path("error");
                String description = (str(error,"code") + " " + str(error,"type") + " " + str(error,"message"))
                    .toLowerCase(Locale.ROOT);
                if (description.contains("context") || description.contains("prompt is too long"))
                    return new CallFailure("CONTEXT_LIMIT", false);
            } catch (CallFailure ignored) { /* Use the status only. */ }
        }
        return switch (status) {
            case 401, 403 -> new CallFailure("AUTH_FAILED", false);
            case 429 -> new CallFailure("RATE_LIMITED", true);
            case 408, 504 -> new CallFailure("TIMEOUT", true);
            case 502, 503 -> new CallFailure("OFFLINE", true);
            default -> new CallFailure("HTTP_" + status, status >= 500);
        };
    }
}
