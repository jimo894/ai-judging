package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.function.Supplier;
import static cn.agentlens.Json.*;
import static cn.agentlens.PolicyValidator.*;

@Service
public class ReleasePolicyService {
    static final String FAMILY="release_policy", DRAFT="policy_draft", VERSION="policy_version", BINDING="policy_binding";
    private final Platform platform;
    private final Store store;
    private final TransactionTemplate tx;

    public ReleasePolicyService(Platform platform,TransactionTemplate tx) {
        this.platform=platform;
        store=platform.store;
        this.tx=tx;
    }
    private ObjectNode dataset(String project,String id) {
        var d=store.get(id,"dataset");
        check(project.equals(str(d,"project_id")),403,"PROJECT_ACCESS","题集不属于该项目");
        check("PUBLISHED".equals(str(d,"status")) && d.path("cases").isArray() && !d.path("cases").isEmpty()
            && str(d,"content_hash").equals(hash(d.get("cases"))),422,"POLICY_DATASET","请核对题集发布状态与内容哈希");
        return d;
    }
    private ObjectNode dataset(JsonNode family) {
        var d=dataset(str(family,"project_id"),str(family,"dataset_id"));
        sameContent(family,d);
        return d;
    }
    private static void sameContent(JsonNode source,JsonNode d) {
        check(str(source,"project_id").equals(str(d,"project_id")) && str(source,"dataset_hash").equals(str(d,"content_hash")),
            422,"POLICY_DATASET","策略与题集不匹配，请重新配置必测范围");
    }
    private static String versionId(String id,int version) { return id+"-v"+version; }
    private static String bindingId(String project,String digest) {
        return "binding-"+hash(obj("project",project,"digest",digest));
    }
    private ObjectNode published(JsonNode family,int version) {
        var v=store.get(versionId(str(family,"id"),version),VERSION);
        check(str(family,"id").equals(str(v,"policy_id")) && str(family,"project_id").equals(str(v,"project_id"))
            && str(family,"dataset_id").equals(str(v,"dataset_id")) && str(family,"dataset_hash").equals(str(v,"dataset_hash"))
            && v.path("version").asInt()==version && hash(v.path("config")).equals(str(v,"config_hash")),
            409,"POLICY_VERSION","发布快照不一致");
        return v;
    }
    private void verify(JsonNode v,JsonNode d) {
        sameContent(v,d);
        var scope=PolicyScope.resolve(v.path("config"),d);
        PolicyScope.publishable(scope);
        check(scope.equals(v.path("scope"))&&scope.get("critical_cases").equals(v.path("critical_cases")),
            409,"POLICY_SCOPE","必测范围与发布快照不一致");
    }

    ObjectNode resolve(JsonNode d) {
        String project=str(d,"project_id"), digest=str(d,"content_hash");
        var binding=store.find(bindingId(project,digest));
        if(binding.isEmpty()) return PolicyScope.fallback(d);
        var b=binding.get();
        try {
            sameContent(b,d);
            valid(BINDING.equals(str(b,"kind")),"绑定类型异常");
            var family=store.get(required(b,"policy_id"),FAMILY);
            var v=published(family,integer(b,"version",1));
            verify(v,d);
            valid(str(v,"config_hash").equals(str(b,"config_hash")),"配置不匹配");
            return v.put("binding_revision",integer(b,"revision",1))
                .put("activated_by",str(b,"actor")).put("activated_at",str(b,"activated_at"));
        } catch(ApiError e) {
            throw new ApiError(409,"POLICY_BINDING","默认策略指向异常，请管理员核对绑定和发布快照");
        }
    }
    ObjectNode effective(String project,String datasetId,Authentication auth) {
        synchronized(platform) {
            platform.project(project,auth);
            return resolve(dataset(project,datasetId));
        }
    }
    boolean changed(JsonNode gate) {
        var old=gate.path("policy");
        String digest=gate.at("/dataset/content_hash").asText();
        var binding=store.find(bindingId(str(gate,"project_id"),digest));
        if(binding.isEmpty()) return old.hasNonNull("policy_id");
        var b=binding.get();
        return !str(old,"policy_id").equals(str(b,"policy_id")) || !old.path("version").equals(b.path("version"))
            || !str(old,"config_hash").equals(str(b,"config_hash"));
    }
    private boolean admin(String project,Authentication auth) {
        return "ADMIN".equals(platform.project(project,auth).path("members").path(auth.getName()).asText());
    }
    List<ObjectNode> list(String project,Authentication auth) {
        synchronized(platform) {
            boolean edit=admin(project,auth);
            var result=new ArrayList<ObjectNode>();
            for(var f:store.list(FAMILY,project)) {
                if(!edit) f.remove("draft_id");
                if(edit||f.path("latest").asInt()>0) result.add(f);
            }
            return result;
        }
    }
    ObjectNode detail(String id,Authentication auth) {
        synchronized(platform) {
            var f=platform.access(id,FAMILY,auth);
            String project=str(f,"project_id");
            if(admin(project,auth)) {
                if(f.has("draft_id")) f.set("draft",draft(f,str(f,"draft_id")));
            } else {
                f.remove("draft_id");
                check(f.path("latest").asInt()>0,404,"NOT_FOUND","暂无发布版本");
            }
            var refs=new HashMap<String,Integer>();
            for(var gate:store.list("release_gate",project)) refs.merge(gate.at("/policy/id").asText(),1,Integer::sum);
            for(var gate:store.list("repeat_gate",project)) refs.merge(gate.at("/policy/id").asText(),1,Integer::sum);
            var versions=f.putArray("versions");
            for(int i=f.path("latest").asInt();i>0;i--) {
                var v=published(f,i);
                versions.add(v.put("references",refs.getOrDefault(str(v,"id"),0)));
            }
            return f;
        }
    }
    ObjectNode version(String id,int number,Authentication auth) {
        synchronized(platform) { return published(platform.access(id,FAMILY,auth),number); }
    }

