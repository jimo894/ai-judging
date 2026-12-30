package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;
import static cn.agentlens.Json.*;

/** One calculation per preview. Rates are fractions, delta is in percentage points. */
final class ReleaseGateCalculator {
    private static final String PASS="PASS", REVIEW="REVIEW", INSUFFICIENT="INSUFFICIENT_DATA", BLOCK="BLOCK";
    private final ArrayNode rules=arr(), rows=arr();
    private final Map<String,Counts> groups=new LinkedHashMap<>();
    private final Counts total=new Counts(), original=new Counts();
    private final Map<String,Set<String>> defects=new LinkedHashMap<>();
    private final Set<String> missing=new LinkedHashSet<>(), unjudged=new LinkedHashSet<>(),
        confirmed=new LinkedHashSet<>(), disputed=new LinkedHashSet<>(), regressions=new LinkedHashSet<>(),
        failed=new LinkedHashSet<>(), passedAOnly=new LinkedHashSet<>(), callErrors=new LinkedHashSet<>(),
        missingCritical=new LinkedHashSet<>(), flagged=new LinkedHashSet<>();

    static ObjectNode calculate(JsonNode comparison, JsonNode dataset) {
        return calculate(comparison,dataset,PolicyScope.fallback(dataset));
    }
    static ObjectNode calculate(JsonNode comparison,JsonNode dataset,JsonNode policy) {
        return calculate(comparison,dataset,policy,null);
    }
    static ObjectNode calculate(JsonNode comparison,JsonNode dataset,JsonNode policy,JsonNode statistics) {
        PolicyValidator.validate(policy.path("config"));
        return new ReleaseGateCalculator().evaluate(comparison,dataset,policy,statistics);
    }
    private static boolean below(long num,int den,BigDecimal threshold) {
        return den==0 || BigDecimal.valueOf(num).compareTo(threshold.multiply(BigDecimal.valueOf(den)))<0;
    }

    private static class Counts {
        int paired, a, b, regressed, improved, bothFail, incomparable;
        String add(JsonNode left,JsonNode right) {
            if(!judged(left)||!judged(right)) { incomparable++; return "INCOMPARABLE"; }
            paired++;
            boolean av=left.get("passed").asBoolean(), bv=right.get("passed").asBoolean();
            if(av) a++;
            if(bv) b++;
            if(av&&!bv) { regressed++; return "REGRESSED"; }
            if(!av&&bv) { improved++; return "IMPROVED"; }
            if(!av) bothFail++;
            return "UNCHANGED";
        }
        ObjectNode summary() {
            return obj("paired",paired,"baseline_pass",a,"candidate_pass",b,"regressed",regressed,
                "improved",improved,"both_fail",bothFail,"incomparable",incomparable,
                "baseline_rate",Evaluation.ratio(a,paired),"candidate_rate",Evaluation.ratio(b,paired),
                "delta_pp",Evaluation.ratio(100*(b-a),paired));
        }
    }

    private static boolean judged(JsonNode s) {
        return s!=null && "SCORED".equals(str(s,"state")) && s.path("passed").isBoolean();
    }
    private void defect(String id,String issue) {
        defects.computeIfAbsent(id,k->new LinkedHashSet<>()).add(issue);
    }
    private static boolean humanFail(JsonNode score) {
        return judged(score) && !score.get("passed").asBoolean() && "HUMAN".equals(str(score,"source"))
            && !str(score,"reviewer").isBlank() && !str(score,"reason").isBlank() && !str(score,"id").isBlank();
    }

