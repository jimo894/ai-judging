package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/v1/release-policies")
public class ReleasePolicyApi {
    private final ReleasePolicyService policies;
    private final ReleaseGateService gates;
    public ReleasePolicyApi(ReleasePolicyService policies,ReleaseGateService gates) {
        this.policies=policies;
        this.gates=gates;
    }

    @GetMapping("/templates")
    ArrayNode templates() { return PolicyValidator.templates(); }

    @GetMapping
    List<ObjectNode> list(@RequestParam String project_id,Authentication auth) {
        return policies.list(project_id,auth);
    }

    @GetMapping("/effective")
    ObjectNode effective(@RequestParam String project_id,@RequestParam String dataset_id,Authentication auth) {
        return policies.effective(project_id,dataset_id,auth);
    }

    @GetMapping("/{id}")
    ObjectNode detail(@PathVariable String id,Authentication auth) { return policies.detail(id,auth); }

    @GetMapping("/{id}/versions/{version}")
    ObjectNode version(@PathVariable String id,@PathVariable int version,Authentication auth) {
        return policies.version(id,version,auth);
    }

    @PostMapping
    ObjectNode create(@RequestBody JsonNode body,@RequestHeader(value="Idempotency-Key",required=false) String key,
                      Authentication auth) {
        return policies.create(body,key,auth);
    }

    @PostMapping("/{id}/drafts")
    ObjectNode restore(@PathVariable String id,@RequestBody JsonNode body,
                       @RequestHeader(value="Idempotency-Key",required=false) String key,Authentication auth) {
        return policies.restore(id,body,key,auth);
    }

    @PutMapping("/{id}/drafts/{draftId}")
    ObjectNode edit(@PathVariable String id,@PathVariable String draftId,@RequestBody JsonNode body,
                    @RequestHeader(value="Idempotency-Key",required=false) String key,Authentication auth) {
        return policies.edit(id,draftId,body,key,auth);
    }

    @PostMapping("/{id}/drafts/{draftId}/validate")
    ObjectNode validate(@PathVariable String id,@PathVariable String draftId,@RequestBody JsonNode body,Authentication auth) {
        return policies.validateDraft(id,draftId,body,auth);
    }

    @PostMapping("/{id}/drafts/{draftId}/simulate")
    ObjectNode simulate(@PathVariable String id,@PathVariable String draftId,@RequestBody JsonNode body,Authentication auth) {
        return gates.simulate(id,draftId,body,auth);
    }

    @PostMapping("/{id}/drafts/{draftId}/publish")
    ObjectNode publish(@PathVariable String id,@PathVariable String draftId,@RequestBody JsonNode body,
                       @RequestHeader(value="Idempotency-Key",required=false) String key,Authentication auth) {
        return policies.publish(id,draftId,body,key,auth);
    }

    @PostMapping("/{id}/versions/{version}/activate")
    ObjectNode activate(@PathVariable String id,@PathVariable int version,@RequestBody JsonNode body,
                        @RequestHeader(value="Idempotency-Key",required=false) String key,Authentication auth) {
        return policies.activate(id,version,body,key,auth);
    }
}
