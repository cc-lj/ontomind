package com.ontomind.mdp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/**
 * MDP Catalog 变更通知器 — 通知 ontomind-mcp 资产发生变更
 * 异步调用，失败不影响主流程
 */
@Component
public class MdpCatalogNotifier {

    private static final Logger log = LoggerFactory.getLogger(MdpCatalogNotifier.class);
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${mdp.catalog-refresh-url:http://ontomind-mcp:8101/api/v1/mdp/catalog/refresh}")
    private String catalogRefreshUrl;

    @Async
    public void notifyRefresh(String source) {
        try {
            restTemplate.postForEntity(catalogRefreshUrl, null, Void.class);
            log.info("MDP 目录刷新通知已发送，来源: {}", source);
        } catch (Exception e) {
            log.debug("MDP catalog refresh notify failed (non-critical) [source={}]: {}", source, e.getMessage());
        }
    }
}
