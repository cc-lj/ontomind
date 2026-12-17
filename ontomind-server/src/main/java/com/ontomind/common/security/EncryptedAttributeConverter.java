package com.ontomind.common.security;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/**
 * JPA 属性加密转换器：实体字段（数据源 config_json、模型 api_key 等）落库前 AES-256-GCM 加密、
 * 读库后解密，对上层业务代码透明。存量明文行（无 {@code enc:v1:} 前缀）读时原样返回、写时惰性加密。
 */
@Converter
public class EncryptedAttributeConverter implements AttributeConverter<String, String> {

    @Override
    public String convertToDatabaseColumn(String attribute) {
        return SecretCipher.encrypt(attribute);
    }

    @Override
    public String convertToEntityAttribute(String dbData) {
        return SecretCipher.decrypt(dbData);
    }
}
