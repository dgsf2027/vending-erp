package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 接入点#6 · BI 自然语言查数 (P1-1 真 Text2SQL 修复 + 角色视图围栏 + 诚实降级):
 * 1. 只读白名单视图 + 角色围栏: 老板/财务可查全部 5 张视图; 补货员/录单员仅可查日销/库存/损耗 3 张运营视图;
 * 2. 只允许单条 SELECT + 禁注释/逗号连表/写操作 + 强制 LIMIT <= 200;
 * 3. 真 8200 中台在线且未精确命中预置快捷问句时,真正请求 LLM 生成受限 SQL 并经安全闸校验执行;
 *    若 LLM 失败/生成非法 SQL/执行异常,自动退回角色允许的最佳规则模板并诚实标 mode="rule_fallback"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NlQueryService {

    public static final List<String> WHITELIST_VIEWS = Arrays.asList(
            "v_ai_month_gross", "v_ai_machine_daily_sales", "v_ai_stock_current", "v_ai_loss", "v_ai_cash_summary");

    public static final List<String> OPS_ONLY_VIEWS = Arrays.asList(
            "v_ai_machine_daily_sales", "v_ai_stock_current", "v_ai_loss");

    private static final int MAX_LIMIT = 200;
    private static final Pattern FORBIDDEN = Pattern.compile(
            "\\b(insert|update|delete|drop|alter|create|truncate|replace|grant|call|merge|into|outfile|load_file)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_REF = Pattern.compile(
            "(?:from|join)\\s+([a-zA-Z_][a-zA-Z0-9_]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FROM_CLAUSE = Pattern.compile(
            "\\bfrom\\b(.*?)(?=\\bwhere\\b|\\bgroup\\b|\\bhaving\\b|\\border\\b|\\blimit\\b|\\bunion\\b|\\bjoin\\b|$)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final JdbcTemplate jdbcTemplate;
    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;

    @Value
    static class Template {
        List<String> keywords;
        String question;
        String sql;
        String viewName;
    }

    private static final List<Template> TEMPLATES = Arrays.asList(
            new Template(Arrays.asList("毛利", "赚", "利润"), "各机器本月毛利排行",
                    "SELECT 机器, SUM(毛利) AS 毛利 FROM v_ai_month_gross GROUP BY 机器 ORDER BY 毛利 DESC",
                    "v_ai_month_gross"),
            new Template(Arrays.asList("日销", "每天", "卖了多少", "销量"), "近期机器日销",
                    "SELECT 日期, 机器, 销量件数, 实收金额 FROM v_ai_machine_daily_sales ORDER BY 日期 DESC",
                    "v_ai_machine_daily_sales"),
            new Template(Arrays.asList("库存", "还剩", "结存", "现货"), "当前库存现状",
                    "SELECT 位置, 机器, 商品, 结存数量, 成本金额 FROM v_ai_stock_current ORDER BY 成本金额 DESC",
                    "v_ai_stock_current"),
            new Template(Arrays.asList("损耗", "丢", "亏", "报损", "盘亏"), "损耗按原因汇总",
                    "SELECT 月份, 原因, 损耗件数, 损耗金额 FROM v_ai_loss ORDER BY 月份 DESC, 损耗金额 DESC",
                    "v_ai_loss"),
            new Template(Arrays.asList("现金", "流水", "收支", "花了", "账户"), "资金流水按类别汇总",
                    "SELECT 月份, 方向, 类别, 金额, 笔数 FROM v_ai_cash_summary ORDER BY 月份 DESC",
                    "v_ai_cash_summary")
    );

    @Value
    public static class QueryResult {
        String question;
        String matchedTemplate;
        String sql;
        List<Map<String, Object>> rows;
        Long llmCallId;
        boolean cacheHit;
        String mode;
    }

    /** 兼容旧签名(默认老板视图权限,保障 AiFamilyTest 向后兼容) */
    public QueryResult ask(String nl, boolean force) {
        return ask(nl, force, "老板");
    }

    public QueryResult ask(String nl, boolean force, String userRole) {
        if (StrUtil.isBlank(nl)) {
            throw new BizException("请先输入要查什么");
        }
        String effectiveRole = StrUtil.isBlank(userRole) ? "老板" : userRole.trim();
        List<String> allowedViews = allowedViewsForRole(effectiveRole);
        String cleanNl = AiPiiSanitizer.sanitize(nl.trim());

        // 若非老板/财务直接明确问毛利或资金流水,直接明确给出权限边界提示而非误导
        if (!isFinanceOrBoss(effectiveRole)
                && (cleanNl.contains("毛利") || cleanNl.contains("利润") || cleanNl.contains("资金") || cleanNl.contains("现金流水"))) {
            throw new BizException("当前角色(" + effectiveRole + ")仅支持查询日销、库存与损耗视图，毛利与资金流水仅限老板/财务查看");
        }

        Match match = matchBest(cleanNl, allowedViews);
        Template tpl = match.getTpl();
        boolean exactPreset = tpl != null && tpl.getQuestion().equals(cleanNl);

        String safeSql = null;
        String matched = null;
        List<Map<String, Object>> rows = null;
        Long callId = null;
        boolean cacheHit = false;
        String mode;
        BigDecimal confidence;

        // 真 8200 Text2SQL 路径(当网关配置且非精确快捷芯片时真正调 LLM 生成 SQL 并严过安全闸)
        if (llmProperties.isConfigured() && !exactPreset) {
            String text2SqlPrompt = buildText2SqlPrompt(cleanNl, allowedViews);
            String fallbackJson = tpl != null
                    ? new JSONObject().set("sql", tpl.getSql()).set("explain", tpl.getQuestion()).toString()
                    : new JSONObject().set("sql", defaultTemplateFor(allowedViews).getSql()).set("explain", "默认运营查询").toString();

            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.NLQUERY)
                    .bizKey("q:" + effectiveRole + ":" + cleanNl)
                    .prompt(text2SqlPrompt)
                    .reasoning("8200 Text2SQL(角色:" + effectiveRole + ",允许视图:" + allowedViews + "),生成 SQL 必经安全闸校验")
                    .inputDigest(new JSONObject().set("question", cleanNl).set("role", effectiveRole).set("allowedViews", allowedViews).toString())
                    .confidence(new BigDecimal("0.82"))
                    .confidenceSource("fixed")
                    .promptFingerprint("nlquery-v2")
                    .fallbackText(fallbackJson)
                    .build(), force);

            callId = gw.getCall().getId();
            cacheHit = gw.isCacheHit();
            String model = gw.getCall().getModel();
            if (!"degraded".equals(model) && !StrUtil.startWith(model, "mock") && !"rule-0ms".equals(model)) {
                String candidateSql = extractSqlFromJson(gw.getCall().getOutputText());
                if (StrUtil.isNotBlank(candidateSql)) {
                    try {
                        String checked = enforceSafety(candidateSql, effectiveRole);
                        List<Map<String, Object>> execRows = jdbcTemplate.queryForList(checked);
                        safeSql = checked;
                        rows = execRows;
                        matched = extractExplainFromJson(gw.getCall().getOutputText(), "AI 生成只读查询");
                        return new QueryResult(cleanNl, matched, safeSql, rows, callId, cacheHit, "LLM text2SQL");
                    } catch (RuntimeException ex) {
                        log.warn("[NlQuery] LLM 生成 SQL 未通过安全闸或执行失败,诚实降级 rule_fallback: {}", ex.getMessage());
                    }
                }
            }
            // LLM 未能给出可执行安全 SQL -> 诚实降级到规则模板
            Template fb = tpl != null ? tpl : defaultTemplateFor(allowedViews);
            safeSql = enforceSafety(fb.getSql(), effectiveRole);
            rows = jdbcTemplate.queryForList(safeSql);
            matched = fb.getQuestion() + " (AI 未生成合规SQL，已自动切换规则模板)";
            return new QueryResult(cleanNl, matched, safeSql, rows, callId, cacheHit, "rule_fallback");
        }

        // 0ms 规则模板匹配路径(mock 断路或精确快捷问句)
        Template chosen = tpl != null ? tpl : defaultTemplateFor(allowedViews);
        safeSql = enforceSafety(chosen.getSql(), effectiveRole);
        rows = jdbcTemplate.queryForList(safeSql);
        matched = tpl != null
                ? chosen.getQuestion()
                : ("未精确匹配,默认给「" + chosen.getQuestion() + "」(真网关接入后由 8200 AI 按问题生成 SQL)");
        confidence = tpl != null
                ? new BigDecimal(0.50 + 0.40 * match.getRatio()).setScale(2, RoundingMode.HALF_UP)
                : new BigDecimal("0.30");
        mode = llmProperties.isConfigured() ? "rule_fallback" : "mock模板匹配";

        String draft = String.format("%s按「%s」查得 %d 行结果。",
                llmProperties.isConfigured() ? "" : "[MOCK] ", matched, rows.size());
        LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                .scene(AiScenes.NLQUERY)
                .bizKey("q:" + effectiveRole + ":" + cleanNl)
                .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n只读查数草稿:" + draft)
                .reasoning("NL→SQL:规则模板匹配「" + matched + "」;角色=" + effectiveRole + ";SQL=" + safeSql)
                .inputDigest(new JSONObject().set("question", cleanNl).set("sql", safeSql)
                        .set("rowCount", rows.size()).set("matchRatio", match.getRatio()).toString())
                .confidence(confidence)
                .confidenceSource("computed")
                .promptFingerprint("nlquery-v2")
                .fallbackText(draft)
                .build(), force);

        return new QueryResult(cleanNl, matched, safeSql, rows, gw.getCall().getId(), gw.isCacheHit(), mode);
    }

    public List<String> suggestions() {
        return suggestions("老板");
    }

    public List<String> suggestions(String userRole) {
        List<String> allowed = allowedViewsForRole(StrUtil.isBlank(userRole) ? "老板" : userRole);
        List<String> list = new ArrayList<>();
        for (Template t : TEMPLATES) {
            if (allowed.contains(t.getViewName())) {
                list.add(t.getQuestion());
            }
        }
        return list;
    }

    public static boolean isFinanceOrBoss(String role) {
        if (StrUtil.isBlank(role)) return true;
        String r = role.trim();
        return "老板".equals(r) || "财务".equals(r) || "boss".equalsIgnoreCase(r) || "admin".equalsIgnoreCase(r);
    }

    public static List<String> allowedViewsForRole(String role) {
        return isFinanceOrBoss(role) ? WHITELIST_VIEWS : OPS_ONLY_VIEWS;
    }

    /** 兼容旧单参签名 */
    public String enforceSafety(String rawSql) {
        return enforceSafety(rawSql, "老板");
    }

    /** 三重安全闸: 仅单条 SELECT + 禁写/注释/逗号连表 + 角色视图白名单 + 强制 LIMIT <= 200 */
    public String enforceSafety(String rawSql, String userRole) {
        if (StrUtil.isBlank(rawSql)) {
            throw new BizException("空 SQL");
        }
        String sql = rawSql.trim().replaceAll(";+\\s*$", "");
        String lower = sql.toLowerCase();
        if (sql.contains(";")) {
            throw new BizException("拒绝执行:不允许多条语句");
        }
        if (lower.contains("--") || lower.contains("/*")) {
            throw new BizException("拒绝执行:不允许 SQL 注释");
        }
        if (!lower.startsWith("select")) {
            throw new BizException("拒绝执行:只允许 SELECT 查询");
        }
        if (FORBIDDEN.matcher(lower).find()) {
            throw new BizException("拒绝执行:检测到写操作关键字");
        }
        Matcher fromM = FROM_CLAUSE.matcher(lower);
        while (fromM.find()) {
            if (fromM.group(1).contains(",")) {
                throw new BizException("拒绝执行:不允许逗号连表(隐式多表),只允许单表或显式 JOIN 白名单视图");
            }
        }

        List<String> allowed = allowedViewsForRole(StrUtil.isBlank(userRole) ? "老板" : userRole);
        Matcher m = TABLE_REF.matcher(lower);
        int tableCount = 0;
        while (m.find()) {
            tableCount++;
            String tbl = m.group(1).toLowerCase();
            if (!WHITELIST_VIEWS.contains(tbl)) {
                throw new BizException("拒绝执行:视图「" + tbl + "」不在只读白名单中");
            }
            if (!allowed.contains(tbl)) {
                throw new BizException("拒绝执行:当前角色无权访问财务敏感视图「" + tbl + "」");
            }
        }
        if (tableCount == 0) {
            throw new BizException("拒绝执行:未检测到合法白名单视图");
        }

        Matcher lim = Pattern.compile("\\blimit\\s+(\\d+)", Pattern.CASE_INSENSITIVE).matcher(sql);
        if (lim.find()) {
            int n = Integer.parseInt(lim.group(1));
            if (n > MAX_LIMIT) {
                sql = sql.substring(0, lim.start(1)) + MAX_LIMIT + sql.substring(lim.end(1));
            }
        } else {
            sql = sql + " LIMIT " + MAX_LIMIT;
        }
        return sql;
    }

    private String buildText2SqlPrompt(String question, List<String> allowedViews) {
        StringBuilder sb = new StringBuilder();
        sb.append(AiPromptGuard.DEFENSE_PREAMBLE).append("\n");
        sb.append("你是售卖机 ERP 的只读 MySQL Text2SQL 助手。只能用下方白名单视图写单条 SELECT 语句(带 LIMIT <= 200),绝不能碰任何其他表。\n");
        sb.append("可用视图与中文列名:\n");
        if (allowedViews.contains("v_ai_month_gross")) {
            sb.append("- v_ai_month_gross(月份, 机器, 销售额, 成本, 毛利)\n");
        }
        if (allowedViews.contains("v_ai_machine_daily_sales")) {
            sb.append("- v_ai_machine_daily_sales(日期, 机器, 销量件数, 实收金额)\n");
        }
        if (allowedViews.contains("v_ai_stock_current")) {
            sb.append("- v_ai_stock_current(位置, 机器, 商品, 结存数量, 成本金额)\n");
        }
        if (allowedViews.contains("v_ai_loss")) {
            sb.append("- v_ai_loss(月份, 原因, 行数, 损耗件数, 损耗金额)\n");
        }
        if (allowedViews.contains("v_ai_cash_summary")) {
            sb.append("- v_ai_cash_summary(月份, 方向, 类别, 金额, 笔数)\n");
        }
        sb.append(AiPromptGuard.wrapUntrusted("user_question", question)).append("\n");
        sb.append("只输出 JSON: {\"sql\":\"SELECT ... LIMIT 50\",\"explain\":\"一句话说明查了什么\"}");
        return sb.toString();
    }

    private String extractSqlFromJson(String text) {
        if (StrUtil.isBlank(text)) return null;
        int s = text.indexOf('{');
        int e = text.lastIndexOf('}');
        if (s < 0 || e <= s) return null;
        try {
            JSONObject obj = JSONUtil.parseObj(text.substring(s, e + 1));
            AiPromptGuard.assertNoDecisionKeys(obj);
            return StrUtil.trimToNull(obj.getStr("sql"));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private String extractExplainFromJson(String text, String fallback) {
        if (StrUtil.isBlank(text)) return fallback;
        int s = text.indexOf('{');
        int e = text.lastIndexOf('}');
        if (s < 0 || e <= s) return fallback;
        try {
            String ex = JSONUtil.parseObj(text.substring(s, e + 1)).getStr("explain");
            return StrUtil.isNotBlank(ex) ? ex.trim() : fallback;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private Template defaultTemplateFor(List<String> allowedViews) {
        for (Template t : TEMPLATES) {
            if (allowedViews.contains(t.getViewName())) return t;
        }
        return TEMPLATES.get(1);
    }

    @Value
    private static class Match {
        Template tpl;
        double ratio;
    }

    private Match matchBest(String nl, List<String> allowedViews) {
        Template best = null;
        int bestHits = 0;
        double bestRatio = 0.0;
        for (Template t : TEMPLATES) {
            if (!allowedViews.contains(t.getViewName())) continue;
            int hits = 0;
            for (String kw : t.getKeywords()) {
                if (nl.contains(kw)) hits++;
            }
            if (hits > bestHits) {
                bestHits = hits;
                best = t;
                bestRatio = (double) hits / t.getKeywords().size();
            }
        }
        return new Match(best, bestRatio);
    }
}
