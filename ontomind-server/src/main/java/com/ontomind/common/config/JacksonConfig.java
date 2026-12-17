package com.ontomind.common.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * Jackson 配置：启用非标准 JSON 特性以容忍 LLM 输出的 JSON。
 * LLM 经常在 JSON 数组中插入 // 或 /* 注释，默认 Jackson 会拒绝解析。
 */
@Configuration
public class JacksonConfig {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer jacksonCommentCustomizer() {
        return builder -> builder.featuresToEnable(
                JsonParser.Feature.ALLOW_COMMENTS,
                JsonParser.Feature.ALLOW_YAML_COMMENTS,
                JsonParser.Feature.ALLOW_SINGLE_QUOTES,
                JsonParser.Feature.ALLOW_UNQUOTED_FIELD_NAMES,
                JsonParser.Feature.ALLOW_TRAILING_COMMA
        );
    }

    /**
     * 同时覆盖默认的 ObjectMapper Bean，确保 new ObjectMapper() 未被使用时
     * 也能通过依赖注入获得宽松配置的 ObjectMapper。
     */
    @Bean
    public ObjectMapper objectMapper(Jackson2ObjectMapperBuilder builder) {
        return builder.createXmlMapper(false).build();
    }
}
