package cn.agentlens;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import static cn.agentlens.Json.*;

/** Read-only analysis of collected cases and their human judgments. */
@Service
@Transactional(readOnly = true)
public class FailureAnalyticsService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final Platform platform;

    public FailureAnalyticsService(Platform platform) {
        this.platform = platform;
    }

    enum Metric { TOTAL, PENDING_CONFIRMATION, MISSING_CRITERIA, UNTESTED, BASIS_CHANGED, LATEST_PASS, LATEST_FAIL,
        PENDING_VERIFICATION, VERIFIED, REOPENED, UNASSIGNED }

    record Filter(String project, LocalDate from, LocalDate to, String source, String status, String repair,
                  String priority, String assignee, String category, boolean unresolved) {
        boolean matches(LocalDate created, String caseSource, String caseStatus, ObjectNode state) {
            String repairStatus = str(state, "repair_status");
            return (from == null || !created.isBefore(from)) && (to == null || !created.isAfter(to))
                && (source.isEmpty() || source.equals(caseSource)) && (status.isEmpty() || status.equals(caseStatus))
                && (repair.isEmpty() || repair.equals(repairStatus))
                && (priority.isEmpty() || ("UNSET".equals(priority) ? str(state, "priority").isBlank() : priority.equals(str(state, "priority"))))
                && (assignee.isEmpty() || ("@unassigned".equals(assignee) ? str(state, "assignee_id").isBlank() : assignee.equals(str(state, "assignee_id"))))
                && (category.isEmpty() || category.equals(FailureTrackingService.category(state)))
                && (!unresolved || !"VERIFIED".equals(repairStatus));
        }
    }

    private record Row(ObjectNode record, Instant created, LocalDate date, String source,
                       ObjectNode latest, EnumSet<Metric> metrics, ObjectNode tracking) {
        ObjectNode summary() {
            return obj("id", record.get("id"), "title", record.get("title"), "created_at", record.get("created_at"),
                "source_type", source, "status", record.get("status"), "basis_changed", metrics.contains(Metric.BASIS_CHANGED),
                "missing_criteria", metrics.contains(Metric.MISSING_CRITERIA),
                "tracking", obj("repair_status", tracking.get("repair_status"), "priority", tracking.get("priority"),
                    "category", FailureTrackingService.CATEGORIES.contains(str(tracking, "category")) ? tracking.get("category") : null,
                    "scenario_tags", tracking.path("scenario_tags").isArray() ? tracking.get("scenario_tags") : arr(),
                    "assignee_id", tracking.get("assignee_id"),
                    "verified_retest_id", tracking.get("verified_retest_id"), "last_tested_at", tracking.get("last_tested_at"),
                    "round_id", tracking.get("round_id"), "basis_changed", tracking.path("basis_changed").asBoolean(),
                    "target_agent_id", tracking.get("target_agent_id"), "target_version", tracking.get("target_version")),
                "latest_retest", latest == null ? null : obj("id", latest.get("id"), "verdict", latest.get("verdict"),
                    "created_at", latest.get("created_at"), "created_by", latest.get("created_by")));
        }
    }

    public ObjectNode summary(Filter filter, int days, Authentication auth) {
        var selection = select(filter, auth);
        var rows = selection.rows;
        var groups = new TreeMap<String, ObjectNode>();
        for (String key : FailureTrackingService.CATEGORIES) groups.put(key, group(key));
        groups.put("UNCLASSIFIED", group("UNCLASSIFIED"));
        var counts = new EnumMap<Metric, Integer>(Metric.class);
        for (Metric metric : Metric.values()) counts.put(metric, 0);
        var sources = new LinkedHashMap<String, Integer>();
        sources.put("MANUAL", 0);
        sources.put("EVALUATION_IMPORT", 0);
        LocalDate today = LocalDate.now(ZONE);
        var daily = new LinkedHashMap<LocalDate, ObjectNode>();
        for (int i = days - 1; i >= 0; i--) {
            LocalDate date = today.minusDays(i);
            daily.put(date, obj("date", date.toString(), "count", 0, "verified", 0, "reopened", 0));
        }
        var ids = new HashSet<String>();
        for (Row row : rows) {
            ids.add(str(row.record, "id"));
            var group = groups.get(FailureTrackingService.category(row.tracking));
            increment(group, "total");
            if (!row.metrics.contains(Metric.VERIFIED)) increment(group, "unresolved");
            row.metrics.forEach(metric -> counts.merge(metric, 1, Integer::sum));
            sources.merge(row.source, 1, Integer::sum);
            increment(daily.get(row.date), "count");
        }
        for (var event : platform.store.list(FailureTrackingService.EVENT, filter.project)) {
            if (!ids.contains(str(event, "failure_case_id"))) continue;
            var day = daily.get(Instant.parse(str(event, "created_at")).atZone(ZONE).toLocalDate());
            switch (str(event, "action")) {
                case "VERIFICATION_PASS" -> increment(day, "verified");
                case "REOPEN", "REGRESSION_FAIL" -> increment(day, "reopened");
            }
        }
        var ranking = groups.values().stream()
            .sorted(Comparator.comparingInt((ObjectNode group) -> group.path("total").asInt()).reversed()
                .thenComparing(Comparator.comparingInt((ObjectNode group) -> group.path("unresolved").asInt()).reversed()))
            .toList();
        return obj("timezone", ZONE.getId(), "days", days, "assignees", selection.assignees, "category_ranking", ranking,
            "filters", obj("project_id", filter.project, "date_from", Objects.toString(filter.from, null),
                "date_to", Objects.toString(filter.to, null), "source_type", filter.source, "status", filter.status,
                "repair_status", filter.repair, "priority", filter.priority, "assignee_id", filter.assignee,
                "category", filter.category, "unresolved", filter.unresolved),
            "verified_ratio", rows.isEmpty() ? null : counts.get(Metric.VERIFIED) / (double) rows.size(),
            "counts", counts, "sources", sources, "trend", daily.values());
    }

    private static ObjectNode group(String category) {
        return obj("category", category, "total", 0, "unresolved", 0);
    }

    private static void increment(ObjectNode day, String key) {
        if (day != null) day.put(key, day.path(key).asInt() + 1);
    }

    public ObjectNode cases(Filter filter, Metric metric, int page, int size, boolean repairOrder, Authentication auth) {
        Comparator<Row> order = Comparator.comparing(Row::created).reversed();
        if (repairOrder) {
            order = Comparator.comparing((Row row) -> !"REOPENED".equals(str(row.tracking, "repair_status")))
                .thenComparing(row -> row.tracking.path("priority").asText("Z")).thenComparing(order);
        }
        var matches = select(filter, auth).rows.stream().filter(row -> row.metrics.contains(metric))
            .sorted(order).toList();
        var items = matches.stream().skip((long) (page - 1) * size).limit(size).map(Row::summary).toList();
        return obj("metric", metric, "total", matches.size(), "page", page, "page_size", size, "items", items);
    }

    private record Selection(List<Row> rows, Set<String> assignees) {}

    private Selection select(Filter filter, Authentication auth) {
        var members = platform.project(filter.project, auth).path("members");
        var assignees = new TreeSet<String>();
        members.fieldNames().forEachRemaining(assignees::add);
        var records = platform.store.list("failure_case", filter.project);
        var tracking = new HashMap<String, ObjectNode>();
        var untracked = FailureTrackingService.defaults();
        for (var state : platform.store.list(FailureTrackingService.KIND, filter.project)) {
            tracking.put(str(state, "failure_case_id"), state);
        }
        // Use the entire history, even when the case creation window is narrow. On a tie
        // keep the first Store.list entry, as in the stable sort in FailureCaseApi.retests.
        var latest = new HashMap<String, ObjectNode>();
        for (var retest : platform.store.list("failure_case_retest", filter.project)) {
            String verdict = str(retest, "verdict");
            if (!"PASS".equals(verdict) && !"FAIL".equals(verdict)) continue;
            latest.merge(str(retest, "failure_case_id"), retest, (first, next) ->
                Instant.parse(str(next, "created_at")).isAfter(Instant.parse(str(first, "created_at"))) ? next : first);
        }
        var rows = new ArrayList<Row>();
        for (var record : records) {
            Instant created = Instant.parse(str(record, "created_at"));
            LocalDate date = created.atZone(ZONE).toLocalDate();
            String source = switch (str(record, "source_type")) {
                case "MANUAL" -> "MANUAL";
                case "EVALUATION_IMPORT" -> "EVALUATION_IMPORT";
                default -> "UNKNOWN";
            };
            var state = tracking.getOrDefault(str(record, "id"), untracked);
            if (!str(state, "assignee_id").isBlank()) assignees.add(str(state, "assignee_id"));
            if (!filter.matches(date, source, str(record, "status"), state)) continue;
            var retest = latest.get(str(record, "id"));
            var metrics = classify(record, retest);
            if (str(state, "assignee_id").isBlank()) metrics.add(Metric.UNASSIGNED);
            switch (str(state, "repair_status")) {
                case "PENDING_VERIFICATION" -> metrics.add(Metric.PENDING_VERIFICATION);
                case "VERIFIED" -> metrics.add(Metric.VERIFIED);
                case "REOPENED" -> metrics.add(Metric.REOPENED);
            }
            rows.add(new Row(record, created, date, source, retest, metrics, state));
        }
        return new Selection(rows, assignees);
    }

    private static EnumSet<Metric> classify(ObjectNode record, ObjectNode latest) {
        var metrics = EnumSet.of(Metric.TOTAL);
        String status = str(record, "status");
        boolean confirmed = "CONFIRMED".equals(status);
        if ("PENDING_CONFIRMATION".equals(status)) metrics.add(Metric.PENDING_CONFIRMATION);
        if (confirmed && str(record, "pass_criteria").isBlank()) metrics.add(Metric.MISSING_CRITERIA);
        boolean ready = confirmed && !str(record, "reference_answer").isBlank() && !str(record, "pass_criteria").isBlank();
        if (latest == null) {
            if (ready) metrics.add(Metric.UNTESTED);
        } else if (!Objects.equals(record.get("reference_answer"), latest.get("reference_snapshot"))
                || !Objects.equals(record.get("pass_criteria"), latest.get("criteria_snapshot"))) {
            // Clearing the criteria can make a case both incomplete and out of date.
            metrics.add(Metric.BASIS_CHANGED);
        } else if (ready) {
            metrics.add("PASS".equals(str(latest, "verdict")) ? Metric.LATEST_PASS : Metric.LATEST_FAIL);
        }
        return metrics;
    }
}
