package com.ontomind.gitconfig.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 自建 GitLab API v4 客户端
 * 用于读取源端信息（项目列表 / 分支列表），token 用 PRIVATE-TOKEN header 传入。
 * 实际 push/pull 由 notebook 侧走 git CLI，不经此处。
 */
@Slf4j
@Component
public class GitLabClient {

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    public GitLabClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(20_000);
        this.restTemplate = new RestTemplate(factory);
    }

    /** 列出当前 token 有权限访问的项目 */
    public JsonNode listProjects(String baseUrl, String token) {
        String url = apiBase(baseUrl) + "/projects?membership=true&simple=true&per_page=100";
        return get(url, token);
    }

    /** 列出指定项目的分支 */
    public JsonNode listBranches(String baseUrl, String token, String projectId) {
        String id = URLEncoder.encode(projectId, StandardCharsets.UTF_8);
        String url = apiBase(baseUrl) + "/projects/" + id + "/repository/branches";
        return get(url, token);
    }

    private JsonNode get(String url, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("PRIVATE-TOKEN", token);
        try {
            ResponseEntity<String> resp = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            return objectMapper.readTree(resp.getBody());
        } catch (HttpStatusCodeException e) {
            String detail = extractMessage(e.getResponseBodyAsString());
            log.warn("GitLab API {} 返回 {}: {}", url, e.getStatusCode().value(), detail);
            throw new BusinessException("GitLab 接口错误(" + e.getStatusCode().value() + "): " + detail);
        } catch (ResourceAccessException e) {
            log.warn("GitLab API 连接失败 {}: {}", url, e.getMessage());
            throw new BusinessException("无法连接 GitLab 服务器，请检查地址与网络");
        } catch (Exception e) {
            log.warn("GitLab API 调用失败 {}: {}", url, e.getMessage());
            throw new BusinessException("GitLab 接口调用失败: " + e.getMessage());
        }
    }

    private String extractMessage(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            if (node.has("message")) {
                return node.get("message").asText("");
            }
            if (node.has("error")) {
                return node.get("error").asText("");
            }
        } catch (Exception ignored) {
        }
        return body.length() > 300 ? body.substring(0, 300) : body;
    }

    private String apiBase(String baseUrl) {
        return baseUrl.trim().replaceAll("/+$", "") + "/api/v4";
    }
}
