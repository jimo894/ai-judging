package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.math.BigDecimal;
import java.util.*;
import static cn.agentlens.Json.*;

/** All ratios are fractions except delta_pp. The same schema applies to templates and saved snapshots. */
final class PolicyValidator {
    private static final Set<String> ACTIONS=Set.of("REVIEW","BLOCK");
    private static final Set<String> LEVELS=Set.of("P0","P1","P2","P3");
    private static final Map<String,String> TEMPLATES=new LinkedHashMap<>();
    static {
        TEMPLATES.put("standard","标准");
        TEMPLATES.put("strict","严格");
        TEMPLATES.put("service","客服");
        TEMPLATES.put("cost","成本敏感");
        TEMPLATES.put("performance","性能敏感");
    }
    static ArrayNode templates() {
        var out=arr();
        TEMPLATES.forEach((id,name)->out.add(obj("id",id,"name",name,"example",true,"config",template(id),
            "hint",id.equals("service")?"请按实际业务选择隐私、身份核验、订单等必测题":"示例配置，请核对业务要求")));
        return out;
    }
    private static ObjectNode growth(double limit,boolean strict) {
        return obj("enabled",true,"limit",limit,"action",strict?"BLOCK":"REVIEW","missing",strict?"INSUFFICIENT_DATA":"INFO");
    }
    static ObjectNode template(String id) {
        valid(TEMPLATES.containsKey(id),"未知模板");
        boolean strict=id.equals("strict"), cost=id.equals("cost"), perf=id.equals("performance");
        return obj("min_pairs",20,"coverage",.95,"pass_rate",strict?.98:.90,"delta_pp",-2,
            "min_attempts",20,"success_rate",.99,"max_regressions",strict?0:2,"regression_action","REVIEW",
            "p95",growth(perf?.10:.20,perf),"cost",growth(cost?.05:.15,cost),
            "default_level","P2","cases",arr(),"tags",arr(),"groups",arr());
    }
    static void valid(boolean ok,String message) { check(ok,400,"POLICY_INVALID",message); }
    static void fields(JsonNode n,String... keys) {
        valid(n.isObject(),"请提供策略对象");
        var allow=Set.of(keys);
        n.fieldNames().forEachRemaining(k->valid(allow.contains(k),"未知字段 "+k));
    }
    static int integer(JsonNode c,String k,int min) {
        var n=c.path(k);
        valid(n.isIntegralNumber()&&n.canConvertToInt()&&n.intValue()>=min,k+" 应为不小于 "+min+" 的整数");
        return n.intValue();
    }
    private static void number(JsonNode c,String k,int min,Integer max,boolean positive,int precision) {
        var n=c.path(k);
        valid(n.isNumber()&&Double.isFinite(n.asDouble()),k+" 需要有效数字");
        var v=n.decimalValue().stripTrailingZeros();
        valid(v.scale()<=precision && v.compareTo(BigDecimal.valueOf(min))>=0 && (!positive||v.signum()>0)
            && (max==null||v.compareTo(BigDecimal.valueOf(max))<=0),k+" 超出范围或精度");
    }
    static void validate(JsonNode c) {
        fields(c,"min_pairs","coverage","pass_rate","delta_pp","min_attempts","success_rate","max_regressions",
            "regression_action","p95","cost","default_level","cases","tags","groups");
        integer(c,"min_pairs",1);
        integer(c,"min_attempts",1);
        integer(c,"max_regressions",0);
        number(c,"coverage",0,1,true,4);
        number(c,"success_rate",0,1,true,4);
        number(c,"pass_rate",0,1,false,4);
        number(c,"delta_pp",-100,100,false,2);
        valid(LEVELS.contains(str(c,"default_level")),"默认等级无效");
        valid(ACTIONS.contains(str(c,"regression_action")),"退化动作无效");
        for(String key:List.of("cost","p95")) {
            var g=c.path(key);
            fields(g,"enabled","limit","action","missing");
            number(g,"limit",0,null,false,4);
            valid(g.path("enabled").isBoolean() && ACTIONS.contains(str(g,"action"))
                && Set.of("INFO","REVIEW","INSUFFICIENT_DATA").contains(str(g,"missing")),key+" 动作或开关无效");
        }
        for(String key:List.of("cases","tags","groups")) {
            valid(c.path(key).isArray(),key+" 需要规则列表");
            var seen=new HashSet<String>();
            for(var r:c.path(key)) {
                String field=key.equals("cases")?"case_id":"tag";
                String match=str(r,field);
                valid(r.path(field).isTextual()&&!match.isBlank()&&seen.add(match),"空白或重复规则 "+match);
                if(key.equals("groups")) {
                    fields(r,"tag","min_pairs","pass_rate","action");
                    integer(r,"min_pairs",1);
                    number(r,"pass_rate",0,1,false,4);
                    valid(ACTIONS.contains(str(r,"action")),"业务组动作无效");
                } else {
                    fields(r,field,"level");
                    valid(LEVELS.contains(str(r,"level")),"风险等级无效");
                }
            }
        }
    }
}
