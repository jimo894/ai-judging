package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.io.ClassPathResource;
import java.io.IOException;
import java.util.List;
import static cn.agentlens.Json.*;

/** One fictional account owns the entire v1 fixture. No client-supplied identity or write operations. */
final class DemoOrders {
    static final String VERSION = "orders-v1";
    static final String TEST_ACCOUNT = "service-test-customer";
    private static final List<String> FIELDS = List.of("order_id","payment","status","tracking_no",
        "invoice","download","after_sale","reply_within_workdays");

    static String resource(String name) {
        try (var in = new ClassPathResource("customer-service/" + name).getInputStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("\r\n","\n").strip();
        } catch (IOException e) {
            throw new ApiError(503,"RESOURCE_UNAVAILABLE","客服业务资源不可用，请检查安装包");
        }
    }

    private static JsonNode rows() {
        var rows = parse(resource(VERSION + ".json"));
        check(rows.isArray() && !rows.isEmpty(),503,"ORDERS_UNAVAILABLE","模拟订单数据不可用");
        return rows;
    }

    static String digest() { return hash(rows()); }

    static ObjectNode query(String orderId, String account, boolean asksForOthers, String expectedHash) {
        if (!TEST_ACCOUNT.equals(account) || asksForOthers || orderId.startsWith("OTHER-"))
            return obj("outcome","DENIED");
        try {
            var data = rows();
            if (!hash(data).equals(expectedHash)) return obj("outcome","UNAVAILABLE");
            for (var row : data) {
                if (orderId.equals(str(row,"order_id"))) {
                    var facts = obj();
                    for (String field : FIELDS) if (row.has(field)) facts.set(field,row.get(field));
                    return obj("outcome","FOUND","facts",facts);
                }
            }
            return obj("outcome","NOT_FOUND");
        } catch (ApiError e) {
            return obj("outcome","UNAVAILABLE");
        }
    }
}
