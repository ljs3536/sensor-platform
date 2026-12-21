package com.sensorplatform.common.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.GenericConversionService;
import org.springframework.core.serializer.support.DeserializingConverter;
import org.springframework.core.serializer.support.SerializationFailedException;
import org.springframework.core.serializer.support.SerializingConverter;

/**
 * 로그인 세션({@code SPRING_SESSION_ATTRIBUTES}) 직렬화 설정.
 * <p>
 * 세션에는 {@code AppUserPrincipal}이 클래스 이름째로 저장된다. 배포로 클래스의 패키지나 구조가 바뀌면 예전 세션을 읽을 수 없는데,
 * 기본 동작은 예외라서 그 브라우저의 모든 요청이 500이 된다. 읽을 수 없는 값은 없는 것으로 보아 다시 로그인하게 한다.
 */
@Configuration
public class SessionConfig {

    private static final Logger log = LoggerFactory.getLogger(SessionConfig.class);

    /** Spring Session JDBC가 이 이름의 빈을 세션 속성 변환에 쓴다. */
    @Bean("springSessionConversionService")
    public ConversionService springSessionConversionService() {
        ClassLoader loader = getClass().getClassLoader();
        DeserializingConverter reader = new DeserializingConverter(loader);
        GenericConversionService service = new GenericConversionService();
        service.addConverter(Object.class, byte[].class, new SerializingConverter());
        service.addConverter(byte[].class, Object.class, bytes -> {
            try {
                return reader.convert(bytes);
            } catch (SerializationFailedException e) {
                log.warn("읽을 수 없는 로그인 세션을 무시합니다(다시 로그인 필요): {}", e.getMostSpecificCause().toString());
                return null;
            }
        });
        return service;
    }
}
