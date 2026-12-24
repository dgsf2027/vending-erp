package top.aole.vend.modules.ai.interfaces;

import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import top.aole.vend.common.result.R;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.IPdcaDraftService;
import top.aole.vend.modules.ai.service.AiGovernanceService;
import top.aole.vend.modules.ai.service.AiHealthService;
import top.aole.vend.modules.ai.service.AiRoleGuard;
import top.aole.vend.modules.ai.service.AiModelRouteService;
import top.aole.vend.modules.ai.service.AliasSuggestService;
import top.aole.vend.modules.ai.service.AnomalyService;
import top.aole.vend.modules.ai.service.CredentialOcrService;
import top.aole.vend.modules.ai.service.DashboardDecisionService;
import top.aole.vend.modules.ai.service.AiConfigAssistService;
import top.aole.vend.modules.ai.service.EntityCheckupService;
import top.aole.vend.modules.ai.service.InsightService;
import top.aole.vend.modules.ai.service.LlmTransparencyService;
import top.aole.vend.modules.ai.service.NlQueryService;
import top.aole.vend.modules.basedata.interfaces.Operators;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 接入点全家桶统一接口(M4-5)。
 * 铁律:所有结论走 LlmGateway(mock 断路/24h idempotent/四件套落库);模型可切换不写死。
 */
@Api(tags = "AI · 接入点全家桶(mock 网关,真 key 后一键启用)")
@RestController
@RequestMapping("/v1/ai")
@RequiredArgsConstructor
public class AiController {

    private final AiModelRouteService routeService;
    private final AliasSuggestService aliasSuggestService;
    private final CredentialOcrService credentialOcrService;
    private final InsightService insightService;
    private final AnomalyService anomalyService;
    private final NlQueryService nlQueryService;
    private final IPdcaDraftService pdcaDraftService;
    private final LlmTransparencyService transparencyService;
    private final AiHealthService aiHealthService;
    private final AiGovernanceService governanceService;
    private final DashboardDecisionService dashboardDecisionService;
    private final EntityCheckupService entityCheckupService;
    private final AiConfigAssistService configAssistService;

    // ============================== 设置中心:AI 模型配置 ==============================

    @ApiOperation("模型路由表:12 接入点 + 默认模型 + 当前覆盖 + 期数/是否已挂接")
    @GetMapping("/models")
    public R<List<Map<String, Object>>> models() {
        Map<String, String> overrides = routeService.allOverrides();
        List<Map<String, Object>> list = new ArrayList<>();
        for (AiScenes s : AiScenes.all()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", s.getKey());
            row.put("label", s.getLabel());
            row.put("description", s.getDescription());
            row.put("defaultModel", s.getDefaultModel());
            row.put("configuredModel", overrides.get(s.getKey()));
            row.put("effectiveModel", routeService.resolve(s));
            row.put("phase", s.getPhase());
            row.put("wired", s.isWired());
            list.add(row);
        }
        return R.ok(list);
    }

    @Data
    public static class SetModelReq {
        private String scene;
        private String model;
    }

    @ApiOperation("设置某接入点模型(空=清覆盖回默认;写 op_log)")
    @PutMapping("/models")
    public R<Void> setModel(@RequestBody SetModelReq req,
                            @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        routeService.setModel(AiScenes.byKey(req.getScene()), req.getModel(), Operators.resolve(userName));
        return R.ok();
    }

    // ============================== #1 别名归集复核 ==============================

    @ApiOperation("#1 生成别名绑定建议(规则打分,写回 alias_pending.suggest/confidence/llm_call_id)")
    @PostMapping("/alias/suggest")
    public R<Map<String, Object>> aliasSuggest(@RequestParam(defaultValue = "false") boolean force) {
        return R.ok(aliasSuggestService.suggestAll(force));
    }

    // ============================== #2 凭证识别 ==============================

    @ApiOperation("#2 顶部翻转凭证预览(图片/PDF/一句话财务说明 -> 分类+防重+待付匹配+暂存附件)")
    @PostMapping("/ocr/preview")
    public R<CredentialOcrService.VoucherPreviewResp> ocrPreview(
            @RequestParam(value = "file", required = false) org.springframework.web.multipart.MultipartFile file,
            @RequestParam(value = "rawText", required = false) String rawText,
            @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(credentialOcrService.previewVoucher(file, rawText, Operators.resolve(userName)));
    }

    @Data
    public static class BindTempVoucherReq {
        private String tempToken;
        private String refType;
        private Long refId;
        private String attType;
    }

