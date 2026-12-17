package com.ontomind.ontology.service.reasoning;

import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.repository.OntologyRepository;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.tdb2.TDB2Factory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 一次性「单库 → 多租户」TDB2 数据拆分迁移。
 *
 * <p>旧版本所有命名图都写在同一目录 {@code storage/tdb2}（根目录），本组件在启动时检测到
 * 根目录下存在旧单库数据文件（而非仅租户子目录）时，按命名图逐图解析所属租户，批量拷入
 * {@link Tdb2TenantManager} 管理的各租户 Dataset，随后把旧文件归档到
 * {@code storage/tdb2/.legacy-backup-{ts}/} 并落盘标记文件 {@code .tenant-migration-done}，
 * 保证只跑一次、可安全重跑（图级覆盖，不会产生重复三元组）。</p>
 *
 * <p>租户解析规则（按优先级）：
 * <ol>
 *   <li>决策 PROV-O 图 {@code {instanceGraphUri}:prov:decision:{id}} → 前缀实例图反查；</li>
 *   <li>溯源图 {@code {graphUri}:prov:rule:{rule}} → 前缀先按实例 graphUri、再按 ontologyId 反查；</li>
 *   <li>实例 ABox 图 {@code http://ontomind.com/instance/{id}} → {@code tm_ontology_instance.graph_uri} 反查 tenant_id；</li>
 *   <li>Pellet 元图 {@code urn:ontomind:pellet-materialized} → default；</li>
 *   <li>其余命名图按 ontologyId 反查 TBox；查不到统一落 default。</li>
 * </ol>
 * 未绑定租户的历史数据安全地落到默认租户 {@code default}，不会丢失。</p>
 */
@Component
public class Tdb2TenantMigration {

    private static final Logger log = LoggerFactory.getLogger(Tdb2TenantMigration.class);

    /** 迁移完成标记文件名（位于 tdb2 根目录） */
    public static final String MARKER = ".tenant-migration-done";

    /** 旧单库的 Data-NNNN 段目录名模式（归档时需一并移走，否则根目录会残留死段与锁文件）。 */
    private static final Pattern DATA_DIR = Pattern.compile("Data-\\d+");

    /** 单批写入三元组数（与流式加载的批量提交同量级，控制单事务内存占用） */
    private static final int BATCH = 500_000;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Tdb2TenantManager tenantManager;
    private final OntologyInstanceRepository instanceRepository;
    private final OntologyRepository ontologyRepository;
    private final Path basePath;

    public Tdb2TenantMigration(Tdb2TenantManager tenantManager,
                               OntologyInstanceRepository instanceRepository,
                               OntologyRepository ontologyRepository,
                               @Value("${jena.tdb2.storage-path:./storage/tdb2}") String storagePath) {
        this.tenantManager = tenantManager;
        this.instanceRepository = instanceRepository;
        this.ontologyRepository = ontologyRepository;
        this.basePath = Paths.get(storagePath);
    }

    /** 迁移结果统计 */
    public static final class MigrationResult {
        public final boolean migrated;
        public final String skipReason;
        public final int graphsMigrated;
        public final long triplesMigrated;
        public final List<String> orphanGraphs;
        public final String archivedPath;

        MigrationResult(boolean migrated, String skipReason, int graphsMigrated,
                        long triplesMigrated, List<String> orphanGraphs, String archivedPath) {
            this.migrated = migrated;
            this.skipReason = skipReason;
            this.graphsMigrated = graphsMigrated;
            this.triplesMigrated = triplesMigrated;
            this.orphanGraphs = orphanGraphs;
            this.archivedPath = archivedPath;
        }

        @Override
        public String toString() {
            return migrated
                    ? String.format("迁移完成: 图=%d, 三元组=%d, 孤儿图=%d, 归档=%s",
                            graphsMigrated, triplesMigrated, orphanGraphs.size(), archivedPath)
                    : "跳过迁移: " + skipReason;
        }
    }

    /** 幂等入口：已迁移或无需迁移时直接跳过。 */
    public MigrationResult migrateIfNeeded() {
        Path marker = basePath.resolve(MARKER);
        if (Files.exists(marker)) {
            return new MigrationResult(false, "已迁移（标记文件存在）", 0, 0, List.of(), null);
        }
        if (!hasLegacyDataset()) {
            // 全新安装 / 已经按租户拆分：写标记避免每次启动重复探测
            writeMarker("fresh");
            return new MigrationResult(false, "无旧单库数据", 0, 0, List.of(), null);
        }
        return doMigrate();
    }

    /**
     * 检测根目录下是否存在旧单库的 TDB2 数据。
     * Jena 5.x 的 TDB2 存储全部落在 {@code Data-NNNN} 分段目录内（没有 nodeTable.dat 这类根目录文件），
     * 因此以「根目录下存在 Data-NNNN 子目录」为旧单库标志；迁移后根目录只剩各租户子目录，不会误判。
     */
    private boolean hasLegacyDataset() {
        if (!Files.isDirectory(basePath)) {
            return false;
        }
        try (var stream = Files.list(basePath)) {
            return stream.anyMatch(p -> Files.isDirectory(p)
                    && DATA_DIR.matcher(p.getFileName().toString()).matches());
        } catch (Exception e) {
            log.warn("[Tdb2迁移] 检测旧数据目录失败: {}", e.getMessage());
            return false;
        }
    }

    private MigrationResult doMigrate() {
        log.info("[Tdb2迁移] 检测到旧单库数据，开始拆分迁移: {}", basePath);
        long totalTriples = 0;
        int graphCount = 0;
        List<String> orphanGraphs = new ArrayList<>();

        Dataset legacy = TDB2Factory.connectDataset(basePath.toString());
        try {
            // 1) 命名图
            List<String> names = new ArrayList<>();
            legacy.begin(ReadWrite.READ);
            try {
                legacy.listNames().forEachRemaining(names::add);
            } finally {
                legacy.end();
            }

            for (String name : names) {
                String tenant = resolveTenant(name);
                if (Tdb2TenantManager.DEFAULT_TENANT.equals(tenant)) {
                    orphanGraphs.add(name);
                }
                long n = copyGraph(legacy, name, tenant);
                totalTriples += n;
                graphCount++;
                log.info("[Tdb2迁移] 命名图 {} → 租户 {}: {} 三元组", name, tenant, n);
            }

            // 2) 无名默认图（极少见，防御性处理，落到 default 租户）
            long defCount = copyGraph(legacy, null, Tdb2TenantManager.DEFAULT_TENANT);
            if (defCount > 0) {
                totalTriples += defCount;
                graphCount++;
                log.info("[Tdb2迁移] 无名默认图 → default: {} 三元组", defCount);
            }
        } finally {
            legacy.close();
        }

        // 3) 归档旧文件（保留为备份，避免迁移错误导致数据不可回滚）
        String archive = archiveLegacy();
        // 4) 写完成标记
        writeMarker(archive);
        log.info("[Tdb2迁移] 完成: 图={}, 三元组={}, 孤儿图={}, 归档={}",
                graphCount, totalTriples, orphanGraphs.size(), archive);
        return new MigrationResult(true, null, graphCount, totalTriples, orphanGraphs, archive);
    }

    /**
     * 把旧库中的一个图拷到目标租户。
     * {@code graphName == null} 表示无名默认图，否则为命名图。
     * 读在调用线程（迁移线程）的 READ 事务中进行，写走租户单写线程队列，二者线程隔离、互不干扰。
     */
    private long copyGraph(Dataset legacy, String graphName, String tenantId) {
        final long[] count = {0};
        legacy.begin(ReadWrite.READ);
        try {
            Model src = graphName == null ? legacy.getDefaultModel() : legacy.getNamedModel(graphName);
            // 先清空目标图，保证重跑幂等（图级覆盖，不产生重复三元组）
            tenantManager.inWrite(tenantId, ds -> {
                if (graphName != null && ds.containsNamedModel(graphName)) {
                    ds.removeNamedModel(graphName);
                } else if (graphName == null && !ds.getDefaultModel().isEmpty()) {
                    ds.getDefaultModel().removeAll();
                }
                return null;
            });

            StmtIterator it = src.listStatements();
            Model batch = ModelFactory.createDefaultModel();
            long batchCount = 0;
            while (it.hasNext()) {
                batch.add(it.nextStatement());
                batchCount++;
                if (batchCount >= BATCH) {
                    final Model toWrite = batch;
                    tenantManager.inWrite(tenantId, ds -> {
                        addModel(ds, graphName, toWrite);
                        return null;
                    });
                    batch = ModelFactory.createDefaultModel();
                    count[0] += batchCount;
                    batchCount = 0;
                }
            }
            if (batchCount > 0) {
                final Model toWrite = batch;
                tenantManager.inWrite(tenantId, ds -> {
                    addModel(ds, graphName, toWrite);
                    return null;
                });
                count[0] += batchCount;
            }
        } finally {
            legacy.end();
        }
        return count[0];
    }

    private void addModel(Dataset ds, String graphName, Model batch) {
        if (graphName == null) {
            ds.getDefaultModel().add(batch);
        } else {
            ds.getNamedModel(graphName).add(batch);
        }
    }

    /** 按图名解析所属租户（解析失败落 default）。 */
    private String resolveTenant(String graphName) {
        // 1) 决策 PROV-O: {instanceGraphUri}:prov:decision:{id}（必须先于实例 ABox 前缀判断，
        //    否则以 http://ontomind.com/instance/ 开头的溯源图会被误当作实例 ABox）
        int decIdx = graphName.indexOf(":prov:decision:");
        if (decIdx > 0) {
            return instanceRepository.findByGraphUri(graphName.substring(0, decIdx))
                    .map(OntologyInstance::getTenantId)
                    .map(this::normalize)
                    .orElse(Tdb2TenantManager.DEFAULT_TENANT);
        }
        // 2) 溯源图: {graphUri}:prov:rule:{rule} —— 前缀可能是实例 graphUri（实例化路径）或本体 UUID（本体级推理路径）
        int ruleIdx = graphName.indexOf(":prov:rule:");
        if (ruleIdx > 0) {
            String prefix = graphName.substring(0, ruleIdx);
            String t = instanceRepository.findByGraphUri(prefix)
                    .map(OntologyInstance::getTenantId)
                    .map(this::normalize)
                    .orElse(null);
            if (t == null) {
                t = ontologyRepository.findById(prefix)
                        .map(Ontology::getTenantId)
                        .map(this::normalize)
                        .orElse(null);
            }
            return t != null ? t : Tdb2TenantManager.DEFAULT_TENANT;
        }
        // 2b) Pellet 推断溯源图: {graphUri}:prov:pellet —— 前缀解析同 rule 图
        int pelletIdx = graphName.indexOf(":prov:pellet");
        if (pelletIdx > 0) {
            String prefix = graphName.substring(0, pelletIdx);
            String t = instanceRepository.findByGraphUri(prefix)
                    .map(OntologyInstance::getTenantId)
                    .map(this::normalize)
                    .orElse(null);
            if (t == null) {
                t = ontologyRepository.findById(prefix)
                        .map(Ontology::getTenantId)
                        .map(this::normalize)
                        .orElse(null);
            }
            return t != null ? t : Tdb2TenantManager.DEFAULT_TENANT;
        }
        // 3) 实例 ABox
        if (graphName.startsWith("http://ontomind.com/instance/")) {
            return instanceRepository.findByGraphUri(graphName)
                    .map(OntologyInstance::getTenantId)
                    .map(this::normalize)
                    .orElse(Tdb2TenantManager.DEFAULT_TENANT);
        }
        // 4) Pellet 元图（纯缓存，可再生成）
        if ("urn:ontomind:pellet-materialized".equals(graphName)) {
            return Tdb2TenantManager.DEFAULT_TENANT;
        }
        // 5) 其余按 ontologyId（TBox 以 ontologyId 为图名）
        return ontologyRepository.findById(graphName)
                .map(Ontology::getTenantId)
                .map(this::normalize)
                .orElse(Tdb2TenantManager.DEFAULT_TENANT);
    }

    private String normalize(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? Tdb2TenantManager.DEFAULT_TENANT : tenantId.trim();
    }

    /** 把根目录下的旧单库数据（常规文件 + Data-NNNN 段目录）移入 {@code .legacy-backup-{ts}/} 归档目录。 */
    private String archiveLegacy() {
        String dir = ".legacy-backup-" + LocalDateTime.now().format(TS);
        Path archive = basePath.resolve(dir);
        try {
            Files.createDirectories(archive);
            try (var stream = Files.list(basePath)) {
                stream
                        // 只归档「常规文件 + Data-NNNN 段目录」，租户子目录（default/uuid…）必须原地保留。
                        // 若只移常规文件（原实现），会遗留 Data-* 段目录 → 根目录仍被 isTdb2Container(base)
                        // 误判为 container，且段内残留 tdb.lock（内容 PID=1）会让后续 compact 子进程 lockEx 误判锁被持有。
                        .filter(p -> Files.isRegularFile(p) || DATA_DIR.matcher(p.getFileName().toString()).matches())
                        .filter(p -> !MARKER.equals(p.getFileName().toString()))
                        .forEach(p -> {
                            try {
                                Files.move(p, archive.resolve(p.getFileName()),
                                        StandardCopyOption.REPLACE_EXISTING);
                            } catch (Exception e) {
                                log.warn("[Tdb2迁移] 归档 {} 失败: {}", p, e.getMessage());
                            }
                        });
            }
        } catch (Exception e) {
            log.warn("[Tdb2迁移] 创建归档目录失败: {}", e.getMessage());
        }
        return dir;
    }

    private void writeMarker(String note) {
        try {
            Files.createDirectories(basePath);
            Files.writeString(basePath.resolve(MARKER),
                    "note=" + note + "\nmigratedAt=" + LocalDateTime.now() + "\n");
        } catch (Exception e) {
            log.warn("[Tdb2迁移] 写完成标记失败: {}", e.getMessage());
        }
    }
}
