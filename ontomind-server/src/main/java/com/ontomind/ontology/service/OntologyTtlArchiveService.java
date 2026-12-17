package com.ontomind.ontology.service;

import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.model.Folder;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.service.FolderService;
import com.ontomind.connector.storage.MinioStorageStrategy;
import com.ontomind.connector.storage.StorageStrategy;
import com.ontomind.connector.storage.StorageStrategyFactory;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.repository.OntologyRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本体版本 TTL 的 MinIO 归档。
 *
 * <p>本地存储卷（{@code storage/ttl/<uuid>.ttl}）仍是运行时读取源；此处额外按
 * {@code 本体模型/<模型名>/<版本>.ttl} 的结构把每个版本的 TTL 归档到 MinIO，
 * 便于按模型/版本浏览、下载与备份。</p>
 *
 * <p>归档属于旁路能力：MinIO 不可用或上传失败只记日志，不影响本体保存主流程。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OntologyTtlArchiveService {

    /** MinIO 根目录下的本体模型文件夹 */
    public static final String ROOT_FOLDER = "本体模型";

    private static final long AVAILABILITY_CACHE_MS = 60_000L;

    private final MinioStorageStrategy minioStorageStrategy;
    private final OntologyRepository ontologyRepository;
    private final FileUploadService fileUploadService;
    private final FolderService folderService;
    private final StorageStrategyFactory storageStrategyFactory;

    @Value("${ontology.ttl.minio-archive.enabled:true}")
    private boolean enabled;

    @Value("${ontology.ttl.minio-archive.backfill-on-startup:true}")
    private boolean backfillOnStartup;

    private volatile long lastAvailabilityCheck = 0L;
    private volatile boolean lastAvailable = false;

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isBackfillOnStartup() {
        return backfillOnStartup;
    }

    /** MinIO 可用性缓存，避免每次保存都执行 listBuckets。 */
    private boolean available() {
        long now = System.currentTimeMillis();
        if (now - lastAvailabilityCheck < AVAILABILITY_CACHE_MS) {
            return lastAvailable;
        }
        boolean ok;
        try {
            ok = minioStorageStrategy.isAvailable();
        } catch (Exception e) {
            ok = false;
        }
        lastAvailable = ok;
        lastAvailabilityCheck = now;
        return ok;
    }

    /** 归档上传（同名对象覆盖）。失败仅告警。 */
    public boolean archive(Ontology ontology, String ttlContent) {
        if (!enabled || ontology == null || ttlContent == null || ttlContent.isBlank()) {
            return false;
        }
        if (!available()) {
            log.debug("[TTL归档] MinIO 暂不可用，跳过归档: {}", ontology.getName());
            return false;
        }
        String key = objectKey(ontology);
        try {
            byte[] bytes = ttlContent.getBytes(StandardCharsets.UTF_8);
            minioStorageStrategy.overwriteFile(key, bytes, "text/turtle");
            log.info("[TTL归档] 已上传 MinIO: {} ({} 字符)", key, ttlContent.length());
            // 登记为文件管理记录：出现在「非结构化数据管理 / 本体模型 / <模型名>」下
            try {
                String fileName = safeSegment(versionLabel(ontology), "版本") + ".ttl";
                fileUploadService.upsertArchivedFile(fileName, null, (long) bytes.length, key, modelFolderPath(ontology));
            } catch (Exception regEx) {
                log.warn("[TTL归档] 登记版本 TTL 到文件管理失败（不影响归档）: key={}, error={}",
                        key, regEx.getMessage());
            }
            return true;
        } catch (Exception e) {
            log.warn("[TTL归档] 上传失败（不影响本体保存）: key={}, error={}", key, e.getMessage());
            return false;
        }
    }

    /** 读取本地 TTL 文件并归档（用于编辑/重建/回填等已有文件场景）。 */
    public boolean archiveFromFile(Ontology ontology) {
        if (!enabled || ontology == null) {
            return false;
        }
        String ttlPath = ontology.getTtlPath();
        if (ttlPath == null || ttlPath.isBlank()) {
            return false;
        }
        try {
            Path path = Paths.get(ttlPath);
            if (!Files.exists(path)) {
                return false;
            }
            return archive(ontology, Files.readString(path, StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("[TTL归档] 读取本地 TTL 失败: ontologyId={}, error={}", ontology.getId(), e.getMessage());
            return false;
        }
    }

    /** 重命名后迁移归档：先按新名称/版本上传，成功后再删除旧对象。 */
    public void moveArchive(String oldModelName, String oldVersionLabel, Ontology updated) {
        if (!enabled || updated == null) {
            return;
        }
        String oldKey = objectKey(updated.getTenantId(), oldModelName, oldVersionLabel);
        String newKey = objectKey(updated);
        boolean archived = archiveFromFile(updated);
        if (archived && !oldKey.equals(newKey)) {
            deleteObjectKey(oldKey);
            deleteRegisteredRecord(oldKey);
        }
        // 源 TTL 同步迁移到新模型目录
        String sourceFileId = updated.getSourceMdFileId();
        if (sourceFileId != null && !sourceFileId.isBlank()) {
            try {
                FileUpload sourceUpload = fileUploadService.getFileUpload(sourceFileId);
                relocateSourceUpload(updated, sourceUpload, true);
            } catch (Exception e) {
                log.warn("[TTL归档] 重命名后迁移源 TTL 失败: ontologyId={}, error={}",
                        updated.getId(), e.getMessage());
            }
        }
    }

    /** 版本删除时清理对应归档与文件管理登记。 */
    public void delete(Ontology ontology) {
        if (!enabled || ontology == null) {
            return;
        }
        String key = objectKey(ontology);
        deleteObjectKey(key);
        deleteRegisteredRecord(key);
        // 清理该版本的源 TTL 归档与文件记录
        String sourceFileId = ontology.getSourceMdFileId();
        if (sourceFileId != null && !sourceFileId.isBlank()) {
            try {
                FileUpload sourceUpload = fileUploadService.getFileUpload(sourceFileId);
                String sourcePath = sourceUpload.getStoragePath();
                if (sourcePath != null && sourcePath.startsWith(ROOT_FOLDER + "/")) {
                    deleteObjectKey(sourcePath);
                    fileUploadService.deleteRegisteredByStoragePathPrefix(sourcePath);
                }
            } catch (Exception e) {
                log.warn("[TTL归档] 清理源 TTL 失败: ontologyId={}, error={}",
                        ontology.getId(), e.getMessage());
            }
        }
    }

    private void deleteRegisteredRecord(String storagePath) {
        try {
            fileUploadService.deleteRegisteredByStoragePathPrefix(storagePath);
        } catch (Exception e) {
            log.warn("[TTL归档] 清理文件管理登记失败: path={}, error={}", storagePath, e.getMessage());
        }
    }

    private void deleteObjectKey(String key) {
        if (!available()) {
            return;
        }
        try {
            if (minioStorageStrategy.fileExists(key)) {
                minioStorageStrategy.deleteFile(key);
                log.info("[TTL归档] 已删除 MinIO 归档: {}", key);
            }
        } catch (Exception e) {
            log.warn("[TTL归档] 删除失败: key={}, error={}", key, e.getMessage());
        }
    }

    /** 启动回填：把历史版本 TTL 归档到 MinIO（幂等，MinIO 不可用则跳过）。 */
    public int backfill() {
        if (!enabled) {
            return 0;
        }
        if (!available()) {
            log.warn("[TTL归档] MinIO 不可用，跳过历史版本回填");
            return 0;
        }
        List<Ontology> ontologies = ontologyRepository.findAll();
        int success = 0;
        int failed = 0;
        for (Ontology ontology : ontologies) {
            if (ontology.getTtlPath() == null || ontology.getTtlPath().isBlank()) {
                continue;
            }
            if (archiveFromFile(ontology)) {
                success++;
            } else {
                failed++;
            }
        }
        int relocated = backfillSourceUploads(ontologies);
        log.info("[TTL归档] 历史回填完成: 版本 TTL 成功 {}，失败/跳过 {}；源 TTL 迁移 {}", success, failed, relocated);
        return success;
    }

    /**
     * 回填历史导入的源 TTL：把仍位于租户目录下的 .ttl 上传对象迁移到
     * {@code 本体模型/<模型名>/source/}。仅在能唯一归属到某个本体时迁移，避免错放。
     */
    private int backfillSourceUploads(List<Ontology> ontologies) {
        Map<String, Ontology> ownerByFileId = new LinkedHashMap<>();
        Map<String, List<Ontology>> byFileName = new LinkedHashMap<>();
        java.util.Set<String> versionObjectKeys = new java.util.HashSet<>();
        for (Ontology o : ontologies) {
            if (o.getSourceMdFileId() != null && !o.getSourceMdFileId().isBlank()) {
                ownerByFileId.putIfAbsent(o.getSourceMdFileId(), o);
            }
            String name = o.getSourceMdFileName();
            if (name != null && name.toLowerCase().endsWith(".ttl")) {
                byFileName.computeIfAbsent(name, k -> new ArrayList<>()).add(o);
            }
            if (o.getTtlPath() != null && !o.getTtlPath().isBlank()) {
                versionObjectKeys.add(objectKey(o));
            }
        }
        int moved = 0;
        for (FileUpload upload : fileUploadService.listAllCompletedFileUploads()) {
            String name = upload.getOriginalFilename();
            String path = upload.getStoragePath();
            if (name == null || !name.toLowerCase().endsWith(".ttl") || path == null) {
                continue;
            }
            // 版本 TTL 的文件记录（archive 已登记）不按“导入源文件”处理
            if (versionObjectKeys.contains(path)) {
                continue;
            }
            Ontology owner = resolveOwner(upload, ownerByFileId, byFileName);
            if (owner == null) {
                log.debug("[TTL归档] 源 TTL 无法唯一归属本体，跳过迁移: {}", path);
                continue;
            }
            // allowArchived=true：对象已在 本体模型/ 下时只补齐目录归属
            boolean allowArchived = path.startsWith(ROOT_FOLDER + "/");
            if (relocateSourceUpload(owner, upload, allowArchived)) {
                moved++;
                // 历史版本没有记录 sourceMdFileId，回填后补上，版本列表可直接下载归档后的源 TTL
                if (owner.getSourceMdFileId() == null || owner.getSourceMdFileId().isBlank()) {
                    owner.setSourceMdFileId(upload.getId());
                    ontologyRepository.save(owner);
                }
            }
        }
        return moved;
    }

    /** 为上传文件找到所属版本：优先 sourceMdFileId，其次同名且未绑定源文件的版本（按创建时间最接近）。 */
    private Ontology resolveOwner(FileUpload upload,
                                  Map<String, Ontology> ownerByFileId,
                                  Map<String, List<Ontology>> byFileName) {
        Ontology owner = ownerByFileId.get(upload.getId());
        if (owner != null) {
            return owner;
        }
        String name = upload.getOriginalFilename();
        List<Ontology> sameName = name == null ? null : byFileName.get(name);
        if (sameName == null) {
            return null;
        }
        // 仅考虑尚未绑定源文件的版本，避免覆盖已归档的源
        List<Ontology> candidates = new ArrayList<>();
        for (Ontology c : sameName) {
            if (c.getSourceMdFileId() == null || c.getSourceMdFileId().isBlank()) {
                candidates.add(c);
            }
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (candidates.size() > 1 && upload.getCreatedAt() != null) {
            // 同名文件多次导入：按创建时间最接近的版本归属（导入时上传与建版本基本在同一分钟内）
            Ontology best = null;
            long bestDiffMinutes = Long.MAX_VALUE;
            for (Ontology c : candidates) {
                if (c.getCreatedAt() == null) {
                    continue;
                }
                long diff = Math.abs(Duration.between(c.getCreatedAt(), upload.getCreatedAt()).toMinutes());
                if (diff < bestDiffMinutes) {
                    bestDiffMinutes = diff;
                    best = c;
                }
            }
            if (best != null && bestDiffMinutes <= 60) {
                return best;
            }
        }
        return null;
    }

    /** 把单个上传的源 TTL 迁移到模型目录（上传新对象 → 更新文件记录 → 删除旧对象）。 */
    public boolean relocateSourceUpload(Ontology ontology, FileUpload upload) {
        return relocateSourceUpload(ontology, upload, false);
    }

    /**
     * @param allowArchived 对象已在 {@code 本体模型/} 下时是否继续处理（仅补齐目录归属）
     */
    private boolean relocateSourceUpload(Ontology ontology, FileUpload upload, boolean allowArchived) {
        if (!enabled || ontology == null || upload == null) {
            return false;
        }
        String path = upload.getStoragePath();
        String filename = upload.getOriginalFilename();
        if (path == null || path.isBlank() || filename == null || filename.isBlank()) {
            return false;
        }
        if (!allowArchived && path.startsWith(ROOT_FOLDER + "/")) {
            return false;
        }
        if (!available()) {
            return false;
        }
        try {
            String newKey = sourceObjectKey(ontology, filename);
            String folderPath = ensureSourceFolder(ontology);
            if (newKey.equals(path)) {
                // 对象已在目标位置：只补齐「非结构化数据管理」目录归属
                if (folderPath != null && !folderPath.equals(upload.getTenantId())) {
                    fileUploadService.updateStorageLocation(upload.getId(), path, FileUpload.StorageType.MINIO, folderPath);
                    log.info("[TTL归档] 源 TTL 目录已归位: {} -> {}", upload.getTenantId(), folderPath);
                    return true;
                }
                return false;
            }
            StorageStrategy source = upload.getStorageType() != null
                    ? storageStrategyFactory.getStrategy(StorageStrategy.StorageType.valueOf(upload.getStorageType().name()))
                    : storageStrategyFactory.getDefaultStrategy();
            byte[] bytes;
            try (InputStream in = source.getFileInputStream(path)) {
                bytes = in.readAllBytes();
            }
            if (!archiveSource(ontology, filename, bytes)) {
                return false;
            }
            fileUploadService.updateStorageLocation(upload.getId(), newKey, FileUpload.StorageType.MINIO, folderPath);
            try {
                source.deleteFile(path);
            } catch (Exception delEx) {
                log.warn("[TTL归档] 源 TTL 旧对象删除失败（残留不影响使用）: path={}, error={}",
                        path, delEx.getMessage());
            }
            log.info("[TTL归档] 源 TTL 已迁移: {} -> {}", path, newKey);
            return true;
        } catch (Exception e) {
            log.warn("[TTL归档] 源 TTL 迁移失败（不影响主流程）: id={}, path={}, error={}",
                    upload.getId(), path, e.getMessage());
            return false;
        }
    }

    public String objectKey(Ontology ontology) {
        return objectKey(ontology.getTenantId(), ontology.getName(), versionLabel(ontology));
    }

    /**
     * 对象键：本体模型/[租户/]<模型名>/<版本>.ttl。
     * 默认租户不额外分层（保持用户期望的根目录结构）；非默认租户加一层，避免同名模型跨租户覆盖。
     */
    private String objectKey(String tenantId, String modelName, String versionLabel) {
        StringBuilder key = new StringBuilder(ROOT_FOLDER).append('/');
        appendTenantSegment(key, tenantId);
        key.append(safeSegment(modelName, "未命名本体")).append('/')
           .append(safeSegment(versionLabel, "版本")).append(".ttl");
        return key.toString();
    }

    /** 导入源 TTL 的归档键：本体模型/[租户/]&lt;模型名&gt;/source/&lt;版本&gt;-&lt;原文件名&gt; */
    public String sourceObjectKey(Ontology ontology, String originalFilename) {
        StringBuilder key = new StringBuilder(ROOT_FOLDER).append('/');
        appendTenantSegment(key, ontology.getTenantId());
        key.append(safeSegment(ontology.getName(), "未命名本体")).append("/source/")
           .append(safeSegment(versionLabel(ontology), "版本")).append('-')
           .append(safeSegment(originalFilename, "source.ttl"));
        return key.toString();
    }

    /** 上传导入的源 TTL 到模型目录（覆盖同名对象）。失败仅告警。 */
    public boolean archiveSource(Ontology ontology, String originalFilename, byte[] content) {
        if (!enabled || ontology == null || content == null || content.length == 0) {
            return false;
        }
        if (!available()) {
            return false;
        }
        String key = sourceObjectKey(ontology, originalFilename);
        try {
            minioStorageStrategy.overwriteFile(key, content, "text/turtle");
            log.info("[TTL归档] 已上传导入源 TTL: {} ({} bytes)", key, content.length);
            return true;
        } catch (Exception e) {
            log.warn("[TTL归档] 上传导入源 TTL 失败（不影响导入）: key={}, error={}", key, e.getMessage());
            return false;
        }
    }

    private void appendTenantSegment(StringBuilder key, String tenantId) {
        if (tenantId != null && !tenantId.isBlank() && !"default".equals(tenantId)) {
            key.append(safeSegment(tenantId, "default")).append('/');
        }
    }

    /**
     * 确保「非结构化数据管理」中存在 /本体模型 与 /本体模型/&lt;模型名&gt; 目录，
     * 返回模型目录路径；任一目录无法确保时返回 null（文件保留原目录展示）。
     */
    private String ensureSourceFolder(Ontology ontology) {
        java.util.Set<String> known = new java.util.HashSet<>();
        try {
            for (Folder folder : folderService.listAllFolders()) {
                if (folder.getPath() != null) {
                    known.add(folder.getPath());
                }
            }
        } catch (Exception e) {
            log.debug("[TTL归档] 读取文件目录失败，将尝试创建: {}", e.getMessage());
        }
        String root = "/" + ROOT_FOLDER;
        if (!ensureFolder(ROOT_FOLDER, root, known)) {
            return null;
        }
        StringBuilder path = new StringBuilder(root);
        String tenant = ontology.getTenantId();
        if (tenant != null && !tenant.isBlank() && !"default".equals(tenant)) {
            String tenantSegment = safeSegment(tenant, "default");
            path.append('/').append(tenantSegment);
            if (!ensureFolder(tenantSegment, path.toString(), known)) {
                return null;
            }
        }
        String modelSegment = safeSegment(ontology.getName(), "未命名本体");
        path.append('/').append(modelSegment);
        if (!ensureFolder(modelSegment, path.toString(), known)) {
            return null;
        }
        return path.toString();
    }

    /** 文件管理中的模型目录：/本体模型/[租户/]<模型名> */
    private String modelFolderPath(Ontology ontology) {
        StringBuilder path = new StringBuilder("/").append(ROOT_FOLDER);
        String tenant = ontology.getTenantId();
        if (tenant != null && !tenant.isBlank() && !"default".equals(tenant)) {
            path.append('/').append(safeSegment(tenant, "default"));
        }
        path.append('/').append(safeSegment(ontology.getName(), "未命名本体"));
        return path.toString();
    }

    private boolean ensureFolder(String name, String path, java.util.Set<String> known) {
        if (known.contains(path)) {
            return true;
        }
        try {
            folderService.createFolder(name, path, "default", "MINIO");
            known.add(path);
            return true;
        } catch (Exception e) {
            // 并发创建或已存在时忽略；其它失败则不改目录，避免文件在 UI 中不可见
            log.warn("[TTL归档] 创建文件目录失败，保留原目录: path={}, error={}", path, e.getMessage());
            return false;
        }
    }

    private String versionLabel(Ontology ontology) {
        String versionName = ontology.getVersionName();
        if (versionName != null && !versionName.isBlank()) {
            return versionName;
        }
        String version = ontology.getVersion();
        return (version != null && !version.isBlank()) ? version : "版本";
    }

    private String safeSegment(String raw, String fallback) {
        String s = raw == null ? "" : raw.trim();
        s = s.replace('\\', '_').replace('/', '_');
        s = s.replaceAll("\\s+", " ").trim();
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) {
            s = fallback;
        }
        return s;
    }
}
