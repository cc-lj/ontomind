package com.ontomind.common.exception;

import lombok.Getter;

/**
 * 业务异常
 */
@Getter
public class BusinessException extends RuntimeException {

    private final int code;

    public BusinessException(String message) {
        super(message);
        this.code = 500;
    }

    public BusinessException(int code, String message) {
        super(message);
        this.code = code;
    }

    public BusinessException(String message, Throwable cause) {
        super(message, cause);
        this.code = 500;
    }

    /** 创建 401 未授权异常（如密码错误、用户不存在） */
    public static BusinessException unauthorized(String message) {
        return new BusinessException(401, message);
    }

    /** 创建 403 禁止访问异常（如账号被禁用） */
    public static BusinessException forbidden(String message) {
        return new BusinessException(403, message);
    }
}
