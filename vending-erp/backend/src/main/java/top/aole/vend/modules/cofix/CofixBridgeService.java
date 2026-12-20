package top.aole.vend.modules.cofix;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import top.aole.vend.common.auth.AuthTokenService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 智慧园区售卖机 ERP 共修指挥台同源 HMAC-SHA256 桥接服务（纯 Java 8，零新依赖）：
 * - 强制绑定登录人身份 vend:<userId>，绝不透传跨人管理权限；
 * - 擦除手机号、身份证号与 URL 查询串/锚点/凭据；
 * - 校验图片附件白名单与大小上限；
 * - 禁用 3xx 重定向跟随并释放连接，防止 HMAC 头外泄或 SSRF；
 * - 原子滑动窗口限流：每人每分钟 5 次提报 / 20 次预览。
 */
@Service
public class CofixBridgeService {

    public static final String PROJECT_KEY = "vend";
    private static final long RATE_WINDOW_MS = 60_000L;
    private static final int SUBMIT_RATE_LIMIT = 5;
    private static final int PREVIEW_RATE_LIMIT = 20;
    private static final int MAX_ATTACHMENTS = 3;
    private static final int MAX_ATTACHMENT_DATA_URL_LEN = 3_200_000;
    private static final int MAX_REPRO_STEPS = 30;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    private static final Pattern TICKET_CODE_RE = Pattern.compile("^FB-\\d{1,10}$");
    private static final Pattern PHONE_RE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern ID_CARD_RE = Pattern.compile(
            "(?<!\\d)[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?!\\d)");
    private static final Pattern IMAGE_DATA_URL_RE = Pattern.compile(
            "^data:image/(?:png|jpeg|jpg|webp|gif);base64,[A-Za-z0-9+/=]+$", Pattern.CASE_INSENSITIVE);

