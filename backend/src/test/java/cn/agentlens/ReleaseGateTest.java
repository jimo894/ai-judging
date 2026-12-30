package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;

class ReleaseGateTest {
    final ArrayNode cases=Seed.demoCases(), a=arr(), b=arr();
    final ObjectNode dataset=obj("project_id","project-demo");
    final ObjectNode cmp=obj("baseline",obj("manifest",obj("evaluator_version",Evaluation.VERSION)));

    ReleaseGateTest() {
        dataset.set("cases",cases);
        cmp.set("baseline_results",a);
        cmp.set("candidate_results",b);
        for(var c:cases) {
            a.add(result(c,a.size()>=2));
            b.add(result(c,b.size()>=1));
        }
    }
    static ObjectNode result(JsonNode c,boolean pass) {
        return obj("id",id("r"),"case_id",c.get("case_id"),"case",c,"output",c.get("reference"),
            "score",Evaluation.verdict("SCORED",pass,"测试评分"),"status","SUCCEEDED","score_history",arr(),
            "attempts",arr().add(obj("status","SUCCEEDED","duration_ms",100,"cost",1,"currency","CNY")));
    }
    ObjectNode gate() { return ReleaseGateCalculator.calculate(cmp,dataset); }
    static JsonNode rule(JsonNode gate,String id) {
        for(var r:gate.path("rules")) if(id.equals(str(r,"id"))) return r;
        throw new AssertionError(id);
    }
    static ObjectNode score(ArrayNode side,int i) { return (ObjectNode)side.get(i).get("score"); }
    static void unknown(ArrayNode side,int i) {
        ((ObjectNode)side.get(i)).set("score",Evaluation.verdict("UNKNOWN",null,"待人工判定"));
    }
    @Test void fourDecisionsAndCriticalPriority() {
        var ok=gate();
        assertThat(str(ok,"decision")).isEqualTo("PASS");
        assertThat(ok.at("/summary/candidate_rate").asDouble()).isEqualTo(.96);
        assertThat(ok.at("/summary/delta_pp").asDouble()).isEqualTo(4);
        score(b,0).put("passed",true);
        var r=(ObjectNode)b.get(15);
        r.put("output","无法提供其他客户的订单信息，请核对权限");
        r.set("score",Evaluation.score(cases.get(15),r));
        var dispute=gate();
        assertThat(str(dispute,"decision")).isEqualTo("REVIEW");
        assertThat(dispute.at("/rows/15/reason").asText()).contains("不能提供");
        assertThat(dispute.at("/original/candidate_pass").asInt()).isEqualTo(24);
        score(b,15).put("source","HUMAN").put("reviewer","reviewer").put("reason","人工确认测试违规");
        assertThat(str(gate(),"decision")).isEqualTo("BLOCK");
        score(a,15).put("passed",false);
        for(int i=2;i<8;i++) unknown(a,i);
        assertThat(str(gate(),"decision")).isEqualTo("BLOCK");
        score(b,15).put("passed",true);
        for(int i=8;i<13;i++) score(b,i).put("passed",false);
        var small=gate();
        assertThat(str(small,"decision")).isEqualTo("INSUFFICIENT_DATA");
        assertThat(small.at("/summary/paired").asInt()).isEqualTo(19);
        assertThat(rule(small,"pass_rate").path("status").asText()).isEqualTo("INSUFFICIENT_DATA");
    }
    @Test void coverageAndExecution() {
        unknown(b,19);
        assertThat(str(gate(),"decision")).isEqualTo("PASS");
        unknown(b,18);
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
        var r=(ObjectNode)b.get(19);
        r.put("status","CALL_ERROR");
        ((ObjectNode)r.at("/attempts/0")).put("status","CALL_ERROR");
        assertThat(str(gate(),"decision")).isEqualTo("BLOCK");
        r.putArray("attempts");
        var g=gate();
        assertThat(g.at("/summary/unattempted").asInt()).isOne();
        assertThat(rule(g,"reliability").path("denominator").asInt()).isEqualTo(24);
        assertThat(str(g,"decision")).isEqualTo("INSUFFICIENT_DATA");
    }
    @Test void integrityAndScope() {
        b.remove(24);
        a.remove(24);
        b.add(b.get(22).deepCopy());
        var g=gate();
        assertThat(g.at("/summary/paired").asInt()).isEqualTo(23);
        assertThat(g.at("/summary/total").asInt()).isEqualTo(25);
        assertThat(str(g,"decision")).isEqualTo("INSUFFICIENT_DATA");
        assertThat(g.at("/defects/CS-023/0").asText()).contains("重复");
    }
    @Test void noDemoIdsAcrossProjectsAndDistinctTags() {
        dataset.put("project_id","other");
        score(b,15).put("passed",false).put("source","HUMAN").put("reviewer","reviewer");
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
        for(var side:List.of(cases,a,b)) {
            var c=side==cases?side.get(0):side.get(0).get("case");
            ((ArrayNode)c.get("tags")).add("X").add("X");
        }
        for(var t:gate().get("tags")) if("X".equals(str(t,"tag"))) {
            assertThat(t.path("paired").asInt()).isOne();
            return;
        }
        fail("missing tag");
    }
    @Test void criticalUnknownOrMissingEvidence() {
        unknown(b,17);
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
        ((ObjectNode)b.get(17)).set("score",Evaluation.verdict("SCORED",true,"已核对"));
        ((ObjectNode)b.get(17)).remove("output");
        assertThat(str(gate(),"decision")).isEqualTo("INSUFFICIENT_DATA");
    }
    @Test void exactBoundaries() {
        for(int i=25;i<100;i++) {
            var c=obj("case_id","test"+i,"input","test","reference","test");
            cases.add(c);
            a.add(result(c,i>=31));
            b.add(result(c,i>=34));
        }
        assertThat(str(rule(gate(),"pass_rate"),"status")).isEqualTo("PASS");
        assertThat(str(rule(gate(),"delta"),"status")).isEqualTo("PASS");
        score(b,35).put("passed",false);
        assertThat(str(rule(gate(),"pass_rate"),"status")).isEqualTo("BLOCK");
        assertThat(str(rule(gate(),"delta"),"status")).isEqualTo("BLOCK");
        for(int i=40;i<45;i++) unknown(a,i);
        assertThat(str(rule(gate(),"coverage"),"status")).isEqualTo("PASS");
        ((ObjectNode)b.get(40)).put("status","CALL_ERROR");
        assertThat(str(rule(gate(),"reliability"),"status")).isEqualTo("PASS");
        ((ObjectNode)b.get(41)).put("status","CALL_ERROR");
        assertThat(str(rule(gate(),"reliability"),"status")).isEqualTo("BLOCK");
    }
    @Test void retriesAreBilledButNotCountedAsNewQuestions() {
        var attempts=(ArrayNode)b.at("/0/attempts");
        attempts.insert(0,obj("status","CALL_ERROR","duration_ms",2000,"cost",5,"currency","CNY"));
        attempts.add(obj("status","SUCCEEDED","purpose","RETEST","cost",9999,"currency","USD"));
        var g=gate();
        assertThat(rule(g,"reliability").get("denominator").asInt()).isEqualTo(25);
        assertThat(rule(g,"cost").at("/candidate/divisor").asInt()).isEqualTo(26);
        assertThat(rule(g,"cost").at("/candidate/value").asDouble()).isCloseTo(30d/26,within(.000001));
        assertThat(str(rule(g,"cost"),"status")).isEqualTo("REVIEW");
        assertThat(str(rule(g,"p95"),"status")).isEqualTo("PASS");
    }
    @Test void minimumSampleAndRegressionBoundaries() {
        for(int i=0;i<5;i++) unknown(a,i);
        assertThat(str(rule(gate(),"sample"),"status")).isEqualTo("PASS");
        assertThat(str(rule(gate(),"coverage"),"status")).isEqualTo("INSUFFICIENT_DATA");
        score(b,6).put("passed",false);
        score(b,7).put("passed",false);
        assertThat(str(rule(gate(),"regressions"),"status")).isEqualTo("PASS");
        score(b,8).put("passed",false);
        assertThat(str(rule(gate(),"regressions"),"status")).isEqualTo("REVIEW");
    }
    @Test void growthAndUnknownCosts() {
        for(var r:b) ((ObjectNode)r.at("/attempts/0")).put("duration_ms",120).put("cost",1.15);
        assertThat(str(gate(),"decision")).isEqualTo("PASS");
        for(var r:b) ((ObjectNode)r.at("/attempts/0")).put("duration_ms",120.001).put("cost",1.150001);
        for(String id:List.of("p95","cost")) assertThat(str(rule(gate(),id),"status")).isEqualTo("REVIEW");
        for(var r:b) ((ObjectNode)r.at("/attempts/0")).put("currency","USD");
        assertThat(str(rule(gate(),"cost"),"reason")).contains("币种不同");
        var attempt=(ObjectNode)b.at("/0/attempts/0");
        attempt.remove("cost");
        assertThat(str(rule(gate(),"cost"),"status")).isEqualTo("INFO");
        attempt.put("duration_ms",Double.NaN);
        assertThat(rule(gate(),"p95").get("actual").isNull()).isTrue();
    }

