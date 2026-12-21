package com.sensorplatform.user.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.user.dto.RoleListResponse;
import com.sensorplatform.user.dto.RoleSaveRequest;
import com.sensorplatform.user.dto.RoleSaveResponse;
import com.sensorplatform.user.mapper.RoleMapper;
import com.sensorplatform.user.service.RoleService;
import com.sensorplatform.user.vo.RoleVO;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** {@link RoleService} 구현. */
@Service("roleService")
public class RoleServiceImpl implements RoleService {

    /** 역할 코드 형식: 영문 대문자 시작, 총 2~32자(영문 대문자·숫자·밑줄). */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{1,31}$");
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};
    /** 역할 등록 시 허용 페이지를 생략하면 쓰는 기본값 */
    private static final List<String> DEFAULT_PAGES = List.of("site", "settings.account");

    private final RoleMapper roleMapper;
    private final ObjectMapper objectMapper;
    private final Map<String, RoleInfo> cache = new ConcurrentHashMap<>();

    public RoleServiceImpl(RoleMapper roleMapper, ObjectMapper objectMapper) {
        this.roleMapper = roleMapper;
        this.objectMapper = objectMapper;
    }

    @Override
    public void evictCache() {
        cache.clear();
    }

    @Override
    public RoleInfo getRole(String code) {
        if (code == null || code.isBlank()) return null;
        String norm = code.trim().toUpperCase();
        RoleInfo cached = cache.get(norm);
        if (cached != null) return cached;
        RoleVO row = roleMapper.findRoleByCode(norm);
        if (row == null) return null;
        RoleInfo info = toRoleInfo(row);
        cache.put(norm, info);
        return info;
    }

    @Override
    public boolean roleExists(String code) {
        return getRole(code) != null;
    }

    @Override
    public boolean isAdmin(AppUserPrincipal user) {
        if (user == null) return false;
        RoleInfo r = getRole(user.getRole());
        return r != null ? r.isAdmin() : "ADMIN".equals(user.getRole());
    }

    @Override
    public boolean canOperate(AppUserPrincipal user) {
        if (user == null) return false;
        RoleInfo r = getRole(user.getRole());
        return r != null ? (r.isAdmin() || r.canOperate()) : ("ADMIN".equals(user.getRole()) || "OPERATOR".equals(user.getRole()));
    }

    @Override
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

    @Override
    public RoleListResponse listRoles() {
        List<RoleVO> rows = roleMapper.selectAllRoles();
        for (RoleVO r : rows) {
            boolean admin = Boolean.TRUE.equals(r.getIsAdmin());
            r.setIsSystem(Boolean.TRUE.equals(r.getIsSystem()));
            r.setIsAdmin(admin);
            r.setCanOperate(Boolean.TRUE.equals(r.getCanOperate()));
            r.setAllowedPages(parsePages(r.getAllowedPagesJson(), admin));
        }
        RoleListResponse out = new RoleListResponse();
        out.setItems(rows);
        out.setCatalog(PAGE_CATALOG);
        return out;
    }

    @Override
    public RoleSaveResponse createRole(RoleSaveRequest req) {
        String code = Values.str(req.getCode()).toUpperCase();
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw ApiException.badRequest("역할 코드는 영문 대문자로 시작하는 2~32자 영문·숫자·밑줄(_)이어야 합니다.");
        }
        if (roleMapper.countRoleByCode(code) > 0) {
            throw ApiException.conflict("DUPLICATE_ROLE", "이미 존재하는 역할 코드입니다: " + code);
        }
        String name = validateName(req.getName());
        String desc = validateDesc(req.getDescription());
        boolean canOperate = Boolean.TRUE.equals(req.getCanOperate());
        List<String> pages = validatePages(req.getAllowedPages() == null ? DEFAULT_PAGES : req.getAllowedPages());
        roleMapper.insertRole(toRow(code, name, desc, canOperate, pages));
        evictCache();
        return response(null, code, name, desc, canOperate, pages);
    }

    @Override
    public RoleSaveResponse updateRole(String rawCode, RoleSaveRequest req) {
        String code = Values.str(rawCode).toUpperCase();
        RoleInfo cur = getRole(code);
        if (cur == null) throw ApiException.notFound("역할을 찾을 수 없습니다: " + code);

        String name = req.has("name") ? validateName(req.getName()) : cur.name();
        String desc = req.has("description") ? validateDesc(req.getDescription()) : cur.description();
        boolean op = cur.isAdmin() || (req.has("canOperate") ? Boolean.TRUE.equals(req.getCanOperate()) : cur.canOperate());
        List<String> pages;
        if (cur.isAdmin()) {
            pages = new ArrayList<>(ALL_PAGE_KEYS);
        } else if (req.has("allowedPages")) {
            pages = validatePages(req.getAllowedPages());
        } else {
            pages = new ArrayList<>(cur.allowedPages());
        }
        roleMapper.updateRole(toRow(code, name, desc, op, pages));
        evictCache();
        return response(Boolean.TRUE, code, name, desc, op, pages);
    }

    @Override
    public String deleteRole(String rawCode) {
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
        return code;
    }

    private RoleVO toRow(String code, String name, String desc, boolean canOperate, List<String> pages) {
        RoleVO row = new RoleVO();
        row.setCode(code);
        row.setName(name);
        row.setDescription(desc);
        row.setCanOperate(canOperate);
        row.setAllowedPagesJson(toJson(pages));
        return row;
    }

    private static RoleSaveResponse response(Boolean ok, String code, String name, String desc, boolean op, List<String> pages) {
        RoleSaveResponse r = new RoleSaveResponse();
        r.setOk(ok);
        r.setCode(code);
        r.setName(name);
        r.setDescription(desc);
        r.setCanOperate(op);
        r.setAllowedPages(pages);
        return r;
    }

    /** DB 행을 불변 {@link RoleInfo}로 변환한다. */
    private RoleInfo toRoleInfo(RoleVO row) {
        boolean isAdmin = Boolean.TRUE.equals(row.getIsAdmin());
        List<String> pages = parsePages(row.getAllowedPagesJson(), isAdmin);
        return new RoleInfo(
            row.getCode(),
            row.getName(),
            row.getDescription() == null ? "" : row.getDescription(),
            Boolean.TRUE.equals(row.getIsSystem()),
            isAdmin,
            isAdmin || Boolean.TRUE.equals(row.getCanOperate()),
            Collections.unmodifiableSet(new LinkedHashSet<>(pages))
        );
    }

    /** {@code allowed_pages} JSON을 카탈로그에 있는 키 목록으로 파싱한다(관리자는 전체). */
    private List<String> parsePages(String raw, boolean isAdmin) {
        if (isAdmin) return new ArrayList<>(ALL_PAGE_KEYS);
        if (raw != null && !raw.isBlank()) {
            try {
                List<String> parsed = objectMapper.readValue(raw, LIST_TYPE);
                List<String> clean = new ArrayList<>();
                for (String k : parsed) {
                    if (ALL_PAGE_KEYS.contains(k) && !clean.contains(k)) clean.add(k);
                }
                return clean;
            } catch (Exception ignored) {
                // 손상된 JSON이면 허용 페이지 없음
            }
        }
        return new ArrayList<>();
    }

    /** 요청한 허용 페이지 키가 모두 카탈로그에 있는지 검증한다. */
    private static List<String> validatePages(Collection<String> raw) {
        if (raw == null) {
            throw ApiException.badRequest("allowedPages는 문자열 배열이어야 합니다.");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String item : raw) {
            String k = Values.str(item);
            if (!ALL_PAGE_KEYS.contains(k)) {
                throw ApiException.badRequest("알 수 없는 페이지 권한 키입니다: " + k);
            }
            out.add(k);
        }
        return new ArrayList<>(out);
    }

    private static String validateName(String raw) {
        String s = Values.str(raw);
        if (s.isEmpty() || s.length() > 64) throw ApiException.badRequest("역할 이름은 1~64자여야 합니다.");
        return s;
    }

    private static String validateDesc(String raw) {
        String s = Values.str(raw);
        if (s.length() > 300) throw ApiException.badRequest("역할 설명은 300자 이하여야 합니다.");
        return s;
    }

    private String toJson(Object val) {
        try {
            return objectMapper.writeValueAsString(val);
        } catch (Exception ex) {
            throw new IllegalArgumentException(ex);
        }
    }
}