    private static final Set<String> ALLOWED_KINDS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("bug", "ux", "ux_pain", "tweak", "feature", "wish", "question", "hallucination")));
    private static final Set<String> ALLOWED_LIST_STATUS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("open", "all", "closed", "verify")));
    private static final Set<String> INTERNAL_BRIDGE_CODES = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("BRIDGE_AUTH_INVALID", "BRIDGE_AUTH_EXPIRED", "BRIDGE_AUTH_REQUIRED",
                    "BRIDGE_PROJECT_REQUIRED", "BRIDGE_NOT_CONFIGURED")));

    public static final class UpstreamResponse {
        public final int status;
        public final String body;

        public UpstreamResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    public interface HttpTransport {
        UpstreamResponse send(String method, String url, Map<String, String> headers, String body, int timeoutMs)
                throws IOException;
    }

    private final CofixProperties props;
    private final ObjectMapper objectMapper;
    private final HttpTransport transport;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, List<Long>> submitHistory = new ConcurrentHashMap<String, List<Long>>();
    private final ConcurrentHashMap<String, List<Long>> previewHistory = new ConcurrentHashMap<String, List<Long>>();
    private final AtomicLong lastSubmitSweepMs = new AtomicLong(0L);
    private final AtomicLong lastPreviewSweepMs = new AtomicLong(0L);

    @Autowired
    public CofixBridgeService(CofixProperties props, ObjectMapper objectMapper) {
        this(props, objectMapper, defaultTransport(), System::currentTimeMillis);
    }

    CofixBridgeService(CofixProperties props, ObjectMapper objectMapper, HttpTransport transport, LongSupplier clock) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.transport = transport;
        this.clock = clock;
    }

    static HttpTransport defaultTransport() {
        return new HttpTransport() {
            @Override
            public UpstreamResponse send(
                    String method, String targetUrl, Map<String, String> headers, String body, int timeoutMs)
                    throws IOException {
                HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
                try {
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod(method);
                    conn.setConnectTimeout(timeoutMs);
                    conn.setReadTimeout(timeoutMs);
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                    if (body != null) {
                        conn.setDoOutput(true);
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        conn.setFixedLengthStreamingMode(bytes.length);
                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(bytes);
                        }
                    }
                    int code = conn.getResponseCode();
                    if (code >= 300 && code < 400) {
                        return new UpstreamResponse(code, "");
                    }
                    InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    String respText = readBoundedUtf8(is);
                    return new UpstreamResponse(code, respText);
                } finally {
                    conn.disconnect();
                }
            }
        };
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("enabled", props.isReady());
        out.put("projectKey", PROJECT_KEY);
        out.put("publicTicketBaseUrl", props.normalizedPublicBaseUrl() + "/p/" + PROJECT_KEY + "/tasks/");
        return out;
    }

    public Map<String, Object> previewTriage(AuthTokenService.Claims claims, Map<String, Object> raw) {
        assertReady();
        Map<String, Object> body = raw == null ? Collections.<String, Object>emptyMap() : raw;
        String cat = firstNonEmpty(str(body.get("category")), str(body.get("kind"))).trim().toLowerCase(Locale.ROOT);
        if (!cat.isEmpty() && !ALLOWED_KINDS.contains(cat)) {
            throw new CofixBridgeException(400, "INVALID_INPUT", "工单分类不受支持");
        }
        assertRateLimit(previewHistory, lastPreviewSweepMs, String.valueOf(claims.userId), PREVIEW_RATE_LIMIT, "预览过于频繁，请稍后再试");
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("content", truncate(scrubPii(str(body.get("content"))), 4000));
        payload.put("category", cat);
        payload.put("location", truncate(scrubPii(str(body.get("location"))), 120));
        payload.put("route", sanitizeRoutePath(str(body.get("route"))));
        int attCount = Math.max(0, Math.min(MAX_ATTACHMENTS, intVal(body.get("attachmentCount"), 0)));
        payload.put("attachmentCount", attCount);
        payload.put("techContext", sanitizeTechContext(asMap(body.get("techContext")), null, null, null, null));
        return requestBridge("POST", "/api/bridge/triage/preview", payload);
    }

    public Map<String, Object> createTicket(AuthTokenService.Claims claims, Map<String, Object> raw) {
        assertReady();
        Map<String, Object> body = raw == null ? Collections.<String, Object>emptyMap() : raw;

        String rawContent = str(body.get("content")).trim();
        if (rawContent.length() < 4 || rawContent.length() > 4000) {
            throw new CofixBridgeException(400, "INVALID_INPUT", "问题描述须在 4 至 4000 字之间");
        }
        String kind = firstNonEmpty(str(body.get("kind")), str(body.get("category"))).trim().toLowerCase(Locale.ROOT);
        if (!kind.isEmpty() && !ALLOWED_KINDS.contains(kind)) {
            throw new CofixBridgeException(400, "INVALID_INPUT", "工单分类不受支持");
        }

        String safeContent = scrubPii(rawContent);
        Map<String, Object> techIn = asMap(body.get("techContext"));
        String safeRoute = sanitizeRoutePath(firstNonEmpty(str(body.get("route")), str(techIn.get("route"))));

        Map<String, Object> structuredIn = asMap(body.get("structured"));
        Map<String, Object> safeStructured = new LinkedHashMap<String, Object>();
        safeStructured.put("location", truncate(scrubPii(firstNonEmpty(str(structuredIn.get("location")), str(body.get("location")))), 120));
        safeStructured.put("phenomenon", truncate(scrubPii(firstNonEmpty(str(structuredIn.get("phenomenon")), safeContent)), 4000));
        safeStructured.put("expected", truncate(scrubPii(str(structuredIn.get("expected"))), 800));

        List<Map<String, Object>> safeAttachments = sanitizeAttachments(body.get("attachments"));
        assertRateLimit(submitHistory, lastSubmitSweepMs, String.valueOf(claims.userId), SUBMIT_RATE_LIMIT, "提交过于频繁，请 1 分钟后再试");

        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("actor", buildActor(claims));
        payload.put("kind", kind);
        payload.put("content", safeContent);
        payload.put("isAnon", Boolean.TRUE.equals(body.get("isAnon")));
        payload.put("route", safeRoute);
        payload.put("structured", safeStructured);
        payload.put("techContext", sanitizeTechContext(
                techIn,
                safeRoute,
                firstNonEmpty(str(body.get("selector")), str(techIn.get("selector"))),
                firstNonEmpty(str(body.get("elementLabel")), str(techIn.get("elementLabel"))),
                firstNonEmpty(str(body.get("viewport")), str(techIn.get("viewport")))));
        payload.put("reproSteps", sanitizeReproSteps(body.get("reproSteps")));
        payload.put("sourceLoc", truncate(scrubPii(str(body.get("sourceLoc"))), 200));
        payload.put("voiceTranscript", truncate(scrubPii(str(body.get("voiceTranscript"))), 1000));
        payload.put("attachments", safeAttachments);

        return requestBridge("POST", "/api/bridge/tickets", payload);
    }

    public Map<String, Object> listMine(AuthTokenService.Claims claims, String status, Integer limit) {
        assertReady();
        Map<String, String> actor = buildActor(claims);
        int lim = limit == null ? 20 : Math.max(1, Math.min(50, limit));
        StringBuilder qs = new StringBuilder();
        qs.append("reporterUid=").append(urlEncode(actor.get("reporterUid")));
        qs.append("&limit=").append(lim);
        if (status != null && ALLOWED_LIST_STATUS.contains(status.trim())) {
            qs.append("&status=").append(urlEncode(status.trim()));
        }
        return requestBridge("GET", "/api/bridge/tickets?" + qs.toString(), null);
    }

    public Map<String, Object> getTicket(AuthTokenService.Claims claims, String rawCode) {
        assertReady();
        String code = assertValidCode(rawCode);
        Map<String, String> actor = buildActor(claims);
        String path = "/api/bridge/tickets/" + urlEncode(code) + "?reporterUid=" + urlEncode(actor.get("reporterUid"));
        return requestBridge("GET", path, null);
    }

    public Map<String, Object> confirmTicket(AuthTokenService.Claims claims, String rawCode, Map<String, Object> raw) {
        assertReady();
        String code = assertValidCode(rawCode);
        Map<String, Object> body = raw == null ? Collections.<String, Object>emptyMap() : raw;
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("actor", buildActor(claims));
        payload.put("note", truncate(scrubPii(str(body.get("note"))), 500));
        return requestBridge("POST", "/api/bridge/tickets/" + urlEncode(code) + "/confirm", payload);
    }

    public Map<String, Object> rejectTicket(AuthTokenService.Claims claims, String rawCode, Map<String, Object> raw) {
        return submitReasonAction(claims, rawCode, raw, "reject");
    }

    public Map<String, Object> reopenTicket(AuthTokenService.Claims claims, String rawCode, Map<String, Object> raw) {
        return submitReasonAction(claims, rawCode, raw, "reopen");
    }

    private Map<String, Object> submitReasonAction(
            AuthTokenService.Claims claims, String rawCode, Map<String, Object> raw, String action) {
        assertReady();
        String code = assertValidCode(rawCode);
        Map<String, Object> body = raw == null ? Collections.<String, Object>emptyMap() : raw;
        String reason = str(body.get("reason")).trim();
        if (reason.length() < 4 || reason.length() > 800) {
            throw new CofixBridgeException(400, "INVALID_INPUT", "请至少写明 4 个字的原因（不超过 800 字）");
        }
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("actor", buildActor(claims));
        payload.put("reason", scrubPii(reason));
        return requestBridge("POST", "/api/bridge/tickets/" + urlEncode(code) + "/" + action, payload);
    }

    private void assertReady() {
        if (!props.isReady()) {
            throw new CofixBridgeException(503, "COFIX_BRIDGE_DISABLED", "问题反馈通道尚未开启");
        }
    }

    private void assertRateLimit(
            ConcurrentHashMap<String, List<Long>> bucket, AtomicLong lastSweepMs, String userId, int limit, String msg) {
        long now = clock.getAsLong();
        long cutoff = now - RATE_WINDOW_MS;
        long prevSweep = lastSweepMs.get();
        if (bucket.size() > 500 && now - prevSweep >= RATE_WINDOW_MS && lastSweepMs.compareAndSet(prevSweep, now)) {
            for (String key : bucket.keySet()) {
                bucket.computeIfPresent(key, (k, list) -> {
                    list.removeIf(ts -> ts < cutoff);
                    return list.isEmpty() ? null : list;
                });
            }
        }
        AtomicBoolean exceeded = new AtomicBoolean(false);
        bucket.compute(userId, (k, existing) -> {
            List<Long> list = existing == null ? new ArrayList<Long>() : existing;
            list.removeIf(ts -> ts < cutoff);
            if (list.size() >= limit) {
                exceeded.set(true);
                return list;
            }
            list.add(now);
            return list;
        });
        if (exceeded.get()) {
            throw new CofixBridgeException(429, "RATE_LIMITED", msg);
        }
    }

    private Map<String, String> buildActor(AuthTokenService.Claims claims) {
        String uid = String.valueOf(claims.userId);
        String name = str(claims.name).trim();
        if (name.isEmpty()) name = "成员-" + uid;
        String role = str(claims.role).trim();
        if (role.isEmpty()) role = "售卖机成员";
        Map<String, String> actor = new LinkedHashMap<String, String>();
        actor.put("reporterUid", PROJECT_KEY + ":" + uid);
        actor.put("reporterName", truncate(scrubPii(name), 64));
        actor.put("roleName", truncate(scrubPii(role), 64));
        return actor;
    }

    private Map<String, Object> requestBridge(String method, String pathAndQuery, Map<String, Object> body) {
        String baseUrl = props.normalizedBaseUrl();
        String secret = props.getSecret().trim();
        String rawBody = "";
        if (body != null) {
            try {
                rawBody = objectMapper.writeValueAsString(body);
            } catch (Exception e) {
                throw new CofixBridgeException(400, "INVALID_JSON", "请求体序列化失败");
            }
        }

        Map<String, String> headers = signHeaders(secret, method, pathAndQuery, rawBody, clock.getAsLong());
        if (body != null) {
            headers.put("Content-Type", "application/json; charset=UTF-8");
        }

        UpstreamResponse resp;
        try {
            resp = transport.send(method, baseUrl + pathAndQuery, headers, body != null ? rawBody : null, props.clampedTimeoutMs());
        } catch (IOException e) {
            throw new CofixBridgeException(503, "COFIX_BRIDGE_UNREACHABLE", "共修服务暂时连不上，请稍后再试");
        }

        if (resp.status >= 300 && resp.status < 400) {
            throw new CofixBridgeException(503, "COFIX_BRIDGE_UNREACHABLE", "共修服务返回了非预期重定向");
        }

        Map<String, Object> json = parseJsonObjectOrNull(resp.body);
        if (resp.status < 200 || resp.status >= 300) {
            String upstreamCode = json != null && json.get("code") instanceof String
                    ? (String) json.get("code") : "COFIX_UPSTREAM_ERROR";
            String upstreamMsg = "共修服务处理失败";
            if (json != null) {
                if (json.get("error") instanceof String && !((String) json.get("error")).trim().isEmpty()) {
                    upstreamMsg = (String) json.get("error");
                } else if (json.get("message") instanceof String && !((String) json.get("message")).trim().isEmpty()) {
                    upstreamMsg = (String) json.get("message");
                }
            }
            if (INTERNAL_BRIDGE_CODES.contains(upstreamCode)) {
                throw new CofixBridgeException(503, "COFIX_BRIDGE_MISCONFIGURED", "共修服务通道配置异常，请联系管理员");
            }
            if (resp.status == 400 || resp.status == 403 || resp.status == 404 || resp.status == 409) {
                throw new CofixBridgeException(resp.status, upstreamCode, upstreamMsg);
            }
            if (resp.status == 413) {
                throw new CofixBridgeException(413, upstreamCode, "附件体积超过上限，请删减或压缩截图后重试");
            }
            throw new CofixBridgeException(503, "COFIX_UPSTREAM_UNAVAILABLE", "共修服务暂时不可用，请稍后再试");
        }

        if (json == null) {
            throw new CofixBridgeException(503, "COFIX_UPSTREAM_INVALID_RESPONSE", "共修服务返回了非预期响应，请稍后再试");
        }
        return json;
    }

    public static Map<String, String> signHeaders(
            String secret, String method, String pathAndQuery, String rawBody, long nowMs) {
        String ts = String.valueOf(nowMs);
        String bodyHash = sha256Hex(rawBody == null ? "" : rawBody);
        String payload = ts + "\n" + method.toUpperCase(Locale.ROOT) + "\n" + pathAndQuery + "\n" + bodyHash;
        String sig = hmacSha256Hex(secret, payload);
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("X-Bridge-Project", PROJECT_KEY);
        headers.put("X-Bridge-Ts", ts);
        headers.put("X-Bridge-Sig", sig);
        return headers;
    }

    public static String scrubPii(String input) {
        if (input == null || input.isEmpty()) return "";
        String s = PHONE_RE.matcher(input).replaceAll("1**********");
        return ID_CARD_RE.matcher(s).replaceAll("******************");
    }

    public static String sanitizeRoutePath(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String clean = raw.trim();
        if (clean.regionMatches(true, 0, "http://", 0, 7) || clean.regionMatches(true, 0, "https://", 0, 8)) {
            try {
                String p = URI.create(clean).getRawPath();
                clean = p == null ? "" : p;
            } catch (Exception e) {
                clean = clean.replaceFirst("(?i)^https?://[^/?#]*", "");
            }
        }
        int q = clean.indexOf('?');
        int h = clean.indexOf('#');
        int cut = -1;
        if (q >= 0 && h >= 0) cut = Math.min(q, h);
        else if (q >= 0) cut = q;
        else if (h >= 0) cut = h;
        String base = cut >= 0 ? clean.substring(0, cut) : clean;
        return truncate(scrubPii(base), 200);
    }

    private String assertValidCode(String rawCode) {
        String code = str(rawCode).trim().toUpperCase(Locale.ROOT);
        if (!TICKET_CODE_RE.matcher(code).matches()) {
            throw new CofixBridgeException(400, "INVALID_TICKET_CODE", "工单编号格式不正确");
        }
        return code;
    }

    private List<Map<String, Object>> sanitizeAttachments(Object raw) {
        if (!(raw instanceof List)) return Collections.emptyList();
        List<?> list = (List<?>) raw;
        if (list.size() > MAX_ATTACHMENTS) {
            throw new CofixBridgeException(400, "INVALID_INPUT", "最多支持上传 3 张图片附件");
        }
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Object item : list) {
            Map<String, Object> m = asMap(item);
            String dataUrl = str(m.get("dataUrl")).trim();
            if (dataUrl.isEmpty() || dataUrl.length() > MAX_ATTACHMENT_DATA_URL_LEN
                    || !IMAGE_DATA_URL_RE.matcher(dataUrl).matches()) {
                throw new CofixBridgeException(400, "INVALID_INPUT", "仅支持单张不超过 2.3MB 的 PNG/JPEG/WebP/GIF 图片附件");
            }
            Map<String, Object> att = new LinkedHashMap<String, Object>();
            String label = str(m.get("label")).trim();
            att.put("label", truncate(scrubPii(label.isEmpty() ? "screenshot" : label), 80));
            att.put("dataUrl", dataUrl);
            att.put("width", Math.max(0, Math.min(8000, intVal(m.get("width"), 0))));
            att.put("height", Math.max(0, Math.min(8000, intVal(m.get("height"), 0))));
            out.add(att);
        }
        return out;
    }

    private List<Map<String, Object>> sanitizeReproSteps(Object raw) {
        if (!(raw instanceof List)) return Collections.emptyList();
        List<?> list = (List<?>) raw;
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        int max = Math.min(MAX_REPRO_STEPS, list.size());
        for (int i = 0; i < max; i++) {
            Map<String, Object> step = asMap(list.get(i));
            Map<String, Object> clean = new LinkedHashMap<String, Object>();
            if (step.get("ts") instanceof Number) {
                clean.put("ts", ((Number) step.get("ts")).longValue());
            }
            if (step.get("atOffsetMs") instanceof Number) {
                long off = ((Number) step.get("atOffsetMs")).longValue();
                if (off >= 0) clean.put("atOffsetMs", off);
            }
            putIfNonEmpty(clean, "type", truncate(scrubPii(str(step.get("type"))), 32));
            putIfNonEmpty(clean, "target", truncate(scrubPii(str(step.get("target"))), 120));
            putIfNonEmpty(clean, "label", truncate(scrubPii(str(step.get("label"))), 120));
            putIfNonEmpty(clean, "path", sanitizeRoutePath(str(step.get("path"))));
            putIfNonEmpty(clean, "route", sanitizeRoutePath(str(step.get("route"))));
            putIfNonEmpty(clean, "selector", truncate(scrubPii(str(step.get("selector"))), 200));
            putIfNonEmpty(clean, "sourceLoc", truncate(scrubPii(str(step.get("sourceLoc"))), 200));
            out.add(clean);
        }
        return out;
    }

    private Map<String, Object> sanitizeTechContext(
            Map<String, Object> raw, String route, String selector, String elementLabel, String viewport) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        putIfNonEmpty(out, "route", sanitizeRoutePath(firstNonEmpty(route, str(raw.get("route")))));
        putIfNonEmpty(out, "selector", truncate(scrubPii(firstNonEmpty(selector, str(raw.get("selector")))), 200));
        putIfNonEmpty(out, "elementLabel", truncate(scrubPii(firstNonEmpty(elementLabel, str(raw.get("elementLabel")))), 120));
        putIfNonEmpty(out, "viewport", truncate(firstNonEmpty(viewport, str(raw.get("viewport"))), 40));
        putIfNonEmpty(out, "recentApiError", truncate(scrubPii(str(raw.get("recentApiError"))), 400));
        putIfNonEmpty(out, "consoleError", truncate(scrubPii(str(raw.get("consoleError"))), 400));
        return out;
    }

    private Map<String, Object> parseJsonObjectOrNull(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            Object parsed = objectMapper.readValue(raw, new TypeReference<Object>() {});
            if (parsed instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) parsed;
                return map;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readBoundedUtf8(InputStream is) throws IOException {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("upstream response too large");
                }
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String sha256Hex(String data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int v = b & 0xff;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map) return (Map<String, Object>) obj;
        return Collections.emptyMap();
    }

    private static String str(Object obj) {
        return obj == null ? "" : String.valueOf(obj);
    }

    private static int intVal(Object obj, int def) {
        if (obj instanceof Number) return ((Number) obj).intValue();
        try {
            return obj == null ? def : Integer.parseInt(String.valueOf(obj).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.trim().isEmpty()) return a;
        return b == null ? "" : b;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void putIfNonEmpty(Map<String, Object> m, String k, String v) {
        if (v != null && !v.isEmpty()) m.put(k, v);
    }
}
