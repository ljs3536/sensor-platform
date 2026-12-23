package com.sensorplatform.user.service.impl;

import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.user.dto.RoleListResponse;
import com.sensorplatform.user.dto.RoleSaveRequest;
import com.sensorplatform.user.dto.RoleSaveResponse;
import com.sensorplatform.user.event.AccessChangedEvent;
import com.sensorplatform.user.mapper.RoleMapper;
import com.sensorplatform.user.service.RoleService;
import com.sensorplatform.user.vo.RolePageVO;
import com.sensorplatform.user.vo.RoleVO;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** {@link RoleService} 구현. */
@Service("roleService")
public class RoleServiceImpl implements RoleService {

    /** 역할 코드 형식: 영문 대문자 시작, 총 2~32자(영문 대문자·숫자·밑줄). */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{1,31}$");
    /** 역할 등록 시 허용 페이지를 생략하면 쓰는 기본값 */
    private static final List<String> DEFAULT_PAGES = List.of("site");

    private final RoleMapper roleMapper;
    private final ApplicationEventPublisher events;
    private final Map<String, RoleInfo> cache = new ConcurrentHashMap<>();

    public RoleServiceImpl(RoleMapper roleMapper, ApplicationEventPublisher events) {
        this.roleMapper = roleMapper;
        this.events = events;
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
        RoleInfo info = toRoleInfo(row, roleMapper.selectPagesByRole(norm));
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
    public boolean roleWithin(String code, AppUserPrincipal user) {
        if (user == null) return false;
        RoleInfo target = getRole(code);
        if (target == null) return false;
        if (isAdmin(user)) return true;
        RoleInfo mine = getRole(user.getRole());
        return mine != null && grantWithin(mine, target.isAdmin(), target.canOperate(), target.allowedPages());
    }

    /** 관리자 역할이 아니고, 조작 허용·허용 페이지가 모두 {@code mine} 안에 있는지 */
    private static boolean grantWithin(RoleInfo mine, boolean admin, boolean canOperate, Collection<String> pages) {
        if (admin) return false;
        if (canOperate && !mine.canOperate()) return false;
        return mine.allowedPages().containsAll(pages);
    }

    /** 관리자가 아닌 요청자가 자기 권한 밖의 페이지나 조작 허용을 주려 하면 403. */
    private void requireGrantWithin(AppUserPrincipal actor, boolean canOperate, Collection<String> pages) {
        if (isAdmin(actor)) return;
        RoleInfo mine = getRole(actor.getRole());
        if (mine == null || !grantWithin(mine, false, canOperate, pages)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "자신에게 없는 권한은 역할에 줄 수 없습니다.");
        }
    }

    /** 관리자가 아닌 요청자가 기본 역할·자기 역할·자기보다 큰 역할을 고치거나 지우려 하면 403. */
    private void requireRoleEditable(AppUserPrincipal actor, RoleInfo target) {
        if (isAdmin(actor)) return;
        if (target.isSystem() || target.code().equals(actor.getRole()) || !roleWithin(target.code(), actor)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE", "기본 역할, 자신의 역할, 자신보다 권한이 큰 역할은 바꿀 수 없습니다.");
        }
    }

    @Override
    public RoleListResponse listRoles() {
        List<RoleVO> rows = roleMapper.selectAllRoles();
        Map<String, Set<String>> pagesByRole = new HashMap<>();
        for (RolePageVO p : roleMapper.selectAllRolePages()) {
            pagesByRole.computeIfAbsent(p.getRoleCode(), k -> new LinkedHashSet<>()).add(p.getPageKey());
        }
        for (RoleVO r : rows) {
            boolean admin = Boolean.TRUE.equals(r.getIsAdmin());
            r.setIsSystem(Boolean.TRUE.equals(r.getIsSystem()));
            r.setIsAdmin(admin);
            r.setCanOperate(Boolean.TRUE.equals(r.getCanOperate()));
            r.setAllowedPages(catalogOrder(pagesByRole.get(r.getCode()), admin));
        }
        RoleListResponse out = new RoleListResponse();
        out.setItems(rows);
        out.setCatalog(PAGE_CATALOG);
        return out;
    }

