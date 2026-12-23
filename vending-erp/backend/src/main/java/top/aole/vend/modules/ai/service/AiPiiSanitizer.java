package top.aole.vend.modules.ai.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 出站前敏感信息脱敏器(ai-first-design 铁律6):
 * 所有进 8200 中台与落库日志的文本先脱敏手机号、身份证号、银行卡/长商户号及 Bearer/API Key 凭据。
 */
public final class AiPiiSanitizer {

    private static final Pattern BEARER = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{8,}");
    private static final Pattern SECRET_KV = Pattern.compile("(?i)((?:api[_-]?key|ai_hub_key|password|secret|token)\\s*[=:]\\s*)[^\\s,;\"'\\]}]+");
    private static final Pattern SK_KEY = Pattern.compile("\\b(sk-[A-Za-z0-9_\\-]{10,})\\b");
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)([1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx])(?!\\d)");
    private static final Pattern BANK_OR_MERCHANT = Pattern.compile("(?<!\\d)(\\d{16,19})(?!\\d)");
    private static final Pattern CN_MOBILE = Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");

    private AiPiiSanitizer() {
    }

    public static String sanitize(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String s = BEARER.matcher(input).replaceAll("$1[REDACTED]");
        s = SECRET_KV.matcher(s).replaceAll("$1[REDACTED]");
        s = SK_KEY.matcher(s).replaceAll("[REDACTED_KEY]");
        s = maskTail4(ID_CARD, s, "ID****");
        s = maskTail4(BANK_OR_MERCHANT, s, "ACCT****");
        s = CN_MOBILE.matcher(s).replaceAll("$1****$3");
        return s;
    }

    private static String maskTail4(Pattern pattern, String text, String prefix) {
        Matcher m = pattern.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String raw = m.group(1);
            String tail = raw.length() > 4 ? raw.substring(raw.length() - 4) : "****";
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + tail));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
