package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import static cn.agentlens.Json.*;

@RestController
@RequestMapping("/api/v1/repeat-experiments")
class RepeatExperimentApi {
    private final RepeatExperiments experiments;
    private final RepeatGateService gates;
    RepeatExperimentApi(RepeatExperiments experiments,RepeatGateService gates) {
        this.experiments=experiments;
        this.gates=gates;
    }
    @PostMapping("/plan")
    ObjectNode plan(@RequestBody JsonNode body,Authentication auth) { return experiments.plan(body,auth); }
    @PostMapping
    @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
    ObjectNode start(@RequestBody JsonNode body,@RequestHeader("Idempotency-Key") String key,Authentication auth) {
        return experiments.detail(experiments.start(body,key,auth));
    }
    @GetMapping
    List<ObjectNode> list(@RequestParam String project_id,Authentication auth) { return experiments.list(project_id,auth); }
    @GetMapping("/{id}")
    ObjectNode detail(@PathVariable String id,Authentication auth) {
        return experiments.detail(experiments.platform.access(id,RepeatExperiments.KIND,auth));
    }
    @PostMapping("/{id}/cancel")
    ObjectNode cancel(@PathVariable String id,@RequestBody(required=false) JsonNode body,
                      @RequestHeader("Idempotency-Key") String key,Authentication auth) {
        return experiments.detail(experiments.cancel(id,body==null?obj():body,key,auth));
    }
    @PostMapping("/{id}/preview")
    ObjectNode preview(@PathVariable String id,@RequestBody(required=false) JsonNode body,Authentication auth) {
        return gates.preview(id,body==null?obj():body,auth);
    }
    @PostMapping("/{id}/gates")
    ObjectNode save(@PathVariable String id,@RequestBody JsonNode body,
                    @RequestHeader("Idempotency-Key") String key,Authentication auth) {
        return gates.save(id,body,key,auth);
    }
    @GetMapping("/{id}/gates")
    List<ObjectNode> history(@PathVariable String id,Authentication auth) { return gates.history(id,auth); }
    @GetMapping("/{id}/gates/{gateId}")
    ObjectNode gate(@PathVariable String id,@PathVariable String gateId,Authentication auth) {
        return gates.detail(id,gateId,auth);
    }
}
