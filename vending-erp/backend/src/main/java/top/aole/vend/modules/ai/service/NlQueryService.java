package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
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
    private static final int SQL_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS;
    private static final Pattern FORBIDDEN = Pattern.compile(
            "\\b(insert|update|delete|drop|alter|create|truncate|replace|grant|revoke|call|merge|into|outfile|dumpfile|load_file"
                    + "|union|intersect|except|join|straight_join|lateral|table|values|sleep|benchmark|get_lock|release_lock"
                    + "|extractvalue|updatexml|handler|information_schema|performance_schema|mysql|sys"
                    + "|show|describe|explain|with|offset|database|schema|current_user|session_user|system_user|user|version|current_role|roles_graphml|connection_id|release_all_locks)\\b",
            SQL_FLAGS);
    private static final Pattern SELECT_START = Pattern.compile("^select\\s+", SQL_FLAGS);
    private static final Pattern SELECT_KW = Pattern.compile("\\bselect\\b", SQL_FLAGS);
    private static final Pattern FROM_KW = Pattern.compile("\\bfrom\\b", SQL_FLAGS);
    private static final Pattern LIMIT_KW = Pattern.compile("\\blimit\\b", SQL_FLAGS);
    private static final Pattern LOCK_READ = Pattern.compile("\\b(for\\s+update|for\\s+share|lock\\s+in\\s+share\\s+mode)\\b", SQL_FLAGS);
    private static final Pattern LIMIT_COMMA = Pattern.compile("\\blimit\\s+\\d+\\s*,", SQL_FLAGS);
    // 仅在剥离字符串字面量后的 structural SQL 上匹配整个 FROM 表引用段,且终止关键字前必为空白,防 Unicode 标识符拼接截断
    private static final Pattern FROM_CLAUSE = Pattern.compile(
            "\\s+from\\s+(.*?)(?=\\s+(?:where|group|having|order|limit)(?:\\s|['\"(]|$)|$)",
            SQL_FLAGS | Pattern.DOTALL);
    // 严格单视图 ASCII 文法: 只允许 1 张白名单视图 + 可选纯 ASCII 别名,零连表/零派生表/零跨库点号/零非ASCII表别名
    private static final Pattern SINGLE_TABLE_REF = Pattern.compile(
            "^\\s*([a-zA-Z_][a-zA-Z0-9_]*)(?:\\s+(?:as\\s+)?([a-zA-Z_][a-zA-Z0-9_]*))?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> RESERVED_ALIAS = Arrays.asList(
            "where", "group", "having", "order", "limit", "join", "on", "using", "union", "table", "values", "from", "select");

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
        String effectiveRole = AiRoleGuard.resolve(userRole);
        List<String> allowedViews = allowedViewsForRole(effectiveRole);
        String cleanNl = AiPiiSanitizer.sanitize(nl.trim());

        // 若非老板/财务直接明确问毛利或资金流水,直接明确给出权限边界提示而非误导
        if (!isFinanceOrBoss(effectiveRole)
                && (cleanNl.contains("毛利") || cleanNl.contains("利润") || cleanNl.contains("资金") || cleanNl.contains("现金流水"))) {
            throw new BizException(403, "当前角色(" + effectiveRole + ")仅支持查询日销、库存与损耗视图，毛利与资金流水仅限老板/财务查看");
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
                    .bizKey("q:" + DigestUtil.sha256Hex(effectiveRole + ":" + cleanNl).substring(0, 24))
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
            if (!gw.isDegraded() && !StrUtil.startWith(model, "mock") && !"rule-0ms".equals(model)) {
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
                .bizKey("q:" + DigestUtil.sha256Hex(effectiveRole + ":" + cleanNl).substring(0, 24))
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
        List<String> allowed = allowedViewsForRole(AiRoleGuard.resolve(userRole));
        List<String> list = new ArrayList<>();
        for (Template t : TEMPLATES) {
            if (allowed.contains(t.getViewName())) {
                list.add(t.getQuestion());
            }
        }
        return list;
    }

    public static boolean isFinanceOrBoss(String role) {
        return AiRoleGuard.isFinanceOrBoss(role);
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
            throw new BizException("SQL 不能为空");
        }
        String sql = rawSql.trim();
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).trim();
        }
        if (sql.contains(";") || sql.contains("--") || sql.contains("/*") || sql.contains("*/")
                || sql.contains("#") || sql.contains("`") || sql.contains("\\")) {
            throw new BizException("安全拦截:禁止多条语句、注释、反引号或转义字符");
        }
        // 先校验引号配对并将所有单/双引号字符串字面量替换为占位空串,杜绝 'where'/'limit' 伪造子句边界
        String structural = stripStringLiterals(sql);
        if (structural.contains("@")) {
            throw new BizException("安全拦截:禁止访问系统变量或会话变量(@)");
        }
        if (!SELECT_START.matcher(structural).find()) {
            throw new BizException("安全拦截:只允许 SELECT 只读查询");
        }
        if (FORBIDDEN.matcher(structural).find() || LOCK_READ.matcher(structural).find()) {
            throw new BizException("安全拦截:包含禁止的 SQL 关键字(写操作/JOIN/TABLE/UNION/系统库/锁读/函数)");
        }
        // 严禁子查询或多个 SELECT / FROM / LIMIT
        int selectCount = countMatches(SELECT_KW, structural);
        int fromCount = countMatches(FROM_KW, structural);
        int limitCount = countMatches(LIMIT_KW, structural);
        if (selectCount != 1 || fromCount != 1 || limitCount > 1) {
            throw new BizException("安全拦截:只允许单条单视图 SELECT 查询且最多一个末尾 LIMIT");
        }
        Matcher fc = FROM_CLAUSE.matcher(structural);
        if (!fc.find()) {
            throw new BizException("安全拦截:SQL 未指向任何白名单视图");
        }
        String fromSegment = fc.group(1);
        if (fromSegment.contains(",")) {
            throw new BizException("安全拦截:禁止逗号连表(只能查白名单视图)");
        }
        Matcher single = SINGLE_TABLE_REF.matcher(fromSegment);
        if (!single.matches()) {
            throw new BizException("安全拦截:FROM 子句只允许指向单张白名单视图(禁止连表/派生表/跨库限定名)");
        }
        String alias = single.group(2);
        if (alias != null && RESERVED_ALIAS.contains(alias.toLowerCase())) {
            throw new BizException("安全拦截:非法的表别名「" + alias + "」");
        }
        String tbl = single.group(1).toLowerCase();
        if (!WHITELIST_VIEWS.contains(tbl)) {
            throw new BizException("安全拦截:表/视图「" + tbl + "」不在只读白名单内");
        }
        List<String> allowed = allowedViewsForRole(AiRoleGuard.resolve(userRole));
        if (!allowed.contains(tbl)) {
            throw new BizException(403, "权限围栏拦截:当前角色无权查询敏感财务视图「" + tbl + "」");
        }
        if (LIMIT_COMMA.matcher(structural).find()) {
            throw new BizException("安全拦截:禁止 LIMIT offset,count 写法,只允许单一 LIMIT N");
        }
        Matcher lm = Pattern.compile("\\blimit\\s+(\\d+)\\s*$", SQL_FLAGS).matcher(structural);
        if (lm.find()) {
            long n;
            try {
                n = Long.parseLong(lm.group(1));
            } catch (NumberFormatException e) {
                n = MAX_LIMIT + 1L;
            }
            if (n <= 0 || n > MAX_LIMIT) {
                Matcher rawLm = Pattern.compile("\\blimit\\s+\\d+\\s*$", SQL_FLAGS).matcher(sql);
                if (!rawLm.find()) {
                    throw new BizException("安全拦截:非法的 LIMIT 子句");
                }
                sql = sql.substring(0, rawLm.start()) + "LIMIT " + MAX_LIMIT;
            }
        } else {
            if (limitCount > 0) {
                throw new BizException("安全拦截:非法的 LIMIT 子句");
            }
            sql = sql + " LIMIT " + MAX_LIMIT;
        }
        return sql;
    }

    /** 剥离字符串字面量(反斜杠已提前禁止,只需处理 '' / "" 双写转义),未闭合引号直接拦截 */
    private static String stripStringLiterals(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char ch = sql.charAt(i);
            if (ch == '\'' || ch == '"') {
                char quote = ch;
                out.append(quote);
                i++;
                boolean closed = false;
                while (i < len) {
                    char c = sql.charAt(i);
                    if (c == quote) {
                        if (i + 1 < len && sql.charAt(i + 1) == quote) {
                            i += 2;
                            continue;
                        }
                        closed = true;
                        out.append(quote);
                        i++;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException("安全拦截:存在未闭合的字符串引号");
                }
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    private static int countMatches(Pattern p, String text) {
        Matcher m = p.matcher(text);
        int c = 0;
        while (m.find()) c++;
        return c;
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