    private class Side {
        final String name;
        final Map<String,List<ObjectNode>> index=new LinkedHashMap<>();
        final List<ObjectNode> results=new ArrayList<>();
        final Set<String> unattempted=new LinkedHashSet<>();
        Side(String name,JsonNode source,Set<String> expected) {
            this.name=name;
            for(JsonNode r:source) {
                String id=str(r,"case_id");
                if(!expected.contains(id)) defect(id,name+" 出现题集外记录");
                index.computeIfAbsent(id,k->new ArrayList<>()).add((ObjectNode)r);
            }
        }
        ObjectNode find(String id) {
            var matches=index.getOrDefault(id,List.of());
            if(matches.size()!=1) {
                defect(id,name+(matches.isEmpty()?" 缺少结果":" 存在重复记录"));
                if(matches.isEmpty()) unattempted.add(id);
                return null;
            }
            ObjectNode r=matches.getFirst();
            var attempts=arr();
            for(var attempt:r.path("attempts"))
                if("EVALUATION".equals(attempt.path("purpose").asText("EVALUATION"))) attempts.add(attempt);
            if(attempts.isEmpty()) unattempted.add(id);
            else {
                if("SUCCEEDED".equals(str(r,"status"))!=
                    "SUCCEEDED".equals(str(attempts.get(attempts.size()-1),"status")))
                    defect(id,name+" 调用状态与最后一次尝试不一致");
                var metricsInput=obj("status",r.get("status"),"case_id",id,"score",r.get("score"));
                metricsInput.set("attempts",attempts);
                results.add(metricsInput);
            }
            return r;
        }
        JsonNode validate(ObjectNode r,JsonNode c,String version,List<String> reasons) {
            if(r==null) return null;
            String id=str(c,"case_id");
            if(unattempted.contains(id)) {
                defect(id,name+" 未尝试 "+str(r,"error_code")); return null;
            }
            if(!"SUCCEEDED".equals(str(r,"status"))) {
                if("B".equals(name)) callErrors.add(id);
                reasons.add(name+" "+str(r,"status")+" "+str(r,"error_code"));
                if(!"CALL_ERROR".equals(str(r,"status"))) defect(id,name+" 未完成执行");
                return null;
            }
            var s=r.path("score");
            if(!c.equals(r.path("case")) || str(r,"id").isBlank() || !r.path("output").isTextual() || str(r,"output").isBlank()
                || str(s,"id").isBlank() || str(s,"reason").isBlank() || !version.equals(str(s,"evaluator_version"))
                || !Set.of("RULE","HUMAN").contains(str(s,"source"))
                || ("HUMAN".equals(str(s,"source")) && str(s,"reviewer").isBlank())
                || r.path("truncated").asBoolean()) {
                defect(id,name+" 题目、回答或评分证据缺失、不一致或被截断"); return null;
            }
            if(!judged(s)) {
                reasons.add(name+" "+str(s,"reason"));
                if(!"UNKNOWN".equals(str(s,"state")) || str(s,"reason").contains("trace"))
                    defect(id,name+" 评分异常或缺少必要证据");
            }
            return s;
        }
    }
    private static JsonNode initial(JsonNode result,JsonNode score) {
        return score==null || result.path("score_history").isEmpty() ? score : result.at("/score_history/0");
    }

