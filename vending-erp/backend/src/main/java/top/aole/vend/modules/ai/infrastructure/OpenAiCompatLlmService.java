package top.aole.vend.modules.ai.infrastructure;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.ILlmService;
import top.aole.vend.modules.ai.domain.LlmReply;
import top.aole.vend.modules.ai.service.AiPiiSanitizer;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 真网关实现:统一对接本地 8200 AI 中台 OpenAI 兼容协议 POST {AI_HUB_URL}/chat/completions。
 */
@Slf4j
@Service("openAiCompatLlmService")
@RequiredArgsConstructor
public class OpenAiCompatLlmService implements ILlmService {

    private final LlmProperties llmProperties;

    private final AtomicLong requestCount = new AtomicLong(0);

    public long getRequestCount() {
        return requestCount.get();
    }

    @Override
    public String chat(String prompt) {
        return chat(llmProperties.effectiveModel(), prompt).getText();
    }

    @Override
    public LlmReply chat(String model, String prompt) {
        if (!llmProperties.isConfigured()) {
            throw new BizException("本地 AI 中台未配置(AI_HUB_URL/AI_HUB_KEY 为空),拒绝外呼");
        }
        llmProperties.assertHubCompliant();
        requestCount.incrementAndGet();
        String url = llmProperties.effectiveBaseUrl().replaceAll("/+$", "") + "/chat/completions";
        String safePrompt = AiPiiSanitizer.sanitize(prompt);
        JSONObject body = new JSONObject();
        String chosenModel = (model == null || model.isEmpty()) ? llmProperties.effectiveModel() : model;
        body.set("model", (chosenModel == null || chosenModel.isEmpty()) ? "auto" : chosenModel);
        JSONArray messages = new JSONArray();
        messages.add(new JSONObject().set("role", "user").set("content", safePrompt));
        body.set("messages", messages);

        long start = System.currentTimeMillis();
        try (HttpResponse resp = HttpRequest.post(url)
                .header("Authorization", "Bearer " + llmProperties.effectiveApiKey())
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(60_000)
                .execute()) {
            if (!resp.isOk()) {
                throw new BizException("AI 中台返回 " + resp.getStatus() + ":" + abbreviate(resp.body()));
            }
            JSONObject json = JSONUtil.parseObj(resp.body());
            String text = json.getJSONArray("choices")
                    .getJSONObject(0).getJSONObject("message").getStr("content", "");
            JSONObject usage = json.getJSONObject("usage");
            LlmReply reply = new LlmReply(text,
                    usage == null ? null : usage.getInt("prompt_tokens"),
                    usage == null ? null : usage.getInt("completion_tokens"),
                    "openai-compat");
            log.info("[AI-Hub] {} 调用成功,{}ms,tokens {}/{}", body.getStr("model"),
                    System.currentTimeMillis() - start, reply.getTokensIn(), reply.getTokensOut());
            return reply;
        }
    }

    public LlmReply chatVision(String model, String prompt, byte[] image, String mime) {
        if (!llmProperties.isConfigured()) {
            throw new BizException("本地 AI 中台未配置,拒绝外呼(vision)");
        }
        llmProperties.assertHubCompliant();
        requestCount.incrementAndGet();
        String url = llmProperties.effectiveBaseUrl().replaceAll("/+$", "") + "/chat/completions";
        String safePrompt = AiPiiSanitizer.sanitize(prompt);
        String dataUrl = "data:" + mime + ";base64," + java.util.Base64.getEncoder().encodeToString(image);
        JSONArray content = new JSONArray();
        content.add(new JSONObject().set("type", "text").set("text", safePrompt));
        content.add(new JSONObject().set("type", "image_url")
                .set("image_url", new JSONObject().set("url", dataUrl)));
        JSONArray visionMessages = new JSONArray();
        visionMessages.add(new JSONObject().set("role", "user").set("content", content));
        JSONObject body = new JSONObject()
                .set("model", (model == null || model.isEmpty()) ? "auto" : model)
                .set("messages", visionMessages);
        try (HttpResponse resp = HttpRequest.post(url)
                .header("Authorization", "Bearer " + llmProperties.effectiveApiKey())
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(120_000)
                .execute()) {
            if (!resp.isOk()) {
                throw new BizException("AI 中台 vision 返回 " + resp.getStatus() + ":" + abbreviate(resp.body()));
            }
            JSONObject json = JSONUtil.parseObj(resp.body());
            String text = json.getJSONArray("choices")
                    .getJSONObject(0).getJSONObject("message").getStr("content", "");
            JSONObject usage = json.getJSONObject("usage");
            return new LlmReply(text,
                    usage == null ? null : usage.getInt("prompt_tokens"),
                    usage == null ? null : usage.getInt("completion_tokens"),
                    "openai-compat");
        }
    }

    private String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
