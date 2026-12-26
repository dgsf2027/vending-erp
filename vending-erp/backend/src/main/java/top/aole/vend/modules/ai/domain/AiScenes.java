package top.aole.vend.modules.ai.domain;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.Arrays;
import java.util.List;

/**
 * AI 接入点注册表(调研 §12.1 + AI-First 演进)。
 * 每个接入点:路由键(设置中心可独立换模型,config key = ai.model.<key>)+ 默认模型 + 期数 + 实测接线状态。
 * 总原则:确定性代码出数字与过账,本地 8200 中台只做识单/语义/解释/起草;未配或不可达时 0ms 优雅降级。
 */
@Getter
@AllArgsConstructor
public enum AiScenes {

    ALIAS("alias", "别名归集", "#1 SKU别名语义归集与防重建档:候选召回+复核置信度,人只点确认", "deepseek-v3", 1, true),
    OCR("ocr", "凭证识别", "#2 转账截图/电子发票PDF/平台账单 → 反向起草财务单草稿(不自动过账)", "qwen3-vl-plus", 1, true),
    PURCHASE_OCR("purchase_ocr", "采购识单", "#2B 送货单照片/PDF/微信拿货文本 → 三态核对入库草稿(不自动过账)", "qwen3-vl-plus", 1, true),
    EXPLAIN("explain", "解释层", "#3 驾驶舱/补货/盘点差异/结算两差/资产环比 的同源factRefs解读", "deepseek-v3", 1, true),
    ANOMALY("anomaly", "异常侦探", "#4 销量骤变/盘差/结算差/清仓滞留/涨价 → 归因叙事(规则侦测出清单)", "deepseek-v3", 2, true),
    MONTHLY("monthly", "月报起草", "#5 月度经营分析报告2分钟决策卡与综述(长上下文同源校验)", "kimi-k2", 2, true),
    NLQUERY("nlquery", "NL查数", "#6 自然语言→SQL(5张只读白名单视图+角色权限围栏+LIMIT)", "deepseek-v3", 2, true),
    PDCA("pdca", "PDCA起草", "#7 C指标红灯→起草改进措施+推荐验证指标键,一键采纳", "qwen-plus", 2, true),
    PICK("pick", "选品推荐", "#8 机器体检与货道选品腾挪建议(纯参谋不自动改货道)", "qwen-plus", 3, true),
    IMPORT_FIX("importfix", "导入自愈", "#9 厂家改模板→规则+AI猜列映射并记忆指纹复用", "deepseek-v3", 2, true),
    BARGAIN("bargain", "议价助手", "#10 供应商历史进价波动+第二供应商价差→议价要点与话术", "qwen-max", 3, true),
    CHECKUP("checkup", "实体体检", "#11B 货/机/人三大实体30秒体检报告(同源facts_json+下钻)", "deepseek-v3", 2, true),
    CONFIG_ASSIST("config_assist", "规则配置", "#12B 大白话配置补货参数与固定任务+确定性试算对比", "deepseek-v3", 2, true),
    PHOTO_COUNT("photocount", "拍照盘点", "#11 拍货道照片→视觉清点【待硬件试点】", "qwen3-vl-plus", 3, false),
    CHAT_OPS("chatops", "对话入口", "#12 自由对话建单【由顶部翻转入口替代】", "kimi-k2", 3, false);

    private final String key;
    private final String label;
    private final String description;
    private final String defaultModel;
    private final int phase;
    private final boolean wired;

    public static AiScenes byKey(String key) {
        return Arrays.stream(values())
                .filter(s -> s.key.equals(key))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知 AI 接入点:" + key));
    }

    public static List<AiScenes> all() {
        return Arrays.asList(values());
    }
}
