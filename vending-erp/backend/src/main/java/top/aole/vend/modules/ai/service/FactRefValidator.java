package top.aole.vend.modules.ai.service;

import lombok.AllArgsConstructor;
import lombok.Data;
import top.aole.vend.modules.ai.domain.FactBundle;
import top.aole.vend.modules.ai.domain.FactBundle.ConclusionItem;
import top.aole.vend.modules.ai.domain.FactBundle.EvidenceItem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 结论同源绑定与权限随人围栏校验器(铁律5):
 * 1. 每条 AI 结论至少带 1 个合法 factRef 且全部命中 evidenceMap;
 * 2. 按当前用户角色过滤并校验越权证据(非老板/财务不可引用 FINANCE/BOSS 级证据);
 * 3. 任一条不通过即判定校验失败 → 业务方切回确定性 rule_fallback,零幻觉不越权。
 */
public final class FactRefValidator {

    private FactRefValidator() {
    }

    @Data
    @AllArgsConstructor
    public static class Result {
        private boolean valid;
        private String reason;
        private List<ConclusionItem> conclusions;
        private Map<String, EvidenceItem> allowedEvidence;
    }

    public static boolean canView(String minRole, String userRole) {
        if (minRole == null || "ALL".equalsIgnoreCase(minRole)) {
            return true;
        }
        String r = userRole == null ? "" : userRole.trim();
        if ("BOSS".equalsIgnoreCase(minRole)) {
            return "老板".equals(r);
        }
        if ("FINANCE".equalsIgnoreCase(minRole)) {
            return "老板".equals(r) || "财务".equals(r);
        }
        return true;
    }

    public static Map<String, EvidenceItem> filterEvidenceForRole(FactBundle bundle, String userRole) {
        Map<String, EvidenceItem> allowed = new LinkedHashMap<>();
        if (bundle == null || bundle.getEvidenceMap() == null) {
            return allowed;
        }
        for (Map.Entry<String, EvidenceItem> e : bundle.getEvidenceMap().entrySet()) {
            if (canView(e.getValue().getMinRole(), userRole)) {
                allowed.put(e.getKey(), e.getValue());
            }
        }
        return allowed;
    }

    public static Result validate(FactBundle bundle, List<ConclusionItem> conclusions, String userRole) {
        Map<String, EvidenceItem> allowed = filterEvidenceForRole(bundle, userRole);
        if (conclusions == null || conclusions.isEmpty()) {
            return new Result(false, "AI 输出结论为空", new ArrayList<>(), allowed);
        }
        for (ConclusionItem item : conclusions) {
            if (item == null || item.getSummary() == null || item.getSummary().trim().isEmpty()) {
                return new Result(false, "存在空白结论项", new ArrayList<>(), allowed);
            }
            if (item.getFactRefs() == null || item.getFactRefs().isEmpty()) {
                return new Result(false, "结论「" + item.getTitle() + "」缺少 factRefs 证据绑定", new ArrayList<>(), allowed);
            }
            for (String ref : item.getFactRefs()) {
                if (bundle == null || bundle.getEvidenceMap() == null || !bundle.getEvidenceMap().containsKey(ref)) {
                    return new Result(false, "检测到幻觉引用 factRef=" + ref, new ArrayList<>(), allowed);
                }
                if (!allowed.containsKey(ref)) {
                    return new Result(false, "权限围栏拦截:角色「" + userRole + "」无权引用证据 " + ref, new ArrayList<>(), allowed);
                }
            }
        }
        return new Result(true, "ok", conclusions, allowed);
    }
}
