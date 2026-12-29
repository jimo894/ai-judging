package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/v1/release-gates")
public class ReleaseGateApi {
    private final ReleaseGateService service;
    public ReleaseGateApi(ReleaseGateService service) { this.service=service; }

    @PostMapping("/preview")
    ObjectNode preview(@RequestBody JsonNode body,Authentication auth) {
        return service.preview(body,auth);
    }
    @PostMapping
    ObjectNode save(@RequestBody JsonNode body,@RequestHeader(value="Idempotency-Key",required=false)String key,
                    Authentication auth) {
        return service.save(body,key,auth);
    }
    @GetMapping
    List<ObjectNode> list(@RequestParam String project_id,Authentication auth) {
        return service.list(project_id,auth);
    }
    @GetMapping("/{id}")
    ObjectNode get(@PathVariable String id,Authentication auth) {
        return service.get(id,auth);
    }
}
