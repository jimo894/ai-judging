package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static cn.agentlens.Json.*;

/** Dotted object keys only on write. Reads may also index arrays. No templates or expression evaluation. */
final class FieldMapping {
    static final Set<String> REQUEST = Set.of("input","request_id","case_id","session_id","context");
    static final Set<String> RESPONSE = Set.of("output","input_tokens","output_tokens","total_tokens",
        "usage","trace","trace_complete","model","agent_version","model_version");
    private static final Set<String> RESERVED = Set.of("__proto__","constructor","prototype",
        "authorization","headers","cookie","api_key","access_token","password","secret",
        "reference","checks","demo_index","evidence","demo_case","actual_answer","review","score","score_history");

    static String path(String path, boolean read) {
        String[] keys = path.split("\\.",-1);
        check(keys.length<=8 && path.length()<=200,400,"FIELD_PATH","字段路径最多 8 层、200 字符");
        for (String key:keys)
            check((key.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}") || read && key.matches("0|[1-9][0-9]{0,5}"))
                && !RESERVED.contains(key.toLowerCase(Locale.ROOT)),400,"FIELD_PATH","请使用安全的点分字段名，响应可使用数字下标");
        return path;
    }

    static void configure(JsonNode in, ObjectNode data, String name, Set<String> keys) {
        if (!in.has(name)) return;
        var mapping = in.get(name);
        boolean read = name.equals("response_map");
        check(mapping.isObject() && !mapping.isEmpty() && (read || mapping.has("input")),400,"MAPPING","请求映射必须包含 input，映射须为非空对象");
        var used = new HashSet<String>();
        for (var entry:mapping.properties()) {
            check(keys.contains(entry.getKey()) && entry.getValue().isTextual(),400,"MAPPING","不支持的映射字段");
            String target = path(entry.getValue().asText(),read);
            if (!read) check(used.stream().noneMatch(k -> k.equals(target) || k.startsWith(target+".") || target.startsWith(k+".")),
                400,"MAPPING","请求字段路径不能重叠");
            used.add(target);
        }
        data.set(name,canonical(mapping));
    }

    static ObjectNode request(JsonNode config, ObjectNode safe) {
        var map = config.path("request_map");
        if (map.isMissingNode()) return safe;
        var body = obj();
        for (var e:map.properties()) {
            var cursor = body;
            String[] keys = e.getValue().asText().split("\\.");
            for (int i=0;i<keys.length-1;i++) cursor = cursor.withObjectProperty(keys[i]);
            cursor.set(keys[keys.length-1],safe.get(e.getKey()));
        }
        return body;
    }

    static JsonNode get(JsonNode root, String path) {
        for (var key:path.split("\\.")) root = root.isArray() && key.matches("[0-9]{1,6}")
            ? root.path(Integer.parseInt(key)) : root.path(key);
        return root;
    }

    static ObjectNode response(JsonNode config, JsonNode root) {
        var map = config.path("response_map");
        var fields = obj();
        for (String k:RESPONSE) {
            if (k.endsWith("_tokens")) continue;
            var value = get(root,map.path(k).asText(k));
            if (!value.isMissingNode()) fields.set(k,value);
        }
        var counts = obj();
        for (String k:List.of("input_tokens","output_tokens","total_tokens")) {
            var value = map.has(k) ? get(root,str(map,k)) : fields.path("usage").path(k);
            if (!value.isMissingNode()) counts.set(k,value);
        }
        fields.set("usage",counts);
        return fields;
    }
}
