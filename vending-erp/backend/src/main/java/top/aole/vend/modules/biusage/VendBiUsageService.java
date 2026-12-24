package top.aole.vend.modules.biusage;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Service
public class VendBiUsageService {

    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter MYSQL_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RANGE_DAYS = 93;
    private static final long PING_COOLDOWN_MS = 30_000L;

    public static final class AuthException extends RuntimeException {
        private final int status;
        private final String code;

        public AuthException(int status, String code, String message) {
            super(message); this.status = status; this.code = code;
        }
        public int getStatus() { return status; }
        public String getCode() { return code; }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Function<String, String> envLookup;
    private final ConcurrentHashMap<String, Long> pingCooldown = new ConcurrentHashMap<String, Long>();

    @Autowired
    public VendBiUsageService(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC(), System::getenv);
    }

    public VendBiUsageService(JdbcTemplate jdbc, Clock clock, Function<String, String> envLookup) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.envLookup = envLookup;
    }

    public static List<Map<String, Object>> moduleCatalog() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(mod("purchase", "采购进货", true));
        list.add(mod("sales", "销售导入", true));
        list.add(mod("stock", "库存与盘点", true));
        list.add(mod("replenish", "补货与点位", true));
        list.add(mod("finance", "资金与对账", true));
        list.add(mod("expense", "费用与赔付", true));
        list.add(mod("ai", "AI 辅助", false));
        return Collections.unmodifiableList(list);
    }

    private static Map<String, Object> mod(String key, String label, boolean isCore) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("key", key); m.put("label", label); m.put("isCoreBusiness", isCore);
        return m;
    }

    public static String normalizeModule(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        if (s.startsWith("/")) s = s.substring(1);
        if (s.contains("purchase") || s.contains("supplier") || s.contains("doc_head")) return "purchase";
        if (s.contains("sale") || s.contains("import") || s.contains("product") || s.contains("alias") || s.contains("sku")) return "sales";
        if (s.contains("stock") || s.contains("inventory") || s.contains("outbound") || s.contains("asset_snapshot")) return "stock";
        if (s.contains("replenish") || s.contains("machine") || s.contains("task")) return "replenish";
        if (s.contains("cash") || s.contains("account") || s.contains("settle") || s.contains("finance") || s.contains("dashboard") || s.contains("report")) return "finance";
        if (s.contains("expense") || s.contains("claim") || s.contains("deduct")) return "expense";
        if (s.contains("ai") || s.contains("llm")) return "ai";
        if (s.contains("auth") || s.contains("config") || s.contains("setting") || s.contains("reset") || s.contains("system")) return "system";
        return "stock";
    }

    public static String isoWeekKey(LocalDate day) {
        WeekFields wf = WeekFields.ISO;
        return String.format(Locale.ROOT, "%04d-W%02d", day.get(wf.weekBasedYear()), day.get(wf.weekOfWeekBasedYear()));
    }

    private static boolean isTestAccountName(String name) {
        if (name == null) return false;
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return lower.contains("测试") || lower.contains("e2e") || lower.contains("smoke") || lower.contains("bot") || lower.contains("guest");
    }

    private static boolean isSharedAdmin(String username, String displayName) {
        String u = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        String n = displayName == null ? "" : displayName.trim();
        return "admin".equals(u) || "管理员".equals(n) || "系统管理员".equals(n);
    }

    private static boolean safeTokenMatch(String expected, String provided) {
        if (expected == null || provided == null || expected.isEmpty() || provided.isEmpty()) return false;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return MessageDigest.isEqual(md.digest(expected.getBytes(StandardCharsets.UTF_8)), md.digest(provided.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { return false; }
    }

    public void verifySnapshotToken(String headerToken, String authorization) {
        String enabled = envLookup.apply("BI_EXPORT_ENABLED");
        String expected = envLookup.apply("BI_SYNC_TOKEN");
        if (!"true".equalsIgnoreCase(enabled == null ? "" : enabled.trim())
                || expected == null || expected.trim().length() < 16) {
            throw new AuthException(503, "BI_EXPORT_DISABLED", "BI 只读使用快照通道尚未开启");
        }
        String provided = headerToken == null ? "" : headerToken.trim();
        if (provided.isEmpty() && authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            provided = authorization.substring(7).trim();
        }
        if (!safeTokenMatch(expected.trim(), provided)) {
            throw new AuthException(401, "BI_SYNC_UNAUTHORIZED", "BI 同步令牌无效");
        }
    }

    public Map<String, Object> recordPing(long userId, String rawModule, String rawClient, Integer rawActiveSec) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String mod = normalizeModule(rawModule);
        if (userId <= 0 || mod == null) {
            out.put("recorded", false);
            return out;
        }
        String client = "mobile".equalsIgnoreCase(rawClient) ? "mobile" : "pc";
        int activeSec = rawActiveSec == null ? 0 : Math.max(0, Math.min(300, rawActiveSec));
        long nowMs = clock.millis();
        String key = userId + ":" + mod + ":" + client;
        Long prev = pingCooldown.get(key);
        if (prev != null && (nowMs - prev) < PING_COOLDOWN_MS) {
            out.put("recorded", true);
            out.put("coalesced", true);
            return out;
        }
        if (pingCooldown.size() > 5000) pingCooldown.clear();
        pingCooldown.put(key, nowMs);
        String day = Instant.ofEpochMilli(nowMs).atZone(SHANGHAI).toLocalDate().format(DAY_FMT);
        try {
            jdbc.update(
                    "INSERT INTO yc_vend_usage_page_daily (user_id, day, module, client, hits, active_sec, first_at, last_at) "
                            + "VALUES (?, ?, ?, ?, 1, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)) "
                            + "ON DUPLICATE KEY UPDATE hits = hits + 1, active_sec = active_sec + VALUES(active_sec), last_at = UTC_TIMESTAMP(3)",
                    userId, day, mod, client, activeSec);
            out.put("recorded", true);
            out.put("module", mod);
            out.put("day", day);
        } catch (Exception ignored) {
            out.put("recorded", false);
        }
        return out;
    }

    private List<Map<String, Object>> safeQuery(String sql, Object... args) {
        try { return (args == null || args.length == 0) ? jdbc.queryForList(sql) : jdbc.queryForList(sql, args); } catch (Exception e) { return Collections.emptyList(); }
    }

    private static String toIsoString(Object val) {
        if (val == null) return null;
        if (val instanceof Timestamp) return ((Timestamp) val).toInstant().toString();
        if (val instanceof LocalDateTime) return ((LocalDateTime) val).atZone(SHANGHAI).toInstant().toString();
        if (val instanceof java.util.Date) return Instant.ofEpochMilli(((java.util.Date) val).getTime()).toString();
        return String.valueOf(val);
    }

    private static String toShanghaiDay(Object val) {
        if (val == null) return null;
        if (val instanceof Timestamp) return ((Timestamp) val).toInstant().atZone(SHANGHAI).toLocalDate().format(DAY_FMT);
        if (val instanceof LocalDateTime) return ((LocalDateTime) val).toLocalDate().format(DAY_FMT);
        if (val instanceof java.util.Date) return Instant.ofEpochMilli(((java.util.Date) val).getTime()).atZone(SHANGHAI).toLocalDate().format(DAY_FMT);
        String s = String.valueOf(val).trim();
        return s.length() >= 10 ? s.substring(0, 10) : null;
    }

    private static long toEpochMs(Object val) {
        if (val == null) return 0L;
        if (val instanceof Timestamp) return ((Timestamp) val).getTime();
        if (val instanceof LocalDateTime) return ((LocalDateTime) val).atZone(SHANGHAI).toInstant().toEpochMilli();
        if (val instanceof java.util.Date) return ((java.util.Date) val).getTime();
        return 0L;
    }

    private static int toInt(Object val) {
        if (val == null) return 0;
        if (val instanceof Number) return ((Number) val).intValue();
        try { return Integer.parseInt(String.valueOf(val)); } catch (Exception e) { return 0; }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> buildSnapshot(String fromRaw, String toRaw) {
        long nowMs = clock.millis();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(SHANGHAI).toLocalDate();
        LocalDate toDate;
        LocalDate fromDate;
        try {
            toDate = (toRaw == null || toRaw.trim().isEmpty()) ? today : LocalDate.parse(toRaw.trim(), DAY_FMT);
            fromDate = (fromRaw == null || fromRaw.trim().isEmpty()) ? toDate.minusDays(13) : LocalDate.parse(fromRaw.trim(), DAY_FMT);
        } catch (Exception e) {
            throw new AuthException(400, "INVALID_RANGE", "日期格式须为 YYYY-MM-DD");
        }
        if (fromDate.isAfter(toDate)) throw new AuthException(400, "INVALID_RANGE", "from 不能晚于 to");
        if (ChronoUnit.DAYS.between(fromDate, toDate) + 1 > MAX_RANGE_DAYS) {
            throw new AuthException(400, "INVALID_RANGE", "单次查询窗口不能超过 " + MAX_RANGE_DAYS + " 天");
        }

        String fromDay = fromDate.format(DAY_FMT);
        String toDay = toDate.format(DAY_FMT);
        String fromTs = fromDate.atStartOfDay().format(MYSQL_DT_FMT);
        String toTs = toDate.plusDays(1).atStartOfDay().format(MYSQL_DT_FMT);

        List<Map<String, Object>> usersRaw = safeQuery(
                "SELECT id, portal_uid, username, display_name, role, status, created_at FROM yc_vend_auth_user ORDER BY id ASC");
        List<Map<String, Object>> firstWritesRaw = safeQuery(
                "SELECT user_id, MIN(create_time) AS first_at FROM yc_vend_op_log "
                        + "WHERE user_id IS NOT NULL AND target_type NOT IN ('auth','config','vend_business_reset') GROUP BY user_id");
        Map<String, String> firstWriteByUser = new HashMap<String, String>();
        for (Map<String, Object> r : firstWritesRaw) {
            if (r.get("user_id") != null && r.get("first_at") != null) {
                firstWriteByUser.put(String.valueOf(r.get("user_id")), toIsoString(r.get("first_at")));
            }
        }

        List<Map<String, Object>> members = new ArrayList<Map<String, Object>>();
        Map<String, Map<String, Object>> memberById = new HashMap<String, Map<String, Object>>();
        Map<String, String> memberIdByName = new HashMap<String, String>();
        for (Map<String, Object> u : usersRaw) {
            String uid = String.valueOf(u.get("id"));
            String username = u.get("username") == null ? "" : String.valueOf(u.get("username")).trim();
            String disp = u.get("display_name") == null ? "" : String.valueOf(u.get("display_name")).trim();
            String name = !disp.isEmpty() ? disp : (!username.isEmpty() ? username : "成员#" + uid);
            String portalUid = u.get("portal_uid") == null ? null : String.valueOf(u.get("portal_uid")).trim();
            if (portalUid != null && portalUid.isEmpty()) portalUid = null;
            boolean sharedAdmin = isSharedAdmin(username, name);
            boolean testAcc = isTestAccountName(name) || isTestAccountName(username);
            String stStr = u.get("status") == null ? "1" : String.valueOf(u.get("status")).trim().toLowerCase(Locale.ROOT);
            boolean disabled = "0".equals(stStr) || "disabled".equals(stStr) || "inactive".equals(stStr);
            String roleName = u.get("role") == null ? "成员" : String.valueOf(u.get("role")).trim();
            if (roleName.isEmpty()) roleName = "成员";

            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("extMemberId", uid);
            m.put("portalUid", portalUid);
            m.put("name", name);
            m.put("roleName", roleName);
            m.put("isLockedAdmin", sharedAdmin);
            m.put("isSharedAdmin", sharedAdmin);
            m.put("isTestAccount", testAcc);
            m.put("disabled", disabled);
            m.put("joinedAt", toIsoString(u.get("created_at")));
            m.put("firstBizWriteAt", firstWriteByUser.get(uid));
            members.add(m);
            memberById.put(uid, m);
            if (!disp.isEmpty()) memberIdByName.put(disp, uid);
            if (!username.isEmpty()) memberIdByName.put(username, uid);
        }

        boolean usageTrackingAvailable = true;
        List<Map<String, Object>> usageRows = Collections.emptyList();
        try {
            usageRows = jdbc.queryForList(
                    "SELECT user_id, day, module, hits, active_sec FROM yc_vend_usage_page_daily WHERE day >= ? AND day <= ?",
                    fromDay, toDay);
        } catch (Exception e) {
            usageTrackingAvailable = false;
        }

        Map<String, Map<String, Object>> memberDayMap = new LinkedHashMap<String, Map<String, Object>>();
        Map<String, Map<String, Object>> moduleDayMap = new LinkedHashMap<String, Map<String, Object>>();

        for (Map<String, Object> ur : usageRows) {
            String uid = ur.get("user_id") == null ? "" : String.valueOf(ur.get("user_id"));
            String day = ur.get("day") == null ? "" : String.valueOf(ur.get("day"));
            String mod = normalizeModule(ur.get("module") == null ? null : String.valueOf(ur.get("module")));
            if (uid.isEmpty() || day.isEmpty() || mod == null) continue;
            Map<String, Object> md = ensureMemberDay(memberDayMap, uid, day);
            md.put("visited", true);
            md.put("visitHits", toInt(md.get("visitHits")) + toInt(ur.get("hits")));
            md.put("visitActiveSec", toInt(md.get("visitActiveSec")) + toInt(ur.get("active_sec")));
            ((Set<String>) md.get("visitedModules")).add(mod);
            Map<String, Integer> mv = (Map<String, Integer>) md.get("moduleVisits");
            mv.put(mod, mv.getOrDefault(mod, 0) + toInt(ur.get("hits")));
            if (!isTest(memberById.get(uid))) {
                ((Set<String>) ensureModuleDay(moduleDayMap, mod, day).get("visitUsers")).add(uid);
            }
        }

        List<Map<String, Object>> ops = safeQuery(
                "SELECT user_id, user_name, action, target_type, COALESCE(op_time, create_time) AS ts FROM yc_vend_op_log "
                        + "WHERE COALESCE(op_time, create_time) >= ? AND COALESCE(op_time, create_time) < ? ORDER BY ts ASC",
                fromTs, toTs);
        Map<String, Integer> sharedAdminWritesByWeek = new HashMap<String, Integer>();
        Map<String, String> sharedAdminLatestDay = new HashMap<String, String>();

        for (Map<String, Object> op : ops) {
            String uid = op.get("user_id") != null ? String.valueOf(op.get("user_id")) : null;
            if ((uid == null || !memberById.containsKey(uid)) && op.get("user_name") != null) {
                uid = memberIdByName.get(String.valueOf(op.get("user_name")).trim());
            }
            if (uid == null || !memberById.containsKey(uid)) continue;
            String day = toShanghaiDay(op.get("ts"));
            if (day == null || day.compareTo(fromDay) < 0 || day.compareTo(toDay) > 0) continue;
            String target = op.get("target_type") == null ? "" : String.valueOf(op.get("target_type")).toLowerCase(Locale.ROOT);
            String action = op.get("action") == null ? "" : String.valueOf(op.get("action")).toLowerCase(Locale.ROOT);
            Map<String, Object> md = ensureMemberDay(memberDayMap, uid, day);
            if ("auth".equals(target) || action.contains("login")) {
                md.put("authCount", toInt(md.get("authCount")) + 1);
                md.put("visited", true);
                continue;
            }
            if ("config".equals(target) || "vend_business_reset".equals(target)) {
                md.put("adminConfigCount", toInt(md.get("adminConfigCount")) + 1);
                md.put("visited", true);
                continue;
            }
            String mod = normalizeModule(target);
            if (mod == null || "system".equals(mod)) mod = "stock";
            md.put("visited", true);
            md.put("bizWriteCount", toInt(md.get("bizWriteCount")) + 1);
            ((Set<String>) md.get("visitedModules")).add(mod);
            Map<String, Integer> mw = (Map<String, Integer>) md.get("moduleWrites");
            mw.put(mod, mw.getOrDefault(mod, 0) + 1);
            if (action.contains("delete") || action.contains("void") || action.contains("red_flush") || action.contains("cancel")) {
                md.put("deleteUndoCount", toInt(md.get("deleteUndoCount")) + 1);
            }
            Map<String, Object> mem = memberById.get(uid);
            if (mem != null && Boolean.TRUE.equals(mem.get("isSharedAdmin"))) {
                String wk = isoWeekKey(LocalDate.parse(day, DAY_FMT));
                String swKey = wk + ":" + uid;
                sharedAdminWritesByWeek.put(swKey, sharedAdminWritesByWeek.getOrDefault(swKey, 0) + 1);
                String prevDay = sharedAdminLatestDay.get(swKey);
                if (prevDay == null || day.compareTo(prevDay) > 0) sharedAdminLatestDay.put(swKey, day);
            }
            if (!isTest(mem)) {
                Map<String, Object> modRow = ensureModuleDay(moduleDayMap, mod, day);
                ((Set<String>) modRow.get("writeUsers")).add(uid);
                modRow.put("writeCount", toInt(modRow.get("writeCount")) + 1);
            }
        }

        List<Map<String, Object>> aiRows = safeQuery(
                "SELECT create_user, create_time FROM yc_vend_llm_call_log WHERE create_time >= ? AND create_time < ? AND call_status = 'OK'",
                fromTs, toTs);
        Set<String> aiUsers = new HashSet<String>();
        int aiSessions = 0;
        for (Map<String, Object> ai : aiRows) {
            aiSessions++;
            if (ai.get("create_user") == null) continue;
            String uid = String.valueOf(ai.get("create_user"));
            String day = toShanghaiDay(ai.get("create_time"));
            if (day == null || day.compareTo(fromDay) < 0 || day.compareTo(toDay) > 0) continue;
            if (!isTest(memberById.get(uid))) aiUsers.add(uid);
            if (memberById.containsKey(uid)) {
                Map<String, Object> md = ensureMemberDay(memberDayMap, uid, day);
                md.put("visited", true);
                md.put("aiAssistedCount", toInt(md.get("aiAssistedCount")) + 1);
            }
        }

        List<Map<String, Object>> frictionItems = new ArrayList<Map<String, Object>>();
        long h48 = 48L * 3_600_000L;
        List<Map<String, Object>> docs = safeQuery(
                "SELECT id, doc_no, doc_type, doc_status, create_time FROM yc_vend_doc_head WHERE is_deleted = 0");
        for (Map<String, Object> d : docs) {
            String st = d.get("doc_status") == null ? "" : String.valueOf(d.get("doc_status")).toLowerCase(Locale.ROOT);
            String dt = d.get("doc_type") == null ? "" : String.valueOf(d.get("doc_type")).toLowerCase(Locale.ROOT);
            String mod = dt.contains("purchase") || dt.contains("in") ? "purchase" : "stock";
            String day = toShanghaiDay(d.get("create_time"));
            if (day != null && day.compareTo(fromDay) >= 0 && day.compareTo(toDay) <= 0) {
                Map<String, Object> mr = ensureModuleDay(moduleDayMap, mod, day);
                mr.put("createdCount", toInt(mr.get("createdCount")) + 1);
                Map<String, Integer> f = (Map<String, Integer>) mr.get("funnel");
                f.put("poTotal", f.getOrDefault("poTotal", 0) + 1);
                if (st.contains("confirm") || st.contains("done") || st.contains("closed") || st.contains("posted")) {
                    mr.put("closedCount", toInt(mr.get("closedCount")) + 1);
                    f.put("poClosed", f.getOrDefault("poClosed", 0) + 1);
                }
            }
            long cMs = toEpochMs(d.get("create_time"));
            if ((st.contains("draft") || st.contains("pending")) && cMs > 0 && (nowMs - cMs) >= h48) {
                long hours = (nowMs - cMs) / 3_600_000L;
                String no = d.get("doc_no") == null ? ("DOC-" + d.get("id")) : String.valueOf(d.get("doc_no"));
                Map<String, Object> fr = new LinkedHashMap<String, Object>();
                fr.put("refKey", "stalled_doc:" + d.get("id"));
                fr.put("day", day != null ? day : toDay);
                fr.put("category", "stalled_draft");
                fr.put("severity", hours >= 96 ? "high" : "med");
                fr.put("extMemberId", null);
                fr.put("entityType", "doc_head");
                fr.put("entityRef", no);
                fr.put("title", "售卖机业务单 " + no + " 草稿/待确认已滞留 " + hours + " 小时");
                fr.put("detail", "超 48 小时未确认过账，易导致库存与往来账失真");
                fr.put("deepLinkPath", "purchase".equals(mod) ? "/purchase" : "/inventory");
                Map<String, Object> raw = new LinkedHashMap<String, Object>();
                raw.put("docNo", no); raw.put("docType", dt); raw.put("waitHours", hours);
                fr.put("rawFacts", raw);
                frictionItems.add(fr);
            }
        }

        List<Map<String, Object>> checks = safeQuery(
                "SELECT id, check_no, check_status, create_time FROM yc_vend_cash_check WHERE is_deleted = 0");
        for (Map<String, Object> ck : checks) {
            String st = ck.get("check_status") == null ? "" : String.valueOf(ck.get("check_status")).toLowerCase(Locale.ROOT);
            long cMs = toEpochMs(ck.get("create_time"));
            if ((st.contains("draft") || st.contains("pending")) && cMs > 0 && (nowMs - cMs) >= h48) {
                long hours = (nowMs - cMs) / 3_600_000L;
                String no = ck.get("check_no") == null ? ("CK-" + ck.get("id")) : String.valueOf(ck.get("check_no"));
                Map<String, Object> fr = new LinkedHashMap<String, Object>();
                fr.put("refKey", "stalled_cash_check:" + ck.get("id"));
                fr.put("day", toShanghaiDay(ck.get("create_time")) != null ? toShanghaiDay(ck.get("create_time")) : toDay);
                fr.put("category", "stalled_draft");
                fr.put("severity", "med");
                fr.put("extMemberId", null);
                fr.put("entityType", "cash_check");
                fr.put("entityRef", no);
                fr.put("title", "对账单 " + no + " 待确认已超 " + hours + " 小时");
                fr.put("detail", "资金核对长期停留草稿态，建议尽快核销收口");
                fr.put("deepLinkPath", "/dashboard");
                Map<String, Object> raw = new LinkedHashMap<String, Object>();
                raw.put("checkNo", no); raw.put("waitHours", hours);
                fr.put("rawFacts", raw);
                frictionItems.add(fr);
            }
        }

        int dueTasks = 0, doneTasks = 0;
        List<Map<String, Object>> actions = safeQuery(
                "SELECT id, item_status, create_time FROM yc_vend_action_item WHERE is_deleted = 0 AND create_time >= ? AND create_time < ?",
                fromTs, toTs);
        for (Map<String, Object> act : actions) {
            dueTasks++;
            String st = act.get("item_status") == null ? "" : String.valueOf(act.get("item_status")).toLowerCase(Locale.ROOT);
            if (st.contains("done") || st.contains("closed") || st.contains("verified")) doneTasks++;
        }

        for (Map.Entry<String, Integer> e : sharedAdminWritesByWeek.entrySet()) {
            String[] parts = e.getKey().split(":", 2);
            String wk = parts[0], uid = parts[1];
            String mName = memberById.get(uid) == null ? "管理员" : String.valueOf(memberById.get(uid).get("name"));
            Map<String, Object> fr = new LinkedHashMap<String, Object>();
            fr.put("refKey", "shared_account:" + wk + ":" + uid);
            fr.put("day", sharedAdminLatestDay.getOrDefault(e.getKey(), toDay));
            fr.put("category", "shared_account");
            fr.put("severity", e.getValue() >= 10 ? "high" : "med");
            fr.put("extMemberId", uid);
            fr.put("entityType", "member");
            fr.put("entityRef", mName);
            fr.put("title", "共享管理员账号「" + mName + "」本周(" + wk + ")产生 " + e.getValue() + " 笔售卖机操作");
            fr.put("detail", "请改用实名门户账号录单与核账");
            fr.put("deepLinkPath", "/settings");
            Map<String, Object> raw = new LinkedHashMap<String, Object>();
            raw.put("weekKey", wk); raw.put("writes", e.getValue());
            fr.put("rawFacts", raw);
            frictionItems.add(fr);
        }

        String toWeekKey = isoWeekKey(toDate);
        String recent7Start = toDate.minusDays(6).isBefore(fromDate) ? fromDay : toDate.minusDays(6).format(DAY_FMT);
        Set<String> writers7 = new HashSet<String>();
        Set<String> visited7 = new HashSet<String>();
        for (Map<String, Object> md : memberDayMap.values()) {
            String d = String.valueOf(md.get("day"));
            if (d.compareTo(recent7Start) < 0 || d.compareTo(toDay) > 0) continue;
            String uid = String.valueOf(md.get("extMemberId"));
            if (toInt(md.get("bizWriteCount")) > 0) writers7.add(uid);
            if (Boolean.TRUE.equals(md.get("visited")) || toInt(md.get("visitHits")) > 0 || toInt(md.get("authCount")) > 0) visited7.add(uid);
        }
        for (Map<String, Object> m : members) {
            if (Boolean.TRUE.equals(m.get("disabled")) || Boolean.TRUE.equals(m.get("isSharedAdmin")) || Boolean.TRUE.equals(m.get("isTestAccount"))) continue;
            String uid = String.valueOf(m.get("extMemberId"));
            if (!writers7.contains(uid)) {
                boolean vis = visited7.contains(uid);
                String name = String.valueOf(m.get("name"));
                Map<String, Object> fr = new LinkedHashMap<String, Object>();
                fr.put("refKey", "silent:" + toWeekKey + ":" + uid);
                fr.put("day", toDay);
                fr.put("category", "silent_member");
                fr.put("severity", vis ? "med" : "low");
                fr.put("extMemberId", uid);
                fr.put("entityType", "member");
                fr.put("entityRef", name);
                fr.put("title", vis ? "成员「" + name + "」近 7 天仅浏览售卖机系统，0 笔录单" : "成员「" + name + "」近 7 天未到场也无售卖机录单");
                fr.put("detail", vis ? "已浏览页面但未产生进销存或核账操作" : "近 7 天无访问或业务操作记录");
                fr.put("deepLinkPath", "/dashboard");
                Map<String, Object> raw = new LinkedHashMap<String, Object>();
                raw.put("weekKey", toWeekKey); raw.put("visited", vis);
                fr.put("rawFacts", raw);
                frictionItems.add(fr);
            }
        }

        List<Map<String, Object>> memberDailyOut = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> md : memberDayMap.values()) {
            Map<String, Object> copy = new LinkedHashMap<String, Object>(md);
            copy.put("visitedModules", new ArrayList<String>((Set<String>) md.get("visitedModules")));
            memberDailyOut.add(copy);
        }
        List<Map<String, Object>> moduleDailyOut = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> mr : moduleDayMap.values()) {
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("module", mr.get("module"));
            row.put("day", mr.get("day"));
            row.put("visitUsers", ((Set<String>) mr.get("visitUsers")).size());
            row.put("writeUsers", ((Set<String>) mr.get("writeUsers")).size());
            row.put("writeCount", mr.get("writeCount"));
            row.put("createdCount", mr.get("createdCount"));
            row.put("closedCount", mr.get("closedCount"));
            row.put("funnel", mr.get("funnel"));
            moduleDailyOut.add(row);
        }

        List<Map<String, Object>> catalog = moduleCatalog();
        List<String> enabledModules = new ArrayList<String>();
        for (Map<String, Object> c : catalog) enabledModules.add(String.valueOf(c.get("key")));
        int activeMemberCount = 0;
        for (Map<String, Object> m : members) {
            if (!Boolean.TRUE.equals(m.get("disabled")) && !Boolean.TRUE.equals(m.get("isTestAccount"))) activeMemberCount++;
        }

        Map<String, Object> snap = new LinkedHashMap<String, Object>();
        snap.put("schemaVersion", "BiSourceSnapshotV1");
        snap.put("systemCode", "vend");
        snap.put("orgId", "vend");
        snap.put("orgName", "售卖机 ERP");
        snap.put("fromDay", fromDay);
        snap.put("toDay", toDay);
        snap.put("snapshotAt", Instant.ofEpochMilli(nowMs).toString());
        snap.put("usageTrackingAvailable", usageTrackingAvailable);
        snap.put("enabledModules", enabledModules);
        snap.put("moduleCatalog", catalog);
        snap.put("members", members);
        snap.put("memberDaily", memberDailyOut);
        snap.put("moduleDaily", moduleDailyOut);
        snap.put("frictionItems", frictionItems);
        snap.put("approvalsSummary", mapOf3("totalApproved", 0, "within24hCount", 0, "medianHours", null));
        snap.put("tasksSummary", mapOf3("dueCount", dueTasks, "completedOnTimeCount", doneTasks, "completedTotalCount", doneTasks));
        snap.put("guideSummary", mapOf4("totalActiveMembers", activeMemberCount, "completedMembers", 0, "completedPlaybooks", 0, "convertedToBizWriteMembers", 0));
        snap.put("aiSummary", mapOf3("sessionCount", aiSessions, "activeUsers", aiUsers.size(), "aiAssistedWrites", aiSessions));
        snap.put("qualitySummary", zeroQualitySummary());
        return snap;
    }

    private static boolean isTest(Map<String, Object> mem) { return mem != null && Boolean.TRUE.equals(mem.get("isTestAccount")); }

    private static Map<String, Object> ensureMemberDay(Map<String, Map<String, Object>> map, String uid, String day) {
        String key = uid + ":" + day;
        Map<String, Object> row = map.get(key);
        if (row == null) {
            row = new LinkedHashMap<String, Object>();
            row.put("extMemberId", uid); row.put("day", day); row.put("visited", false);
            row.put("visitHits", 0); row.put("visitActiveSec", 0);
            row.put("visitedModules", new LinkedHashSet<String>());
            row.put("bizWriteCount", 0); row.put("adminConfigCount", 0);
            row.put("moduleWrites", new LinkedHashMap<String, Integer>());
            row.put("moduleVisits", new LinkedHashMap<String, Integer>());
            row.put("authCount", 0); row.put("authFailCount", 0); row.put("deleteUndoCount", 0);
            row.put("switchAccountFlags", 0); row.put("aiAssistedCount", 0); row.put("guideCompletedCount", 0);
            map.put(key, row);
        }
        return row;
    }

    private static Map<String, Object> ensureModuleDay(Map<String, Map<String, Object>> map, String mod, String day) {
        String key = mod + ":" + day;
        Map<String, Object> row = map.get(key);
        if (row == null) {
            row = new LinkedHashMap<String, Object>();
            row.put("module", mod); row.put("day", day);
            row.put("visitUsers", new LinkedHashSet<String>()); row.put("writeUsers", new LinkedHashSet<String>());
            row.put("writeCount", 0); row.put("createdCount", 0); row.put("closedCount", 0);
            row.put("funnel", new LinkedHashMap<String, Integer>());
            map.put(key, row);
        }
        return row;
    }

    private static Map<String, Object> mapOf3(String k1, Object v1, String k2, Object v2, String k3, Object v3) {
        Map<String, Object> m = new LinkedHashMap<String, Object>(); m.put(k1, v1); m.put(k2, v2); m.put(k3, v3); return m;
    }

    private static Map<String, Object> mapOf4(String k1, Object v1, String k2, Object v2, String k3, Object v3, String k4, Object v4) {
        Map<String, Object> m = new LinkedHashMap<String, Object>(); m.put(k1, v1); m.put(k2, v2); m.put(k3, v3); m.put(k4, v4); return m;
    }

    private static Map<String, Object> zeroQualitySummary() {
        Map<String, Object> q = new LinkedHashMap<String, Object>();
        q.put("totalSingleAssets", 0); q.put("taggedAssets", 0); q.put("totalReceipts", 0); q.put("receiptsWithPhoto", 0);
        q.put("dirtyBrandCount", 0); q.put("duplicateEntityCount", 0); q.put("totalBizWritesWithDate", 0); q.put("avgEntryLagDays", null);
        return q;
    }
}
