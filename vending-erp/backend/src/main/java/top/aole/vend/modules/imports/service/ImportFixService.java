package top.aole.vend.modules.imports.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.LlmReply;
import top.aole.vend.modules.ai.service.AiPiiSanitizer;
import top.aole.vend.modules.ai.service.AiPromptGuard;
import top.aole.vend.modules.ai.service.LlmGateway;
import top.aole.vend.modules.imports.domain.entity.ImportColmap;
import top.aole.vend.modules.imports.dto.ImportDtos;
import top.aole.vend.modules.imports.dto.ImportDtos.FixMapping;
import top.aole.vend.modules.imports.dto.ImportDtos.FixSuggestResp;
import top.aole.vend.modules.imports.mapper.ImportColmapMapper;
import top.aole.vend.modules.imports.service.ImportService.FixContext;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class ImportFixService {

    private final ImportService importService;
    private final LlmGateway llmGateway;
    private final ImportColmapMapper importColmapMapper;

    private static final String PROMPT_FP = "importfix-v2";
    private static final double SUGGEST_THRESHOLD = 0.5;

    public FixSuggestResp suggest(String token, boolean force) {
        FixContext ctx = importService.peekForFix(token);
        FixSuggestResp resp = new FixSuggestResp();
        resp.setToken(token);

        if (ctx.getMissingExpected().isEmpty()) {
            resp.setMode("无需修复(列都齐)");
            resp.setConfidence(BigDecimal.ONE);
            return resp;
        }

        if (!force) {
            ImportColmap mem = findMemory(ctx);
            if (mem != null && StrUtil.isNotBlank(mem.getColumnMapJson())) {
                List<FixMapping> memMappings = buildFromMemory(ctx, mem);
                if (memMappings != null) {
                    mem.setHitCount((mem.getHitCount() == null ? 1 : mem.getHitCount()) + 1);
                    importColmapMapper.updateById(mem);
                    LlmGateway.GatewayResult rec = llmGateway.record(LlmGateway.LlmTask.builder()
                            .scene(AiScenes.IMPORT_FIX)
                            .sceneLabel("导入自愈(模板记忆):" + ctx.getFileType())
                            .bizKey("mem:" + ctx.getFileType() + ":" + headerMd5(ctx))
                            .prompt("memory-hit:" + headerMd5(ctx))
                            .reasoning("0ms 命中历史已确认表头指纹(" + mem.getHitCount() + "次),免调大模型")
                            .inputDigest(inputDigest(ctx))
                            .confidence(computeConfidence(ctx, memMappings))
                            .confidenceSource("computed")
                            .promptFingerprint(PROMPT_FP)
                            .build(), LlmReply.rule(mem.getColumnMapJson()), false);
                    resp.setMappings(memMappings);
                    resp.setLlmCallId(rec.getCall().getId());
                    resp.setMemoryHit(true);
                    resp.setMode("历史模板记忆(0ms命中)");
                    resp.setConfidence(computeConfidence(ctx, memMappings));
                    return resp;
                }
            }
        }

        List<FixMapping> mappings = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (String expected : ctx.getMissingExpected()) {
            FixMapping m = new FixMapping();
            m.setExpected(expected);
            m.setRequired(isRequired(ctx, expected));
            List<String> ranked = rankCandidates(expected, ctx.getHeaders(), used);
            m.setCandidates(ranked);
            if (!ranked.isEmpty() && similarity(expected, ranked.get(0)) >= SUGGEST_THRESHOLD) {
                m.setSuggested(ranked.get(0));
                used.add(ranked.get(0));
                m.setReason("表头「" + ranked.get(0) + "」与「" + expected + "」最接近");
            } else {
                m.setReason(ranked.isEmpty() ? "没找到相近表头,请手动指定" : "没有足够接近的表头,请手动确认");
            }
            mappings.add(m);
        }

        LlmGateway.GatewayResult r = llmGateway.invoke(LlmGateway.LlmTask.builder()
                .scene(AiScenes.IMPORT_FIX)
                .sceneLabel("导入自愈:" + ctx.getFileType())
                .bizKey(ctx.getFileType() + ":" + headerMd5(ctx))
                .prompt(buildPrompt(ctx, mappings))
                .reasoning("规则按表头字符相似度初猜,8200 中台复核纠正;只允许选文件里真实存在的表头。")
                .inputDigest(inputDigest(ctx))
                .confidence(computeConfidence(ctx, mappings))
                .confidenceSource("computed")
                .promptFingerprint(PROMPT_FP)
                .fallbackText(toRuleJson(mappings))
                .build(), force);

        applyLlmOverride(r.getCall().getOutputText(), mappings, ctx.getHeaders());

        resp.setMappings(mappings);
        resp.setLlmCallId(r.getCall().getId());
        String model = r.getCall().getModel();
        if (r.isDegraded()) {
            resp.setMode("规则初猜(AI降级0ms兜底)");
        } else if (StrUtil.startWith(model, "mock") || "rule-0ms".equals(model)) {
            resp.setMode("规则初猜(mock断路)");
        } else {
            resp.setMode("AI 复核");
        }
        resp.setConfidence(computeConfidence(ctx, mappings));
        return resp;
    }

    public ImportDtos.PreviewResp applyAndRemember(String token, Map<String, String> columnMap) {
        FixContext beforeCtx = null;
        try {
            beforeCtx = importService.peekForFix(token);
        } catch (RuntimeException ignore) {}

        ImportDtos.PreviewResp resp = importService.applyFix(token, columnMap);
        if (beforeCtx != null && resp.isColumnsOk() && columnMap != null && !columnMap.isEmpty()) {
            saveMemory(beforeCtx, columnMap);
        }
        return resp;
    }

    private void saveMemory(FixContext ctx, Map<String, String> columnMap) {
        Map<String, String> clean = new LinkedHashMap<>();
        Set<String> validHeaders = new HashSet<>(ctx.getHeaders());
        for (Map.Entry<String, String> e : columnMap.entrySet()) {
            if (StrUtil.isNotBlank(e.getKey()) && StrUtil.isNotBlank(e.getValue()) && validHeaders.contains(e.getValue())) {
                clean.put(e.getKey().trim(), e.getValue().trim());
            }
        }
        if (clean.isEmpty()) return;
        String md5 = headerMd5(ctx);
        ImportColmap existing = findMemory(ctx);
        if (existing == null) {
            ImportColmap row = new ImportColmap();
            row.setTenantId("000000");
            row.setFileType(ctx.getFileType());
            row.setHeaderMd5(md5);
            row.setHeadersJson(JSONUtil.toJsonStr(ctx.getHeaders()));
            row.setColumnMapJson(JSONUtil.toJsonStr(clean));
            row.setHitCount(1);
            importColmapMapper.insert(row);
        } else {
            existing.setColumnMapJson(JSONUtil.toJsonStr(clean));
            existing.setHitCount((existing.getHitCount() == null ? 0 : existing.getHitCount()) + 1);
            importColmapMapper.updateById(existing);
        }
    }

    private ImportColmap findMemory(FixContext ctx) {
        return importColmapMapper.selectOne(new LambdaQueryWrapper<ImportColmap>()
                .eq(ImportColmap::getFileType, ctx.getFileType())
                .eq(ImportColmap::getHeaderMd5, headerMd5(ctx))
                .last("LIMIT 1"));
    }

    private List<FixMapping> buildFromMemory(FixContext ctx, ImportColmap mem) {
        try {
            JSONObject mapObj = JSONUtil.parseObj(mem.getColumnMapJson());
            Set<String> validHeaders = new HashSet<>(ctx.getHeaders());
            List<FixMapping> out = new ArrayList<>();
            int matchedRequired = 0;
            int totalRequired = 0;
            Set<String> used = new HashSet<>();
            for (String expected : ctx.getMissingExpected()) {
                boolean req = isRequired(ctx, expected);
                if (req) totalRequired++;
                FixMapping fm = new FixMapping();
                fm.setExpected(expected);
                fm.setRequired(req);
                String remembered = mapObj.getStr(expected);
                List<String> candidates = rankCandidates(expected, ctx.getHeaders(), used);
                if (StrUtil.isNotBlank(remembered) && validHeaders.contains(remembered)) {
                    fm.setSuggested(remembered);
                    fm.setReason("历史模板记忆命中(累计复用 " + (mem.getHitCount() == null ? 1 : mem.getHitCount()) + " 次)");
                    used.add(remembered);
                    if (!candidates.contains(remembered)) {
                        candidates.add(0, remembered);
                    }
                    if (req) matchedRequired++;
                } else {
                    fm.setReason("记忆中无此列,请确认");
                }
                fm.setCandidates(candidates);
                out.add(fm);
            }
            if (totalRequired > 0 && matchedRequired == 0) {
                return null;
            }
            return out;
        } catch (RuntimeException ex) {
            log.warn("读取列映射记忆失败,降级规则重算: {}", ex.getMessage());
            return null;
        }
    }

    private boolean isRequired(FixContext ctx, String expected) {
        for (String[] col : ctx.getSpec()) {
            if (col[0].equals(expected)) {
                return "1".equals(col[1]);
            }
        }
        return false;
    }

    private List<String> rankCandidates(String expected, List<String> headers, Set<String> used) {
        List<String> ranked = new ArrayList<>();
        headers.stream()
                .filter(h -> !used.contains(h))
                .map(h -> new Object[]{h, similarity(expected, h)})
                .filter(a -> (double) a[1] > 0.0)
                .sorted((a, b) -> Double.compare((double) b[1], (double) a[1]))
                .limit(3)
                .forEach(a -> ranked.add((String) a[0]));
        return ranked;
    }

    private double similarity(String a, String b) {
        if (StrUtil.isBlank(a) || StrUtil.isBlank(b)) {
            return 0;
        }
        Set<Character> sa = new HashSet<>();
        for (char c : a.toCharArray()) sa.add(c);
        Set<Character> sb = new HashSet<>();
        for (char c : b.toCharArray()) sb.add(c);
        Set<Character> inter = new HashSet<>(sa);
        inter.retainAll(sb);
        int max = Math.max(sa.size(), sb.size());
        return max == 0 ? 0 : (double) inter.size() / max;
    }

    private String buildPrompt(FixContext ctx, List<FixMapping> ruleGuess) {
        StringBuilder sb = new StringBuilder();
        sb.append(AiPromptGuard.DEFENSE_PREAMBLE).append("\n");
        sb.append("你是数据导入的列映射助手。厂家改了导出模板,请把系统期望的列名对到文件里真实存在的表头。\n");
        sb.append("文件类型:").append(ctx.getFileType()).append("\n");
        sb.append("缺失的期望列:").append(JSONUtil.toJsonStr(ctx.getMissingExpected())).append("\n");
        sb.append("规则初猜(供参考,可纠正):").append(toRuleJson(ruleGuess)).append("\n");
        sb.append(AiPromptGuard.wrapUntrusted("headers", AiPiiSanitizer.sanitize(JSONUtil.toJsonStr(ctx.getHeaders())))).append("\n");
        sb.append(AiPromptGuard.wrapUntrusted("sample_rows", AiPiiSanitizer.sanitize(JSONUtil.toJsonStr(ctx.getSampleRows())))).append("\n");
        sb.append("请只输出一个 JSON 对象,形如 {\"期望列名\":\"文件表头名\"};值必须是 headers 中真实表头之一,判断不了填 null。");
        return sb.toString();
    }

    private String toRuleJson(List<FixMapping> mappings) {
        Map<String, String> m = new LinkedHashMap<>();
        for (FixMapping fm : mappings) {
            m.put(fm.getExpected(), fm.getSuggested());
        }
        return JSONUtil.toJsonStr(m);
    }

    private String inputDigest(FixContext ctx) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("fileType", ctx.getFileType());
        d.put("headers", ctx.getHeaders());
        d.put("missing", ctx.getMissingExpected());
        return JSONUtil.toJsonStr(d);
    }

    private BigDecimal computeConfidence(FixContext ctx, List<FixMapping> mappings) {
        long reqMissing = mappings.stream().filter(FixMapping::isRequired).count();
        if (reqMissing == 0) {
            return BigDecimal.ONE;
        }
        long reqHit = mappings.stream()
                .filter(FixMapping::isRequired)
                .filter(m -> StrUtil.isNotBlank(m.getSuggested()))
                .count();
        return BigDecimal.valueOf(reqHit)
                .divide(BigDecimal.valueOf(reqMissing), 2, RoundingMode.HALF_UP);
    }

    private void applyLlmOverride(String output, List<FixMapping> mappings, List<String> validHeaders) {
        if (StrUtil.isBlank(output)) return;
        String json = extractJson(output);
        if (json == null) return;
        JSONObject obj;
        try {
            obj = JSONUtil.parseObj(json);
            AiPromptGuard.assertNoDecisionKeys(obj);
        } catch (RuntimeException e) {
            log.warn("导入自愈 LLM 输出校验未通过,沿用规则初猜: {}", e.getMessage());
            return;
        }
        Set<String> valid = new HashSet<>(validHeaders);
        for (FixMapping m : mappings) {
            if (!obj.containsKey(m.getExpected())) continue;
            String v = obj.getStr(m.getExpected());
            if (StrUtil.isNotBlank(v) && valid.contains(v)) {
                if (!v.equals(m.getSuggested())) {
                    m.setSuggested(v);
                    m.setReason("AI 复核:选定「" + v + "」");
                    if (!m.getCandidates().contains(v)) {
                        m.getCandidates().add(0, v);
                    }
                }
            }
        }
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return null;
    }

    private String bizKey(FixContext ctx) {
        List<String> sorted = new ArrayList<>(ctx.getHeaders());
        sorted.sort(String::compareTo);
        return ctx.getFileType() + "|" + String.join(",", sorted);
    }

    private String headerMd5(FixContext ctx) {
        return DigestUtil.md5Hex(bizKey(ctx));
    }
}