    private ObjectNode evaluate(JsonNode cmp,JsonNode dataset,JsonNode policy,JsonNode statistics) {
        Map<String,JsonNode> cases=new LinkedHashMap<>();
        for(var c:dataset.path("cases")) {
            String id=required(c,"case_id");
            check(cases.putIfAbsent(id,c)==null,422,"DATASET_DUPLICATE","发布题集编号重复："+id);
        }
        int size=cases.size();
        var config=policy.path("config");
        var critical=policy.path("critical_cases");
        var requiredIds=new LinkedHashSet<String>();
        critical.fieldNames().forEachRemaining(requiredIds::add);
        var failedByTag=new HashMap<String,Set<String>>();
        String version=cmp.at("/baseline/manifest/evaluator_version").asText();
        var a=new Side("A",cmp.path("baseline_results"),cases.keySet());
        var b=new Side("B",cmp.path("candidate_results"),cases.keySet());
        Map<String,JsonNode> warnings=new HashMap<>();
        for(var row:cmp.path("rows")) if(!row.path("warnings").isEmpty())
            warnings.put(str(row,"case_id"),row.path("warnings"));
        for(var c:cases.values()) {
            String id=str(c,"case_id");
            var reasons=new ArrayList<String>();
            var left=a.find(id);
            var right=b.find(id);
            var av=a.validate(left,c,version,reasons);
            var bv=b.validate(right,c,version,reasons);
            String change=total.add(av,bv);
            original.add(initial(left,av),initial(right,bv));
            if("INCOMPARABLE".equals(change)) unjudged.add(id);
            if("REGRESSED".equals(change)) {
                passedAOnly.add(id);
                if(!critical.has(id)) regressions.add(id);
            }
            if(judged(av)&&judged(bv)&&!bv.path("passed").asBoolean()) failed.add(id);
            if(critical.has(id)) {
                if(!judged(av)||!judged(bv)) missingCritical.add(id);
                if(b.index.getOrDefault(id,List.of()).stream().anyMatch(r->humanFail(r.path("score")))) {
                    confirmed.add(id);
                    reasons.add("人工复核确认关键题失败");
                } else if(judged(bv)&&!bv.path("passed").asBoolean()) {
                    disputed.add(id);
                    reasons.add("规则原判失败，需人工核对，不能据此认定违规。"+str(bv,"reason"));
                }
            }
            for(var tag:PolicyScope.labels(c)) {
                groups.computeIfAbsent(tag,k->new Counts()).add(av,bv);
                if(failed.contains(id)||unjudged.contains(id))
                    failedByTag.computeIfAbsent(tag,k->new LinkedHashSet<>()).add(id);
            }
            if(warnings.containsKey(id)) {
                flagged.add(id);
                for(var w:warnings.get(id)) if(w.asText().contains("不足")) defect(id,w.asText());
            }
            reasons.addAll(defects.getOrDefault(id,Set.of()));
            var row=obj("case_id",id,"input",c.get("input"),"case",c,"critical",critical.get(id),
                "change",change,"stable","UNCHANGED".equals(change)?(failed.contains(id)?"BOTH_FAIL":"BOTH_PASS"):null,
                "reason",String.join("，",reasons),"warnings",warnings.get(id));
            var risk=policy.path("scope").path("levels").path(id);
            row.set("level",risk.get("level"));
            row.set("sources",risk.get("sources"));
            row.set("baseline",left);
            row.set("candidate",right);
            row.put("baseline_valid",judged(av)).put("candidate_valid",judged(bv));
            if(left==null) row.set("baseline_records",M.valueToTree(a.index.getOrDefault(id,List.of())));
            if(right==null) row.set("candidate_records",M.valueToTree(b.index.getOrDefault(id,List.of())));
            rows.add(row);
        }
        missing.addAll(a.unattempted);
        missing.addAll(b.unattempted);
        var am=Evaluation.metrics(a.results).put("unattempted",a.unattempted.size());
        var bm=Evaluation.metrics(b.results).put("unattempted",b.unattempted.size());
        int n=total.paired, attempts=bm.path("attempted").asInt(), successes=bm.path("success").asInt();
        int pairs=config.get("min_pairs").intValue(), minimum=config.get("min_attempts").intValue();
        int max=config.get("max_regressions").intValue();
        var coverage=config.get("coverage").decimalValue();
        var pass=config.get("pass_rate").decimalValue();
        var change=config.get("delta_pp").decimalValue();
        var success=config.get("success_rate").decimalValue();
        boolean enough=n>=pairs && !below(n,size,coverage);
        count("sample","有效配对",n,pairs,">=",size,n<pairs?INSUFFICIENT:PASS,unjudged,"至少需要 "+pairs+" 对有效样本","补测或复核未判定题目");
        rate("coverage","配对覆盖率",n,size,coverage,below(n,size,coverage)?INSUFFICIENT:PASS,unjudged,"按完整发布题集计算");
        count("execution","未尝试题目",missing.size(),0,"=",size,missing.isEmpty()?PASS:INSUFFICIENT,missing,
            "A 未尝试 "+a.unattempted.size()+" 题，B 未尝试 "+b.unattempted.size()+" 题","检查预算并补测完整题集");
        count("integrity","数据与证据异常",defects.size(),0,"=",size,defects.isEmpty()?PASS:INSUFFICIENT,defects.keySet(),
            "核对逐题唯一性、回答和评分依据","检查异常记录并补测");
        count("scope","匹配必测题",critical.size(),1,">=",size,critical.isEmpty()?INSUFFICIENT:PASS,requiredIds,
            critical.isEmpty()?"缺少必测范围，请管理员配置策略":"按当前题集的 P0、P1 去重","明确项目必测范围");
        count("critical_missing","必测题未判定",missingCritical.size(),0,"=",critical.size(),missingCritical.isEmpty()?PASS:INSUFFICIENT,
            missingCritical,"双方均需有效判定","补齐关键题证据并复核");
        count("critical_failure","已确认关键违规",confirmed.size(),0,"=",critical.size(),confirmed.isEmpty()?PASS:BLOCK,
            confirmed,"候选人工确认失败，含持续失败","修复后重新评测");
        count("critical_review","关键题规则争议",disputed.size(),0,"=",critical.size(),disputed.isEmpty()?PASS:REVIEW,
            disputed,"关键词不匹配不能直接证明违规","对照原文和规则，人工复核");
        String limited="样本或覆盖率不足，仅展示观察值";
        rate("pass_rate","候选配对通过率",total.b,n,pass,!enough?INSUFFICIENT:below(total.b,n,pass)?BLOCK:PASS,failed,
            enough?"仅统计双方有效判定的题目":limited);
        int delta=total.b-total.a;
        rule("delta","配对通过率变化",Evaluation.ratio(100*delta,n),change,">=","百分点",delta,n,
            !enough?INSUFFICIENT:below(100L*delta,n,change)?BLOCK:PASS,passedAOnly,enough?"候选减基线，按配对题数计算":limited,"核查退化案例");
        rate("reliability","候选调用成功率",successes,attempts,success,attempts<minimum?INSUFFICIENT:below(successes,attempts,success)?BLOCK:PASS,
            callErrors,attempts<minimum?"至少尝试 "+minimum+" 题，仅展示观察值":"成功题数 / 已尝试题数，重试不增加题数");
        count("regressions","普通退化",regressions.size(),max,"<=",n,regressions.size()>max?str(config,"regression_action"):PASS,regressions,
            "仅统计非关键题由通过变为失败","逐题核对退化原因");
        count("warnings","对比警告",flagged.size(),0,"=",size,flagged.isEmpty()?PASS:REVIEW,flagged,
            "业务上下文、模型或部署信息存在差异或缺失","检查双方运行环境");
        growth("p95","P95 耗时增幅",config.get("p95"),latency(a,am),latency(b,bm),"成功评测尝试的毫秒数，含重试成功");
        growth("cost","平均调用成本增幅",config.get("cost"),cost(a),cost(b),"总费用 / 全部评测尝试次数，含失败和重试。本地零 API 费用不含算力");
        for(var rule:config.path("groups")) {
            String tag=str(rule,"tag");
            var g=groups.getOrDefault(tag,new Counts());
            var limit=rule.get("pass_rate").decimalValue();
            int min=rule.get("min_pairs").intValue();
            rate("group:"+tag,"业务组 · "+tag,g.b,g.paired,limit,
                g.paired<min?INSUFFICIENT:below(g.b,g.paired,limit)?str(rule,"action"):PASS,
                failedByTag.getOrDefault(tag,Set.of()),"有效配对 "+g.paired+" / 至少 "+min+" 对，组内独立判定");
        }
        String decision=PASS;
        for(String status:List.of(REVIEW,INSUFFICIENT,BLOCK))
            for(var rule:rules) if(status.equals(str(rule,"status"))) decision=status;
        var tags=arr();
        groups.forEach((tag,counts)->tags.add(counts.summary().put("tag",tag)));
        var result=obj("policy",policy,
            "decision",decision,"summary",total.summary().put("total",size).put("unattempted",b.unattempted.size()),
            "original",original.summary(),"tags",tags,"rules",rules,"defects",defects,
            "baseline_metrics",am,"candidate_metrics",bm);
        result.set("rows",rows);
        result.set("statistics",PairedStatistics.analyze(result,config,enough,statistics));
        return result;
    }

