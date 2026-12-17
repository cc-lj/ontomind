package com.ontomind.auth.model;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 创建用户请求
 */
@Data
public class CreateUserRequest {

    @NotBlank(message = "用户名不能为空")
    @Size(min = 2, max = 50, message = "用户名长度为2-50个字符")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 100, message = "密码长度为6-100个字符")
    private String password;

    @Email(message = "邮箱格式不正确")
    private String email;

    @NotBlank(message = "平台角色不能为空")
    private String role;

    private String tenantId;

    /** 加入的组（可空：为空则兜底加入 default-group 读写授权，与公开注册口径一致） */
    private List<String> groupIds;
}
