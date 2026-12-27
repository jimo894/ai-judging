package cn.agentlens;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import static cn.agentlens.Json.check;
import static cn.agentlens.FailureAnalyticsService.*;

@RestController
@RequestMapping("/api/v1/failure-cases/analytics")
public class FailureAnalyticsApi {
    private final FailureAnalyticsService analytics;

    public FailureAnalyticsApi(FailureAnalyticsService analytics) {
        this.analytics = analytics;
    }

    @GetMapping
    public ObjectNode summary(@RequestParam Map<String, String> query, Authentication auth) {
        int days = positive(query, "days", 7);
        check(days == 7 || days == 30, 400, "VALIDATION", "趋势仅支持近 7 天或 30 天");
        return analytics.summary(filter(query), days, auth);
    }

    @GetMapping("/cases")
    public ObjectNode cases(@RequestParam Map<String, String> query, Authentication auth) {
        Metric metric;
        try {
            metric = Metric.valueOf(query.getOrDefault("metric", "TOTAL"));
        } catch (IllegalArgumentException e) {
            throw new ApiError(400, "VALIDATION", "未知的统计指标");
        }
        int size = positive(query, "page_size", 10);
        check(size <= 100, 400, "VALIDATION", "每页最多返回 100 条案例");
        String sort = query.getOrDefault("sort", "created");
        check(Set.of("created", "repair").contains(sort), 400, "VALIDATION", "排序方式无效");
        return analytics.cases(filter(query), metric, positive(query, "page", 1), size, sort.equals("repair"), auth);
    }

    private static Filter filter(Map<String, String> query) {
        String project = query.getOrDefault("project_id", "");
        String source = query.getOrDefault("source_type", "");
        String status = query.getOrDefault("status", "");
        String repair = query.getOrDefault("repair_status", "");
        String priority = query.getOrDefault("priority", "");
        String owner = query.getOrDefault("assignee_id", "");
        String category = query.getOrDefault("category", "");
        String unresolved = query.getOrDefault("unresolved", "");
        check(priority.isEmpty() || "UNSET".equals(priority) || FailureTrackingService.PRIORITIES.contains(priority),
            400, "VALIDATION", "优先级无效");
        check(category.isEmpty() || "UNCLASSIFIED".equals(category) || FailureTrackingService.CATEGORIES.contains(category),
            400, "VALIDATION", "主类型无效");
        check(Set.of("", "true", "false").contains(unresolved), 400, "VALIDATION", "未解决筛选无效");
        check(owner.length() <= 100, 400, "VALIDATION", "负责人筛选无效");
        check(repair.isEmpty() || FailureTrackingService.STATUSES.contains(repair), 400, "VALIDATION", "修复进度无效");
        check(!project.isBlank(), 400, "VALIDATION", "请选择项目");
        check(Set.of("", "MANUAL", "EVALUATION_IMPORT", "UNKNOWN").contains(source), 400, "VALIDATION", "案例来源无效");
        check(Set.of("", "PENDING_CONFIRMATION", "CONFIRMED").contains(status), 400, "VALIDATION", "确认状态无效");
        LocalDate from = date(query.get("date_from")), to = date(query.get("date_to"));
        check(from == null || to == null || !from.isAfter(to), 400, "VALIDATION", "创建开始日期不能晚于结束日期");
        return new Filter(project, from, to, source, status, repair, priority, owner, category, Boolean.parseBoolean(unresolved));
    }

    private static LocalDate date(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new ApiError(400, "VALIDATION", "创建日期格式应为 YYYY-MM-DD");
        }
    }

    private static int positive(Map<String, String> query, String key, int fallback) {
        if (!query.containsKey(key)) return fallback;
        try {
            int value = Integer.parseInt(query.get(key));
            if (value > 0) return value;
        } catch (NumberFormatException ignored) { }
        throw new ApiError(400, "VALIDATION", key + " 必须为正整数");
    }
}