    @ApiOperation("#2 将顶部暂存凭证一步正式绑定到刚建好的单据")
    @PostMapping("/ocr/bind-temp")
    public R<Long> bindTempVoucher(
            @RequestBody BindTempVoucherReq req,
            @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(credentialOcrService.bindTemp(
                req.getTempToken(), req.getRefType(), req.getRefId(), req.getAttType(), null, Operators.resolve(userName)));
    }

    @ApiOperation("#2 识别凭证 → 金额/日期/对方(预填表单可人工改;写 attachment.ocr_json)")
    @PostMapping("/ocr/{attachmentId}")
    public R<Object> ocr(@PathVariable Long attachmentId,
                         @RequestParam(defaultValue = "false") boolean force) {
        return R.ok(credentialOcrService.recognize(attachmentId, force));
    }

    // ============================== #3 解释层扩点 ==============================

    @ApiOperation("#3 经营解读(subScene=stocktake-diff/settlement-diff/asset-mom/money-overview; 资金/资产项限老板/财务)")
    @GetMapping("/insight/{subScene}")
    public R<Map<String, Object>> insight(@PathVariable String subScene,
                                          @RequestParam(defaultValue = "false") boolean force,
                                          @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(insightService.generate(subScene, force, AiRoleGuard.resolve(userRole)));
    }

    // ============================== P1-1 驾驶舱 / BI 2 分钟决策卡 ==============================

    @ApiOperation("P1-1 2 分钟经营决策卡(scope=dashboard|bi; 按角色自动过滤财务证据)")
    @GetMapping("/decision-card/{scope}")
    public R<Map<String, Object>> decisionCard(
            @PathVariable String scope,
            @RequestParam(required = false) String month,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        String role = AiRoleGuard.resolve(userRole);
        if ("dashboard".equalsIgnoreCase(scope)) {
            return R.ok(dashboardDecisionService.dashboardCard(month, role, force));
        }
        if ("bi".equalsIgnoreCase(scope)) {
            return R.ok(dashboardDecisionService.biCard(month, role, force));
        }
        throw new top.aole.vend.common.exception.BizException("未知决策卡范围:" + scope + "(仅支持 dashboard/bi)");
    }

    // ============================== #4 异常侦探 ==============================

    @ApiOperation("#4 异常清单(纯规则侦测:销量骤变/盘差/结算差异)")
    @GetMapping("/anomalies")
    public R<List<AnomalyService.Anomaly>> anomalies() {
        return R.ok(anomalyService.detect());
    }

    @Data
    public static class ExplainReq {
        /** 只收异常定位 key,服务端重新 detect() 用自算 metrics 起草(P1-2:不吃客户端数字/幂等键) */
        private String key;
    }

    @ApiOperation("#4 给一条异常挂 LLM 归因叙事(只收 key,服务端重侦测定位,不信客户端数字)")
    @PostMapping("/anomalies/explain")
    public R<Map<String, Object>> anomalyExplain(@RequestBody ExplainReq req,
                                                 @RequestParam(defaultValue = "false") boolean force) {
        return R.ok(anomalyService.explainByKey(req == null ? null : req.getKey(), force));
    }

    // ============================== #6 NL 查数 ==============================

    @ApiOperation("#6 自然语言查数(只读白名单视图+角色围栏+LIMIT)")
    @GetMapping("/nl-query")
    public R<NlQueryService.QueryResult> nlQuery(@RequestParam String q,
                                                 @RequestParam(defaultValue = "false") boolean force,
                                                 @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(nlQueryService.ask(q, force, AiRoleGuard.resolve(userRole)));
    }

    @ApiOperation("#6 常见问题建议(按角色过滤可见视图 chips)")
    @GetMapping("/nl-query/suggestions")
    public R<List<String>> nlSuggestions(@RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(nlQueryService.suggestions(AiRoleGuard.resolve(userRole)));
    }

    // ============================== #7 PDCA 起草 ==============================

    @ApiOperation("#7 起草改进措施+验证指标(C 指标红灯 → 措施草案;走网关落四件套+24h idempotent)")
    @PostMapping("/pdca/draft")
    public R<IPdcaDraftService.PdcaDraftResult> pdcaDraft(
            @RequestBody IPdcaDraftService.PdcaDraftReq req) {
        return R.ok(pdcaDraftService.draft(req));
    }

    // ============================== 透明四件套 ==============================

