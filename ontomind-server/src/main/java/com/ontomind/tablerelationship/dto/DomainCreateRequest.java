package com.ontomind.tablerelationship.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class DomainCreateRequest {

    @NotBlank(message = "领域名称不能为空")
    @Size(min = 1, max = 255, message = "领域名称长度为1-255个字符")
    private String name;

    private String description;
}
