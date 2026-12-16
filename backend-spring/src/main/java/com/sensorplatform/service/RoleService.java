package com.sensorplatform.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.error.ApiException;
import com.sensorplatform.mapper.RoleMapper;
import com.sensorplatform.security.AppUserPrincipal;
import com.sensorplatform.support.Values;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 동적 역할({@code app_role}) 및 화면 메뉴·하위 탭별 접근 권한을 관리하는 RBAC 서비스.
 * <p>
 * 역할 정보를 인메모리 {@link ConcurrentHashMap}에 캐싱하여 매 요청마다 발생하는
 * 인터셉터·권한 검사의 DB 부하를 줄이고, 역할 생성·수정·삭제 시 캐시를 즉시 무효화한다.
 */
@Service
public class RoleService {

    /** 역할 코드 형식: 영문 대문자 시작, 총 2~32자(영문 대문자·숫자·밑줄). */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{1,31}$");
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    /** 프론트엔드 화면/하위 탭 권한 카탈로그 항목 정의 레코드. */
    public record PageDef(String key, String group, String groupLabel, String label, boolean adminOnly) {}

    /** 플랫폼 전체에서 제어 가능한 화면·하위 탭 권한 마스터 카탈로그. */
    public static final List<PageDef> PAGE_CATALOG = List.of(
        new PageDef("site", "site", "센서 현황", "센서 현황 (평면도 · 목록 · 알림)", false),
        new PageDef("monitor", "monitor", "센서 수신 모니터", "센서 수신 모니터", false),
        new PageDef("analysis", "analysis", "데이터 분석", "데이터 분석 (진동 · 초음파)", false),
        new PageDef("models.data", "models", "진단모델", "데이터 확인 · 학습", false),
        new PageDef("models.infer", "models", "진단모델", "추론 테스트 · 이력", false),
        new PageDef("models.manage", "models", "진단모델", "모델 관리", false),
        new PageDef("stats.vibration", "stats", "통계", "진동 SRSS (ISO 20816-3)", false),
        new PageDef("stats.ultrasonic", "stats", "통계", "초음파 dB · ΔdB", false),
        new PageDef("settings.devices", "settings", "설정", "장치 관리", false),
        new PageDef("settings.plan", "settings", "설정", "평면도 배치 (관리자 전용)", true),
        new PageDef("settings.models", "settings", "설정", "진단모델 관리", false),
        new PageDef("settings.stat", "settings", "설정", "진동 통계 기준", false),
        new PageDef("settings.ultradb", "settings", "설정", "초음파 dB 보정", false),
        new PageDef("settings.mems", "settings", "설정", "MEMS 보정", false),
        new PageDef("settings.system", "settings", "설정", "수집 · 보관 (관리자 전용)", true),
        new PageDef("settings.csv", "settings", "설정", "CSV 가져오기 (관리자 전용)", true),
        new PageDef("settings.account", "settings", "설정", "내 계정 (비밀번호 변경)", false)
    );

    public static final Set<String> ALL_PAGE_KEYS;
    static {
        Set<String> s = new LinkedHashSet<>();
        for (PageDef p : PAGE_CATALOG) s.add(p.key());
        ALL_PAGE_KEYS = Collections.unmodifiableSet(s);
    }

    /** DB에서 조회·캐싱되는 역할 메타데이터 및 허용 페이지 집합 레코드. */
    public record RoleInfo(
            String code,
            String name,
            String description,
            boolean isSystem,
            boolean isAdmin,
            boolean canOperate,
            Set<String> allowedPages) {}

    private final RoleMapper roleMapper;
    private final ObjectMapper objectMapper;
    private final Map<String, RoleInfo> cache = new ConcurrentHashMap<>();

    /**
     * 역할 서비스를 초기화한다.
     *
     * @param roleMapper   {@code app_role} MyBatis 매퍼
     * @param objectMapper {@code allowed_pages} JSON 직렬화/역직렬화 매퍼
     */
    public RoleService(RoleMapper roleMapper, ObjectMapper objectMapper) {
        this.roleMapper = roleMapper;
        this.objectMapper = objectMapper;
    }

    /** 역할 인메모리 캐시를 전체 무효화한다. */
    public void evictCache() {
        cache.clear();
    }

