package com.ontomind.ontology.service.reasoning;

import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.repository.OntologyRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 一次性迁移：把「本体 TBox 命名图」从 default 租户搬回各自正确租户。
 * <p>历史根因：本体创建链路把 {@code tm_ontology.tenant_id} 落成了 default（未从登录上下文取租户），
 * 导致 TBox 图（本体 UUID 命名图）在 default 租户的 TDB2 目录里，而实例 ABox 图在真实租户目录。
 * 回填只修了 DB 元数据（{@code tm_ontology.tenant_id}），没有搬 TDB2 数据，故需本迁移把图搬回。</p>
 * <p>幂等（marker 文件防重跑）。只处理「tenant_id 非 default 且图仍在 default、正确租户尚为空」的本体，
 * 其余（本身就在 default 的本体、已归位的本体）一律跳过。搬移走 {@link ReasoningService#moveNamedGraphAcrossTenants}
 * 的「先拷后删」，中断不丢源数据。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TboxTenantRealignmentMigration implements CommandLineRunner {

    /** 迁移完成标记文件名（位于 tdb2 根目录） */
    private static final String MARKER = ".tbox-tenant-realign-done";

    private final OntologyRepository ontologyRepository;
    private final ReasoningService reasoningService;

    @Value("${jena.tdb2.storage-path:./storage/tdb2}")
    private String storagePath;

    @Override
    public void run(String... args) {
        try {
            realignIfNeeded();
        } catch (Exception e) {
            // 迁移失败不阻断启动：TBox 归位是数据修复，失败下次启动重试（幂等）
            log.error("[TBox租户归位] 迁移失败，将在下次启动重试: {}", e.getMessage(), e);
        }
    }

    private void realignIfNeeded() {
        Path marker = Paths.get(storagePath).resolve(MARKER);
        if (Files.exists(marker)) {
            return;
        }
        List<Ontology> mislocated = ontologyRepository.findAll().stream()
                .filter(o -> o.getTenantId() != null && !o.getTenantId().isBlank()
                        && !Tdb2TenantManager.DEFAULT_TENANT.equals(o.getTenantId()))
                .filter(o -> reasoningService.isModelLoaded(Tdb2TenantManager.DEFAULT_TENANT, o.getId()))
                .filter(o -> !reasoningService.isModelLoaded(o.getTenantId(), o.getId()))
                .collect(Collectors.toList());
        if (mislocated.isEmpty()) {
            writeMarker(marker, "nothing-to-do");
            return;
        }

        int moved = 0;
        long triples = 0;
        for (Ontology o : mislocated) {
            log.info("[TBox租户归位] {}: default → {}", o.getName(), o.getTenantId());
            long n = reasoningService.moveNamedGraphAcrossTenants(
                    Tdb2TenantManager.DEFAULT_TENANT, o.getTenantId(), o.getId());
            triples += n;
            moved++;
        }

        writeMarker(marker, "moved=" + moved + ", triples=" + triples);
        log.info("[TBox租户归位] 完成: 本体={}, 三元组={}", moved, triples);
    }

    private void writeMarker(Path marker, String detail) {
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, detail + " @"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        } catch (Exception e) {
            log.warn("[TBox租户归位] 写标记文件失败: {}", e.getMessage());
        }
    }
}