    @ApiOperation("🔬 AI 过程四件套(推理/输出/置信/原始数据),前端 LlmTransparencyBadge 用")
    @GetMapping("/transparency/{llmCallId}")
    public R<Map<String, Object>> transparency(@PathVariable Long llmCallId) {
        return R.ok(transparencyService.detail(llmCallId));
    }

    // ============================== 8200 中台探活 / 治理策略 / 推翻反馈 ==============================

    @ApiOperation("本地 8200 AI 中台健康状态探活(online/degraded/mock)")
    @GetMapping("/health")
    public R<Map<String, Object>> health(@RequestParam(defaultValue = "false") boolean force) {
        return R.ok(aiHealthService.status(force));
    }

    @ApiOperation("记录人工采纳/修改/推翻/撤销 AI 建议(30天超15%自动熔断)")
    @PostMapping("/feedback")
    public R<Map<String, Object>> feedback(@RequestBody AiGovernanceService.FeedbackReq req,
                                           @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(governanceService.recordFeedback(req, Operators.resolve(userName)));
    }

    @ApiOperation("查看 AI 场景放权与自动熔断策略表")
    @GetMapping("/policies")
    public R<List<Map<String, Object>>> policies() {
        return R.ok(governanceService.listPolicies());
    }

    @Data
    public static class PolicyReq {
        private String rolloutMode;
    }

    @ApiOperation("更新场景放权档位(OFF/SHADOW/ENABLED,仅老板角色)")
    @PutMapping("/policies/{scene}")
    public R<Object> updatePolicy(@PathVariable String scene,
                                  @RequestBody PolicyReq req,
                                  @RequestHeader(value = Operators.HEADER, required = false) String userName,
                                  @RequestHeader(value = "X-User-Role", required = false) String role) {
        return R.ok(governanceService.updatePolicy(scene, req == null ? null : req.getRolloutMode(),
                Operators.resolve(userName), AiRoleGuard.resolve(role)));
    }

    // ============================== P2-1 三大实体 AI 体检 + #8 选品 + #10 议价 ==============================

    @ApiOperation("P2-1 单品 AI 体检(非老板/财务自动隐藏成本与毛利)")
    @GetMapping("/checkup/product/{id}")
    public R<Map<String, Object>> checkupProduct(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(entityCheckupService.productCheckup(id, AiRoleGuard.resolve(userRole), force));
    }

    @ApiOperation("P2-1 机器 AI 体检 + #8 货道选品腾挪建议")
    @GetMapping("/checkup/machine/{id}")
    public R<Map<String, Object>> checkupMachine(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(entityCheckupService.machineCheckup(id, AiRoleGuard.resolve(userRole), force));
    }

    @ApiOperation("P2-1 员工 AI 工作负荷画像(强权限围栏: 仅老板或本人可查,他人403)")
    @GetMapping("/checkup/staff/{name}")
    public R<Map<String, Object>> checkupStaff(
            @PathVariable String name,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = Operators.HEADER, required = false) String userName,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(entityCheckupService.staffCheckup(name, Operators.resolve(userName), AiRoleGuard.resolve(userRole), force));
    }

    @ApiOperation("P2-1 #10 供应商议价参谋(限老板/财务,非财务403)")
    @GetMapping("/bargain/supplier/{id}")
    public R<Map<String, Object>> bargainSupplier(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean force,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(entityCheckupService.supplierBargain(id, AiRoleGuard.resolve(userRole), force));
    }

    // ============================== P2-2 大白话参数配置试算 + 任务排班起草 ==============================

    @Data
    public static class NlConfigReq {
        private String rawText;
        private boolean force;
    }

    @ApiOperation("P2-2 补货参数大白话解析 + ReplenishCalc 只读改前/改后试算预览")
    @PostMapping("/config-assist/replenish-simulate")
    public R<Map<String, Object>> simulateReplenishConfig(
            @RequestBody NlConfigReq req,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(configAssistService.simulateReplenishConfig(
                req == null ? null : req.getRawText(), AiRoleGuard.resolve(userRole), req != null && req.isForce()));
    }

    @ApiOperation("P2-2 固定任务大白话起草 + TaskService.isDue() 未来 14 天排班预览")
    @PostMapping("/config-assist/task-draft")
    public R<Map<String, Object>> draftRoutineTask(
            @RequestBody NlConfigReq req,
            @RequestHeader(value = "X-User-Role", required = false) String userRole) {
        return R.ok(configAssistService.draftRoutineTask(
                req == null ? null : req.getRawText(), AiRoleGuard.resolve(userRole), req != null && req.isForce()));
    }
}
