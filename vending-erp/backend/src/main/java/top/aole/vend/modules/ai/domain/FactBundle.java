package top.aole.vend.modules.ai.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同源事实包(ai-first-design 铁律5 + drilldown-protocol):
 * 后端确定性算好 facts + evidenceMap,AI 结论必须通过 factRefs 绑定到 evidenceMap 真实键,
 * 下钻抽屉 L2/L3 100% 直接读 evidenceMap,绝不由 LLM 重新计算或编造数字。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FactBundle {

    /** 数据截至时间(铁律1 水印) */
    private String dataAsOf;

    /** 确定性算好的汇总事实对象 */
    @Builder.Default
    private Map<String, Object> facts = new LinkedHashMap<>();

    /** 同源证据表:factKey -> EvidenceItem */
    @Builder.Default
    private Map<String, EvidenceItem> evidenceMap = new LinkedHashMap<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceItem {
        private String key;
        private String label;
        private String value;
        private String verdict;
        private String source;
        private String asOf;
        private String formula;
        private String deepLink;
        /** 最低可见角色:ALL(全员) / FINANCE(仅老板或财务) / BOSS(仅老板) */
        @Builder.Default
        private String minRole = "ALL";
        @Builder.Default
        private List<Map<String, Object>> rawRows = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConclusionItem {
        /** overview / highlight / blocker / action */
        private String kind;
        private String title;
        private String summary;
        /** 可选原地直达路由 */
        private String actionLink;
        private String actionLabel;
        /** 强绑定到 evidenceMap 的引用键 */
        @Builder.Default
        private List<String> factRefs = new ArrayList<>();
    }

    public FactBundle putEvidence(EvidenceItem item) {
        if (item != null && item.getKey() != null) {
            this.evidenceMap.put(item.getKey(), item);
        }
        return this;
    }
}
