package com.sensorplatform.system.service.impl;

import com.sensorplatform.system.mapper.SystemMapper;
import com.sensorplatform.system.service.HealthService;
import org.springframework.stereotype.Service;

/** {@link HealthService} 구현. */
@Service("healthService")
public class HealthServiceImpl implements HealthService {

    private final SystemMapper systemMapper;

    public HealthServiceImpl(SystemMapper systemMapper) {
        this.systemMapper = systemMapper;
    }

    @Override
    public void pingDatabase() {
        systemMapper.ping();
    }
}
