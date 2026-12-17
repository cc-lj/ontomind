package com.ontomind.auth.model;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户DTO
 */
@Data
public class UserDTO {

    private String id;

    @NotBlank(message = "用户名不能为空")
    @Size(min = 2, max = 50, message = "用户名长度为2-50个字符")
    private String username;

    @Email(message = "邮箱格式不正确")
    private String email;

    @NotBlank(message = "平台角色不能为空")
    private String role;

    private String tenantId;

    /** 数据角色（iam_role.id 列表，经组继承） */
    private List<String> dataRoleIds;

    /** 所在组 */
    private List<String> groupIds;

    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    private LocalDateTime lastActiveAt;

    private LocalDateTime lastLoginAt;

    /** 是否在线（lastActiveAt 在最近5分钟内有更新） */
    private boolean online;
}
