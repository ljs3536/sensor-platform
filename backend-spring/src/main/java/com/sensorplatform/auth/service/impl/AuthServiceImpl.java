package com.sensorplatform.auth.service.impl;

import com.sensorplatform.auth.dto.MeResponse;
import com.sensorplatform.auth.service.AuthService;
import com.sensorplatform.auth.service.SessionService;
import com.sensorplatform.common.config.AppProperties;
import com.sensorplatform.common.error.ApiException;
import com.sensorplatform.common.security.AppUserPrincipal;
import com.sensorplatform.common.support.Values;
import com.sensorplatform.system.service.AuditService;
import com.sensorplatform.user.mapper.UserGroupMapper;
import com.sensorplatform.user.service.RoleService;
import com.sensorplatform.user.vo.UserVO;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** {@link AuthService} 구현. */
@Service("authService")
public class AuthServiceImpl implements AuthService {

    private final UserGroupMapper userGroupMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final AppProperties props;
    private final SessionService sessionService;
    private final RoleService roleService;

    /** 존재하지 않는 계정 로그인 시 비교용 BCrypt 해시(기동 시 무작위 값, 같은 비용 계수). */
    private final String dummyHash;

    public AuthServiceImpl(UserGroupMapper userGroupMapper, PasswordEncoder passwordEncoder, AuditService auditService,
                           AppProperties props, SessionService sessionService, RoleService roleService) {
        this.userGroupMapper = userGroupMapper;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.props = props;
        this.sessionService = sessionService;
        this.roleService = roleService;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    private String lockMessage() {
        return "로그인 " + props.getLockoutMaxFailures() + "회 연속 실패로 계정이 " + props.getLockoutMinutes() + "분간 잠겼습니다.";
    }

    @Override
    public AppUserPrincipal authenticate(String rawUsername, String rawPassword, String ip) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        String password = rawPassword == null ? "" : rawPassword;
        if (username.isEmpty() || password.isEmpty()) {
            throw ApiException.badRequest("아이디와 비밀번호를 입력하세요.");
        }

        UserVO row = userGroupMapper.findUserByUsername(username);
        if (row == null) {
            // 없는 아이디도 BCrypt 비교 1회를 수행해 응답 시간으로 계정 존재 여부가 드러나지 않게 한다.
            passwordEncoder.matches(password, dummyHash);
            auditService.record(null, username, "LOGIN_FAILED", "", Map.of("reason", "unknown_user"), ip);
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "아이디 또는 비밀번호가 올바르지 않습니다.");
        }

        long userId = row.getId();
        if (!Boolean.TRUE.equals(row.getEnabled())) {
            auditService.record(userId, username, "LOGIN_FAILED", "", Map.of("reason", "disabled"), ip);
            throw ApiException.unauthorized("ACCOUNT_DISABLED", "비활성화된 계정입니다. 관리자에게 문의하세요.");
        }

        Timestamp lockedUntil = row.getLockedUntil() == null ? null : new Timestamp(row.getLockedUntil().getTime());
        if (lockedUntil != null && lockedUntil.toInstant().isAfter(Instant.now())) {
            auditService.record(userId, username, "LOGIN_LOCKED", "",
                Map.of("lockedUntil", lockedUntil.toString()), ip);
            throw ApiException.unauthorized("ACCOUNT_LOCKED", lockMessage());
        }
        // 잠금 기간이 지났으면 실패 횟수를 0부터 다시 센다(그대로 두면 잠금 해제 직후 1회 실패로 곧바로 다시 잠긴다).
        int prevFails = lockedUntil != null || row.getFailedLoginCount() == null ? 0 : row.getFailedLoginCount();

        if (!passwordEncoder.matches(password, row.getPasswordHash())) {
            int fails = prevFails + 1;
            if (fails >= props.getLockoutMaxFailures()) {
                Timestamp lockUntil = Timestamp.from(Instant.now().plus(props.getLockoutMinutes(), ChronoUnit.MINUTES));
                userGroupMapper.updateLoginLock(userId, fails, lockUntil);
                auditService.record(userId, username, "LOGIN_LOCKED", "", Map.of("failedCount", fails), ip);
                throw ApiException.unauthorized("ACCOUNT_LOCKED", lockMessage());
            }
            userGroupMapper.updateLoginFailed(userId, fails);
            auditService.record(userId, username, "LOGIN_FAILED", "", Map.of("failedCount", fails), ip);
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "아이디 또는 비밀번호가 올바르지 않습니다.");
        }

        userGroupMapper.updateLoginSuccess(userId);
        return new AppUserPrincipal(userId, row.getUsername(), String.valueOf(row.getDisplayName()), row.getRole(), true);
    }

    @Override
    public MeResponse me(AppUserPrincipal user) {
        RoleService.RoleInfo roleInfo = roleService.getRole(user.getRole());
        boolean isAdmin = roleInfo != null ? roleInfo.isAdmin() : user.isAdmin();
        boolean canOperate = roleInfo != null ? (roleInfo.isAdmin() || roleInfo.canOperate()) : user.isOperatorOrAdmin();
        MeResponse out = new MeResponse();
        out.setId(user.getId());
        out.setUsername(user.getUsername());
        out.setDisplayName(user.getDisplayName());
        out.setRole(user.getRole());
        out.setRoleName(roleInfo != null ? roleInfo.name() : user.getRole());
        out.setIsAdmin(isAdmin);
        out.setCanOperate(canOperate);
        out.setAllowedPages(new ArrayList<>(roleInfo != null ? roleInfo.allowedPages() : RoleService.ALL_PAGE_KEYS));
        out.setGroups(userGroupMapper.selectUserGroups(user.getId()));
        out.setAllMacs(isAdmin);
        return out;
    }

    @Override
    public void changePassword(AppUserPrincipal user, String currentPassword, String newPassword, String keepSessionId) {
        String current = currentPassword == null ? "" : currentPassword;
        String next = newPassword == null ? "" : newPassword;
        if (current.isEmpty()) {
            throw ApiException.badRequest("현재 비밀번호를 입력하세요.");
        }
        Values.checkPassword(next, "새 비밀번호");
        String hash = userGroupMapper.findPasswordHashById(user.getId());
        if (hash == null || !passwordEncoder.matches(current, hash)) {
            throw ApiException.badRequest("현재 비밀번호가 일치하지 않습니다.");
        }
        userGroupMapper.updatePasswordHash(user.getId(), passwordEncoder.encode(next));
        // 다른 브라우저·기기에 남은 세션은 종료(현재 세션은 유지)
        sessionService.invalidateOthers(user.getUsername(), keepSessionId);
    }
}
