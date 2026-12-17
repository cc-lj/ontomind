package com.ontomind.auth.model;

import jakarta.validation.constraints.Email;
import lombok.Data;

import java.util.List;

/**
 * 更新用户请求
 */
@Data
public class UpdateUserRequest {

    @Email(message = "邮箱格式不正确")
    private String email;

    private String role;

    private String status;

    private String tenantId;

    /** 加入的组（可空：不传则不变；传空数组则清空组成员关系） */
    private List<String> groupIds;
}
