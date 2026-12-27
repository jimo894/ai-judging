package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/failure-cases/{id}/tracking")
public class FailureTrackingApi {
    private final FailureTrackingService tracking;

    public FailureTrackingApi(FailureTrackingService tracking) {
        this.tracking = tracking;
    }

    @GetMapping
    public ObjectNode detail(@PathVariable String id, @RequestParam(name = "project_id", required = false) String project,
                             Authentication auth) {
        return tracking.detail(id, project, auth);
    }

    @PostMapping("/actions")
    public ObjectNode act(@PathVariable String id, @RequestParam(name = "project_id", required = false) String project,
                          @RequestBody JsonNode body, Authentication auth) {
        return tracking.act(id, project, body, auth);
    }
}