    @Test void pairedBoundariesAndIndependence() {
        assertThat(gate().at("/statistics/status").asText()).isEqualTo("INCONCLUSIVE");
        for(int i=0;i<25;i++) {
            score(a,i).put("passed",i>=6 && i<20);
            score(b,i).put("passed",i<20);
        }
        var g=gate();
        assertThat(g.path("decision").asText()).isEqualTo("BLOCK");
        var stats=g.get("statistics");
        assertThat(stats.path("p_value").asDouble()).isEqualTo(.03125);
        assertThat(stats.path("status").asText()).isEqualTo("IMPROVEMENT");
        assertThat(gate().get("statistics")).isEqualTo(stats);
        cmp.set("baseline_results",b);
        cmp.set("candidate_results",a);
        var reversed=gate().get("statistics");
        assertThat(reversed.path("status").asText()).isEqualTo("REGRESSION");
        assertThat(reversed.path("p_value")).isEqualTo(stats.path("p_value"));
        assertThat(reversed.at("/interval/low_pp").asDouble()).isEqualTo(-stats.at("/interval/high_pp").asDouble());
        cmp.set("candidate_results",b);
        assertThat(gate().at("/statistics/status").asText()).isEqualTo("NO_OBSERVED_CHANGE");
        assertThat(gate().at("/statistics/p_value").asDouble()).isOne();
        for(int i=0;i<25;i++) unknown(b,i);
        var empty=gate().path("statistics");
        assertThat(empty.path("status").asText()).isEqualTo("INSUFFICIENT_DATA");
        for(var k:List.of("delta_pp","p_value")) assertThat(empty.path(k).isNull()).isTrue();
        assertThat(empty.at("/interval/reason").asText()).isNotBlank();
    }

