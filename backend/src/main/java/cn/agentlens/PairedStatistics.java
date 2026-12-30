package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static cn.agentlens.Json.*;

final class PairedStatistics {
    private static final double ALPHA=.05;

    // At m <= 1000 even 2^-m is a normal double. Sum only the smaller tail.
    static double exact(int b,int c) {
        int m=b+c, k=Math.min(b,c);
        if(m-2*k<=1) return 1;
        double term=Math.scalb(1d,-m), sum=term;
        for(int i=1;i<=k;i++) {
            term*= (double)(m-i+1)/i;
            sum+=term;
        }
        return Math.min(1,2*sum);
    }

    static ObjectNode interval(int n,int b,int c) {
        var ci=obj("method","paired-bootstrap-percentile","confidence",.95,"low_pp",null,"high_pp",null);
        if(n==0) return ci.put("reason","无有效配对");
        if(b+c==0||b==n||c==n) return ci.put("reason","所有配对差值相同，重采样区间退化，无法据此估计不确定性");
        double[] prev=new double[2*n+1], next=new double[2*n+1];
        prev[n]=1;
        for(int i=0;i<n;i++) {
            Arrays.fill(next,0);
            for(int j=n-i;j<=n+i;j++) {
                double weight=prev[j]/n;
                next[j-1]+=weight*c;
                next[j]+=weight*(n-b-c);
                next[j+1]+=weight*b;
            }
            double[] tmp=prev; prev=next; next=tmp;
        }
        double sum=0;
        for(int j=0;j<prev.length;j++) {
            sum+=prev[j];
            double pp=100d*(j-n)/n;
            if(sum>=.025 && ci.path("low_pp").isNull()) ci.put("low_pp",pp);
            if(sum>=.975) return ci.put("high_pp",pp);
        }
        throw new IllegalStateException("重采样分布异常");
    }

    static ObjectNode analyze(JsonNode gate,JsonNode config,boolean enough,JsonNode reuse) {
        var s=gate.path("summary");
        int n=s.path("paired").asInt(), b=s.path("improved").asInt(), c=s.path("regressed").asInt();
        var stats=reuse==null ? evidence(gate,n,b,c) : (ObjectNode)reuse.deepCopy();
        boolean valid=n>0 && enough && gate.path("defects").isEmpty();
        String status=!valid?"INSUFFICIENT_DATA":b+c==0?"NO_OBSERVED_CHANGE":
            stats.path("p_value").asDouble()>=ALPHA?"INCONCLUSIVE":b>c?"IMPROVEMENT":"REGRESSION";
        stats.set("thresholds",obj("min_pairs",config.get("min_pairs"),"coverage",config.get("coverage"),"alpha",ALPHA));
        return stats.put("status",status).put("sufficient",valid);
    }

    private static ObjectNode evidence(JsonNode gate,int n,int b,int c) {
        var table=obj();
        for(String k:List.of("BOTH_PASS","IMPROVED","REGRESSED","BOTH_FAIL")) table.putArray(k);
        var excluded=arr();
        boolean reviewed=false, warned=false;
        for(var row:gate.path("rows")) {
            String id=str(row,"case_id"), change=str(row,"change");
            if("INCOMPARABLE".equals(change)) excluded.add(obj("case_id",id,"reason",row.get("reason")));
            else table.withArray("UNCHANGED".equals(change)?str(row,"stable"):change).add(id);
            for(String side:List.of("baseline","candidate"))
                reviewed|="HUMAN".equals(row.path(side).at("/score/source").asText());
            warned|=!row.path("warnings").isEmpty();
        }
        gate.path("defects").properties().forEach(e->{
            if(e.getValue().toString().contains("题集外记录"))
                excluded.add(obj("case_id",e.getKey(),"reason",e.getValue().toString()));
        });
        var notes=arr().add("人工选题并非随机抽样。区间仅近似反映题目构成变化，不代表生产流量或同题重复生成的波动。")
            .add("双侧精确检验用于判断差异方向，p 值不表示两版相同的概率。不能将差异归因于单个参数。");
        if(reviewed) notes.add("包含人工判定，复核口径可能影响比较。");
        if(warned) notes.add("存在可比性警告，请核对上下文、部署及模型差异。");
        if(!gate.path("defects").isEmpty()) notes.add("配对完整性异常，当前数值仅供观察。");
        return obj("version","paired-v1","method","mcnemar-exact-two-sided","n",n,"net",b-c,
            "delta_pp",n==0?null:100d*(b-c)/n,"table",table,"excluded",excluded,
            "p_value",n==0?null:exact(b,c),"interval",interval(n,b,c),"limitations",notes);
    }
}
