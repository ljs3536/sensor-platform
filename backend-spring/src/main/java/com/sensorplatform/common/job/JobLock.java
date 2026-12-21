package com.sensorplatform.common.job;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 프로세스 간 작업 1건 실행 보장. 운영은 MariaDB 이름 잠금({@link JobDatabase#withNamedLock}),
 * 단위 테스트는 메모리 구현을 쓴다. 잠금을 못 잡으면 작업을 실행하지 않고 빈 값을 돌려준다.
 */
@FunctionalInterface
public interface JobLock {

    <T> Optional<T> run(String name, Supplier<T> work);

    /** 지정 시간(초)까지 대기하며 잠금을 잡는다(기본 구현은 즉시 시도 {@link #run(String, Supplier)}로 위임). */
    default <T> Optional<T> run(String name, int waitSeconds, Supplier<T> work) {
        return run(name, work);
    }

    /** MariaDB 이름 잠금 구현체. */
    static JobLock mariadb(JobDatabase db) {
        return new JobLock() {
            @Override
            public <T> Optional<T> run(String name, Supplier<T> work) {
                return db.withNamedLock(name, 0, work);
            }

            @Override
            public <T> Optional<T> run(String name, int waitSeconds, Supplier<T> work) {
                return db.withNamedLock(name, waitSeconds, work);
            }
        };
    }
}