    /** 역할 코드에 해당하는 {@link RoleInfo}를 캐시 우선으로 조회한다(없으면 DB 조회 후 캐싱). */
    public RoleInfo getRole(String code) {
        if (code == null || code.isBlank()) return null;
        String norm = code.trim().toUpperCase();
        RoleInfo cached = cache.get(norm);
        if (cached != null) return cached;
        Map<String, Object> row = roleMapper.findRoleByCode(norm);
        if (row == null) return null;
        RoleInfo info = toRoleInfo(row);
        cache.put(norm, info);
        return info;
    }

    /** 지정된 역할 코드가 DB에 존재하는지 확인한다. */
    public boolean roleExists(String code) {
        return getRole(code) != null;
    }

    /** 사용자가 관리자 역할({@code is_admin=1})인지 판별한다(역할 미조회 시 코드 문자열 {@code ADMIN} 폴백). */
    public boolean isAdmin(AppUserPrincipal user) {
        if (user == null) return false;
        RoleInfo r = getRole(user.getRole());
        return r != null ? r.isAdmin() : "ADMIN".equals(user.getRole());
    }

    /** 사용자가 조작 권한({@code is_admin=1} 또는 {@code can_operate=1})을 갖는지 판별한다. */
    public boolean canOperate(AppUserPrincipal user) {
        if (user == null) return false;
        RoleInfo r = getRole(user.getRole());
        return r != null ? (r.isAdmin() || r.canOperate()) : ("ADMIN".equals(user.getRole()) || "OPERATOR".equals(user.getRole()));
    }

    /** 사용자의 역할이 지정된 페이지/탭 권한 키 중 하나 이상을 허용하는지 확인한다. */
    public boolean hasAnyPage(AppUserPrincipal user, String... keys) {
        if (user == null) return false;
        RoleInfo r = getRole(user.getRole());
        if (r == null) return "ADMIN".equals(user.getRole());
        if (r.isAdmin()) return true;
        for (String k : keys) {
            if (r.allowedPages().contains(k)) return true;
        }
        return false;
    }

