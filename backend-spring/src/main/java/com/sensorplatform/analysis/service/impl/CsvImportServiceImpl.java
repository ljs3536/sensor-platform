package com.sensorplatform.analysis.service.impl;

import com.sensorplatform.analysis.service.CsvImportService;
import com.sensorplatform.common.client.InternalApiClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;

/** {@link CsvImportService} 구현. */
@Service("csvImportService")
public class CsvImportServiceImpl implements CsvImportService {

    private final InternalApiClient internal;

    public CsvImportServiceImpl(InternalApiClient internal) {
        this.internal = internal;
    }

    @Override
    public Map<String, Object> status() {
        return internal.callIngestor(HttpMethod.GET, "/internal/ingestor/import/csv/status", null, Duration.ofSeconds(5));
    }

    @Override
    public Map<String, Object> start() {
        return internal.callIngestor(HttpMethod.POST, "/internal/ingestor/import/csv", Map.of(), Duration.ofSeconds(5));
    }
}
