package com.sensorplatform.common.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sensorplatform.common.security.AppUserPrincipal;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.ConversionService;

/** 클래스 이름이 바뀐 예전 세션을 만나도 예외 없이 로그아웃 상태로 처리하는지 확인. */
class SessionConfigTest {

    private final ConversionService service = new SessionConfig().springSessionConversionService();

    @Test
    void readsCurrentSession() {
        byte[] bytes = service.convert(new AppUserPrincipal(7, "u", "이름", "ADMIN", true), byte[].class);
        assertEquals("u", ((AppUserPrincipal) service.convert(bytes, Object.class)).getUsername());
    }

    @Test
    void ignoresSessionOfRenamedClass() {
        byte[] bytes = service.convert(new AppUserPrincipal(7, "u", "이름", "ADMIN", true), byte[].class);
        // 길이가 같은 다른 이름으로 바꿔 "지금은 없는 클래스"를 만든다
        String renamed = new String(bytes, StandardCharsets.ISO_8859_1).replace("AppUserPrincipal", "OldUserPrincipal");
        assertNull(service.convert(renamed.getBytes(StandardCharsets.ISO_8859_1), Object.class));
    }
}
