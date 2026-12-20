package top.aole.vend.modules.cofix;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.aole.vend.common.auth.AuthGateFilter;
import top.aole.vend.common.auth.AuthTokenService;
import top.aole.vend.common.exception.GlobalExceptionHandler;

import java.lang.reflect.Constructor;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CofixBridgeControllerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static AuthTokenService.Claims makeClaims(long id, String name, String role) throws Exception {
        Constructor<AuthTokenService.Claims> ctor =
                AuthTokenService.Claims.class.getDeclaredConstructor(long.class, String.class, String.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(id, name, role, System.currentTimeMillis() / 1000 + 3600);
    }

    @Test
    void rejectsMissingOrZeroUserIdClaimsWith401() throws Exception {
        CofixProperties props = new CofixProperties();
        CofixBridgeController ctrl = new CofixBridgeController(new CofixBridgeService(props, mapper));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-User-Name", "forged-admin");
        assertEquals(401, assertThrows(CofixBridgeException.class, () -> ctrl.status(req)).getStatus());

        MockHttpServletRequest zeroReq = new MockHttpServletRequest();
        zeroReq.setAttribute(AuthGateFilter.AUTH_CLAIMS_ATTR, makeClaims(0L, "零号", "店员"));
        assertEquals(401, assertThrows(CofixBridgeException.class, () -> ctrl.status(zeroReq)).getStatus());
    }

    @Test
    void mockMvcHandlesMalformedJsonArrayAndInvalidLimitWithoutFallingThroughToGlobalHandler() throws Exception {
        CofixProperties props = new CofixProperties();
        props.setEnabled(true);
        props.setBaseUrl("http://127.0.0.1:8780");
        props.setSecret("vend-controller-test-secret-2026");

        CofixBridgeService svc = new CofixBridgeService(props, mapper,
                (m, u, h, b, t) -> new CofixBridgeService.UpstreamResponse(200, "{\"ticket\":{\"code\":\"FB-800\"},\"deduplicated\":true}"),
                System::currentTimeMillis);
        CofixBridgeController ctrl = new CofixBridgeController(svc);
        // Attach GlobalExceptionHandler too so we PROVE local handlers win over @RestControllerAdvice!
        MockMvc mvc = MockMvcBuilders.standaloneSetup(ctrl)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthTokenService.Claims claims = makeClaims(9L, "李店员", "店员");

        // 1. Malformed JSON -> real HTTP 400 (NOT HTTP 200!)
        mvc.perform(post("/v1/cofix/api/tickets")
                        .requestAttr(AuthGateFilter.AUTH_CLAIMS_ATTR, claims)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_JSON"));

        // 2. JSON array -> real HTTP 400
        mvc.perform(post("/v1/cofix/api/tickets")
                        .requestAttr(AuthGateFilter.AUTH_CLAIMS_ATTR, claims)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[1,2,3]"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_JSON"));

        // 3. Invalid query param ?limit=abc -> real HTTP 400
        mvc.perform(get("/v1/cofix/api/tickets/mine?limit=abc")
                        .requestAttr(AuthGateFilter.AUTH_CLAIMS_ATTR, claims))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));

        // 4. Deduplicated create -> HTTP 200
        ResponseEntity<Map<String, Object>> resp = ctrl.createTicket(
                new MockHttpServletRequest() {{ setAttribute(AuthGateFilter.AUTH_CLAIMS_ATTR, claims); }},
                Collections.<String, Object>singletonMap("content", "重复提报的采购单报错问题"));
        assertEquals(200, resp.getStatusCodeValue());
    }
}