    /** 모든 역할 목록(소속 사용자 수 및 파싱된 {@code allowedPages} 포함)을 반환한다. */
    public List<Map<String, Object>> listRoles() {
        List<Map<String, Object>> rows = roleMapper.selectAllRoles();
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>(r);
            item.put("isSystem", Values.bool(r.get("isSystem"), false));
            item.put("isAdmin", Values.bool(r.get("isAdmin"), false));
            item.put("canOperate", Values.bool(r.get("canOperate"), false));
            item.put("allowedPages", parsePages(r.get("allowedPages"), Values.bool(r.get("isAdmin"), false)));
            out.add(item);
        }
        return out;
    }

    /** 프론트엔드 역할 편집 UI에 표시할 전체 페이지·탭 권한 카탈로그를 반환한다. */
    public List<Map<String, Object>> catalog() {
        List<Map<String, Object>> out = new ArrayList<>(PAGE_CATALOG.size());
        for (PageDef p : PAGE_CATALOG) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", p.key());
            m.put("group", p.group());
            m.put("groupLabel", p.groupLabel());
            m.put("label", p.label());
            m.put("adminOnly", p.adminOnly());
            out.add(m);
        }
        return out;
    }

    /** 새 사용자 정의 역할을 검증·생성하고 캐시를 무효화한다. */
    public Map<String, Object> createRole(String rawCode, String rawName, String rawDesc, boolean canOperate, Object rawPages) {
        String code = Values.str(rawCode).toUpperCase();
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw ApiException.badRequest("역할 코드는 영문 대문자로 시작하는 2~32자 영문·숫자·밑줄(_)이어야 합니다.");
        }
        if (roleMapper.countRoleByCode(code) > 0) {
            throw ApiException.conflict("DUPLICATE_ROLE", "이미 존재하는 역할 코드입니다: " + code);
        }
        String name = validateName(rawName);
        String desc = validateDesc(rawDesc);
        List<String> pages = validatePages(rawPages);
        roleMapper.insertRole(code, name, desc, canOperate, toJson(pages));
        evictCache();
        return Map.of("code", code, "name", name, "description", desc, "canOperate", canOperate, "allowedPages", pages);
    }

    /**
     * 기존 역할의 이름·설명·조작 권한·허용 페이지를 수정하고 캐시를 무효화한다.
     * <p>
     * {@code isAdmin=true} 역할은 잠금 방지를 위해 항상 {@code canOperate=true} 및 전체 페이지를 유지한다.
     */
    public Map<String, Object> updateRole(String rawCode, String rawName, String rawDesc, Boolean canOperate, Object rawPages) {
        String code = Values.str(rawCode).toUpperCase();
        RoleInfo cur = getRole(code);
        if (cur == null) throw ApiException.notFound("역할을 찾을 수 없습니다: " + code);

        String name = rawName != null ? validateName(rawName) : cur.name();
        String desc = rawDesc != null ? validateDesc(rawDesc) : cur.description();
        boolean op = cur.isAdmin() ? true : (canOperate != null ? canOperate : cur.canOperate());
        List<String> pages = cur.isAdmin()
            ? new ArrayList<>(ALL_PAGE_KEYS)
            : (rawPages != null ? validatePages(rawPages) : new ArrayList<>(cur.allowedPages()));

        roleMapper.updateRole(code, name, desc, op, toJson(pages));
        evictCache();
        return Map.of("ok", true, "code", code, "name", name, "description", desc, "canOperate", op, "allowedPages", pages);
    }

    /** 사용자 정의 역할을 삭제한다(기본 시스템 역할이거나 배정 사용자가 존재하면 거절). */
    public void deleteRole(String rawCode) {
        String code = Values.str(rawCode).toUpperCase();
        RoleInfo cur = getRole(code);
        if (cur == null) throw ApiException.notFound("역할을 찾을 수 없습니다: " + code);
        if (cur.isSystem()) {
            throw ApiException.badRequest("기본 역할(" + code + ")은 삭제할 수 없습니다.");
        }
        int used = roleMapper.countUsersByRole(code);
        if (used > 0) {
            throw ApiException.conflict("ROLE_IN_USE", "이 역할에 배정된 사용자가 " + used + "명 있어 삭제할 수 없습니다.");
        }
        roleMapper.deleteRole(code);
        evictCache();
    }

    /** DB 조회 결과 행을 불변 {@link RoleInfo} 레코드로 변환한다. */
    private RoleInfo toRoleInfo(Map<String, Object> row) {
        boolean isAdmin = Values.bool(row.get("isAdmin"), false);
        List<String> pages = parsePages(row.get("allowedPages"), isAdmin);
        return new RoleInfo(
            String.valueOf(row.get("code")),
            String.valueOf(row.get("name")),
            String.valueOf(row.getOrDefault("description", "")),
            Values.bool(row.get("isSystem"), false),
            isAdmin,
            isAdmin || Values.bool(row.get("canOperate"), false),
            Collections.unmodifiableSet(new LinkedHashSet<>(pages))
        );
    }

    /** {@code allowed_pages} JSON 문자열을 카탈로그에 등록된 유효 키 목록으로 파싱한다. */
    private List<String> parsePages(Object raw, boolean isAdmin) {
        if (isAdmin) return new ArrayList<>(ALL_PAGE_KEYS);
        if (raw instanceof String s && !s.isBlank()) {
            try {
                List<String> parsed = objectMapper.readValue(s, LIST_TYPE);
                List<String> clean = new ArrayList<>();
                for (String k : parsed) {
                    if (ALL_PAGE_KEYS.contains(k) && !clean.contains(k)) clean.add(k);
                }
                return clean;
            } catch (Exception ignored) {
            }
        }
        return List.of();
    }

    /** 요청 본문의 {@code allowedPages} 배열에 알 수 없는 페이지 키가 없는지 검증한다. */
    private List<String> validatePages(Object raw) {
        if (!(raw instanceof Collection<?> col)) {
            throw ApiException.badRequest("allowedPages는 문자열 배열이어야 합니다.");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Object item : col) {
            String k = Values.str(item);
            if (!ALL_PAGE_KEYS.contains(k)) {
                throw ApiException.badRequest("알 수 없는 페이지 권한 키입니다: " + k);
            }
            out.add(k);
        }
        return new ArrayList<>(out);
    }

    /** 역할 표시 이름(1~64자)을 검증한다. */
    private static String validateName(String raw) {
        String s = Values.str(raw);
        if (s.isEmpty() || s.length() > 64) throw ApiException.badRequest("역할 이름은 1~64자여야 합니다.");
        return s;
    }

    /** 역할 설명(최대 300자)을 검증한다. */
    private static String validateDesc(String raw) {
        String s = Values.str(raw);
        if (s.length() > 300) throw ApiException.badRequest("역할 설명은 300자 이하여야 합니다.");
        return s;
    }

    /** 객체를 JSON 문자열로 직렬화한다. */
    private String toJson(Object val) {
        try {
            return objectMapper.writeValueAsString(val);
        } catch (Exception ex) {
            throw new IllegalArgumentException(ex);
        }
    }
}
