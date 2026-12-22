package com.sensorplatform.system.service.impl;

import com.sensorplatform.common.client.InternalApiClient;
import com.sensorplatform.system.service.QuarantineService;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;

/** {@link QuarantineService} 구현. */
@Service("quarantineService")
public class QuarantineServiceImpl implements QuarantineService {

    private final InternalApiClient internal;

    public QuarantineServiceImpl(InternalApiClient internal) {
        this.internal = internal;
    }

    @Override
    public Map<String, Object> summary(int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        return internal.callIngestor(HttpMethod.GET, "/internal/ingestor/quarantine?limit=" + n, null, Duration.ofSeconds(10));
    }
}