    @Override
    @Transactional
    public RoleSaveResponse createRole(AppUserPrincipal actor, RoleSaveRequest req) {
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
        requireGrantWithin(actor, canOperate, pages);
        roleMapper.insertRole(toRow(code, name, desc, canOperate));
        replacePages(code, pages);
        evictNowAndAfterCommit();
        return response(null, code, name, desc, canOperate, pages);
    }

    @Override
    @Transactional
    public RoleSaveResponse updateRole(AppUserPrincipal actor, String rawCode, RoleSaveRequest req) {
        String code = Values.str(rawCode).toUpperCase();
        RoleInfo cur = getRole(code);
        if (cur == null) throw ApiException.notFound("역할을 찾을 수 없습니다: " + code);
        requireRoleEditable(actor, cur);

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
        requireGrantWithin(actor, op, pages);
        roleMapper.updateRole(toRow(code, name, desc, op));
        replacePages(code, pages);
        evictNowAndAfterCommit();
        events.publishEvent(AccessChangedEvent.all());
        return response(Boolean.TRUE, code, name, desc, op, pages);
    }

    @Override
    @Transactional
    public String deleteRole(AppUserPrincipal actor, String rawCode) {
        String code = Values.str(rawCode).toUpperCase();
        RoleInfo cur = getRole(code);
        if (cur == null) throw ApiException.notFound("역할을 찾을 수 없습니다: " + code);
        requireRoleEditable(actor, cur);
        if (cur.isSystem()) {
            throw ApiException.badRequest("기본 역할(" + code + ")은 삭제할 수 없습니다.");
        }
        int used = roleMapper.countUsersByRole(code);
        if (used > 0) {
            throw ApiException.conflict("ROLE_IN_USE", "이 역할에 배정된 사용자가 " + used + "명 있어 삭제할 수 없습니다.");
        }
        roleMapper.deleteRole(code);
        evictNowAndAfterCommit();
        return code;
    }

    /**
     * 역할 캐시를 지금 비우고, 트랜잭션 안이면 커밋 뒤에 한 번 더 비운다.
     * 커밋 전에 다른 요청이 옛 권한을 다시 읽어 캐시에 넣는 경우를 막는다.
     */
    private void evictNowAndAfterCommit() {
        cache.clear();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cache.clear();
                }
            });
        }
    }

    /** 역할의 허용 페이지({@code app_role_page})를 주어진 목록으로 교체한다. */
    private void replacePages(String code, List<String> pages) {
        roleMapper.deleteRolePages(code);
        if (!pages.isEmpty()) roleMapper.insertRolePages(code, pages);
    }

    private RoleVO toRow(String code, String name, String desc, boolean canOperate) {
        RoleVO row = new RoleVO();
        row.setCode(code);
        row.setName(name);
        row.setDescription(desc);
        row.setCanOperate(canOperate);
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
    private RoleInfo toRoleInfo(RoleVO row, Collection<String> stored) {
        boolean isAdmin = Boolean.TRUE.equals(row.getIsAdmin());
        List<String> pages = catalogOrder(stored, isAdmin);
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

    /** 저장된 허용 페이지 중 카탈로그에 있는 키만 카탈로그 순서로 돌려준다(관리자는 전체). */
    private static List<String> catalogOrder(Collection<String> stored, boolean isAdmin) {
        if (isAdmin) return new ArrayList<>(ALL_PAGE_KEYS);
        List<String> out = new ArrayList<>();
        if (stored == null || stored.isEmpty()) return out;
        for (String k : ALL_PAGE_KEYS) {
            if (stored.contains(k)) out.add(k);
        }
        return out;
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
}