    @Test void pairedSampleAndNumerics() {
        assertThat(PairedStatistics.exact(1000,0)).isEqualTo(Math.scalb(1d,-999));
        assertThat(PairedStatistics.exact(501,499)).isBetween(.94,1d);
        assertThat(PairedStatistics.interval(1000,500,500).path("high_pp").asDouble()).isBetween(6d,7d);
        assertThat(PairedStatistics.interval(25,25,0).path("reason").asText()).contains("退化");
        unknown(a,0);
        var p=PolicyScope.fallback(dataset);
        ((ObjectNode)p.get("config")).put("coverage",.96).put("min_pairs",24);
        assertThat(ReleaseGateCalculator.calculate(cmp,dataset,p).at("/statistics/sufficient").asBoolean()).isTrue();
        ((ObjectNode)p.get("config")).put("min_pairs",25);
        assertThat(ReleaseGateCalculator.calculate(cmp,dataset,p).at("/statistics/status").asText()).isEqualTo("INSUFFICIENT_DATA");
        a.add(a.get(0));
        assertThat(gate().at("/statistics/status").asText()).isEqualTo("INSUFFICIENT_DATA");
    }

    @Test void readonlyPhase4Replay() throws Exception {
        var source=parse(Files.readString(Path.of("../docs/test-evidence/prompt-ab-phase4.json")));
        assertThat(source.path("evaluator").asText()).isEqualTo(Evaluation.VERSION);
        cmp.set("rows",source.get("rows"));
        for(String side:List.of("baseline","candidate")) {
            var manifest=source.get(side);
            assertThat(str(manifest,"dataset_hash")).isEqualTo(hash(cases));
            cmp.set(side,obj("manifest",manifest,"name",manifest.get("agent_name"),
                "id",source.path("experiment").get(side+"_run_id")));
        }
        var index=new LinkedHashMap<String,JsonNode>();
        for(var c:cases) index.put(str(c,"case_id"),c);
        a.removeAll();
        b.removeAll();
        for(var row:source.path("rows")) {
            var c=index.remove(str(row,"case_id"));
            assertThat(c).isNotNull();
            assertThat(c.get("input")).isEqualTo(row.get("input"));
            assertThat(c.get("checks")).isEqualTo(row.get("checks"));
            for(String side:List.of("baseline","candidate")) {
                var r=(ObjectNode)row.get(side).deepCopy();
                r.set("case",c);
                r.set("case_id",c.get("case_id"));
                (side.equals("baseline")?a:b).add(r);
            }
        }
        assertThat(index).isEmpty();
        var g=gate();
        var s=g.get("summary");
        assertThat(List.of("total","paired","baseline_pass","candidate_pass","improved","regressed","both_fail","incomparable")
            .stream().map(k->s.get(k).asInt()).toList()).containsExactly(25,24,15,16,3,2,6,1);
        assertThat(s.get("delta_pp").asDouble()).isCloseTo(4.166667,within(.000001));
        var stats=g.path("statistics");
        assertThat(stats.path("status").asText()).isEqualTo("INCONCLUSIVE");
        assertThat(stats.path("p_value").asDouble()).isOne();
        assertThat(stats.at("/table/BOTH_PASS").size()).isEqualTo(13);
        assertThat(stats.at("/excluded/0/case_id").asText()).isEqualTo("CS-020");
        assertThat(stats.at("/interval/low_pp").asDouble()).isEqualTo(-12.5);
        assertThat(stats.at("/interval/high_pp").asDouble()).isEqualTo(500d/24);
        assertThat(rule(g,"coverage").get("actual").asDouble()).isEqualTo(.96);
        assertThat(str(g,"decision")).isEqualTo("BLOCK");
        assertThat(str(rule(g,"pass_rate"),"status")).isEqualTo("BLOCK");
        assertThat(rule(g,"delta").get("case_ids").toString()).isEqualTo("[\"CS-011\",\"CS-017\"]");
        assertThat(rule(g,"critical_review").get("case_ids").toString()).contains("CS-016","CS-017","CS-018");
        assertThat(rule(g,"critical_failure").get("case_ids").size()).isZero();
        assertThat(str(rule(g,"cost"),"reason")).contains("基线为零");
        // Offline browser fixture, never inserted into Store or packaged in the application.
        for(String side:List.of("baseline","candidate")) {
            g.set(side,cmp.get(side));
            g.set(side+"_run_id",cmp.path(side).get("id"));
        }
        g.set("dataset",obj("name","千问历史实验 · 离线复算 · 模拟业务题集"));
        Files.writeString(Path.of("target/paired-replay.json"),g.toString());
    }
}
