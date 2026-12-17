package com.ontomind.modelconfig.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.model.ReasoningConfigUtil;
import com.ontomind.modelconfig.repository.ModelConfigRepository;
import com.ontomind.modelconfig.repository.ModelProviderRepository;
import com.ontomind.modelconfig.service.ModelConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ModelConfigServiceImpl implements ModelConfigService {

    private final ModelProviderRepository providerRepository;
    private final ModelConfigRepository modelConfigRepository;
    private final ObjectMapper objectMapper;

    @Override
    public List<ModelProvider> findAllProviders() {
        return providerRepository.findAllByOrderByCreatedAtDesc().stream()
                .peek(p -> p.setModels(modelConfigRepository.findByProviderIdOrderByCreatedAt(p.getId())))
                .collect(Collectors.toList());
    }

    @Override
    public List<ModelProvider> findActiveProviders() {
        return providerRepository.findByStatusOrderByCreatedAtDesc(ModelProvider.ProviderStatus.ACTIVE).stream()
                .peek(p -> p.setModels(modelConfigRepository.findByProviderIdOrderByCreatedAt(p.getId())))
                .collect(Collectors.toList());
    }

    @Override
    public Optional<ModelProvider> findFirstActiveProvider() {
        return providerRepository.findFirstByStatusOrderByCreatedAtDesc(ModelProvider.ProviderStatus.ACTIVE)
                .map(p -> { p.setModels(modelConfigRepository.findByProviderIdOrderByCreatedAt(p.getId())); return p; });
    }

    @Override
    public ModelProvider findProviderById(String id) {
        ModelProvider provider = providerRepository.findById(id)
                .orElseThrow(() -> new com.ontomind.common.exception.NotFoundException("供应商不存在: " + id));
        provider.setModels(modelConfigRepository.findByProviderIdOrderByCreatedAt(provider.getId()));
        return provider;
    }

    @Override
    @Transactional
    public ModelProvider createProvider(ModelProvider provider) {
        // 规范化 apiUrl：去除重复 scheme 前缀
        if (provider.getApiUrl() != null) {
            provider.setApiUrl(normalizeUrl(provider.getApiUrl()));
        }
        if (provider.getAuthScheme() == null) {
            provider.setAuthScheme(ModelProvider.AuthScheme.BEARER);
        }
        return providerRepository.save(provider);
    }

    @Override
    @Transactional
    public ModelProvider updateProvider(String id, ModelProvider provider) {
        ModelProvider existing = providerRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("供应商不存在: " + id));
        if (provider.getName() != null) existing.setName(provider.getName());
        if (provider.getType() != null) existing.setType(provider.getType());
        if (provider.getApiUrl() != null) {
            existing.setApiUrl(normalizeUrl(provider.getApiUrl()));
        }
        if (provider.getApiKey() != null) existing.setApiKey(provider.getApiKey());
        if (provider.getAuthScheme() != null) existing.setAuthScheme(provider.getAuthScheme());
        if (provider.getIgnoreSslErrors() != null) existing.setIgnoreSslErrors(provider.getIgnoreSslErrors());
        if (provider.getStatus() != null) existing.setStatus(provider.getStatus());
        return providerRepository.save(existing);
    }

    @Override
    @Transactional
    public void deleteProvider(String id) {
        modelConfigRepository.findByProviderIdOrderByCreatedAt(id).forEach(m -> modelConfigRepository.delete(m));
        providerRepository.deleteById(id);
    }

    @Override
    public boolean testConnection(String id) {
        ModelProvider provider = providerRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("供应商不存在: " + id));
        String baseUrl = normalizeUrl(provider.getApiUrl());
        HttpClient client = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors());

        // 1. 先尝试 GET /models（OpenAI 兼容端点，DeepSeek/Qwen/OpenAI 均支持，免费）
        try {
            String modelsUrl = baseUrl + "/models";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(modelsUrl))
                    .header("Authorization", provider.authHeaderValue())
                    .GET()
                    .timeout(Duration.ofSeconds(15))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return true;
            }
            log.info("GET /models 返回非200: status={}, body={}", response.statusCode(),
                    response.body() != null ? response.body().substring(0, Math.min(200, response.body().length())) : "");
        } catch (Exception e) {
            log.info("GET /models 请求异常: {}", e.getMessage());
        }

        // 2. 降级：简单 HTTP HEAD 探活（无 API 调用费用，仅验证网络可达性）
        //    适用于智谱等不支持 /models 端点的供应商
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(10))
                    .build();
            HttpResponse<Void> response = client.send(request,
                    HttpResponse.BodyHandlers.discarding());
            // 任何响应（包括 401/404）都说明端点可达；仅连接失败/超时算不可达
            boolean reachable = response.statusCode() > 0;
            if (reachable) {
                log.info("HEAD {} 探活成功: status={}（API Key 未在此步验证）",
                        baseUrl, response.statusCode());
            }
            return reachable;
        } catch (Exception e) {
            log.warn("连接测试失败（models + HEAD 均不可达）: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public java.util.Map<String, Object> proxyChatCompletion(java.util.Map<String, Object> request) {
        String apiUrl = (String) request.get("apiUrl");
        String apiKey = (String) request.get("apiKey");
        String model = (String) request.get("model");
        ModelProvider.AuthScheme authScheme = ModelProvider.AuthScheme.fromValue((String) request.get("authScheme"));
        Object messages = request.get("messages");
        Object temperature = request.get("temperature");
        Object maxTokens = request.get("max_tokens");
        Object reasoningEffort = request.get("reasoning_effort");
        Object thinkingEnabledRaw = request.get("thinkingEnabled");
        Boolean thinkingEnabled = (thinkingEnabledRaw instanceof Boolean) ? (Boolean) thinkingEnabledRaw : null;
        String providerType = (String) request.get("providerType");
        boolean ignoreSslErrors = Boolean.TRUE.equals(request.get("ignoreSslErrors"));

        if (apiUrl == null || apiUrl.isBlank()) throw new RuntimeException("apiUrl 不能为空");
        if (apiKey == null || apiKey.isBlank()) throw new RuntimeException("apiKey 不能为空");
        if (model == null || model.toString().isBlank()) throw new RuntimeException("model 不能为空");

        // 规范化 URL：去除首尾空白、修复重复 scheme 前缀（如 http://http://...）
        String url = normalizeUrl(apiUrl);

        // 智能拼接 /chat/completions 路径
        if (!url.endsWith("/chat/completions")) {
            url = url + "/chat/completions";
        }

        // 验证最终 URL 的合法性
        try {
            URI.create(url);
        } catch (Exception e) {
            throw new RuntimeException("apiUrl 格式不正确: " + apiUrl + " → " + url);
        }

        try {
            // 构建请求体
            java.util.Map<String, Object> reqBody = new java.util.LinkedHashMap<>();
            reqBody.put("model", model);
            reqBody.put("messages", messages);
            if (temperature != null) reqBody.put("temperature", temperature);
            if (maxTokens != null) reqBody.put("max_tokens", maxTokens);
            // 思考开关 + 强度：按供应商最新能力分流（DeepSeek/Qwen 可关，GLM/Kimi 常开）
            ReasoningConfigUtil.apply(reqBody, ModelProvider.ProviderType.fromValue(providerType), thinkingEnabled,
                    reasoningEffort == null ? null : reasoningEffort.toString());

            String jsonBody = objectMapper.writeValueAsString(reqBody);

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", ModelProvider.authHeaderValue(apiKey, authScheme))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(Duration.ofSeconds(120))
                    .build();

            HttpResponse<String> response = LlmHttpClientFactory.clientFor(ignoreSslErrors).send(httpReq,
                    HttpResponse.BodyHandlers.ofString());

            String body = response.body() != null ? response.body() : "";
            String bodyPreview = body.length() > 500 ? body.substring(0, 500) : body;

            if (response.statusCode() >= 400) {
                // 尝试从响应体中提取错误信息
                String errMsg = bodyPreview;
                try {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> errBody = objectMapper.readValue(body, java.util.Map.class);
                    if (errBody.containsKey("error")) {
                        Object errObj = errBody.get("error");
                        if (errObj instanceof java.util.Map) {
                            @SuppressWarnings("unchecked")
                            java.util.Map<String, Object> err = (java.util.Map<String, Object>) errObj;
                            errMsg = err.getOrDefault("message", bodyPreview).toString();
                        } else if (errObj instanceof String) {
                            errMsg = (String) errObj;
                        }
                    }
                } catch (Exception ignored) {}
                throw new RuntimeException("API 错误 (" + response.statusCode() + "): " + errMsg);
            }

            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> result = objectMapper.readValue(body, java.util.Map.class);
            return result;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            throw new RuntimeException("请求失败: " + detail, e);
        }
    }

    /** 规范化 API URL：去除重复 scheme 前缀、末尾斜杠和 /responses 接口后缀。
     * 平台统一走 OpenAI Chat Completions 协议，用户若粘贴了 Responses 端点（如 .../v1/responses），
     * 归一化为 base URL（如 .../v1），由各调用点自行拼接 /chat/completions。 */
    private static String normalizeUrl(String url) {
        if (url == null) return null;
        return url.trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "")
                .replaceAll("/responses$", "");
    }

    @Override
    public List<ModelConfig> findModelsByProvider(String providerId) {
        return modelConfigRepository.findByProviderIdOrderByCreatedAt(providerId);
    }

    @Override
    public List<ModelConfig> findActiveModelsByProvider(String providerId) {
        ModelProvider provider = providerRepository.findById(providerId).orElse(null);
        if (provider == null || provider.getStatus() != ModelProvider.ProviderStatus.ACTIVE) {
            return List.of();
        }
        return modelConfigRepository.findByProviderIdOrderByCreatedAt(providerId);
    }

    @Override
    public ModelConfig findModelConfig(String providerId, String modelId) {
        return modelConfigRepository.findByProviderIdAndModelId(providerId, modelId).orElse(null);
    }

    @Override
    @Transactional
    public ModelConfig createModelConfig(ModelConfig config) {
        if (modelConfigRepository.existsByProviderIdAndModelId(config.getProviderId(), config.getModelId())) {
            throw new RuntimeException("该供应商下已存在相同模型ID: " + config.getModelId());
        }
        String caps = config.getCapabilities();
        if (caps != null && !caps.isEmpty() && !caps.startsWith("[")) {
            try {
                config.setCapabilities(objectMapper.writeValueAsString(
                        objectMapper.readValue(caps, List.class)));
            } catch (Exception ignored) {}
        }
        return modelConfigRepository.save(config);
    }

    @Override
    @Transactional
    public ModelConfig updateModelConfig(String id, ModelConfig config) {
        ModelConfig existing = modelConfigRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("模型配置不存在: " + id));
        if (config.getName() != null) existing.setName(config.getName());
        if (config.getMaxTokens() != null) existing.setMaxTokens(config.getMaxTokens());
        if (config.getTemperature() != null) existing.setTemperature(config.getTemperature());
        if (config.getThinkingEnabled() != null) existing.setThinkingEnabled(config.getThinkingEnabled());
        // 思考强度：null/空白视为「清除」（跟随模型默认），否则规范化取值
        existing.setReasoningEffort(config.getReasoningEffort() == null || config.getReasoningEffort().isBlank()
                ? null : config.getReasoningEffort().trim());
        String caps = config.getCapabilities();
        if (caps != null) {
            if (!caps.startsWith("[")) {
                try {
                    existing.setCapabilities(objectMapper.writeValueAsString(
                            objectMapper.readValue(caps, List.class)));
                } catch (Exception ignored) {}
            } else {
                existing.setCapabilities(caps);
            }
        }
        return modelConfigRepository.save(existing);
    }

    @Override
    @Transactional
    public void deleteModelConfig(String id) {
        modelConfigRepository.deleteById(id);
    }
}
