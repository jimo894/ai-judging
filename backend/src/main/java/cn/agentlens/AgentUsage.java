package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import static cn.agentlens.Json.*;

/** Preserve partial counts. Absent or malformed counts never imply zero. */
final class AgentUsage {
    static ObjectNode tokens(JsonNode raw, String inputKey, String outputKey) {
        var usage = obj();
        copyCount(raw.get(inputKey), usage, "input_tokens");
        copyCount(raw.get(outputKey), usage, "output_tokens");
        copyCount(raw.get("total_tokens"), usage, "total_tokens");
        if (!usage.has("total_tokens") && usage.has("input_tokens") && usage.has("output_tokens"))
            usage.put("total_tokens", usage.get("input_tokens").asLong() + usage.get("output_tokens").asLong());
        return usage.isEmpty() ? null : usage;
    }

    private static void copyCount(JsonNode count, ObjectNode usage, String key) {
        if (count != null && count.isIntegralNumber() && count.canConvertToInt() && count.asInt() >= 0)
            usage.put(key, count.asInt());
    }

    static void attach(ObjectNode target, JsonNode response) {
        for (String key : List.of("source", "requested_model", "returned_model", "finish_reason",
                "truncated", "actual_version", "usage", "provider_request_id", "context_hash", "template",
                "retrieval_count", "retrieval_dataset_ids", "poll_count", "cached_tokens","cache_hit"))
            if (response.has(key)) target.set(key, response.get(key));
    }

    static void price(ObjectNode attempt, JsonNode agent) {
        var usage = attempt.path("usage");
        attempt.put("currency",agent.path("currency").asText("CNY"))
            .put("price_version",agent.path("price_version").asText("unknown"))
            .put("billing_source",agent.hasNonNull("input_price") && agent.hasNonNull("output_price")
                ? "SNAPSHOT_PER_MILLION" : "UNKNOWN");
        if (usage.path("input_tokens").isNumber() && usage.path("output_tokens").isNumber()
                && agent.hasNonNull("input_price") && agent.hasNonNull("output_price")) {
            attempt.put("cost", (usage.get("input_tokens").asDouble() * agent.get("input_price").asDouble()
                + usage.get("output_tokens").asDouble() * agent.get("output_price").asDouble()) / 1_000_000.0);
        }
    }
}
