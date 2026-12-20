package top.aole.vend.modules.cofix;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import top.aole.vend.common.auth.AuthGateFilter;
import top.aole.vend.common.auth.AuthTokenService;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 售卖机 ERP 同源共修桥接接口（暴露路径 /api/v1/cofix/*）：
 * - 直接返回标准 HTTP 状态码与原始 JSON 契约（不包 R<T>），与 cofix-sdk.js 零适配对接；
 * - 所有解析/方法/媒体类型/未知异常均在控制器内拦截，绝不漏到 GlobalExceptionHandler 返 HTTP 200；
 * - 强制要求 AuthGateFilter 校验通过的真实 Bearer Claims 且 userId > 0，绝不接受未验签占位头。
 */
@Slf4j
@RestController
@RequestMapping("/v1/cofix")
@RequiredArgsConstructor
public class CofixBridgeController {

    private final CofixBridgeService service;

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(HttpServletRequest req) {
        requireClaims(req);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.getStatus());
    }

    @PostMapping("/api/triage/preview")
    public ResponseEntity<Map<String, Object>> preview(
            HttpServletRequest req, @RequestBody(required = false) Map<String, Object> body) {
        AuthTokenService.Claims claims = requireClaims(req);
        return ResponseEntity.ok(service.previewTriage(claims, body));
    }

    @PostMapping("/api/tickets")
    public ResponseEntity<Map<String, Object>> createTicket(
            HttpServletRequest req, @RequestBody(required = false) Map<String, Object> body) {
        AuthTokenService.Claims claims = requireClaims(req);
        Map<String, Object> result = service.createTicket(claims, body);
        int status = Boolean.TRUE.equals(result.get("deduplicated")) ? 200 : 201;
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping("/api/tickets/mine")
    public ResponseEntity<Map<String, Object>> listMine(
            HttpServletRequest req,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit) {
        AuthTokenService.Claims claims = requireClaims(req);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.listMine(claims, status, limit));
    }

    @GetMapping("/api/tickets/{code}")
    public ResponseEntity<Map<String, Object>> getTicket(
            HttpServletRequest req, @PathVariable("code") String code) {
        AuthTokenService.Claims claims = requireClaims(req);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.getTicket(claims, code));
    }

    @PostMapping("/api/tickets/{code}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(
            HttpServletRequest req,
            @PathVariable("code") String code,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthTokenService.Claims claims = requireClaims(req);
        return ResponseEntity.ok(service.confirmTicket(claims, code, body));
    }

    @PostMapping("/api/tickets/{code}/reject")
    public ResponseEntity<Map<String, Object>> reject(
            HttpServletRequest req,
            @PathVariable("code") String code,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthTokenService.Claims claims = requireClaims(req);
        return ResponseEntity.ok(service.rejectTicket(claims, code, body));
    }

    @PostMapping("/api/tickets/{code}/reopen")
    public ResponseEntity<Map<String, Object>> reopen(
            HttpServletRequest req,
            @PathVariable("code") String code,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthTokenService.Claims claims = requireClaims(req);
        return ResponseEntity.ok(service.reopenTicket(claims, code, body));
    }

    @ExceptionHandler(CofixBridgeException.class)
    public ResponseEntity<Map<String, Object>> handleCofixError(CofixBridgeException ex) {
        return errorResponse(ex.getStatus(), ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleBadBody(HttpMessageNotReadableException ex) {
        if (isPayloadTooLarge(ex)) {
            return errorResponse(413, "PAYLOAD_TOO_LARGE", "附件体积超过上限，请删减或压缩截图后重试");
        }
        return errorResponse(400, "INVALID_JSON", "请求体必须是合法 JSON 对象");
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<Map<String, Object>> handleBadParams(Exception ex) {
        return errorResponse(400, "INVALID_INPUT", "请求参数格式不正确");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMediaType(HttpMediaTypeNotSupportedException ex) {
        return errorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "仅支持 application/json 请求体");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethod(HttpRequestMethodNotSupportedException ex) {
        return errorResponse(405, "METHOD_NOT_ALLOWED", "不支持该请求方法");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleFallback(Exception ex) {
        log.error("[cofix] unhandled controller error", ex);
        return errorResponse(500, "COFIX_INTERNAL_ERROR", "共修服务处理失败，请稍后再试");
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(int status, String code, String msg) {
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("code", code);
        err.put("error", msg);
        err.put("message", msg);
        return ResponseEntity.status(status).body(err);
    }

    private static boolean isPayloadTooLarge(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            String name = cur.getClass().getSimpleName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase(Locale.ROOT);
            if ("RequestTooBigException".equals(name)
                    || msg.contains("too large")
                    || msg.contains("exceeds maximum")
                    || msg.contains("max size")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private AuthTokenService.Claims requireClaims(HttpServletRequest req) {
        Object attr = req.getAttribute(AuthGateFilter.AUTH_CLAIMS_ATTR);
        if (!(attr instanceof AuthTokenService.Claims)) {
            throw new CofixBridgeException(401, "UNAUTHENTICATED", "请先登录后再使用问题反馈");
        }
        AuthTokenService.Claims c = (AuthTokenService.Claims) attr;
        if (c.userId <= 0) {
            throw new CofixBridgeException(401, "UNAUTHENTICATED", "当前账号身份无效，请重新登录");
        }
        return c;
    }
}
