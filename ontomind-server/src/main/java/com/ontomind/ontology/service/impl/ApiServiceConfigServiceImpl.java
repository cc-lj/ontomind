package com.ontomind.ontology.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.ontology.model.ApiServiceConfig;
import com.ontomind.ontology.repository.ApiServiceConfigRepository;
import com.ontomind.ontology.service.ApiServiceConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class ApiServiceConfigServiceImpl implements ApiServiceConfigService {

    private final ApiServiceConfigRepository repository;

    @Override
    public List<ApiServiceConfig> findAll() {
        return repository.findAll();
    }

    @Override
    public ApiServiceConfig findById(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new BusinessException("API 服务配置不存在: " + id));
    }

    @Override
    @Transactional
    public ApiServiceConfig create(ApiServiceConfig config) {
        config.setId(null);
        // 前端未传租户时回退 default，保持向后兼容；已选租户则按所选租户落库
        if (config.getTenantId() == null || config.getTenantId().isBlank()) {
            config.setTenantId("default");
        }
        return repository.save(config);
    }

    @Override
    @Transactional
    public ApiServiceConfig update(String id, ApiServiceConfig config) {
        ApiServiceConfig existing = findById(id);
        existing.setName(config.getName());
        existing.setOntologyId(config.getOntologyId());
        existing.setBaseUrl(config.getBaseUrl());
        existing.setApiType(config.getApiType());
        existing.setEnabled(config.getEnabled());
        existing.setMaxQueryLimit(config.getMaxQueryLimit());
        existing.setTimeout(config.getTimeout());
        existing.setAuthEnabled(config.getAuthEnabled());
        // “留空则不修改”语义：incoming 的 authToken 为空时保留存量 Token，避免编辑回显脱敏后把 Token 冲掉
        if (config.getAuthToken() != null && !config.getAuthToken().isBlank()) {
            existing.setAuthToken(config.getAuthToken());
        }
        existing.setDescription(config.getDescription());
        if (config.getTenantId() != null && !config.getTenantId().isBlank()) {
            existing.setTenantId(config.getTenantId());
        }
        return repository.save(existing);
    }

    @Override
    @Transactional
    public void delete(String id) {
        if (!repository.existsById(id)) {
            throw new BusinessException("API 服务配置不存在: " + id);
        }
        repository.deleteById(id);
    }
}
