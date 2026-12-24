package top.aole.vend.modules.ai.service;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.modules.ai.domain.AiScenes;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本地 8200 AI 中台健康探活服务(ai-hub §4.28 + 铁律6):
 * - 30 秒本地缓存 + 2 秒超时,防前端轮询打爆网关;
 * - 严格区分 online / degraded / mock 三态,前端据此显示诚实状态横幅。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiHealthService {

    private static final long CACHE_TTL_MS = 30_000L;
    private static final int PROBE_TIMEOUT_MS = 2_000;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final LlmProperties llmProperties;

    private volatile Map<String, Object> cached;
    private volatile long cachedAtMs = 0L;

    public Map<String, Object> status(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && cached != null && (now - cachedAtMs) < CACHE_TTL_MS) {
            return new LinkedHashMap<>(cached);
        }
        Map<String, Object> result = probeNow();
        cached = result;
        cachedAtMs = now;
        return new LinkedHashMap<>(result);
    }

    public boolean isOnline() {
        return "online".equals(status(false).get("status"));
    }

    private Map<String, Object> probeNow() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("checkedAt", LocalDateTime.now().format(TS));
        resp.put("wiredSceneCount", AiScenes.all().stream().filter(AiScenes::isWired).count());
        resp.put("totalSceneCount", AiScenes.all().size());
        resp.put("piiSanitizerEnabled", true);
        resp.put("promptGuardEnabled", true);

        if (!llmProperties.isConfigured()) {
            resp.put("status", "mock");
            resp.put("configured", false);
            resp.put("hubUrl", "");
            resp.put("message", "未配置 AI_HUB_URL/AI_HUB_KEY,当前走 0ms 本地规则/Mock 兜底,零外呼");
            return resp;
        }
        resp.put("configured", true);
        resp.put("hubUrl", llmProperties.safeDisplayUrl());
        try {
            llmProperties.assertHubCompliant();
        } catch (Exception ex) {
            resp.put("status", "degraded");
            resp.put("message", ex.getMessage());
            return resp;
        }

        String healthUrl = llmProperties.healthzUrl();
        try (HttpResponse r = HttpRequest.get(healthUrl).timeout(PROBE_TIMEOUT_MS).execute()) {
            if (r.isOk()) {
                resp.put("status", "online");
                resp.put("message", "本地 8200 AI 中台在线");
                return resp;
            }
            resp.put("status", "degraded");
            resp.put("message", "8200 中台探活返回 HTTP " + r.getStatus() + ",已自动降级为本地规则兜底");
            return resp;
        } catch (Exception ex) {
            log.debug("[AiHealth] 8200 中台不可达({}):{}", healthUrl, ex.getMessage());
            resp.put("status", "degraded");
            resp.put("message", "8200 AI 中台暂不可达,核心业务已自动降级为本地规则/手工模式");
            return resp;
        }
    }
}
