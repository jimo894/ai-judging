package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.agentlens.Json.*;

@Service
public class ReportService {
    private final Platform platform;
    public ReportService(Platform p){platform=p;}
    public ObjectNode create(JsonNode request,Authentication auth){
        synchronized(platform){
            String baseline=required(request,"baseline_run_id"),candidate=required(request,"candidate_run_id");
            String mode=request.path("mode").asText("redacted");check(Set.of("redacted","internal").contains(mode),400,"MODE","报告模式无效");
            ObjectNode comparison=platform.comparison(baseline,candidate,auth);String project=comparison.path("baseline").path("project_id").asText();
            String timestamp=now();ArrayNode scoreIds=arr();for(JsonNode row:comparison.path("rows")){scoreIds.add(row.path("baseline").path("score").path("id"));scoreIds.add(row.path("candidate").path("score").path("id"));}
            String html=render(comparison,mode,timestamp);
            ObjectNode report=platform.store.insert("report",project,obj("name","Agent 版本验收报告","baseline_run_id",baseline,"candidate_run_id",candidate,"mode",mode,"snapshot_at",timestamp,"score_ids",scoreIds,"template_version","report-v2","html",html));
            platform.audit(project,auth.getName(),"REPORT_EXPORTED",str(report,"id"));ObjectNode summary=report.deepCopy();summary.remove("html");return summary;
        }
    }
    private String rate(JsonNode n){return n.isNumber()?String.format(Locale.ROOT,"%.1f%%",n.asDouble()*100):"无法计算";}
    private String render(ObjectNode c,String mode,String time){
        boolean redacted=mode.equals("redacted");StringBuilder s=new StringBuilder("<!doctype html><html lang='zh-CN'><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'\"><title>AgentLens · 版本验收报告</title><style>body{font:15px/1.8 system-ui,sans-serif;color:#18243b;max-width:1080px;overflow-wrap:anywhere;margin:48px auto;padding:0 28px}h1{font-size:32px}h2{margin-top:36px}small{color:#667085}.banner{padding:18px;background:#eef3ff;border-left:4px solid #536ee8}.grid{display:flex;gap:18px;flex-wrap:wrap}.metric{background:#f5f7fb;padding:18px;flex:1}.metric strong{display:block;font-size:26px}table{border-collapse:collapse;width:100%;font-size:13px}td,th{border:1px solid #dde3ed;padding:10px;text-align:left;vertical-align:top;overflow-wrap:anywhere}pre{white-space:pre-wrap;background:#f5f7fb;padding:16px;overflow-wrap:anywhere}.good{color:#0a8766}.bad{color:#cb4456}@media print{body{margin:12px}tr{break-inside:avoid}}</style><body>");
        s.append("<small>AGENTLENS / EVALUATION REPORT</small><h1>Agent 版本验收报告</h1><p>生成时间：").append(escape(time)).append(" · ").append(redacted?"脱敏演示模式":"内部完整模式").append("</p>");
        s.append("<div class='banner'>数据来源：基线 ").append(escape(c.path("baseline").path("manifest").path("source").asText())).append(" / 候选 ").append(escape(c.path("candidate").path("manifest").path("source").asText())).append("。SIMULATED 表示自建模拟演示，LOCAL_QWEN 表示本地千问，外部来源标识仅说明接入协议，不能作为真实企业联调、性能或业务收益证据。</div>");
        boolean service = CustomerService.enabled(c.at("/baseline/manifest")) && CustomerService.enabled(c.at("/candidate/manifest"));
        boolean experiment = c.hasNonNull("experiment_id");
        if (service) {
            boolean local = LocalQwen.isLocal(c.at("/baseline/manifest")) && LocalQwen.isLocal(c.at("/candidate/manifest"));
            s.append("<h2>").append(local ? "本地千问" : "自建客服")
                .append("PROMPT_AB".equals(str(c,"mode"))?" · 提示词对比":" · 普通版本对比").append("</h2>");
            if (experiment) s.append("<p>实验 ").append(escape(str(c,"experiment_id"))).append(" · 每组 25 题，每题独立会话，不自动重试。</p>");
            s.append(local ? "<p>本地千问真实生成，仅计成功取得的回答。" : "<p>包含外部模型接入，协议测试无法证明供应商已联调。")
                .append("使用模拟业务数据，由客服程序调用只读订单工具。规则评分与人工复核分别留痕。模型别名无法证明部署版本。</p>");
            if ("PROMPT_AB".equals(str(c,"mode"))) s.append("<p>启动时核对了题集、评分规则、模型运行环境、解码参数、手册和工具，配置仅系统提示词不同。</p>");
            else if (experiment) s.append("<p>其他差异或限制 ").append(escape(c.at("/baseline/manifest/experiment/differences").toString())).append("</p>");
            if (!c.path("flagged_cases").isEmpty()) s.append("<p class='bad'>有 ").append(c.path("flagged_cases").size())
                .append(" 题存在环境、上下文、截断或证据问题，详见逐题标记。不能将变化全部归因于提示词。</p>");
            s.append("<p>API 调用费按各侧快照单价计算，未计硬件和电费。</p>");
        }
        s.append("<h2>01 · 配对比较</h2><div class='grid'><div class='metric'>基线配对通过率<strong>").append(rate(c.path("baseline_paired_rate"))).append("</strong></div><div class='metric'>候选配对通过率<strong>").append(rate(c.path("candidate_paired_rate"))).append("</strong></div><div class='metric'>共同判定样本<strong>").append(c.path("paired").asInt()).append("</strong></div></div>");
        s.append("<p>改善 ").append(c.path("improved")).append(" · 退化 ").append(c.path("regressed")).append(" · 维持 ").append(c.path("unchanged")).append(" · 不可比 ").append(c.path("incomparable")).append("。配对统计仅包含双方均已判定的相同 case。</p>");
        s.append("<p>持续通过 ").append(c.get("both_pass")).append(" · 持续失败 ").append(c.get("both_fail"))
            .append(" · 配对通过率差值 ").append(c.path("delta").isNumber() ? String.format(Locale.ROOT,"%+.1f 个百分点",100*c.get("delta").asDouble()) : "暂无可比样本")
            .append("。差值按改善数减退化数，再除以共同判定数计算。关键词检查可能漏掉同义表述。</p>");
        s.append("<table><tr><th>指标</th><th>基线</th><th>候选</th></tr>");
        for(String[] row:new String[][]{{"total","计划样本数"},{"success","成功回答"},{"attempted","已尝试题数"},{"pass","通过"},{"fail","失败"},{"unknown","未知"},{"pending","待评"},{"score_errors","评分异常"},{"call_errors","执行异常"},{"cancelled","取消"},{"attempt_count","实际请求次数"}})s.append("<tr><td>").append(row[1]).append("</td><td>").append(c.path("baseline_metrics").path(row[0])).append("</td><td>").append(c.path("candidate_metrics").path(row[0])).append("</td></tr>");
        for(String[] row:new String[][]{{"reliability","调用成功率"},{"pass_rate","已判定业务通过率"},{"coverage","判定覆盖率"},{"all_pass_rate","全样本通过占比"},{"cost_coverage","成本数据覆盖率"}})s.append("<tr><td>").append(row[1]).append("</td><td>").append(rate(c.path("baseline_metrics").path(row[0]))).append("</td><td>").append(rate(c.path("candidate_metrics").path(row[0]))).append("</td></tr>");
        for(String[] row:new String[][]{{"input_tokens","已知输入 Token"},{"output_tokens","已知输出 Token"},{"total_tokens","已知总 Token"},{"p50_ms","成功请求 P50 / ms"},{"p95_ms","成功请求 P95 / ms"},{"latency_samples","成功请求耗时样本数"},{"known_cost","已知成本 / 各侧配置币种"}})s.append("<tr><td>").append(row[1]).append("</td><td>").append(metric(c,"baseline",row[0])).append("</td><td>").append(metric(c,"candidate",row[0])).append("</td></tr>");
        s.append("</table><h2>02 · 案例与复核依据</h2><table><tr><th>案例</th><th>变化</th><th>基线</th><th>候选</th></tr>");
        int index=0;for(JsonNode row:c.path("rows")){
            s.append("<tr><td>").append(redacted?(experiment?escape(str(row,"case_id")):"案例 "+(++index)):escape(str(row,"case_id"))+"<br>"+escape(str(row,"input"))).append("</td><td>").append(change(row));
            for (var warning : row.path("warnings")) s.append("<br><b class='bad'>").append(escape(warning.asText())).append("</b>");
            s.append("</td>");
            for (var side : List.of("baseline","candidate")) resultCell(s,row.path(side),redacted,experiment);
            s.append("</tr>");
        }
        s.append("</table><h2>03 · 版本与适用限制</h2>");
        for(String side:List.of("baseline","candidate")) {JsonNode r=c.path(side);ObjectNode manifest=((ObjectNode)r.path("manifest")).deepCopy();if(redacted) {
                manifest.remove("agent_name");
                if (!Set.of("SIMULATED","LOCAL_QWEN").contains(str(manifest,"source")))
                    manifest.remove(List.of("knowledge_version","tool_version","requested_model","model"));
                manifest.remove("price_version");
            }
            s.append("<h3>").append(side.equals("baseline")?"基线":"候选").append("</h3><p>批次：").append(escape(str(r,"id"))).append(" · manifest hash：").append(escape(str(r,"manifest_hash"))).append("</p><pre>").append(escape(manifest.toPrettyString())).append("</pre>");}
        s.append("<p>评分：确定性业务规则和人工复核；模型裁判未启用。无完整 trace 不判定工具正确性，无证据不宣称忠实度。成本缺失不按零计算，已知费用覆盖所有可计价尝试。规则通过率不能替代生产可用性结论。</p><p>修正建议：逐项复核退化与无法判断案例，明确业务依据后修改 Agent，使用相同问题集及规则新建批次复测。本报告固定导出时的评分记录，后续改判不改变该文件。</p><footer><small>AgentLens v0.1 · 本文件可离线打开，不包含外部脚本与资源。</small></footer></body></html>");return s.toString();
    }
    private static String change(JsonNode row) {
        return switch (str(row,"change")) {
            case "IMPROVED" -> "<b class='good'>改善</b>";
            case "REGRESSED" -> "<b class='bad'>退化</b>";
            case "UNCHANGED" -> "BOTH_PASS".equals(str(row,"stable")) ? "持续通过" : "持续失败";
            default -> "不可比";
        };
    }
    private static String verdict(JsonNode score) {
        if (!score.path("passed").isBoolean()) return "未判定";
        return score.path("passed").asBoolean() ? "通过" : "失败";
    }
    private void resultCell(StringBuilder s,JsonNode r,boolean redacted,boolean experiment) {
        s.append("<td><b>").append(verdict(r.path("score"))).append("</b> · ").append(escape(str(r,"status")));
        if (r.hasNonNull("error_code")) s.append(" · ").append(escape(str(r,"error_code")));
        if (!redacted || experiment) s.append("<br><small>").append(escape(str(r,"id"))).append("</small>");
        if (!redacted) s.append("<p>").append(escape(str(r,"output"))).append("</p><small>")
            .append(escape(str(r.path("score"),"reason"))).append("</small>");
        else s.append("<br><small>问题、回答、理由与引用已隐藏</small>");
        s.append("<br>").append(value(r.at("/usage/total_tokens"))).append(" Token · ")
            .append(value(r.path("duration_ms"))).append(" ms");
        if (CustomerService.enabled(r)) {
            for (var step : r.path("trace")) if ("query_order".equals(str(step,"name"))) {
                s.append("<br>query_order · ").append(escape(str(step,"status")));
                if (!redacted) s.append(" · ").append(escape(step.at("/args/order_id").asText()));
            }
        }
        var scores = arr();
        for (var old : r.path("score_history")) scores.add(old);
        scores.add(r.path("score"));
        for (var score : scores) if ("HUMAN".equals(str(score,"source"))) {
            s.append("<br>人工修订 · ").append(verdict(score)).append(" · ").append(escape(str(score,"created_at")));
            if (!redacted) s.append(" · ").append(escape(str(score,"reviewer"))).append(" · ").append(escape(str(score,"reason")));
        }
        s.append("</td>");
    }
    private String metric(JsonNode comparison, String side, String key) {
        var metrics = comparison.path(side+"_metrics");
        String amount = value(metrics.path(key));
        if (key.endsWith("_tokens")) return amount+"（"+metrics.path(key+"_samples").asInt()+"/"+metrics.path("attempt_count").asInt()+" 次）";
        if ("known_cost".equals(key) && metrics.path("costs_by_currency").size()>1)
            return escape(metrics.path("costs_by_currency").toString());
        if (!"known_cost".equals(key) || amount.equals("未知")) return amount;
        return amount+" "+escape(comparison.path(side).path("manifest").path("currency").asText("CNY"));
    }
    private String value(JsonNode n){return n.isNull()||n.isMissingNode()?"未知":escape(n.asText());}
}