    // Retain the exact response, including the revision returned by a now superseded write.
    private ObjectNode write(String project,String operation,String target,JsonNode body,String key,
                             Authentication auth,Supplier<ObjectNode> work) {
        check(key!=null&&!key.isBlank()&&key.length()<=100,400,"IDEMPOTENCY","请提供有效 Idempotency-Key");
        String fingerprint=hash(obj("actor",auth.getName(),"operation",operation,"target",target,"body",body));
        String receipt="policy-key-"+hash(obj("project",project,"key",key));
        synchronized(platform) {
            return tx.execute(status->{
                store.getForUpdate(project,"project");
                platform.project(project,auth,"ADMIN");
                var prev=store.find(receipt);
                if(prev.isPresent()) {
                    check(fingerprint.equals(str(prev.get(),"fingerprint")),409,"IDEMPOTENCY_CONFLICT","幂等键已用于其他策略请求");
                    return (ObjectNode)prev.get().get("response");
                }
                var result=work.get();
                store.insert("policy_receipt",project,obj("id",receipt,"fingerprint",fingerprint,"response",result));
                platform.audit(project,auth.getName(),"RELEASE_POLICY_"+operation,str(result,"id"));
                return result;
            });
        }
    }
    private ObjectNode newDraft(ObjectNode family,JsonNode config,JsonNode source,Authentication auth) {
        check(!family.has("draft_id"),409,"DRAFT_CONFLICT","已有编辑中的草稿，请先核对该草稿");
        var scope=PolicyScope.resolve(config,dataset(family));
        var draft=store.insert(DRAFT,str(family,"project_id"),obj("policy_id",family.get("id"),"name",family.get("name"),
            "dataset_id",family.get("dataset_id"),"dataset_hash",family.get("dataset_hash"),
            "revision",1,"source",source,"config",config,"scope",scope,"critical_cases",scope.get("critical_cases"),
            "change_note","","actor",auth.getName()));
        store.save(family.put("draft_id",str(draft,"id")));
        return draft;
    }
    ObjectNode create(JsonNode body,String key,Authentication auth) {
        String project=required(body,"project_id");
        return write(project,"CREATED","",body,key,auth,()->{
            fields(body,"project_id","dataset_id","name","template","source_id","source_version");
            var d=dataset(project,required(body,"dataset_id"));
            String name=required(body,"name");
            valid(body.get("name").isTextual()&&name.length()<=100,"策略名称限 100 字");
            JsonNode config,source;
            if(body.has("source_id")) {
                valid(!body.has("template"),"只能选择一种来源");
                var parent=platform.access(required(body,"source_id"),FAMILY,auth,"ADMIN");
                sameContent(parent,d);
                var v=published(parent,integer(body,"source_version",1));
                config=v.get("config");
                source=origin(v);
            } else {
                valid(!body.has("source_version"),"请选择来源策略");
                String template=required(body,"template");
                config=PolicyScope.fromTemplate(template,d);
                source=obj("template",template);
            }
            var family=store.insert(FAMILY,project,obj("name",name,"dataset_id",d.get("id"),"dataset_hash",d.get("content_hash"),
                "latest",0,"created_by",auth.getName()));
            return newDraft(family,config,source,auth);
        });
    }
    private static ObjectNode origin(JsonNode v) {
        return obj("policy_id",v.get("policy_id"),"version",v.get("version"));
    }
    private String owner(String id,Authentication auth) {
        return str(platform.access(id,FAMILY,auth,"ADMIN"),"project_id");
    }
    ObjectNode restore(String id,JsonNode body,String key,Authentication auth) {
        return write(owner(id,auth),"RESTORED",id,body,key,auth,()->{
            fields(body,"source_version");
            var f=store.get(id,FAMILY);
            var v=published(f,integer(body,"source_version",1));
            return newDraft(f,v.get("config"),origin(v),auth);
        });
    }
    private ObjectNode draft(JsonNode family,String draftId) {
        check(draftId.equals(str(family,"draft_id")),409,"DRAFT_CONFLICT","草稿已发布或已变更，请刷新后核对");
        var d=store.get(draftId,DRAFT);
        check(str(family,"id").equals(str(d,"policy_id"))&&str(family,"project_id").equals(str(d,"project_id")),
            403,"PROJECT_ACCESS","草稿不属于当前策略");
        return d;
    }
    private ObjectNode checked(JsonNode f,String draftId,JsonNode body) {
        var d=draft(f,draftId);
        check(integer(body,"revision",1)==d.get("revision").intValue(),409,"DRAFT_CONFLICT","草稿已更新，请保留本地修改并核对最新版");
        var config=body.has("config")?body.get("config"):d.get("config");
        var scope=PolicyScope.resolve(config,dataset(f));
        d.set("config",config);
        d.set("scope",scope);
        d.set("critical_cases",scope.get("critical_cases"));
        return d;
    }
    ObjectNode validateDraft(String id,String draftId,JsonNode body,Authentication auth) {
        synchronized(platform) {
            fields(body,"revision","config");
            return checked(platform.access(id,FAMILY,auth,"ADMIN"),draftId,body);
        }
    }
    ObjectNode edit(String id,String draftId,JsonNode body,String key,Authentication auth) {
        return write(owner(id,auth),"EDITED",id+"/"+draftId,body,key,auth,()->{
            fields(body,"revision","config","change_note");
            valid(body.has("config"),"缺少验收配置");
            var d=checked(store.get(id,FAMILY),draftId,body);
            if(body.has("change_note")) {
                valid(body.path("change_note").isTextual()&&str(body,"change_note").length()<=500,"变更说明限 500 字");
                d.put("change_note",str(body,"change_note").trim());
            }
            store.save(d.put("revision",d.get("revision").asInt()+1).put("actor",auth.getName()).put("updated_at",now()));
            return d;
        });
    }
    ObjectNode publish(String id,String draftId,JsonNode body,String key,Authentication auth) {
        String project=owner(id,auth);
        return write(project,"PUBLISHED",id+"/"+draftId,body,key,auth,()->{
            fields(body,"revision");
            var family=store.get(id,FAMILY);
            var d=checked(family,draftId,body);
            PolicyScope.publishable(d.get("scope"));
            valid(!str(d,"change_note").isBlank(),"请先保存草稿并填写变更理由");
            int number=family.get("latest").asInt()+1;
            d.remove(List.of("created_at","updated_at","revision"));
            var version=store.insert(VERSION,project,d.put("id",versionId(id,number)).put("version",number)
                .put("config_hash",hash(d.get("config"))).put("actor",auth.getName()));
            family.remove("draft_id");
            store.save(family.put("latest",number));
            return version;
        });
    }
    ObjectNode activate(String id,int version,JsonNode body,String key,Authentication auth) {
        String project=owner(id,auth);
        return write(project,"ACTIVATED",versionId(id,version),body,key,auth,()->{
            fields(body,"binding_revision");
            var family=store.get(id,FAMILY);
            var d=dataset(family);
            var v=published(family,version);
            verify(v,d);
            int revision=integer(body,"binding_revision",0);
            check(resolve(d).get("binding_revision").intValue()==revision,409,"BINDING_CONFLICT","生效策略已更新，请刷新后核对");
            String digest=str(d,"content_hash");
            String bid=bindingId(project,digest);
            var binding=revision==0?obj("id",bid):store.get(bid,BINDING);
            binding.put("dataset_hash",digest).put("policy_id",id).put("version",version).put("revision",revision+1)
                .put("config_hash",str(v,"config_hash")).put("actor",auth.getName()).put("activated_at",now());
            if(revision==0) store.insert(BINDING,project,binding);
            else store.save(binding);
            return resolve(d);
        });
    }
}