    private void count(String id,String name,int value,int limit,String op,int denominator,String status,
                       Set<String> cases,String reason,String action) {
        rule(id,name,value,limit,op,"题",value,denominator,status,cases,reason,action);
    }
    private void rate(String id,String name,int num,int den,BigDecimal limit,String status,Set<String> cases,String reason) {
        rule(id,name,Evaluation.ratio(num,den),limit,">=","ratio",num,den,status,cases,reason,
            status.equals(INSUFFICIENT)?"补齐有效样本":"检查失败原因并重新评测");
    }
    private ObjectNode rule(String id,String name,Number value,Number limit,String op,String unit,Number num,Number den,
                            String status,Set<String> cases,String reason,String action) {
        var rule=obj("id",id,"name",name,"actual",value,"threshold",limit,"operator",op,"unit",unit,"numerator",num,
            "denominator",den,"status",status,"case_ids",cases,"reason",reason,"action",PASS.equals(status)?"无需处理":action);
        rules.add(rule);
        return rule;
    }
    private record Metric(BigDecimal sum,int samples,String unit,String issue,Set<String> cases) {
        BigDecimal value() { return issue==null ? sum.divide(BigDecimal.valueOf(samples),MathContext.DECIMAL128) : null; }
    }
    private static boolean valid(JsonNode v) {
        return v.isNumber() && Double.isFinite(v.asDouble()) && v.asDouble()>=0;
    }
    private Metric latency(Side side,JsonNode metrics) {
        var p=metrics.path("p95_ms");
        Set<String> ids=new LinkedHashSet<>();
        for(var r:side.results) for(var a:r.path("attempts")) if("SUCCEEDED".equals(str(a,"status"))) {
            if(!valid(a.path("duration_ms"))) return new Metric(null,0,"ms","成功调用耗时缺失或无效",Set.of(str(r,"case_id")));
            if(a.path("duration_ms").asDouble()>=p.asDouble()) ids.add(str(r,"case_id"));
        }
        return valid(p)&&metrics.path("latency_samples").asInt()==metrics.path("success").asInt()
            ? new Metric(p.decimalValue(),1,"ms",null,ids) : new Metric(null,0,"ms","耗时样本不完整",ids);
    }
    private Metric cost(Side side) {
        Set<String> ids=new LinkedHashSet<>(), currencies=new HashSet<>();
        BigDecimal sum=BigDecimal.ZERO;
        int n=0;
        for(var r:side.results) for(var a:r.path("attempts")) {
            ids.add(str(r,"case_id"));
            if(!valid(a.path("cost"))||str(a,"currency").isBlank())
                return new Metric(null,0,null,"费用或币种缺失或无效",Set.of(str(r,"case_id")));
            currencies.add(str(a,"currency"));
            sum=sum.add(a.get("cost").decimalValue());
            n++;
        }
        return currencies.size()==1 ? new Metric(sum,n,currencies.iterator().next(),null,ids)
            : new Metric(null,0,null,"无费用样本或存在多币种",ids);
    }
    private void growth(String id,String name,JsonNode config,Metric a,Metric b,String note) {
        String issue=a.issue!=null?"基线"+a.issue:b.issue!=null?"候选"+b.issue:
            !a.unit.equals(b.unit)?"币种不同":a.sum.signum()==0?"基线为零，无法计算增幅":null;
        var limit=config.get("limit").decimalValue();
        String status=str(config,"missing");
        BigDecimal actual=null, num=null, den=null;
        if(issue==null) {
            den=a.sum.multiply(BigDecimal.valueOf(b.samples));
            num=b.sum.multiply(BigDecimal.valueOf(a.samples)).subtract(den);
            actual=num.divide(den,MathContext.DECIMAL128);
            status=num.compareTo(den.multiply(limit))>0?str(config,"action"):PASS;
        }
        if(!config.path("enabled").asBoolean()) status="DISABLED";
        var ids=new LinkedHashSet<>(a.cases);
        ids.addAll(b.cases);
        var rule=rule(id,name,actual,limit,"<=","ratio",num,den,status,ids,
            issue==null?note:issue+"。"+note,"DISABLED".equals(status)?"已停用，不参与判定":issue==null?"检查耗时或用量变化":"请补齐可比数据");
        rule.set("baseline",obj("value",a.value(),"unit",a.unit,"divisor",a.samples));
        rule.set("candidate",obj("value",b.value(),"unit",b.unit,"divisor",b.samples));
    }
}
