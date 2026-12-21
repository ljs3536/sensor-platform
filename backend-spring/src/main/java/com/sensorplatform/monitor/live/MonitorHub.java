package com.sensorplatform.monitor.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.monitor.service.MonitorService;
import com.sensorplatform.user.service.AccessControlService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

/**
 * 실시간 모니터 WebSocket 세션 허브(통합-설계-보완사항 4장, Phase C).
 * <p>
 * ingestor가 밀어 보낸 이벤트({@link #onEvents})를 세션별로 걸러 쌓고, 250ms마다 묶어서 보낸다.
 * <ul>
 *   <li>{@code events}: 패킷 칩 요약({@code chips})·로그({@code logs}). 허용 MAC만. 경량.</li>
 *   <li>{@code graph}: 세션이 보고 있는 MAC(또는 '최근 장비 따라가기')에 새 패킷이 오면 그래프 필드만. 세션당 최소 0.7초 간격.</li>
 *   <li>{@code state}: 전체 스냅샷. 접속·구독 변경·브로커/설정 변경 시, 그리고 15초마다(카운터·스풀 상태 갱신).</li>
 * </ul>
 * 안전장치:
 * <ul>
 *   <li>세션마다 송신 버퍼 상한(512KB)을 두고 넘치면 오래된 메시지부터 버린다(느린 브라우저가 서버 메모리를 잡지 않음).</li>
 *   <li>비관리자 허용 MAC은 30초마다 다시 읽는다(그룹 변경 반영).</li>
 *   <li>60초마다 HTTP 세션이 아직 있는지 확인해, 로그아웃·만료된 세션의 WebSocket은 닫는다.</li>
 * </ul>
 * 단일 웹 인스턴스 전제. 웹을 2대 이상으로 늘리면 인스턴스 간 브로드캐스트 채널(Redis Pub/Sub 등)이 필요하다.
 */
