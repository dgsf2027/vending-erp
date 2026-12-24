package top.aole.vend.modules.biusage;

import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.aole.vend.common.auth.AuthGateFilter;
import top.aole.vend.common.auth.AuthTokenService;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class VendBiUsageController {

    private final VendBiUsageService biUsageService;

    @GetMapping("/internal/bi-usage/snapshot")
    public ResponseEntity<Map<String, Object>> snapshot(
            @RequestHeader(value = "X-Bi-Sync-Token", required = false) String syncToken,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        try {
            biUsageService.verifySnapshotToken(syncToken, authorization);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(biUsageService.buildSnapshot(from, to));
        } catch (VendBiUsageService.AuthException ex) {
            Map<String, Object> err = new LinkedHashMap<String, Object>();
            err.put("error", ex.getMessage());
            err.put("code", ex.getCode());
            return ResponseEntity.status(ex.getStatus())
                    .cacheControl(CacheControl.noStore())
                    .body(err);
        }
    }

    @PostMapping("/usage/ping")
    public ResponseEntity<Map<String, Object>> ping(
            HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        Object attr = request.getAttribute(AuthGateFilter.AUTH_CLAIMS_ATTR);
        if (!(attr instanceof AuthTokenService.Claims) || ((AuthTokenService.Claims) attr).userId <= 0L) {
            Map<String, Object> err = new LinkedHashMap<String, Object>();
            err.put("recorded", false);
            return ResponseEntity.status(401).body(err);
        }
        long userId = ((AuthTokenService.Claims) attr).userId;
        String module = body != null && body.get("module") != null ? String.valueOf(body.get("module")) : null;
        String client = body != null && body.get("client") != null ? String.valueOf(body.get("client")) : "pc";
        Integer activeSec = (body != null && body.get("activeSec") instanceof Number) ? ((Number) body.get("activeSec")).intValue() : 0;
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(biUsageService.recordPing(userId, module, client, activeSec));
    }
}
