package com.ontomind.common.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.domain.Page;

import java.util.List;

/**
 * 统一分页响应结构，用于所有列表接口返回。
 * 前端可依赖此结构实现服务端分页。
 *
 * @param <T> 列表元素类型
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PageResultDTO<T> {
    private List<T> content;
    private long totalElements;
    private int totalPages;
    private int number;
    private int size;

    /**
     * 从 Spring Data Page 对象构建
     */
    public static <T> PageResultDTO<T> from(Page<T> page) {
        return new PageResultDTO<>(
                page.getContent(),
                page.getTotalElements(),
                page.getTotalPages(),
                page.getNumber(),
                page.getSize()
        );
    }
}
