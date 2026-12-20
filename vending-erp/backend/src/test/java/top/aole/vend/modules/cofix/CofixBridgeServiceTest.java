package top.aole.vend.modules.cofix;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import top.aole.vend.common.auth.AuthTokenService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CofixBridgeServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static AuthTokenService.Claims makeClaims(long id, String name, String role) throws Exception {
        Constructor<AuthTokenService.Claims> ctor =
                AuthTokenService.Claims.class.getDeclaredConstructor(long.class, String.class, String.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(id, name, role, System.currentTimeMillis() / 1000 + 3600);
    }

    @Test
    void disabledShortSecretAndToStringRedaction() throws Exception {
        CofixProperties props = new CofixProperties();
        props.setEnabled(true);
        props.setSecret("too-short");
        assertFalse(props.toString().contains("too-short"));
        CofixBridgeService svc = new CofixBridgeService(props, mapper);
        assertEquals(Boolean.FALSE, svc.getStatus().get("enabled"));

        AuthTokenService.Claims user = makeClaims(42L, "王店长", "店长");
        CofixBridgeException ex = assertThrows(CofixBridgeException.class, () -> svc.listMine(user, "all", 20));
        assertEquals(503, ex.getStatus());
        assertEquals("COFIX_BRIDGE_DISABLED", ex.getCode());
    }

    @Test
    void piiScrubbingAndOriginValidation() {
        String out = CofixBridgeService.scrubPii("联系 13800138000 身份证 44010619920202123X 异常");
        assertFalse(out.contains("13800138000"));
        assertFalse(out.contains("44010619920202123X"));
        assertTrue(out.contains("1**********"));
        assertTrue(out.contains("******************"));

        assertEquals("/purchase/1**********", CofixBridgeService.sanitizeRoutePath("https://u:p@vend.vvaix.com/purchase/13912345678?tok=abc#h"));
        assertNull(CofixProperties.resolveOriginOrNull("https://bug.vvaix.com/extra"));
        assertNull(CofixProperties.resolveOriginOrNull("https://u:p@bug.vvaix.com"));
        assertNull(CofixProperties.resolveOriginOrNull("http://bug.vvaix.com:0"));
        assertEquals("http://host.docker.internal:8780", CofixProperties.resolveOriginOrNull("http://host.docker.internal:8780/"));

        CofixProperties p = new CofixProperties();
        p.setPublicBaseUrl("https://u:p@evil.example?a=1");
        assertEquals("https://bug.vvaix.com", p.normalizedPublicBaseUrl());
    }

    @Test
    void endToEndRealDefaultTransportHmacRedirectCapRateLimitAndErrorIsolation() throws Exception {
        final String secret = "vend-unit-test-hmac-secret-2026-01";
        final List<String> seen = new ArrayList<String>();
        final AtomicReference<String> mode = new AtomicReference<String>("ok");
        final AtomicReference<Map<String, Object>> lastReqBody = new AtomicReference<Map<String, Object>>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                String raw = readAll(ex.getRequestBody());
                String method = ex.getRequestMethod();
                String uri = ex.getRequestURI().toString();
                String ts = ex.getRequestHeaders().getFirst("X-Bridge-Ts");
                String sig = ex.getRequestHeaders().getFirst("X-Bridge-Sig");
                String proj = ex.getRequestHeaders().getFirst("X-Bridge-Project");

                assertEquals("vend", proj);
                assertEquals(expectedSig(secret, ts, method, uri, raw), sig);
                seen.add(method + " " + uri);
                if (!raw.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> parsed = mapper.readValue(raw, Map.class);
                    lastReqBody.set(parsed);
                }

                String m = mode.get();
                if ("redirect302".equals(m)) {
                    ex.getResponseHeaders().set("Location", "http://127.0.0.1/steal");
                    respond(ex, 302, "text/plain", "redirect");
                    return;
                }
                if ("oversize".equals(m)) {
                    byte[] big = new byte[4 * 1024 * 1024 + 1024];
                    Arrays.fill(big, (byte) 'a');
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, big.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(big); }
                    return;
                }
                if ("html200".equals(m)) {
                    respond(ex, 200, "text/html", "<html>proxy</html>");
                    return;
                }
                if ("hmac403".equals(m)) {
                    respond(ex, 403, "application/json", "{\"code\":\"BRIDGE_AUTH_INVALID\",\"error\":\"bad hmac\"}");
                    return;
                }
                if ("500".equals(m)) {
                    respond(ex, 500, "application/json", "{\"code\":\"DB_CRASH\",\"error\":\"raw internal sql error\"}");
                    return;
                }
                if ("413".equals(m)) {
                    respond(ex, 413, "application/json", "{\"code\":\"PAYLOAD_TOO_LARGE\",\"error\":\"too big\"}");
                    return;
                }
                if ("GET".equals(method) && uri.startsWith("/api/bridge/tickets?")) {
                    respond(ex, 200, "application/json", "{\"items\":[{\"code\":\"FB-601\",\"status\":\"wait_reporter_confirm\"}],\"total\":1}");
                    return;
                }
                respond(ex, "POST".equals(method) && "/api/bridge/tickets".equals(uri) ? 201 : 200,
                        "application/json", "{\"ticket\":{\"code\":\"FB-601\",\"status\":\"pending\"},\"deduplicated\":false}");
            }
        });
        server.start();

        try {
            CofixProperties props = new CofixProperties();
            props.setEnabled(true);
            props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.setSecret(secret);
            props.setTimeoutMs(5000);

            AtomicLong now = new AtomicLong(1_790_000_000_000L);
            // Exercise production defaultTransport() directly!
            CofixBridgeService svc = new CofixBridgeService(props, mapper, CofixBridgeService.defaultTransport(), now::get);
            AuthTokenService.Claims user = makeClaims(7L, "陈老板", "老板");

            // 1. Illegal SVG attachment rejected with 400 (does NOT consume rate limit)
            Map<String, Object> badBody = new LinkedHashMap<String, Object>();
            badBody.put("kind", "bug");
            badBody.put("content", "测试上传非法 SVG 附件拦截");
            Map<String, Object> svgAtt = new LinkedHashMap<String, Object>();
            svgAtt.put("dataUrl", "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=");
            badBody.put("attachments", Collections.singletonList(svgAtt));
            assertEquals(400, assertThrows(CofixBridgeException.class, () -> svc.createTicket(user, badBody)).getStatus());

            // 2. Valid create with uppercase/spaced kind, PII scrub, reproSteps & PNG attachment
            Map<String, Object> goodBody = new LinkedHashMap<String, Object>();
            goodBody.put("kind", " BUG ");
            goodBody.put("content", "供应商 13800138000 采购单保存后金额未刷新");
            goodBody.put("route", "/purchase?token=xyz#top");
            Map<String, Object> step = new LinkedHashMap<String, Object>();
            step.put("type", "click");
            step.put("atOffsetMs", 820);
            step.put("route", "/purchase?a=1");
            step.put("selector", "button.save");
            step.put("sourceLoc", "Purchase.vue:18");
            goodBody.put("reproSteps", Collections.singletonList(step));
            Map<String, Object> pngAtt = new LinkedHashMap<String, Object>();
            pngAtt.put("label", "shot");
            pngAtt.put("dataUrl", "data:image/png;base64,iVBORw0KGgo=");
            goodBody.put("attachments", Collections.singletonList(pngAtt));

            assertNotNull(svc.createTicket(user, goodBody).get("ticket"));
            assertEquals("bug", lastReqBody.get().get("kind"));
            @SuppressWarnings("unchecked")
            Map<String, Object> actor = (Map<String, Object>) lastReqBody.get().get("actor");
            assertEquals("vend:7", actor.get("reporterUid"));
            assertFalse(String.valueOf(lastReqBody.get().get("content")).contains("13800138000"));
            assertEquals("/purchase", lastReqBody.get().get("route"));

            // 3. listMine / get / confirm / reject / reopen
            assertEquals(1, ((Number) svc.listMine(user, "all", 30).get("total")).intValue());
            svc.getTicket(user, "FB-601");
            svc.confirmTicket(user, "FB-601", Collections.<String, Object>singletonMap("note", "已解决"));
            assertThrows(CofixBridgeException.class, () -> svc.rejectTicket(user, "FB-601", Collections.<String, Object>singletonMap("reason", "短")));
            svc.rejectTicket(user, "FB-601", Collections.<String, Object>singletonMap("reason", "复测仍然报错需要继续修"));
            svc.reopenTicket(user, "FB-601", Collections.<String, Object>singletonMap("reason", "上线三天后问题再次复现"));
            assertTrue(seen.contains("POST /api/bridge/tickets/FB-601/reopen"));

            // 4. Redirect 302, >4MB response, HTML 200, HMAC 403, upstream 500 masking, 413
            mode.set("redirect302");
            assertEquals("COFIX_BRIDGE_UNREACHABLE", assertThrows(CofixBridgeException.class, () -> svc.listMine(user, "all", 10)).getCode());
            assertFalse(seen.stream().anyMatch(s -> s.contains("/steal")));

            mode.set("oversize");
            assertEquals("COFIX_BRIDGE_UNREACHABLE", assertThrows(CofixBridgeException.class, () -> svc.listMine(user, "all", 10)).getCode());

            mode.set("html200");
            assertEquals("COFIX_UPSTREAM_INVALID_RESPONSE", assertThrows(CofixBridgeException.class, () -> svc.listMine(user, "all", 10)).getCode());

            mode.set("hmac403");
            assertEquals("COFIX_BRIDGE_MISCONFIGURED", assertThrows(CofixBridgeException.class, () -> svc.listMine(user, "all", 10)).getCode());

            mode.set("500");
            CofixBridgeException ex500 = assertThrows(CofixBridgeException.class, () -> svc.listMine(user, "all", 10));
            assertEquals(503, ex500.getStatus());
            assertFalse(ex500.getMessage().contains("sql"));

            mode.set("413");
            assertEquals(413, assertThrows(CofixBridgeException.class, () -> svc.createTicket(user, goodBody)).getStatus());

            // 5. Rate limit: 2 creates so far (1 ok + 1 413) -> 3 more ok -> 6th returns 429
            mode.set("ok");
            for (int i = 0; i < 3; i++) svc.createTicket(user, goodBody);
            assertEquals(429, assertThrows(CofixBridgeException.class, () -> svc.createTicket(user, goodBody)).getStatus());

            now.addAndGet(61_000L);
            assertNotNull(svc.createTicket(user, goodBody).get("ticket"));
        } finally {
            server.stop(0);
        }
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = is.read(buf)) != -1) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange ex, int status, String ct, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static String expectedSig(String secret, String ts, String method, String uri, String rawBody) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bh = md.digest(rawBody.getBytes(StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte b : bh) { int v = b & 0xff; if (v < 16) h.append('0'); h.append(Integer.toHexString(v)); }
            String payload = ts + "\n" + method + "\n" + uri + "\n" + h.toString();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder s = new StringBuilder();
            for (byte b : sig) { int v = b & 0xff; if (v < 16) s.append('0'); s.append(Integer.toHexString(v)); }
            return s.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
