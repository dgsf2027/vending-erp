package top.aole.vend.modules.basedata.application;

import cn.hutool.core.util.StrUtil;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 确定性物理商品 SKU 规范名归一器 (ai-first-design 铁律3 · 物理实体强锁定):
 * 1. 统一容量/重量单位: 毫升/ML->ml, 升/L->ml(乘1000), 克/G->g, 千克/KG->g(乘1000);
 * 2. 统一品牌简称字典;
 * 3. 自动剥离动态废词(特价/促销装/新包装/限时/秒杀/N号机专用/清仓/待补/测试);
 * 4. 提取规格数字签名用于防误并(500ml 与 330ml 绝不允许归并)。
 */
public final class ProductNameNormalizer {

    private ProductNameNormalizer() {}

    private static final Pattern SIZE_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(毫升|ml|ML|mL|升|L|l|千克|公斤|kg|KG|克|g|G)(?![a-zA-Z])");
    private static final Pattern NOISE_BRACKET = Pattern.compile(
            "[\\[【(（](?:[^\\]】)）]{0,16}(?:特价|促销|新包装|限时|秒杀|专用|清仓|待补|测试|爆款|新品|推荐|活动|包邮)[^\\]】)）]{0,16})[\\]】)）]");
    private static final Pattern NOISE_WORDS = Pattern.compile(
            "(?:\\d+号机(?:专用|专供)?|特价装?|促销装?|新包装|老包装|限时特惠|限时|秒杀|清仓|待补|测试品?|爆款|新品上市|新品|热卖|推荐|包邮|赠品)");
    private static final Pattern BOX_TAIL = Pattern.compile(
            "[*×xX]\\s*\\d+\\s*(?:瓶|罐|袋|盒|桶|包|支|听)?(?:/箱|箱装|整箱)?");

    private static final Map<String, String> BRAND_ALIASES = new LinkedHashMap<>();
    static {
        BRAND_ALIASES.put("农夫山泉股份有限公司", "农夫山泉");
        BRAND_ALIASES.put("农夫", "农夫山泉");
        BRAND_ALIASES.put("元气森林", "元气森林");
        BRAND_ALIASES.put("元气", "元气森林");
        BRAND_ALIASES.put("东鹏饮料", "东鹏特饮");
        BRAND_ALIASES.put("东鹏", "东鹏特饮");
        BRAND_ALIASES.put("可口可乐公司", "可口可乐");
        BRAND_ALIASES.put("百事可乐", "百事可乐");
        BRAND_ALIASES.put("百事", "百事可乐");
        BRAND_ALIASES.put("红牛维他命", "红牛");
        BRAND_ALIASES.put("康师傅控股", "康师傅");
        BRAND_ALIASES.put("统一企业", "统一");
        BRAND_ALIASES.put("华润怡宝", "怡宝");
        BRAND_ALIASES.put("达能脉动", "脉动");
        BRAND_ALIASES.put("娃哈哈", "娃哈哈");
        BRAND_ALIASES.put("王老吉", "王老吉");
        BRAND_ALIASES.put("加多宝", "加多宝");
        BRAND_ALIASES.put("三得利", "三得利");
        BRAND_ALIASES.put("东方树叶", "农夫山泉");
        BRAND_ALIASES.put("卫龙", "卫龙");
        BRAND_ALIASES.put("乐事", "乐事");
        BRAND_ALIASES.put("奥利奥", "奥利奥");
        BRAND_ALIASES.put("达利园", "达利园");
        BRAND_ALIASES.put("盼盼", "盼盼");
    }

