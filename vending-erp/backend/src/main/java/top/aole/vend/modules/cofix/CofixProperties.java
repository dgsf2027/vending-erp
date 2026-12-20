package top.aole.vend.modules.cofix;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;

/**
 * 共修指挥台同源 HMAC 桥接配置（默认关闭，密钥只从 A 机 .env 注入，不入仓）。
 */
@Data
@ToString(exclude = "secret")
@Component
@ConfigurationProperties(prefix = "cofix.bridge")
public class CofixProperties {
    private boolean enabled = false;
    private String baseUrl = "https://bug.vvaix.com";
    private String secret = "";
    private int timeoutMs = 8000;
    private String publicBaseUrl = "https://bug.vvaix.com";

    public boolean isReady() {
        return enabled && secret != null && secret.trim().length() >= 16 && resolveOriginOrNull(baseUrl) != null;
    }

    public String normalizedBaseUrl() {
        String origin = resolveOriginOrNull(baseUrl);
        if (origin == null) {
            throw new CofixBridgeException(503, "COFIX_BRIDGE_MISCONFIGURED", "共修服务通道配置异常，请联系管理员");
        }
        return origin;
    }

    public String normalizedPublicBaseUrl() {
        String raw = publicBaseUrl == null ? "" : publicBaseUrl.trim();
        if (raw.isEmpty()) return "https://bug.vvaix.com";
        try {
            URI u = URI.create(raw);
            if (!"https".equalsIgnoreCase(u.getScheme())
                    || u.getHost() == null
                    || u.getUserInfo() != null
                    || u.getRawQuery() != null
                    || u.getRawFragment() != null) {
                return "https://bug.vvaix.com";
            }
            return raw.replaceAll("/+$", "");
        } catch (Exception e) {
            return "https://bug.vvaix.com";
        }
    }

    public int clampedTimeoutMs() {
        return Math.max(1000, Math.min(30000, timeoutMs));
    }

    public static String resolveOriginOrNull(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "https://bug.vvaix.com";
        try {
            URI u = URI.create(s);
            String scheme = u.getScheme();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || u.getHost() == null
                    || u.getUserInfo() != null
                    || u.getRawQuery() != null
                    || u.getRawFragment() != null) {
                return null;
            }
            int port = u.getPort();
            if (port == 0 || port > 65535) {
                return null;
            }
            String path = u.getRawPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                return null;
            }
            StringBuilder origin = new StringBuilder();
            origin.append(scheme.toLowerCase(Locale.ROOT)).append("://").append(u.getHost());
            if (port > 0) {
                origin.append(':').append(port);
            }
            return origin.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