@Component
public class MonitorHub implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(MonitorHub.class);
    static final long FLUSH_MS = 250;
    static final long GRAPH_MIN_GAP_MS = 700;
    static final long STATE_MIN_GAP_MS = 1000;
    static final long STATE_REFRESH_MS = 15_000;
    static final long ALLOWED_REFRESH_MS = 30_000;
    static final long SESSION_CHECK_MS = 60_000;
    static final int SEND_TIME_LIMIT_MS = 5_000;
    static final int BUFFER_LIMIT_BYTES = 512 * 1024;
    static final int MAX_PENDING_LOGS = 200;

    /** 세션 1개의 상태. 필드는 허브 스레드와 WebSocket 수신 스레드가 같이 만지므로 동기화한다. */
    static final class LiveSession {
        final String id;
        final WebSocketSession ws;
        final AppUserPrincipal user;
        final String httpSessionId;
        volatile Set<String> allowed; // null = 관리자(전체)
        long allowedAt;
        String device = "";
        final Map<String, Map<String, Object>> chips = new LinkedHashMap<>();
        final List<Map<String, Object>> logs = new ArrayList<>();
        boolean stateDirty = true;
        boolean graphDirty;
        long lastStateAt;
        long lastGraphAt;
        long sessionCheckedAt;

        LiveSession(WebSocketSession ws, AppUserPrincipal user, String httpSessionId, Set<String> allowed, long now) {
            this.id = ws.getId();
            this.ws = new ConcurrentWebSocketSessionDecorator(ws, SEND_TIME_LIMIT_MS, BUFFER_LIMIT_BYTES,
                    ConcurrentWebSocketSessionDecorator.OverflowStrategy.DROP);
            this.user = user;
            this.httpSessionId = httpSessionId;
            this.allowed = allowed;
            this.allowedAt = now;
            this.sessionCheckedAt = now;
        }

        boolean allows(String mac) {
            Set<String> a = allowed;
            return a == null || a.contains(mac);
        }
    }

    private final MonitorService monitor;
    private final AccessControlService access;
    private final ObjectMapper mapper;
    private final SessionRepository<?> httpSessions;
    private final Map<String, LiveSession> sessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "monitor-hub");
        t.setDaemon(true);
        return t;
    });
    private volatile long eventsReceived;

    @org.springframework.beans.factory.annotation.Autowired
    public MonitorHub(MonitorService monitor, AccessControlService access, ObjectMapper mapper, SessionRepository<?> httpSessions) {
        this(monitor, access, mapper, httpSessions, true);
    }

    /** 단위 테스트는 {@code startTimer=false}로 만들고 {@link #flush(long)}를 직접 부른다. */
    MonitorHub(MonitorService monitor, AccessControlService access, ObjectMapper mapper, SessionRepository<?> httpSessions,
               boolean startTimer) {
        this.monitor = monitor;
        this.access = access;
        this.mapper = mapper;
        this.httpSessions = httpSessions;
        if (startTimer) timer.scheduleWithFixedDelay(this::flushSafely, FLUSH_MS, FLUSH_MS, TimeUnit.MILLISECONDS);
    }

    // ---------------- 세션 관리 ----------------

    void open(WebSocketSession ws, AppUserPrincipal user, String httpSessionId) {
        open(ws, user, httpSessionId, System.currentTimeMillis());
    }

    void open(WebSocketSession ws, AppUserPrincipal user, String httpSessionId, long now) {
        Set<String> allowed = user.isAdmin() ? null : access.allowedMacs(user);
        sessions.put(ws.getId(), new LiveSession(ws, user, httpSessionId, allowed, now));
    }

    void close(WebSocketSession ws) {
        sessions.remove(ws.getId());
    }

    public int sessionCount() {
        return sessions.size();
    }

    public long eventsReceived() {
        return eventsReceived;
    }

    /**
     * 구독 대상 MAC 변경. 허용 범위 밖이면 거절한다.
     *
     * @return 거절 사유(허용이면 {@code null})
     */
    String subscribe(WebSocketSession ws, String rawMac) {
        LiveSession s = sessions.get(ws.getId());
        if (s == null) return "세션이 없습니다.";
        String mac = AccessControlService.normalizeMac(rawMac == null ? "" : rawMac);
        if (!mac.isEmpty() && !s.allows(mac)) return "해당 센서에 대한 접근 권한이 없습니다.";
        synchronized (s) {
            s.device = mac;
            s.stateDirty = true;
            s.lastStateAt = 0; // 바로 보낸다
        }
        return null;
    }

    /** 클라이언트 요청에 대한 응답(pong·error). 허브 전송과 같은 직렬화 경로(decorator)를 쓴다. */
    void reply(WebSocketSession ws, Map<String, Object> msg) {
        LiveSession s = sessions.get(ws.getId());
        if (s != null) send(s, msg);
    }

    /** 보기 옵션이 바뀌었으니 그래프를 다시 계산해 보낸다. */
    void refreshGraph(WebSocketSession ws) {
        LiveSession s = sessions.get(ws.getId());
        if (s == null) return;
        synchronized (s) {
            s.graphDirty = true;
            s.lastGraphAt = 0;
        }
    }

    // ---------------- ingestor 이벤트 ----------------

    /** ingestor가 보낸 이벤트 묶음을 세션별로 나눠 쌓는다(전송은 허브 스레드가 한다). */
    public void onEvents(List<Map<String, Object>> events) {
        if (events == null || events.isEmpty()) return;
        eventsReceived += events.size();
        for (Map<String, Object> ev : events) {
            String type = String.valueOf(ev.getOrDefault("type", ""));
            String mac = AccessControlService.normalizeMac(ev.get("mac") == null ? "" : String.valueOf(ev.get("mac")));
            for (LiveSession s : sessions.values()) {
                switch (type) {
                    case "packet" -> {
                        if (mac.isEmpty() || !s.allows(mac)) continue;
                        synchronized (s) {
                            s.chips.put(mac, chip(mac, ev));
                            if (Boolean.TRUE.equals(ev.get("graph")) && (s.device.isEmpty() || s.device.equals(mac))) {
                                s.graphDirty = true;
                            }
                        }
                    }
                    case "log" -> {
                        if (!mac.isEmpty() && !s.allows(mac)) continue;
                        synchronized (s) {
                            if (s.logs.size() >= MAX_PENDING_LOGS) s.logs.remove(0);
                            s.logs.add(logEntry(mac, ev));
                        }
                    }
                    case "broker" -> {
                        synchronized (s) {
                            s.stateDirty = true;
                        }
                    }
                    case "config" -> {
                        if (mac.isEmpty() || s.allows(mac)) {
                            synchronized (s) {
                                s.stateDirty = true;
                            }
                        }
                    }
                    default -> {
                        // 모르는 이벤트는 무시(ingestor가 먼저 업데이트돼도 안전)
                    }
                }
            }
        }
    }

    private static Map<String, Object> chip(String mac, Map<String, Object> ev) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("mac", mac);
        for (String k : List.of("sensorType", "axis", "seq", "battery", "at", "count", "last", "messages")) c.put(k, ev.get(k));
        return c;
    }

    private static Map<String, Object> logEntry(String mac, Map<String, Object> ev) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("at", ev.get("at"));
        l.put("mac", mac);
        l.put("level", ev.get("level"));
        l.put("text", ev.get("text"));
        return l;
    }

    // ---------------- 전송 ----------------

    private void flushSafely() {
        try {
            flush(System.currentTimeMillis());
        } catch (Throwable t) {
            log.warn("monitor hub flush error: {}", t.toString());
        }
    }

    void flush(long now) {
        // 같은 회차 안에서는 같은 그래프 대상 MAC의 ingestor 스냅샷을 한 번만 가져온다.
        Map<String, Map<String, Object>> rawByDevice = new LinkedHashMap<>();
        for (LiveSession s : sessions.values()) {
            if (!s.ws.isOpen()) {
                sessions.remove(s.id);
                continue;
            }
            if (now - s.sessionCheckedAt >= SESSION_CHECK_MS) {
                s.sessionCheckedAt = now;
                if (!httpSessionAlive(s)) {
                    closeQuietly(s, new CloseStatus(4401, "session expired"));
                    continue;
                }
            }
            if (s.allowed != null && now - s.allowedAt >= ALLOWED_REFRESH_MS) {
                s.allowed = access.allowedMacs(s.user);
                s.allowedAt = now;
                synchronized (s) {
                    if (!s.device.isEmpty() && !s.allows(s.device)) s.device = "";
                    s.stateDirty = true;
                }
            }

            Map<String, Object> events = null;
            boolean sendState;
            boolean sendGraph;
            String device;
            synchronized (s) {
                if (!s.chips.isEmpty() || !s.logs.isEmpty()) {
                    events = new LinkedHashMap<>();
                    events.put("type", "events");
                    events.put("chips", new ArrayList<>(s.chips.values()));
                    events.put("logs", new ArrayList<>(s.logs));
                    s.chips.clear();
                    s.logs.clear();
                }
                if (now - s.lastStateAt >= STATE_REFRESH_MS) s.stateDirty = true;
                sendState = s.stateDirty && now - s.lastStateAt >= STATE_MIN_GAP_MS;
                sendGraph = !sendState && s.graphDirty && now - s.lastGraphAt >= GRAPH_MIN_GAP_MS;
                device = s.device;
                if (sendState) {
                    s.stateDirty = false;
                    s.graphDirty = false;
                    s.lastStateAt = now;
                    s.lastGraphAt = now;
                } else if (sendGraph) {
                    s.graphDirty = false;
                    s.lastGraphAt = now;
                }
            }
            if (events != null) send(s, events);
            if (sendState || sendGraph) {
                Map<String, Object> state;
                try {
                    state = buildState(s, device, rawByDevice);
                } catch (Exception ex) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("type", "unavailable");
                    err.put("message", "수신 서버(ingestor) 상태를 가져오지 못했습니다.");
                    send(s, err);
                    continue;
                }
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("type", sendState ? "state" : "graph");
                msg.put("data", sendState ? state : MonitorService.graphPart(state));
                send(s, msg);
            }
        }
    }

    private Map<String, Object> buildState(LiveSession s, String device, Map<String, Map<String, Object>> cache) {
        // 관리자이거나 그래프 대상이 정해진 경우는 원본 스냅샷을 공유해도 된다(사용자 필터는 MonitorService가 매번 적용).
        if (!rawCacheable(s, device)) return monitor.state(s.user, device, s.allowed);
        Map<String, Object> raw = cache.computeIfAbsent(device, monitor::fetchIngestorState);
        return monitor.stateFrom(s.user, device, s.allowed, new LinkedHashMap<>(raw));
    }

    private static boolean rawCacheable(LiveSession s, String device) {
        return !device.isEmpty() || s.allowed == null;
    }

    private boolean httpSessionAlive(LiveSession s) {
        if (s.httpSessionId == null) return false;
        try {
            return httpSessions.findById(s.httpSessionId) != null;
        } catch (Exception ex) {
            return true; // DB 순단으로 확인 못 하면 다음 회차에 다시 본다
        }
    }

    private void send(LiveSession s, Map<String, Object> msg) {
        try {
            s.ws.sendMessage(new TextMessage(mapper.writeValueAsString(msg)));
        } catch (IOException | IllegalStateException ex) {
            closeQuietly(s, CloseStatus.SESSION_NOT_RELIABLE);
        }
    }

    private void closeQuietly(LiveSession s, CloseStatus status) {
        sessions.remove(s.id);
        try {
            s.ws.close(status);
        } catch (Exception ignored) {
        }
    }

    /** 특정 조건의 세션을 모두 닫는다(테스트·관리용). */
    int closeWhere(Predicate<AppUserPrincipal> which) {
        int n = 0;
        for (LiveSession s : sessions.values()) {
            if (which.test(s.user)) {
                closeQuietly(s, CloseStatus.POLICY_VIOLATION);
                n++;
            }
        }
        return n;
    }

    @Override
    public void destroy() {
        timer.shutdownNow();
        for (LiveSession s : sessions.values()) closeQuietly(s, CloseStatus.GOING_AWAY);
    }
}
