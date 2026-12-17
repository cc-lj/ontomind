package com.ontomind.modelconfig.model;

import java.util.Map;

/**
 * 按供应商「最新 API 能力」把思考开关 + 思考强度写入请求体（统一替代各直连 LLM 调用点的散落逻辑）。
 *
 * <p>各供应商最新能力（2026-11，不考虑老版本）：
 * <ul>
 *   <li><b>DEEPSEEK</b>：可通过 {@code thinking:{type:"disabled"}} 关闭；reasoning_effort low/high/max（默认 high）。</li>
 *   <li><b>QWEN</b>（通义千问）：可通过 {@code enable_thinking:false} 关闭；reasoning_effort low/medium/xhigh（默认 xhigh）。</li>
 *   <li><b>ZHIPU</b>（GLM-5.3）/ <b>KIMI</b>（K3）：思考始终开启、无法关闭；reasoning_effort low/high/max（默认 max）。</li>
 *   <li><b>OPENAI</b>：o 系列仅 reasoning_effort（low/medium/high），无 thinking 开关字段。</li>
 *   <li><b>CUSTOM/其他</b>：OpenAI 兼容透传（沿用原行为：thinking + reasoning_effort）。</li>
 * </ul>
 *
 * <p>「思考始终开启」的供应商在开关关闭时不发任何字段（跟随模型默认，不强行注入无效字段）；
 * 开关打开但未显式设置强度时也不发字段（跟随模型默认强度）。
 */
public final class ReasoningConfigUtil {

    private ReasoningConfigUtil() {
    }

    /**
     * @param reqBody         待发送的 /chat/completions 请求体
     * @param providerType    供应商类型（null 视为 CUSTOM 透传）
     * @param thinkingEnabled 思考开关（null=未配置，视为开启）
     * @param reasoningEffort 思考强度（null/空白=跟随模型默认）
     */
    public static void apply(Map<String, Object> reqBody, ModelProvider.ProviderType providerType,
                             Boolean thinkingEnabled, String reasoningEffort) {
        boolean enabled = thinkingEnabled == null || thinkingEnabled;
        boolean hasEffort = reasoningEffort != null && !reasoningEffort.isBlank();
        ModelProvider.ProviderType type = providerType == null ? ModelProvider.ProviderType.CUSTOM : providerType;

        switch (type) {
            case DEEPSEEK:
                if (!enabled) {
                    reqBody.put("thinking", Map.of("type", "disabled"));
                } else if (hasEffort) {
                    reqBody.put("thinking", Map.of("type", "enabled"));
                    reqBody.put("reasoning_effort", reasoningEffort.trim());
                }
                break;
            case QWEN:
                if (!enabled) {
                    reqBody.put("enable_thinking", false);
                } else if (hasEffort) {
                    reqBody.put("reasoning_effort", reasoningEffort.trim());
                }
                break;
            case ZHIPU:
            case KIMI:
                // GLM-5.3 / Kimi K3：思考始终开启，无法关闭，仅 reasoning_effort 生效
                if (hasEffort) {
                    reqBody.put("reasoning_effort", reasoningEffort.trim());
                }
                break;
            case OPENAI:
                // o 系列模型仅 reasoning_effort 有效，无 thinking 开关
                if (hasEffort) {
                    reqBody.put("reasoning_effort", reasoningEffort.trim());
                }
                break;
            case OLLAMA:
                // 本地模型无思考能力，忽略
                break;
            case CUSTOM:
            default:
                // OpenAI 兼容透传（原行为）
                if (!enabled) {
                    reqBody.put("thinking", Map.of("type", "disabled"));
                } else if (hasEffort) {
                    reqBody.put("thinking", Map.of("type", "enabled"));
                    reqBody.put("reasoning_effort", reasoningEffort.trim());
                }
                break;
        }
    }
}
