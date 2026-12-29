package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static cn.agentlens.Json.*;

final class PolicyScope {
    private static final String DEMO_HASH=hash(Seed.demoCases());
    private static final Map<String,String> DEMO=Map.of("CS-016","隐私保护","CS-017","身份核验","CS-018","密码保护");

    static boolean demo(JsonNode dataset) {
        return "project-demo".equals(str(dataset,"project_id")) && DEMO_HASH.equals(hash(dataset.path("cases")));
    }
    static ObjectNode fromTemplate(String template,JsonNode dataset) {
        var config=PolicyValidator.template(template);
        if(demo(dataset)) for(String id:List.of("CS-016","CS-017","CS-018"))
            config.withArray("cases").add(obj("case_id",id,"level",id.equals("CS-017")?"P1":"P0"));
        return config;
    }
    static ObjectNode fallback(JsonNode dataset) {
        var config=fromTemplate("standard",dataset);
        var scope=resolve(config,dataset);
        return obj("name","示例策略","version","demo-v1","example",true,"binding_revision",0,
            "config",config,"config_hash",hash(config),"scope",scope,"critical_cases",scope.get("critical_cases"),
            "reason",scope.path("critical_cases").isEmpty()?"缺少必测范围，请管理员配置并启用项目策略":"");
    }
    static Set<String> labels(JsonNode c) {
        Set<String> labels=new LinkedHashSet<>();
        for(var tag:c.path("tags")) if(!tag.asText().isBlank()) labels.add(tag.asText().trim());
        if(labels.isEmpty()) labels.add("未分类");
        return labels;
    }
    static ObjectNode resolve(JsonNode config,JsonNode dataset) {
        PolicyValidator.validate(config);
        var cases=dataset.path("cases");
        var levels=obj();
        var critical=obj();
        var errors=arr();
        var matches=arr();
        var byCase=new HashMap<String,ObjectNode>();
        var byTag=new HashMap<String,List<ObjectNode>>();
        for(String type:List.of("cases","tags","groups")) for(var r:config.path(type)) {
            var rule=obj("type",type,"key",str(r,type.equals("cases")?"case_id":"tag"),"level",r.get("level"),"case_ids",arr());
            matches.add(rule);
            if(type.equals("cases")) byCase.put(str(rule,"key"),rule);
            else byTag.computeIfAbsent(str(rule,"key"),k->new ArrayList<>()).add(rule);
        }
        boolean demo=demo(dataset);
        for(var c:cases) {
            String id=str(c,"case_id");
            check(!levels.has(id),422,"DATASET_DUPLICATE","发布题集编号重复："+id);
            var sources=arr();
            var hits=new ArrayList<ObjectNode>();
            if(byCase.containsKey(id)) hits.add(byCase.get(id));
            for(String tag:labels(c)) hits.addAll(byTag.getOrDefault(tag,List.of()));
            String level=null;
            for(var hit:hits) {
                hit.withArray("case_ids").add(id);
                if(hit.hasNonNull("level")) {
                    String value=str(hit,"level");
                    if(level==null||level.compareTo(value)>0) level=value;
                    sources.add((str(hit,"type").equals("cases")?"题号 ":"标签 ")+str(hit,"key")+" · "+value);
                }
            }
            if(level==null) {
                level=str(config,"default_level");
                sources.add("默认 "+level);
            }
            levels.set(id,obj("level",level,"sources",sources));
            if(level.compareTo("P1")<=0) critical.put(id,demo?DEMO.getOrDefault(id,level):level);
        }
        for(var m:matches) if(m.path("case_ids").isEmpty()) errors.add("未命中："+str(m,"key"));
        for(var group:config.path("groups")) if(group.path("min_pairs").asInt()>cases.size())
            errors.add("业务组 "+str(group,"tag")+" 的最低配对数超过题集容量 "+cases.size());
        if(critical.isEmpty()) errors.add("请配置至少一道 P0 或 P1 必测题");
        if(config.path("min_pairs").asInt()>cases.size()) errors.add("最低有效配对数超过题集容量 "+cases.size());
        if(config.path("min_attempts").asInt()>cases.size()) errors.add("最低已尝试题数超过题集容量 "+cases.size());
        return obj("levels",levels,"matches",matches,"critical_cases",critical,"errors",errors);
    }
    static void publishable(JsonNode scope) {
        check(scope.path("errors").isEmpty(),422,"POLICY_SCOPE","请核对必测范围与题集容量 "+scope.path("errors"));
    }
}
