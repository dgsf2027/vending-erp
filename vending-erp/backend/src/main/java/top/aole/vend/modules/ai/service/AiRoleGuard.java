package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;

/**
 * AI 接口角色头统一解码与最小权限守卫(匹配 AuthGateFilter.IdentityRequest percent-encode):
 * - 空/缺失角色一律返回空串(fail-closed,绝不默认升级为「老板」);
 * - 对含 % 的中文角色头执行 UTF-8 URLDecoder 解码(如 %E8%80%81%E6%9D%BF -> 老板)。
 */
public final class AiRoleGuard {

    private AiRoleGuard() {
    }

    public static String resolve(String rawHeader) {
        if (StrUtil.isBlank(rawHeader)) {
            return "";
        }
        String value = rawHeader.trim();
        if (value.contains("%")) {
            try {
                value = URLDecoder.decode(value, "UTF-8");
            } catch (UnsupportedEncodingException | IllegalArgumentException ignore) {
                // 解码失败按原样保留,不降级放权
            }
        }
        return value.trim();
    }

    public static boolean isBoss(String role) {
        return "老板".equals(resolve(role));
    }

    public static boolean isFinanceOrBoss(String role) {
        String r = resolve(role);
        return "老板".equals(r) || "财务".equals(r);
    }
}
