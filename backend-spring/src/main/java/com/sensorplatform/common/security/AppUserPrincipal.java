package com.sensorplatform.common.security;

import java.io.Serial;
import java.io.Serializable;
import java.util.Collection;
import java.util.List;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * Spring Security 세션({@code SecurityContext})에 저장되는 인증 사용자 주체(Principal) 구현체.
 * <p>
 * JDBC 세션 직렬화를 지원하기 위해 {@link Serializable}을 구현하며,
 * 사용자 ID·계정명·표시명·역할 코드({@code ADMIN}, {@code OPERATOR}, {@code VIEWER} 또는 커스텀 역할)를 보유한다.
 */
public class AppUserPrincipal implements UserDetails, Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /** {@code app_user.id} 기본 키. */
    private final long id;
    /** 로그인 아이디({@code app_user.username}). */
    private final String username;
    /** 화면 표시 이름({@code app_user.display_name}). */
    private final String displayName;
    /** 역할 코드({@code app_user.role}). */
    private final String role;
    /** 계정 활성화 여부({@code app_user.enabled}). */
    private final boolean enabled;

    /**
     * 인증 사용자 주체를 생성한다.
     *
     * @param id          사용자 ID
     * @param username    로그인 아이디
     * @param displayName 표시 이름({@code null}이면 빈 문자열로 정규화)
     * @param role        역할 코드
     * @param enabled     활성화 여부
     */
    public AppUserPrincipal(long id, String username, String displayName, String role, boolean enabled) {
        this.id = id;
        this.username = username;
        this.displayName = displayName == null ? "" : displayName;
        this.role = role;
        this.enabled = enabled;
    }

    /** 사용자 ID를 반환한다. */
    public long getId() { return id; }
    /** 화면 표시 이름을 반환한다. */
    public String getDisplayName() { return displayName; }
    /** 역할 코드를 반환한다. */
    public String getRole() { return role; }
    /** 시스템 관리자({@code ADMIN}) 역할 여부를 반환한다. */
    public boolean isAdmin() { return "ADMIN".equals(role); }
    /** 운영자({@code OPERATOR}) 또는 관리자({@code ADMIN}) 여부를 반환한다. */
    public boolean isOperatorOrAdmin() { return "ADMIN".equals(role) || "OPERATOR".equals(role); }

    /** Spring Security 권한 목록({@code ROLE_<role>})을 반환한다. */
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role));
    }

    /** 세션 직렬화 시 비밀번호 해시가 노출되지 않도록 빈 문자열을 반환한다. */
    @Override
    public String getPassword() { return ""; }

    @Override
    public String getUsername() { return username; }

    @Override
    public boolean isAccountNonExpired() { return true; }

    @Override
    public boolean isAccountNonLocked() { return true; }

    @Override
    public boolean isCredentialsNonExpired() { return true; }

    @Override
    public boolean isEnabled() { return enabled; }
}
