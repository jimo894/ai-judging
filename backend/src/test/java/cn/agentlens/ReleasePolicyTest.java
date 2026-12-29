package cn.agentlens;

import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static cn.agentlens.Json.*;
import static cn.agentlens.ReleaseGateTest.*;
import static org.assertj.core.api.Assertions.*;

class ReleasePolicyTest {
    final ReleaseGateTest data=new ReleaseGateTest();
    final ObjectNode config=PolicyScope.fromTemplate("standard",data.dataset);
    ObjectNode gate() {
        var scope=PolicyScope.resolve(config,data.dataset);
        return ReleaseGateCalculator.calculate(data.cmp,data.dataset,obj("config",config,"scope",scope,"critical_cases",scope.get("critical_cases")));
    }
    @Test void templatesAndBoundaries() {
        assertThat(PolicyValidator.templates().size()).isEqualTo(5);
        for(var t:PolicyValidator.templates()) PolicyValidator.validate(t.get("config"));
        assertThat(PolicyValidator.template("strict").get("max_regressions").asInt()).isZero();
        config.put("pass_rate",.96).put("delta_pp",4);
        assertThat(str(gate(),"decision")).isEqualTo("PASS");
        config.put("pass_rate",.9601).put("delta_pp",4.01);
        for(String id:List.of("pass_rate","delta")) assertThat(str(rule(gate(),id),"status")).isEqualTo("BLOCK");
        config.put("min_pairs",26).put("min_attempts",26);
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
        assertThat(PolicyScope.resolve(config,data.dataset).get("errors").size()).isEqualTo(2);
    }
    @Test void rejectsInvalidRules() {
        for(var c:List.of(config.deepCopy().put("min_pairs",2.5),config.deepCopy().put("success_rate",0),
                config.deepCopy().put("coverage",1.1),config.deepCopy().put("delta_pp",100.01),
                config.deepCopy().put("pass_rate",.90999),config.deepCopy().put("unknown",true),
                config.deepCopy().putNull("min_attempts"),config.deepCopy().put("default_level","P4"),
                config.deepCopy().put("max_regressions",-1),config.deepCopy().put("coverage",Double.NaN)))
            assertThatThrownBy(()->PolicyValidator.validate(c)).isInstanceOf(ApiError.class);
        config.withArray("cases").add(config.at("/cases/0"));
        assertThatThrownBy(()->PolicyValidator.validate(config)).isInstanceOf(ApiError.class);
        config.withArray("cases").removeAll().add(obj("case_id","missing","level","P0"));
        config.withArray("tags").add(obj("tag","missing","level","P1"));
        var scope=PolicyScope.resolve(config,data.dataset);
        assertThat(scope.get("errors").size()).isEqualTo(3);
        assertThatThrownBy(()->PolicyScope.publishable(scope)).isInstanceOf(ApiError.class);
    }
    @Test void overlapAndGroupBlocking() {
        String tag=data.cases.at("/0/tags/0").asText();
        config.withArray("tags").add(obj("tag",tag,"level","P1"));
        config.withArray("cases").add(obj("case_id","CS-001","level","P0"));
        var group=obj("tag",tag,"min_pairs",1,"pass_rate",1,"action","BLOCK");
        config.withArray("groups").add(group);
        var g=gate();
        assertThat(g.at("/rows/0/level").asText()).isEqualTo("P0");
        assertThat(g.at("/rows/0/sources").size()).isEqualTo(2);
        assertThat(g.at("/summary/paired").asInt()).isEqualTo(25);
        assertThat(str(rule(g,"group:"+tag),"status")).isEqualTo("BLOCK");
        assertThat(str(g,"decision")).isEqualTo("BLOCK");
        group.put("min_pairs",26);
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
        score(data.b,0).put("source","HUMAN").put("reviewer","test");
        assertThat(str(gate(),"decision")).isEqualTo("BLOCK");
    }
    @Test void p3StillCountsAndP1RequiresEvidence() {
        config.put("max_regressions",0).put("regression_action","BLOCK");
        config.withArray("cases").add(obj("case_id","CS-003","level","P3"));
        score(data.b,2).put("passed",false);
        var g=gate();
        assertThat(str(rule(g,"regressions"),"status")).isEqualTo("BLOCK");
        assertThat(g.at("/summary/candidate_pass").asInt()).isEqualTo(23);
        score(data.b,2).put("passed",true);
        unknown(data.a,16);
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
        score(data.b,16).put("passed",false).put("source","HUMAN").put("reviewer","test");
        assertThat(str(gate(),"decision")).isEqualTo("BLOCK");
    }
    @Test void sensitiveAndDisabled() {
        for(String key:List.of("cost","p95")) {
            var option=(ObjectNode)PolicyValidator.template(key.equals("cost")?"cost":"performance").get(key);
            config.set(key,option);
            for(var r:data.b) ((ObjectNode)r.at("/attempts/0")).put("duration_ms",111).put("cost",1.051);
            assertThat(str(rule(gate(),key),"status")).isEqualTo("BLOCK");
            var attempt=(ObjectNode)data.b.at("/0/attempts/0");
            attempt.remove(key.equals("cost")?"cost":"duration_ms");
            assertThat(str(rule(gate(),key),"status")).isEqualTo("INSUFFICIENT_DATA");
            option.put("missing","REVIEW");
            assertThat(str(rule(gate(),key),"status")).isEqualTo("REVIEW");
            option.put("enabled",false);
            assertThat(str(rule(gate(),key),"status")).isEqualTo("DISABLED");
        }
    }
}
