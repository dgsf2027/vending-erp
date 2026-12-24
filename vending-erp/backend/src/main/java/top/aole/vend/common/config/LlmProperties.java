package top.aole.vend.common.config;

import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import top.aole.vend.common.exception.BizException;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 本地 8200 AI 中台统一配置(ai-hub §4.28):
 * - 优先读取 AI_HUB_URL / AI_HUB_KEY(标准 ENV / ai.hub.* 配置);
 * - 向下兼容旧 LLM_BASE_URL / LLM_API_KEY(未迁 ENV 前平滑过渡);
 * - 硬拒绝任何外部模型厂直连域名(api.openai.com/api.anthropic.com/dashscope 等),强制走本地 8200 中台;
 * - 未配 URL/Key 时自动断路走 mock/规则兜底,零外呼。
 */
@Data
@Component
@ConfigurationProperties(prefix = "llm")
public class LlmProperties {

    /** 严禁直连的模型厂域名清单(ai-hub §4.28) */
    public static final Set<String> FORBIDDEN_VENDOR_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "api.openai.com",
            "api.anthropic.com",
            "dashscope.aliyuncs.com",
            "api.deepseek.com",
            "api.moonshot.cn",
            "ark.cn-beijing.volces.com",
            "generativelanguage.googleapis.com",
            "spark-api-open.xf-yun.com",
            "open.bigmodel.cn"
    )));

    /** 标准中台地址(优先),ENV: AI_HUB_URL / prop: ai.hub.url */
    private String aiHubUrl = "";

    /** 标准中台内部 Key(优先,永不硬编码/入库),ENV: AI_HUB_KEY / prop: ai.hub.key */
    private String aiHubKey = "";

    /** 兼容旧字段:OpenAI 兼容网关地址,ENV: LLM_BASE_URL */
    private String baseUrl = "";

    /** 兼容旧字段:API Key,ENV: LLM_API_KEY */
    private String apiKey = "";

    /** 默认模型名,ENV: LLM_MODEL / AI_HUB_MODEL */
    private String model = "";

    @Autowired(required = false)
    private transient Environment environment;

    public String effectiveBaseUrl() {
        String direct = firstNonBlank(aiHubUrl, envProp("ai.hub.url"), envProp("AI_HUB_URL"), baseUrl);
        return direct == null ? "" : direct.trim();
    }

    public String effectiveApiKey() {
        String key = firstNonBlank(aiHubKey, envProp("ai.hub.key"), envProp("AI_HUB_KEY"), apiKey);
        return key == null ? "" : key.trim();
    }

    public String effectiveModel() {
        String m = firstNonBlank(model, envProp("ai.hub.model"), envProp("AI_HUB_MODEL"));
        return m == null ? "" : m.trim();
    }

    /** 是否已配置有效本地中台网关 */
    public boolean isConfigured() {
        String url = effectiveBaseUrl();
        String key = effectiveApiKey();
        return !url.isEmpty() && !key.isEmpty();
    }

    /** 校验目标网关严禁直连模型厂(ai-hub §4.28 硬拦截) */
    public void assertHubCompliant() {
        String url = effectiveBaseUrl();
        if (url.isEmpty()) {
            return;
        }
        String host = extractHost(url);
        if (host != null && isForbiddenVendorHost(host)) {
            throw new BizException("禁止直连模型厂域名(" + host + "),必须统一接入本地 8200 AI 中台(AI_HUB_URL)");
        }
    }

    public static boolean isForbiddenVendorHost(String host) {
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT).trim();
        for (String bad : FORBIDDEN_VENDOR_HOSTS) {
            if (lower.equals(bad) || lower.endsWith("." + bad)) {
                return true;
            }
        }
        return false;
    }

    /** 对外安全展示的中台地址(只保留 scheme + host + port,绝不泄露路径参数或密钥) */
    public String safeDisplayUrl() {
        String url = effectiveBaseUrl();
        if (url.isEmpty()) {
            return "";
        }
        try {
            URI uri = URI.create(url);
            int port = uri.getPort();
            return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "");
        } catch (Exception e) {
            return "(invalid-url)";
        }
    }

    /** 推算中台健康检查地址:将末尾 /v1 替换为 /healthz */
    public String healthzUrl() {
        String url = effectiveBaseUrl();
        if (url.isEmpty()) {
            return "";
        }
        String trimmed = url.replaceAll("/+$", "");
        if (trimmed.endsWith("/v1")) {
            return trimmed.substring(0, trimmed.length() - 3) + "/healthz";
        }
        return trimmed + "/healthz";
    }

    private String envProp(String key) {
        if (environment == null) {
            return null;
        }
        String val = environment.getProperty(key);
        return val == null || val.trim().isEmpty() ? null : val.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String extractHost(String url) {
        try {
            return URI.create(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }
}
