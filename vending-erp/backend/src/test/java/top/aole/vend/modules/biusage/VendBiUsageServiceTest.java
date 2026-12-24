package top.aole.vend.modules.biusage;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VendBiUsageServiceTest {

    @Test
    void tokenGuardPingDebounceAndSnapshotZeroPii() {
        JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
        Map<String, String> env = new HashMap<String, String>();
        Clock clock = Clock.fixed(Instant.parse("2026-12-24T04:00:00Z"), ZoneOffset.UTC);
        VendBiUsageService svc = new VendBiUsageService(jdbc, clock, env::get);

        assertEquals(503, assertThrows(VendBiUsageService.AuthException.class, () -> svc.verifySnapshotToken("x", null)).getStatus());
        env.put("BI_EXPORT_ENABLED", "true");
        env.put("BI_SYNC_TOKEN", "vend-bi-sync-secret-2026-token");
        assertEquals(401, assertThrows(VendBiUsageService.AuthException.class, () -> svc.verifySnapshotToken("bad", null)).getStatus());
        assertDoesNotThrow(() -> svc.verifySnapshotToken("vend-bi-sync-secret-2026-token", null));

        when(jdbc.update(anyString(), any(), any(), any(), any(Object[].class))).thenReturn(1);
        assertEquals("purchase", svc.recordPing(9L, "/purchase", "mobile", 800).get("module"));
        assertEquals(true, svc.recordPing(9L, "/purchase", "mobile", 12).get("coalesced"));
        verify(jdbc, times(1)).update(anyString(), eq(9L), eq("2026-12-24"), eq("purchase"), eq("mobile"), eq(300));

        Map<String, Object> u1 = new LinkedHashMap<String, Object>();
        u1.put("id", 9L); u1.put("portal_uid", "2100000000000000009"); u1.put("username", "wang");
        u1.put("display_name", "王五"); u1.put("role", "店员"); u1.put("status", 1); u1.put("created_at", null);
        when(jdbc.queryForList(contains("FROM yc_vend_auth_user"))).thenReturn(Collections.singletonList(u1));
        when(jdbc.queryForList(contains("FROM yc_vend_usage_page_daily"), any(Object[].class))).thenReturn(Collections.emptyList());
        when(jdbc.queryForList(contains("FROM yc_vend_op_log"), any(Object[].class))).thenReturn(Collections.emptyList());
        when(jdbc.queryForList(contains("FROM yc_vend_llm_call_log"), any(Object[].class))).thenReturn(Collections.emptyList());
        when(jdbc.queryForList(contains("FROM yc_vend_doc_head"))).thenReturn(Collections.emptyList());
        when(jdbc.queryForList(contains("FROM yc_vend_cash_check"))).thenReturn(Collections.emptyList());
        when(jdbc.queryForList(contains("FROM yc_vend_action_item"), any(Object[].class))).thenReturn(Collections.emptyList());

        Map<String, Object> snap = svc.buildSnapshot("2026-12-18", "2026-12-24");
        assertEquals("BiSourceSnapshotV1", snap.get("schemaVersion"));
        assertEquals("vend", snap.get("systemCode"));
        assertEquals(1, ((List<?>) snap.get("members")).size());
        assertFalse(snap.toString().contains("password"));
    }
}