    public static String normalizeSpec(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        String half = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC);
        Matcher m = SIZE_PATTERN.matcher(half);
        if (!m.find()) {
            return half.replaceAll("\\s+", "");
        }
        return formatSize(m.group(1), m.group(2));
    }

    public static Set<String> extractSizeSignatures(String text) {
        Set<String> set = new LinkedHashSet<>();
        if (StrUtil.isBlank(text)) {
            return set;
        }
        String half = Normalizer.normalize(text, Normalizer.Form.NFKC);
        Matcher m = SIZE_PATTERN.matcher(half);
        while (m.find()) {
            set.add(formatSize(m.group(1), m.group(2)));
        }
        return set;
    }

    public static boolean hasConflictingSize(String nameA, String nameB) {
        Set<String> sa = extractSizeSignatures(nameA);
        Set<String> sb = extractSizeSignatures(nameB);
        if (sa.isEmpty() || sb.isEmpty()) {
            return false;
        }
        for (String x : sa) {
            if (sb.contains(x)) {
                return false;
            }
        }
        return true;
    }

    public static String normalizeSingle(String rawName) {
        if (StrUtil.isBlank(rawName)) {
            return "";
        }
        String s = Normalizer.normalize(rawName.trim(), Normalizer.Form.NFKC);
        s = NOISE_BRACKET.matcher(s).replaceAll(" ");
        s = BOX_TAIL.matcher(s).replaceAll(" ");
        s = NOISE_WORDS.matcher(s).replaceAll(" ");

        String spec = "";
        Matcher sm = SIZE_PATTERN.matcher(s);
        if (sm.find()) {
            spec = formatSize(sm.group(1), sm.group(2));
            s = s.substring(0, sm.start()) + " " + s.substring(sm.end());
        }

        s = s.replaceAll("[\\s\\u3000]+", " ").trim();
        String brand = detectBrand(s);
        String body = s;
        if (!brand.isEmpty()) {
            String longestMatch = null;
            for (Map.Entry<String, String> e : BRAND_ALIASES.entrySet()) {
                if (e.getValue().equals(brand) && body.startsWith(e.getKey())) {
                    if (longestMatch == null || e.getKey().length() > longestMatch.length()) {
                        longestMatch = e.getKey();
                    }
                }
            }
            if (longestMatch != null) {
                body = body.substring(longestMatch.length()).trim();
            } else if (body.startsWith(brand)) {
                body = body.substring(brand.length()).trim();
            }
        }
        body = body.replaceAll("^[\\-_/·,，。:：]+|[\\-_/·,，。:：]+$", "").trim();
        return buildCanonicalName(brand, body, "", spec);
    }

    public static String buildCanonicalName(String brand, String coreName, String flavor, String spec) {
        String b = canonicalBrand(brand);
        String c = cleanNoise(coreName);
        String f = cleanNoise(flavor);
        String sp = normalizeSpec(spec);

        List<String> parts = new ArrayList<>();
        if (StrUtil.isNotBlank(b)) {
            parts.add(b);
        }
        String mid = c;
        if (StrUtil.isNotBlank(f) && !mid.contains(f)) {
            mid = mid.isEmpty() ? f : (mid + f);
        }
        if (StrUtil.isNotBlank(mid)) {
            if (!b.isEmpty() && mid.startsWith(b)) {
                mid = mid.substring(b.length()).trim();
            }
            if (!mid.isEmpty()) {
                parts.add(mid);
            }
        }
        if (StrUtil.isNotBlank(sp)) {
            parts.add(sp);
        }
        return String.join(" ", parts).replaceAll("\\s+", " ").trim();
    }

    public static String detectBrand(String text) {
        if (StrUtil.isBlank(text)) {
            return "";
        }
        String bestKey = null;
        String bestVal = "";
        for (Map.Entry<String, String> e : BRAND_ALIASES.entrySet()) {
            if (text.contains(e.getKey())) {
                if (bestKey == null || e.getKey().length() > bestKey.length()) {
                    bestKey = e.getKey();
                    bestVal = e.getValue();
                }
            }
        }
        return bestVal;
    }

    public static String canonicalBrand(String rawBrand) {
        if (StrUtil.isBlank(rawBrand)) {
            return "";
        }
        String t = cleanNoise(rawBrand);
        for (Map.Entry<String, String> e : BRAND_ALIASES.entrySet()) {
            if (t.equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return t;
    }

    public static String compareKey(String name) {
        return normalizeSingle(name).toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\u3000·`~!@#$%^&*()_+\\-=\\[\\]{};:'\",.<>/?（）【】、。,;:！!？?]", "");
    }

    private static String cleanNoise(String s) {
        if (StrUtil.isBlank(s)) {
            return "";
        }
        String half = Normalizer.normalize(s.trim(), Normalizer.Form.NFKC);
        half = NOISE_BRACKET.matcher(half).replaceAll(" ");
        half = NOISE_WORDS.matcher(half).replaceAll(" ");
        return half.replaceAll("\\s+", " ").trim();
    }

    private static String formatSize(String numStr, String unitRaw) {
        BigDecimal num = new BigDecimal(numStr);
        String u = unitRaw.toLowerCase(Locale.ROOT);
        if ("升".equals(u) || "l".equals(u)) {
            num = num.multiply(new BigDecimal("1000"));
            u = "ml";
        } else if ("毫升".equals(u) || "ml".equals(u)) {
            u = "ml";
        } else if ("千克".equals(u) || "公斤".equals(u) || "kg".equals(u)) {
            num = num.multiply(new BigDecimal("1000"));
            u = "g";
        } else {
            u = "g";
        }
        String plain = num.stripTrailingZeros().toPlainString();
        return plain + u;
    }
}
