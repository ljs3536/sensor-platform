package com.sensorplatform.monitor.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.monitor.service.MonitorService;
import com.sensorplatform.site.event.SiteRecheckRequested;
import com.sensorplatform.user.event.AccessChangedEvent;
import com.sensorplatform.user.service.AccessControlService;
import com.sensorplatform.user.service.RoleService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.session.MapSession;
import org.springframework.session.SessionRepository;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * {@link MonitorHub}: 세션별 MAC 필터(IDOR 차단), 그래프는 보는 MAC에만, 메시지 간격 제한, 만료 세션 정리.
 * 설계 4장 Phase C 검증 기준 "권한이 다른 사용자 동시 접속 시 타 그룹 MAC 미노출".
 */
class MonitorHubTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String A = "AA:00:00:00:00:01";
    private static final String B = "BB:00:00:00:00:02";
    /** 실제 시각처럼 큰 값에서 시작(간격 제한 계산이 0 기준이 되지 않게). */
    private static final long T = 1_000_000L;

    /** 보낸 메시지를 모으는 가짜 WebSocket 세션. */
    static final class FakeWs {
        final WebSocketSession ws = mock(WebSocketSession.class);
        final List<Map<String, Object>> sent = new ArrayList<>();
        boolean open = true;
        CloseStatus closed;

        FakeWs(String id) throws Exception {
            when(ws.getId()).thenReturn(id);
            when(ws.isOpen()).thenAnswer(i -> open);
            org.mockito.Mockito.doAnswer(i -> {
                WebSocketMessage<?> m = i.getArgument(0);
                sent.add(MAPPER.readValue(((TextMessage) m).getPayload(), new TypeReference<>() {}));
                return null;
            }).when(ws).sendMessage(any());
            org.mockito.Mockito.doAnswer(i -> {
                open = false;
                closed = i.getArgument(0);
                return null;
            }).when(ws).close(any(CloseStatus.class));
        }

        List<Map<String, Object>> ofType(String type) {
            return sent.stream().filter(m -> type.equals(m.get("type"))).toList();
        }
    }

    private MonitorService monitor;
    private AccessControlService access;
    @SuppressWarnings("rawtypes")
    private SessionRepository httpSessions;
    private MonitorHub hub;
    private final AppUserPrincipal admin = new AppUserPrincipal(1, "admin", "관리자", "ADMIN", true);
    private final AppUserPrincipal opA = new AppUserPrincipal(2, "opa", "A그룹", "OPERATOR", true);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        monitor = mock(MonitorService.class);
        access = mock(AccessControlService.class);
        httpSessions = mock(SessionRepository.class);
        when(access.allowedMacs(opA)).thenReturn(Set.of(A));
        when(httpSessions.findById(anyString())).thenReturn(new MapSession());
        when(monitor.fetchIngestorState(anyString())).thenAnswer(i -> {
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("target", i.getArgument(0));
            raw.put("devices", List.of(A, B));
            return raw;
        });
        when(monitor.stateFrom(any(), anyString(), any(), any())).thenAnswer(i -> {
            Map<String, Object> st = new LinkedHashMap<>(i.getArgument(3));
            Set<String> allowed = i.getArgument(2);
            if (allowed != null) st.put("devices", MonitorService.filterList(st.get("devices"), allowed));
            st.put("latest", "graph-of-" + st.get("target"));
            return st;
        });
        when(monitor.state(any(), anyString(), any())).thenAnswer(i -> {
            Map<String, Object> st = new LinkedHashMap<>();
            Set<String> allowed = i.getArgument(2);
            st.put("devices", allowed == null ? List.of(A, B) : MonitorService.filterList(List.of(A, B), allowed));
            st.put("target", i.getArgument(1));
            st.put("latest", "graph-of-" + i.getArgument(1));
            return st;
        });
        hub = new MonitorHub(monitor, access, MAPPER, httpSessions, false);
    }

    private static Map<String, Object> packet(String mac) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("type", "packet");
        ev.put("mac", mac);
        ev.put("sensorType", "ULTRASONIC");
        ev.put("count", 3);
        ev.put("last", "12-16 10:00:00");
        ev.put("graph", true);
        return ev;
    }

    private static Map<String, Object> logEv(String mac, String text) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("type", "log");
        ev.put("mac", mac);
        ev.put("level", "INFO");
        ev.put("text", text);
        return ev;
    }

    @Test
    void usersWithDifferentGroupsSeeOnlyTheirMacs() throws Exception {
        FakeWs wa = new FakeWs("a");
        FakeWs wadm = new FakeWs("adm");
        hub.open(wa.ws, opA, "h1", T);
        hub.open(wadm.ws, admin, "h2", T);
        hub.flush(T + 0); // 첫 스냅샷

        hub.onEvents(List.of(packet(A), packet(B), logEv(B, "b only"), logEv("", "broker")));
        hub.flush(T + 2000);

        Map<String, Object> evA = wa.ofType("events").get(0);
        assertEquals(List.of(A), macs(evA.get("chips")));
        assertEquals(List.of("broker"), texts(evA.get("logs")), "다른 그룹 MAC 로그는 보이지 않는다");
        Map<String, Object> evAdm = wadm.ofType("events").get(0);
        assertEquals(List.of(A, B), macs(evAdm.get("chips")));
        assertEquals(List.of("b only", "broker"), texts(evAdm.get("logs")));

        // 스냅샷도 허용 범위로 좁혀진다
        @SuppressWarnings("unchecked")
        Map<String, Object> stA = (Map<String, Object>) wa.ofType("state").get(0).get("data");
        assertEquals(List.of(A), stA.get("devices"));
    }

    @Test
    void graphGoesOnlyToSessionWatchingThatMacAndIsRateLimited() throws Exception {
        FakeWs w1 = new FakeWs("w1");
        FakeWs w2 = new FakeWs("w2");
        hub.open(w1.ws, admin, "h", T);
        hub.open(w2.ws, admin, "h", T);
        assertNull(hub.subscribe(w1.ws, A));
        assertNull(hub.subscribe(w2.ws, B));
        hub.flush(T + 1); // 구독 직후 전체 스냅샷
        assertEquals(1, w1.ofType("state").size());

        hub.onEvents(List.of(packet(A)));
        hub.flush(T + 500);  // 아직 0.7초 안 됨
        assertEquals(0, w1.ofType("graph").size());
        hub.flush(T + 800);
        assertEquals(1, w1.ofType("graph").size());
        assertEquals(0, w2.ofType("graph").size(), "B를 보는 세션에는 A 그래프를 보내지 않는다");
        @SuppressWarnings("unchecked")
        Map<String, Object> g = (Map<String, Object>) w1.ofType("graph").get(0).get("data");
        assertEquals("graph-of-" + A, g.get("latest"));
        assertFalse(g.containsKey("devices"), "graph 메시지는 그래프 필드만");
    }

    @Test
    void subscribingToForeignMacIsRejected() throws Exception {
        FakeWs w = new FakeWs("x");
        hub.open(w.ws, opA, "h", T);
        assertNotNull(hub.subscribe(w.ws, B));
        assertNull(hub.subscribe(w.ws, A));
    }

    @Test
    void periodicFullStateAndExpiredHttpSessionIsClosed() throws Exception {
        FakeWs w = new FakeWs("x");
        hub.open(w.ws, admin, "gone", T);
        hub.flush(T + 0);
        hub.flush(T + 16_000);
        assertEquals(2, w.ofType("state").size(), "15초마다 전체 스냅샷");

        when(httpSessions.findById("gone")).thenReturn(null);
        hub.flush(T + 61_000);
        assertTrue(!w.open && w.closed != null && w.closed.getCode() == 4401, "로그아웃·만료 세션은 닫는다");
        assertEquals(0, hub.sessionCount());
    }

    @Test
    void brokerEventTriggersStateForEveryone() throws Exception {
        FakeWs w = new FakeWs("x");
        hub.open(w.ws, opA, "h", T);
        hub.flush(T + 0);
        hub.onEvents(List.of(Map.of("type", "broker", "connected", false)));
        hub.flush(T + 1500);
        assertEquals(2, w.ofType("state").size());
    }

    @Test
    void accessChangedEventImmediatelyRefreshesAllowedMacsAndClearsBuffer() throws Exception {
        RoleService roles = mock(RoleService.class);
        when(roles.isAdmin(opA)).thenReturn(false);
        when(roles.hasAnyPage(opA, "monitor")).thenReturn(true);
        MonitorHub fullHub = new MonitorHub(monitor, access, roles, MAPPER, httpSessions, m -> false, null, false);

        FakeWs wa = new FakeWs("a");
        fullHub.open(wa.ws, opA, "h1", T);
        assertNull(fullHub.subscribe(wa.ws, A));
        fullHub.flush(T + 0);
        assertEquals(1, wa.ofType("state").size());

        // 권한 축소 직전 버퍼에 A 패킷이 들어온 상태에서 그룹이 B로 바뀜
        fullHub.onEvents(List.of(packet(A)));
        when(access.allowedMacs(opA)).thenReturn(Set.of(B));
        fullHub.onAccessChanged(AccessChangedEvent.ofUser("opa"));

        // 30초를 기다리지 않고 다음 flush(250ms)에 즉시 반영
        fullHub.flush(T + 250);
        assertTrue(wa.ofType("events").isEmpty(), "권한 변경 직전 버퍼에 있던 A 이벤트는 비워져 새어 나가지 않는다");
        assertEquals(2, wa.ofType("state").size(), "즉시 새 스냅샷을 전송한다");
        @SuppressWarnings("unchecked")
        Map<String, Object> st = (Map<String, Object>) wa.ofType("state").get(1).get("data");
        assertEquals(List.of(B), st.get("devices"), "허용 범위가 B로 즉시 변경된다");
        assertEquals("", st.get("target"), "허용 범위 밖이 된 구독 대상(A)은 비워진다");
    }

    @Test
    void accessChangedEventImmediatelyClosesExpiredOrRevokedMonitorSession() throws Exception {
        RoleService roles = mock(RoleService.class);
        when(roles.isAdmin(opA)).thenReturn(false);
        when(roles.hasAnyPage(opA, "monitor")).thenReturn(true);
        MonitorHub fullHub = new MonitorHub(monitor, access, roles, MAPPER, httpSessions, m -> false, null, false);

        FakeWs w1 = new FakeWs("s1");
        FakeWs w2 = new FakeWs("s2");
        fullHub.open(w1.ws, opA, "gone", T);
        fullHub.open(w2.ws, opA, "alive", T);
        fullHub.flush(T + 0);

        // 1) 세션 무효화 → 4401 즉시 종료
        when(httpSessions.findById("gone")).thenReturn(null);
        fullHub.onAccessChanged(AccessChangedEvent.ofUser("opa"));
        fullHub.flush(T + 250);
        assertTrue(!w1.open && w1.closed != null && w1.closed.getCode() == 4401);
        assertTrue(w2.open);

        // 2) 역할에서 monitor 권한 회수 → 4403 즉시 종료
        when(roles.hasAnyPage(opA, "monitor")).thenReturn(false);
        fullHub.onAccessChanged(AccessChangedEvent.all());
        fullHub.flush(T + 500);
        assertTrue(!w2.open && w2.closed != null && w2.closed.getCode() == 4403);
        assertEquals(0, fullHub.sessionCount());
    }

    @Test
    void onEventsPublishesSiteRecheckOnlyForAbnormalPacketOrConfigOrBroker() {
        List<Object> published = new ArrayList<>();
        ApplicationEventPublisher pub = published::add;
        MonitorHub fullHub = new MonitorHub(monitor, access, null, MAPPER, httpSessions, B::equals, pub, false);

        // 정상 센서(A) 패킷만 오면 재판정 이벤트를 발행하지 않는다
        fullHub.onEvents(List.of(packet(A)));
        assertTrue(published.isEmpty());

        // 미수신(B) 센서 패킷이 오면 1회 발행
        fullHub.onEvents(List.of(packet(A), packet(B), packet(B)));
        assertEquals(1, published.size());
        assertTrue(published.get(0) instanceof SiteRecheckRequested);

        // config · broker 이벤트도 발행
        fullHub.onEvents(List.of(Map.of("type", "config", "mac", A)));
        fullHub.onEvents(List.of(Map.of("type", "broker", "connected", true)));
        assertEquals(3, published.size());
    }

    @SuppressWarnings("unchecked")
    private static List<String> macs(Object chips) {
        return ((List<Map<String, Object>>) chips).stream().map(c -> String.valueOf(c.get("mac"))).sorted().toList();
    }

    @SuppressWarnings("unchecked")
    private static List<String> texts(Object logs) {
        return ((List<Map<String, Object>>) logs).stream().map(c -> String.valueOf(c.get("text"))).toList();
    }
}
