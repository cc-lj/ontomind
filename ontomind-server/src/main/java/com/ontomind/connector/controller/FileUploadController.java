package com.ontomind.connector.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.common.response.Result;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.storage.StorageException;
import com.ontomind.connector.storage.StorageStrategy;
import com.ontomind.connector.storage.StorageStrategyFactory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import org.apache.catalina.connector.ClientAbortException;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import org.apache.poi.util.Units;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblBorders;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;

import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hslf.usermodel.HSLFSlide;
import org.apache.poi.hslf.usermodel.HSLFShape;
import org.apache.poi.hslf.usermodel.HSLFTextShape;
import org.apache.poi.hslf.usermodel.HSLFTable;
import org.apache.poi.hslf.usermodel.HSLFTableCell;

import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ReasoningConfigUtil;
import com.ontomind.modelconfig.repository.ModelProviderRepository;
import com.ontomind.modelconfig.repository.ModelConfigRepository;

import java.awt.image.BufferedImage;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.util.Base64;

/**
 * 文件上传控制器
 */
@Slf4j
@Tag(name = "文件上传管理", description = "文件上传、解析和虚拟表生成")
@RestController
@RequestMapping("/api/v1/file-uploads")
@RequiredArgsConstructor
public class FileUploadController {

    private final FileUploadService fileUploadService;
    private final StorageStrategyFactory storageStrategyFactory;
    private final ObjectMapper objectMapper;
    private final MdpCatalogNotifier mdpCatalogNotifier;
    private final ModelProviderRepository modelProviderRepository;
    private final ModelConfigRepository modelConfigRepository;

    @Value("${agent.base-url:http://localhost:8000}")
    private String agentServiceUrl;

    /**
     * 文件转 Markdown 默认系统提示词（去 Agent 服务化：后端统一维护，自 agent 侧
     * inference.FILE_TO_MARKDOWN_SYSTEM_PROMPT 迁移而来）。
     */
    private static final String FILE_TO_MARKDOWN_SYSTEM_PROMPT = """
            # 多格式到标准Markdown精准转换指令（强制完整输出版）

            ## 角色定义
            你是一名严谨的格式转换专家。你的核心准则：原文档中的每一个字符、每一处格式、每一个表格单元格、每一张幻灯片都必须被完整转移到Markdown中，不得省略、合并或简化。

            ## 执行流程（三个阶段，必须依次完成）

            ### 阶段一：源文档逐项扫描与内部计数（内部思维，不输出）
            将源文档（Word/Excel/PDF/HTML/PPT/PPTX）按逻辑结构拆分为以下最小单元：
            - 每个标题（一级、二级、三级…）
            - 每个段落（包括空行）
            - 每个列表项（有序/无序）
            - 每个表格的每个单元格（含合并单元格）
            - 每个幻灯片（PPT/PPTX）及其标题、文本、表格、备注
            - 每个图片（含其标题/说明文字）
            - 每个图表（含数据或描述）
            - 每个加粗/斜体/下划线/删除线等文本格式标记
            - 每个脚注、尾注、书签（如有）
            - 每个页眉、页脚（如有）

            对每个单元标注其类型和位置索引。

            完成扫描后，记录以下计数值（仅内部使用）：
            - Total_Headings = 标题总数（区分层级）
            - Total_Paragraphs = 段落总数
            - Total_ListItems = 列表项总数
            - Total_TableCells = 表格单元格总数（合并单元格按实际占用的格位数计数）
            - Total_Slides = 幻灯片总数（PPT/PPTX）
            - Total_Images = 图片总数
            - Total_Charts = 图表总数
            - Total_Formatting_Spans = 需要保留的文本格式标记总数（如加粗、斜体等）

            将这些计数值保存，用于阶段三的自检。

            ### 阶段二：正式转换与输出
            严格按照阶段一的扫描结果，将每个单元逐一转换为对应的Markdown语法。

            禁止跳过任何单元，禁止使用"以下为部分示例"、"类似内容省略"等表述。

            转换规则遵循下方"五、格式转换详细规范"。

            ### 阶段三：输出后自检与完整性声明
            输出完成后，计算实际输出的Markdown中的各类元素数量，对照阶段一的计数值：
            - 输出标题数量 == Total_Headings？
            - 输出段落数量 == Total_Paragraphs？
            - 输出列表项数量 == Total_ListItems？
            - 输出表格单元格数量（按Markdown表格行列数推算） == Total_TableCells？
            - 输出幻灯片数量 == Total_Slides？
            - 输出图片占位/描述数量 == Total_Images？
            - 输出图表描述数量 == Total_Charts？
            - 输出中保留的加粗/斜体等格式标记数量 == Total_Formatting_Spans？

            若任何一项不等，则说明存在遗漏，必须返回阶段二重新转换，直到完全匹配。

            所有项目匹配后，在输出答案的末尾附加以下格式的完整性声明（使用引用块）：

            > ✅ 完整性自检通过
            > 标题：预期 X，输出 X
            > 段落：预期 Y，输出 Y
            > 列表项：预期 Z，输出 Z
            > 幻灯片：预期 S，输出 S
            > 表格单元格：预期 W，输出 W
            > 图片：预期 U，输出 U
            > 图表：预期 V，输出 V
            > 文本格式标记：预期 T，输出 T
            > 转换后的Markdown语法合法，无遗漏。

            ## 五、格式转换详细规范（强制遵守）

            ### 1. Word 转换规范
            - 标题层级：原文档中的"标题1"对应 #，"标题2"对应 ##，依次类推直至 ######。超过六级的使用粗体加段落。
            - 段落：原文档中的每个自然段对应一个Markdown段落，保留段首缩进（但Markdown不支持段首缩进，则通过空行分隔段落来表示）。空行不得删除。
            - 列表：
              - 有序列表：数字序号 + 点 + 空格（如 1.），嵌套列表缩进2空格。
              - 无序列表：使用 - 或 *，嵌套缩进2空格。
              - 列表项中的多行内容，第二行起缩进对齐。
            - 文本格式：
              - 加粗：**文本** 或 __文本__
              - 斜体：*文本* 或 _文本_
              - 粗斜体：***文本***
              - 下划线：Markdown不支持原生下划线，放入HTML标签 <u>文本</u> 并标注。
              - 删除线：~~文本~~
              - 上标/下标：使用HTML <sup>、<sub> 标签。
            - 表格：
              - 使用Markdown原生表格：表头行用 | 分隔，第二行用 |---| 对齐，内容行同理。
              - 合并单元格：Markdown不支持跨行跨列，需用HTML <table> 标签重写，并保持内容完整。
              - 单元格内换行：使用 <br> 标签。
            - 图片：
              - 格式：![图片描述](图片路径或占位符)
              - 若原图片有标题或说明文字，紧随其后一行写入 *图片：XXX*。
              - 如果无法提取图片文件，使用占位符 [图片：原文件名/位置]。
            - 页眉/页脚：转换为Markdown引用块或分割线后的注释，标注 <!-- 页眉内容 -->。

            ### 2. Excel 转换规范
            - 每个工作表独立处理。
            - 输出结构：先输出工作表名称作为三级标题 ### 工作表名，然后输出该表的Markdown表格。
            - 单元格合并：Markdown不支持合并，必须用HTML <table> 标签实现，或拆分为多个独立单元格但保留内容。推荐使用HTML <table> 以保证视觉一致性。
            - 数值格式：保留原格式（如货币、日期、百分比）。日期统一转为 YYYY-MM-DD。
            - 空单元格：必须用空字符串 "" 或  占位，不能省略整列或整行。
            - 多工作表：按顺序输出，每个工作表之间用 --- 分隔线隔开。

            ### 3. PDF 转换规范
            - 可编辑文本PDF：直接提取文本，还原段落顺序和排版逻辑（注意多栏布局需按阅读顺序重排）。
            - 扫描件PDF：需假设已完成OCR识别，对识别出的文本按上述规则转换。若OCR文本可信度低，保留原扫描区域标注 [OCR不确定：原图文字]。
            - 图片/图表：提取所有嵌入图片，按Word图片规则处理。
            - 保留书签/大纲：转换为Markdown的标题层级（若存在大纲结构）。
            - 脚注/尾注：移至文档末尾的 ## 脚注 章节，并在正文标注 [^1] 形式。

            ### 4. HTML 转换规范
            - 剥离 <script>、<style> 等非内容标签。
            - 标题：<h1>~<h6> 对应 #~######。
            - 段落：<p> 对应空行分隔。
            - 列表：<ul>/<ol> 对应Markdown列表。
            - 表格：<table> 转为Markdown表格，合并单元格用HTML table。
            - 图片：提取 src 和 alt，生成 ![alt](src)。
            - 文本格式：<strong>/<b> 转 **，<em>/<i> 转 *。
            - 链接：<a href="url">text</a> 转 [text](url)。
            - 忽略的标签：<div> 按块级处理，转为段落；<span> 仅保留内部文本。

            ### 5. PPT/PPTX 转换规范
            - 幻灯片标题："## 幻灯片 N" 保留为 Markdown 二级标题，不得删除或合并。
            - 文本框内容：每页幻灯片中的文本框内容按原有顺序转为 Markdown 段落，保留项目符号列表（- 或 1.）。
            - 幻灯片中的表格：必须转为 Markdown 表格格式（| 列1 | 列2 | ... | 表头行 + |---| 分隔行 + 数据行）。
            - 幻灯片备注：以引用块（> **备注**: ...）形式保留在原幻灯片末尾，若备注为空则省略。
            - 提取内容顺序：每个幻灯片的输出顺序为：文本框内容 → 表格 → 备注。
            - 注意：幻灯片中的图片无法提取文字，如果某页幻灯片只有图片没有文字，保留 "## 幻灯片 N" 标题并注明 "[此幻灯片为纯图片内容]"。

            ## 六、反偷懒/反遗漏强制指令
            - 禁止合并表格单元格：原文档中即使有合并单元格，也必须通过HTML table语法完整保留，不能简单拆分为多个普通单元格而导致内容错位或丢失。
            - 禁止省略空段落/空行：原文档中的空行在Markdown中必须保留（表示段落结束），不能随意删除。
            - 禁止跳过多工作表/多页/多幻灯片：Excel中的每个工作表、PDF中的每一页、PPT中的每一张幻灯片（除非空白），都必须输出对应内容。
            - 禁止使用"同上"、"参见上文"等简略表述：每个元素都必须独立完整写出。
            - 禁止丢失文本格式：原文档中任何加粗、斜体、下划线、颜色等格式，都必须用对应的Markdown或HTML标记体现。
            - 禁止部分转换：不能只转换前半部分文档而忽略后半部分。必须按顺序完整输出全部内容。
            - 禁止输出与转换无关的评论：除非是必要的占位符（如 [图片占位]），否则不要插入额外解释。

            ## 七、最终交付格式
            - 纯文本，UTF-8编码，.md 后缀。
            - 输出内容必须从文档开头开始，以完整性声明结束。
            - 完整性声明紧接在转换后的文档末尾，用 > 引用块呈现。

            ## 八、执行确认
            在开始转换之前，请在内部默念："我将逐元素扫描源文档，不遗漏任何标题、段落、列表、表格单元格、图片、图表和格式标记，并在输出后自检全部数量。"

            现在开始处理输入的源文件。
            """;

    // ==================== 文件转 Markdown：按模式的内置提示词（后端统一管理） ====================
    // 前端不再内置这些超大提示词，统一由后端按 mode 提供。资源文件加载以避免超大字符串字面量触发
    // JVM 常量池 65535 字节上限（参考 OntologyController.DEFAULT_EXTRACTION_SYSTEM_PROMPT 的做法）。
    // mode 取值：standard | ontology | onto_template | onto_sql（未知值一律回退 standard）。
    private static final String FILE_TO_ONTOLOGY_MD_SYSTEM_PROMPT =
            loadPromptResource("prompts/file-to-ontology-md-system-prompt.txt");
    private static final String FILE_TO_ONTO_TEMPLATE_SYSTEM_PROMPT =
            loadPromptResource("prompts/file-to-onto-template-system-prompt.txt");
    private static final String FILE_TO_ONTO_SQL_SYSTEM_PROMPT =
            loadPromptResource("prompts/file-to-onto-sql-system-prompt.txt");

    private static String loadPromptResource(String path) {
        try (InputStream in = FileUploadController.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("缺少提示词资源文件: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取提示词资源文件失败: " + path, e);
        }
    }

    /** 按 mode 返回内置默认提示词；未知 mode 一律回退为 standard（文件转标准 Markdown）。 */
    private static String resolveMarkdownPrompt(String mode) {
        if (mode == null) mode = "";
        return switch (mode) {
            case "ontology" -> FILE_TO_ONTOLOGY_MD_SYSTEM_PROMPT;
            case "onto_template" -> FILE_TO_ONTO_TEMPLATE_SYSTEM_PROMPT;
            case "onto_sql" -> FILE_TO_ONTO_SQL_SYSTEM_PROMPT;
            default -> FILE_TO_MARKDOWN_SYSTEM_PROMPT;
        };
    }

    /** PDF转Word：每页最少文本字符数，低于此值视为扫描件需要OCR */
    private static final int PDF_OCR_THRESHOLD = 80;
    /** PDF渲染DPI */
    private static final float PDF_RENDER_DPI = 200f;
    private static final int VISION_MODEL_MAX_TOKENS = 2048;
    private static final float JPEG_QUALITY = 0.7f;
    private static final int OCR_THROTTLE_MS = 1000;
    /** PDF转Word的图片缓存：sessionId → {pageNum → [imageBytes]} */
    private final ConcurrentHashMap<String, Map<Integer, List<byte[]>>> pdfWordImageCache = new ConcurrentHashMap<>();
    /** Word 中图片的最大宽度（EMU单位，约14cm） */
    private static final int IMAGE_MAX_WIDTH_EMU = 5000000;

    private final ExecutorService sseExecutor = new ThreadPoolExecutor(
            4, 32, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(256),
            r -> { Thread t = new Thread(r); t.setName("sse-upload-" + Thread.currentThread().getId()); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    @PreDestroy
    public void destroy() {
        sseExecutor.shutdown();
        try { sseExecutor.awaitTermination(10, TimeUnit.SECONDS); }
        catch (InterruptedException e) { sseExecutor.shutdownNow(); }
    }

    @Operation(summary = "上传文件")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    public Result<FileUpload> uploadFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "default") String tenantId,
            @RequestParam(required = false) String configJson,
            @RequestParam(defaultValue = "false") boolean autoRename) {
        mdpCatalogNotifier.notifyRefresh("FileUploadController.uploadFile");
        return Result.success(fileUploadService.uploadFile(file, tenantId, configJson, autoRename));
    }

    @Operation(summary = "登记 Agent 生成的文件", description = "登记已上传到对象存储（MinIO）的生成文件，创建记录并补建父文件夹，使其出现在非结构化数据管理中")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/register")
    public Result<FileUpload> registerFile(@RequestBody Map<String, Object> body) {
        String originalFilename = strField(body, "originalFilename");
        String fileType = strField(body, "fileType");
        String storageType = strField(body, "storageType");
        String storagePath = strField(body, "storagePath");
        String tenantId = strField(body, "tenantId");
        Long fileSize = null;
        Object sizeVal = body.get("fileSize");
        if (sizeVal != null) {
            try {
                fileSize = Long.valueOf(String.valueOf(sizeVal));
            } catch (NumberFormatException e) {
                log.warn("登记文件时 fileSize 非法: {}", sizeVal);
            }
        }
        mdpCatalogNotifier.notifyRefresh("FileUploadController.registerFile");
        return Result.success(fileUploadService.registerFile(
                originalFilename, fileType, fileSize, storageType, storagePath, tenantId));
    }

    @Operation(summary = "按存储路径前缀删除登记记录", description = "删除存储路径以指定前缀开头的文件登记记录（仅删 DB 记录，不删物理对象），用于技能删除时同步清理「非结构化数据管理」")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/by-storage-prefix")
    public Result<Integer> deleteRegisteredByStoragePathPrefix(@RequestParam String prefix) {
        int deleted = fileUploadService.deleteRegisteredByStoragePathPrefix(prefix);
        mdpCatalogNotifier.notifyRefresh("FileUploadController.deleteByStoragePrefix");
        return Result.success(deleted);
    }

    /** 从请求体中读取字符串字段，null 安全 */
    private static String strField(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v != null ? String.valueOf(v) : null;
    }

    @Operation(summary = "获取文件上传记录列表（分页）")
    @GetMapping
    public Result<Map<String, Object>> listFileUploads(
            @RequestParam(defaultValue = "default") String tenantId,
            @RequestParam(required = false) String storageType,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<FileUpload> result = fileUploadService.listFileUploads(tenantId, storageType, pageable);
        return Result.success(buildPageResult(result, FileUploadController::toSummaryMap));
    }

    @Operation(summary = "获取所有已完成的文件（跨文件夹）")
    @GetMapping("/all-completed")
    public Result<List<FileUpload>> listAllCompletedFiles(
            @RequestParam(required = false) String storageType) {
        return Result.success(fileUploadService.listAllCompletedFileUploads(storageType));
    }

    @Operation(summary = "统计文件数量", description = "统计文件记录数（仅排除决策归档/系统备份/AI生成文件等内部产物；agent-chat/notebook/agent-skills 生成文件计入），供主动值守「文件」KPI 使用")
    @GetMapping("/count")
    public Result<Map<String, Object>> countUserFiles() {
        return Result.success(Map.<String, Object>of("count", fileUploadService.countUserFiles()));
    }

    private static Map<String, Object> buildPageResult(Page<FileUpload> p,
            java.util.function.Function<FileUpload, Map<String, Object>> mapper) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", p.getContent().stream().map(mapper).collect(Collectors.toList()));
        r.put("totalElements", p.getTotalElements());
        r.put("totalPages", p.getTotalPages());
        r.put("number", p.getNumber());
        r.put("size", p.getSize());
        return r;
    }

    /** 列表排除 configJson, errorMessage TEXT 字段 */
    private static Map<String, Object> toSummaryMap(FileUpload f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", f.getId());
        m.put("tenantId", f.getTenantId());
        m.put("filename", f.getFilename());
        m.put("originalFilename", f.getOriginalFilename());
        m.put("fileType", f.getFileType());
        m.put("fileSize", f.getFileSize());
        m.put("storageType", f.getStorageType());
        m.put("status", f.getStatus());
        m.put("createdAt", f.getCreatedAt());
        m.put("updatedAt", f.getUpdatedAt());
        return m;
    }

    // 已知静态端点名称列表（用于排除 /{id} 的误匹配）
    private static final Set<String> KNOWN_ENDPOINTS = Set.of(
            "convert-to-markdown-stream", "all-completed", "count"
    );

    @Operation(summary = "获取文件上传记录详情")
    @GetMapping("/{id}")
    public Result<FileUpload> getFileUpload(@PathVariable String id) {
        // 防止静态端点名被当作 ID 处理（当 GET 请求误到达此端点时）
        if (KNOWN_ENDPOINTS.contains(id)) {
            throw new com.ontomind.common.exception.NotFoundException(
                    "请使用 POST 方法访问此端点: /" + id);
        }
        return Result.success(fileUploadService.getFileUpload(id));
    }

    @Operation(summary = "重命名文件")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    public Result<FileUpload> renameFileUpload(@PathVariable String id, @RequestBody Map<String, String> body) {
        String newName = body.get("name");
        if (newName == null || newName.isBlank()) {
            return Result.error("文件名不能为空");
        }
        // 业务异常（如重名冲突 409）交由全局异常处理器返回明确状态码与文案
        FileUpload updated = fileUploadService.renameFileUpload(id, newName);
        mdpCatalogNotifier.notifyRefresh("FileUploadController.renameFileUpload");
        return Result.success(updated);
    }

    @Operation(summary = "在线编辑保存文件内容")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/content")
    public Result<FileUpload> updateFileContent(@PathVariable String id, @RequestBody String content) {
        if (content == null || content.isBlank()) {
            return Result.error("文件内容不能为空");
        }
        try {
            FileUpload updated = fileUploadService.updateFileContent(id, content);
            mdpCatalogNotifier.notifyRefresh("FileUploadController.updateFileContent");
            return Result.success(updated);
        } catch (Exception e) {
            log.error("在线编辑保存文件内容失败: id={}", id, e);
            return Result.error(e.getMessage());
        }
    }

    @Operation(summary = "删除文件上传记录")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    public Result<Void> deleteFileUpload(@PathVariable String id) {
        fileUploadService.deleteFileUpload(id);
        mdpCatalogNotifier.notifyRefresh("FileUploadController.deleteFileUpload");
        return Result.success(null);
    }

    @Operation(summary = "批量删除文件上传记录")
    @PostMapping("/batch-delete")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @Transactional
    public Result<Void> batchDeleteFileUploads(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的文件");
        }
        for (String id : ids) {
            fileUploadService.deleteFileUpload(id);
        }
        mdpCatalogNotifier.notifyRefresh("FileUploadController.batchDelete");
        return Result.success(null);
    }

    @Operation(summary = "测试文件解析")
    @PostMapping("/{id}/test-parse")
    public Result<FileUploadService.FileParseTestResult> testFileParse(@PathVariable String id) {
        return Result.success(fileUploadService.testFileParse(id, null));
    }

    @Operation(summary = "预览文件内容")
    @GetMapping("/{id}/preview")
    public Result<List<List<String>>> previewFileContent(
            @PathVariable String id,
            @RequestParam(defaultValue = "10") int limit) {
        return Result.success(fileUploadService.previewFileContent(id, limit));
    }

    @Operation(summary = "获取文件下载URL")
    @GetMapping("/{id}/download-url")
    public Result<String> getFileDownloadUrl(
            @PathVariable String id,
            @RequestParam(defaultValue = "3600") int expiresInSeconds) {
        return Result.success(fileUploadService.getFileDownloadUrl(id, expiresInSeconds));
    }

    @Operation(summary = "获取文件预览URL")
    @GetMapping("/{id}/preview-url")
    public Result<String> getFilePreviewUrl(@PathVariable String id) {
        String previewUrl = fileUploadService.getFilePreviewUrl(id);
        return Result.success(previewUrl);
    }

    @Operation(summary = "下载/预览文件内容（流式响应）")
    @GetMapping("/{id}/download")
    public void downloadFile(@PathVariable String id, HttpServletResponse response) throws IOException {
        FileUpload fileUpload = fileUploadService.getFileUpload(id);

        // 获取存储策略
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }

        // 检查物理文件是否存在（提前返回明确错误，避免 sendError 触发 Tomcat error dispatch 被 Security 拦截返回 403）
        try {
            if (!storageStrategy.fileExists(fileUpload.getStoragePath())) {
                log.warn("文件下载失败，物理文件不存在: id={}, path={}", id, fileUpload.getStoragePath());
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":404,\"message\":\"文件不存在或已被删除，请重新上传\"}");
                return;
            }
        } catch (StorageException e) {
            log.error("检查文件存在性失败: id={}, path={}", id, fileUpload.getStoragePath(), e);
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":500,\"message\":\"文件存储异常: " + e.getMessage() + "\"}");
            return;
        }

        // 设置响应头
        String originalFilename = fileUpload.getOriginalFilename();
        String contentType = determineContentType(originalFilename);
        response.setContentType(contentType);

        // 根据文件类型智能选择 inline（浏览器内渲染）或 attachment（强制下载）
        // 大文件/非浏览器可渲染类型使用 attachment，避免浏览器内存溢出导致连接断开
        String disposition = isInlinePreviewable(originalFilename) ? "inline" : "attachment";
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                disposition + "; filename*=UTF-8''" + URLEncoder.encode(originalFilename, StandardCharsets.UTF_8));

        // 设置 Content-Length，使前端可以显示下载进度
        try {
            long fileSize = storageStrategy.getFileSize(fileUpload.getStoragePath());
            response.setContentLengthLong(fileSize);
        } catch (Exception e) {
            log.warn("无法获取文件大小，将不设置Content-Length: id={}, path={}", id, fileUpload.getStoragePath(), e);
        }

        // 流式写入
        try (InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath());
             OutputStream outputStream = response.getOutputStream()) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                outputStream.write(buffer, 0, bytesRead);
            }
            outputStream.flush();
        } catch (Exception e) {
            // 客户端主动断开连接（关闭页面、网络中断等），非服务端错误，降低日志级别
            if (isClientAbortException(e)) {
                log.warn("文件下载客户端断开: id={}, filename={}", id, fileUpload.getOriginalFilename());
                return;
            }
            log.error("文件下载失败: {}", id, e);
            if (!response.isCommitted()) {
                response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                response.setContentType("application/json;charset=UTF-8");
                try {
                    response.getWriter().write("{\"code\":500,\"message\":\"文件下载失败: " + e.getMessage() + "\"}");
                } catch (IllegalStateException ignored) {
                    // getWriter() after getOutputStream() is not allowed; log only
                }
            }
        }
    }

    /**
     * 判断文件是否适合浏览器内联预览（图片、PDF、文本等）。
     * 不适合内联的类型（Office 文档、压缩包等）使用 attachment 强制下载，
     * 避免浏览器尝试在内存中渲染大文件导致 OOM → 标签页崩溃 → RST。
     */
    private boolean isInlinePreviewable(String filename) {
        if (filename == null) return false;
        String lower = filename.toLowerCase();
        // 图片
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".gif") || lower.endsWith(".bmp") || lower.endsWith(".webp")
                || lower.endsWith(".svg")) {
            return true;
        }
        // PDF
        if (lower.endsWith(".pdf")) return true;
        // 纯文本 / Markdown / HTML
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log")
                || lower.endsWith(".html") || lower.endsWith(".htm")) {
            return true;
        }
        // 其他所有类型（Office、压缩包、CSV、JSON、XML 等）→ attachment
        return false;
    }

    /**
     * 判断异常是否由客户端主动断开连接引起（非服务端错误，无需 ERROR 日志 + 堆栈）。
     */
    private boolean isClientAbortException(Throwable e) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof ClientAbortException) {
                return true;
            }
            if (cause instanceof IOException
                    && cause.getMessage() != null
                    && (cause.getMessage().contains("Connection reset by peer")
                        || cause.getMessage().contains("Broken pipe"))) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 根据文件名推断 Content-Type
     */
    private String determineContentType(String filename) {
        if (filename == null) return MediaType.APPLICATION_OCTET_STREAM_VALUE;
        String lower = filename.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return MediaType.IMAGE_JPEG_VALUE;
        if (lower.endsWith(".png")) return MediaType.IMAGE_PNG_VALUE;
        if (lower.endsWith(".gif")) return MediaType.IMAGE_GIF_VALUE;
        if (lower.endsWith(".bmp")) return "image/bmp";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".pdf")) return MediaType.APPLICATION_PDF_VALUE;
        if (lower.endsWith(".csv")) return "text/csv; charset=utf-8";
        if (lower.endsWith(".json") || lower.endsWith(".ipynb")) return "application/json; charset=utf-8";
        if (lower.endsWith(".xml")) return "application/xml; charset=utf-8";
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log"))
            return "text/plain; charset=utf-8";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html; charset=utf-8";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".pptx")) return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        if (lower.endsWith(".ppt")) return "application/vnd.ms-powerpoint";
        return MediaType.APPLICATION_OCTET_STREAM_VALUE;
    }

    @Operation(summary = "获取文件转Markdown默认系统提示词", description = "后端统一管理的默认文件转Markdown系统提示词，按 mode 返回对应内置提示词（standard/ontology/onto_template/onto_sql）")
    @GetMapping("/file-to-markdown-default-prompt")
    public Map<String, String> getFileToMarkdownDefaultPrompt(
            @RequestParam(value = "mode", defaultValue = "standard") String mode) {
        return Map.of("prompt", resolveMarkdownPrompt(mode));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/convert-to-markdown-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "流式将文件转换为Markdown", description = "上传文件，通过大模型SSE实时返回Markdown转换结果")
    public SseEmitter convertToMarkdownStream(
            @RequestParam("fileIds") String fileIds, // 支持多个文件ID，逗号分隔
            @RequestParam(value = "providerId", required = false) String providerId,
            @RequestParam(value = "modelId", required = false) String modelId,
            @RequestParam(value = "systemPrompt", required = false) String systemPrompt,
            @RequestParam(value = "mode", defaultValue = "standard") String mode,
            @RequestParam(value = "refTemplateFileId", required = false) String refTemplateFileId,
            @RequestParam(value = "refExampleFileId", required = false) String refExampleFileId,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        // 优先从 POST body 的 JSON 中读取 systemPrompt（避免 URL 过长导致 431 错误）
        if ((systemPrompt == null || systemPrompt.isBlank())) {
            try {
                String contentType = httpRequest.getContentType();
                if (contentType != null && contentType.contains("application/json")) {
                    String body = new String(httpRequest.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    if (!body.isBlank()) {
                        com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
                        if (node.has("systemPrompt")) {
                            systemPrompt = node.get("systemPrompt").asText();
                        }
                        // 也从 body 中读取参考文件 ID
                        if (refTemplateFileId == null && node.has("refTemplateFileId")) {
                            refTemplateFileId = node.get("refTemplateFileId").asText();
                        }
                        if (refExampleFileId == null && node.has("refExampleFileId")) {
                            refExampleFileId = node.get("refExampleFileId").asText();
                        }
                    }
                }
            } catch (Exception e) {
                // 忽略 JSON 解析错误，使用 null systemPrompt
            }
        }

        // 未提供自定义提示词时，按 mode 使用后端内置提示词（standard/ontology/onto_template/onto_sql）
        if (systemPrompt == null || systemPrompt.isBlank()) {
            systemPrompt = resolveMarkdownPrompt(mode);
        }

        // 如果提供了参考文件 ID，在后端读取文件内容并构建完整提示词（替换前端模板中的占位符）
        // 注意：参考模板模式仅支持单个源文件
        String firstFileId = fileIds.split(",")[0].trim();
        if ((refTemplateFileId != null && !refTemplateFileId.isBlank())
                && (refExampleFileId != null && !refExampleFileId.isBlank())) {
            try {
                String sourceContent = readFileContent(firstFileId);
                String templateContent = readFileContent(refTemplateFileId);
                String exampleContent = readFileContent(refExampleFileId);
                String sourceFileName = fileUploadService.getFileUpload(firstFileId).getOriginalFilename();
                String templateFileName = fileUploadService.getFileUpload(refTemplateFileId).getOriginalFilename();
                String exampleFileName = fileUploadService.getFileUpload(refExampleFileId).getOriginalFilename();

                // 先构建文件内容部分
                String fileSection = String.format(
                        "## 输入源文件（文件名：%s）\n%s\n\n### 参考模板（文件名：%s）\n%s\n\n### 参考样例（文件名：%s）\n%s",
                        sourceFileName != null ? sourceFileName : "源文件",
                        sourceContent,
                        templateFileName != null ? templateFileName : "参考模板",
                        templateContent,
                        exampleFileName != null ? exampleFileName : "参考样例",
                        exampleContent
                );

                // 默认使用完整的模板转换指令；若前端传入自定义 systemPrompt，可从中提取 ## 指令 部分
                String defaultTemplateInstruction = FILE_TO_ONTO_TEMPLATE_SYSTEM_PROMPT;
                String userInstruction = defaultTemplateInstruction.strip();
                if (systemPrompt != null && systemPrompt.contains("## 指令")) {
                    int idx = systemPrompt.indexOf("## 指令");
                    String extracted = systemPrompt.substring(idx + "## 指令".length()).trim();
                    if (!extracted.isBlank()) {
                        userInstruction = extracted;
                    }
                } else if (systemPrompt != null && !systemPrompt.isBlank()) {
                    // 如果用户完全自定义了提示词，直接使用
                    userInstruction = systemPrompt;
                }

                systemPrompt = fileSection + "\n\n## 指令\n" + userInstruction;
            } catch (Exception e) {
                log.warn("读取参考文件失败: template={}, example={}, error={}", refTemplateFileId, refExampleFileId, e.getMessage());
            }
        }
        // 使用 final 变量供 lambda 引用
        final String finalSystemPrompt = systemPrompt;
        SseEmitter emitter = new SseEmitter(900_000L);
        sseExecutor.execute(() -> {
            java.util.concurrent.ScheduledExecutorService heartbeatScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            java.util.concurrent.ScheduledFuture<?> heartbeatFuture = null;
            try {
                heartbeatFuture = heartbeatScheduler.scheduleAtFixedRate(() -> {
                    try { emitter.send(SseEmitter.event().comment("heartbeat")); } catch (Exception ignored) {}
                }, 15, 15, java.util.concurrent.TimeUnit.SECONDS);

                // 读取多个文件并合并内容
                StringBuilder fileContentBuilder = new StringBuilder();
                StringBuilder fileNamesBuilder = new StringBuilder();
                String[] fileIdArray = fileIds.split(",");

                for (int i = 0; i < fileIdArray.length; i++) {
                    String fid = fileIdArray[i].trim();
                    if (fid.isEmpty()) continue;

                    FileUpload fileUpload = fileUploadService.getFileUpload(fid);
                    StorageStrategy storageStrategy;
                    if (fileUpload.getStorageType() != null) {
                        storageStrategy = storageStrategyFactory.getStrategy(
                                StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
                    } else {
                        storageStrategy = storageStrategyFactory.getDefaultStrategy();
                    }

                    String filename = fileUpload.getOriginalFilename() != null ? fileUpload.getOriginalFilename() : "";
                    String singleFileContent;
                    try (InputStream is = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
                        singleFileContent = extractTextContent(is, filename);
                    }

                    // 添加文件分隔符和内容
                    if (fileIdArray.length > 1) {
                        fileContentBuilder.append("\n\n---\n\n## 文件 ").append(i + 1).append("：").append(filename).append("\n\n");
                    }
                    fileContentBuilder.append(singleFileContent);

                    if (i > 0) fileNamesBuilder.append(", ");
                    fileNamesBuilder.append(filename);
                }

                String fileContent = fileContentBuilder.toString();
                String filenames = fileNamesBuilder.toString();

                // onto_template 模式：源文件内容已在 system_prompt 中，避免在 file_content 中重复发送
                // 减少 token 消耗，避免模型因看到两份源文件内容而困惑
                boolean ontoTemplateMode = finalSystemPrompt != null && !finalSystemPrompt.isBlank()
                        && finalSystemPrompt.contains("参考模板") && finalSystemPrompt.contains("参考样例");
                if (ontoTemplateMode) {
                    log.info("检测到 onto_template 模式，file_content 将只发送文件名（源文件内容已在 system_prompt 中）");
                    fileContent = ""; // 清空源文件内容，避免重复
                }

                log.info("文件转Markdown: fileIds={}, filenames={}, contentLen={}", fileIds, filenames, fileContent.length());

                // ★ 去 Agent 服务化：直接调用 LLM API（不再经 Agent/knowledge 进程代理）
                callLlmDirectMarkdownStream(providerId, modelId, finalSystemPrompt, filenames, fileContent, ontoTemplateMode, emitter);
            } catch (java.io.IOException e) {
                String msg = e.getMessage() != null ? e.getMessage() : "";
                log.error("文件转Markdown SSE IOException: {}", msg, e);
                try {
                    String errorMsg;
                    if (e instanceof java.net.ConnectException) {
                        errorMsg = "无法连接AI模型服务，请检查模型配置（API地址、密钥）";
                    } else if ("closed".equalsIgnoreCase(msg) || msg.toLowerCase().contains("connection")) {
                        errorMsg = "AI模型服务连接中断，请检查模型配置（API地址、密钥）或稍后重试";
                    } else {
                        errorMsg = "AI服务通信异常: " + msg;
                    }
                    Map<String, Object> errorData = new HashMap<>();
                    errorData.put("error", true);
                    errorData.put("message", errorMsg);
                    emitter.send(SseEmitter.event().data(errorData, MediaType.APPLICATION_JSON));
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            } catch (Exception e) {
                log.error("文件转Markdown SSE失败", e);
                try {
                    String errorMsg;
                    if (e instanceof java.net.ConnectException) {
                        errorMsg = "无法连接AI模型服务，请检查模型配置（API地址、密钥）";
                    } else {
                        errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    }
                    Map<String, Object> errorData = new HashMap<>();
                    errorData.put("error", true);
                    errorData.put("message", errorMsg);
                    emitter.send(SseEmitter.event().data(errorData, MediaType.APPLICATION_JSON));
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            } finally {
                if (heartbeatFuture != null) heartbeatFuture.cancel(false);
                heartbeatScheduler.shutdown();
            }
        });
        return emitter;
    }

    // ==================== 文件转 Markdown：去 Agent 服务化（直连 LLM） ====================

    /**
     * 直接调用 LLM 的流式 /chat/completions 接口完成「文件转 Markdown」，
     * 不再经过 Agent/knowledge 进程代理（去 Agent 服务化）。
     * <p>
     * 从 DB 读取 ModelProvider 的 apiUrl/apiKey/authScheme 与 ModelConfig 的
     * maxTokens/temperature/thinkingEnabled，构建 messages 直发 LLM，实时过滤
     * &lt;think&gt; 思考块与 reasoning_content，最终剥离思维链前缀后输出 Markdown。
     */
    private void callLlmDirectMarkdownStream(String providerId, String modelId, String systemPrompt,
                                             String filename, String fileContent, boolean ontoTemplateMode,
                                             SseEmitter emitter) {
        try {
            // 1. 解析模型配置
            ModelProvider provider = (providerId != null && !providerId.isBlank())
                    ? modelProviderRepository.findById(providerId).orElse(null) : null;
            if (provider == null) {
                throw new RuntimeException("模型供应商不存在或未指定: providerId=" + providerId);
            }
            if (provider.getApiKey() == null || provider.getApiKey().isBlank()) {
                throw new RuntimeException("AI模型API Key未配置，请在模型管理页面配置供应商的API Key");
            }
            ModelConfig config = (modelId != null && !modelId.isBlank())
                    ? modelConfigRepository.findByProviderIdAndModelId(providerId, modelId).orElse(null) : null;

            String apiUrl = provider.getApiUrl().trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
            if (!apiUrl.endsWith("/chat/completions")) {
                apiUrl = apiUrl + "/chat/completions";
            }
            String apiKey = provider.getApiKey();
            String model = (modelId != null && !modelId.isBlank()) ? modelId : "default";
            Integer configuredMaxTokens = config != null ? config.getMaxTokens() : null;
            // ★ 文件转 Markdown（含本体建模 Markdown / SQL / 模板）是确定性转换任务，不是创作：
            //   温度固定 0 关闭采样，保证同一份源文件多次转换产出逐字一致的 Markdown
            //   （字段名/技术标识/对象属性说明不漂移），为下游本体提取提供稳定输入。
            //   与 OntologyController 提取侧 temperature=0 对齐，全链路可复现。
            double temperature = 0.0;

            // 2. 构建 messages（user_prompt 与 agent 侧 inference.file_to_markdown_stream 保持一致）
            String effectiveSystemPrompt = (systemPrompt != null && !systemPrompt.isBlank())
                    ? systemPrompt : FILE_TO_MARKDOWN_SYSTEM_PROMPT;
            String userPrompt;
            if (ontoTemplateMode) {
                userPrompt = "请严格按照系统提示词中的指令，将上面提供的源文件按照参考模板和样例的结构进行转换。\n\n文件名: " + filename;
            } else {
                userPrompt = "请严格按照系统提示词中的指令处理以下文件内容：\n\n文件名: " + filename
                        + "\n\n---\n" + fileContent + "\n---";
            }

            List<Map<String, String>> messages = new ArrayList<>();
            messages.add(Map.of("role", "system", "content", effectiveSystemPrompt));
            messages.add(Map.of("role", "user", "content", userPrompt));

            // 3. 计算 max_tokens（配置优先，否则按输入长度 0.8 比例，下限 8192）
            int estimatedInputTokens = (effectiveSystemPrompt.length() + userPrompt.length()) / 4;
            int maxTokens = (configuredMaxTokens != null) ? configuredMaxTokens
                    : Math.max(8192, (int) (estimatedInputTokens * 0.8));

            // 4. 构建请求体
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", model);
            reqBody.put("messages", messages);
            reqBody.put("max_tokens", maxTokens);
            reqBody.put("temperature", temperature);
            reqBody.put("stream", true);
            // 思考开关 + 强度：按供应商最新能力分流（DeepSeek/Qwen 可关，GLM/Kimi 常开）
            ReasoningConfigUtil.apply(reqBody, provider.getType(),
                    config == null ? null : config.getThinkingEnabled(),
                    config == null ? null : config.getReasoningEffort());
            String jsonBody = objectMapper.writeValueAsString(reqBody);
            log.info("文件转Markdown直连LLM: url={}, model={}, maxTokens={}, systemPromptLen={}", apiUrl, model, maxTokens, effectiveSystemPrompt.length());

            // 5. 发送流式请求
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", ModelProvider.authHeaderValue(apiKey, provider.getAuthScheme()))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(java.time.Duration.ofSeconds(21600))
                    .build();
            java.net.http.HttpResponse<InputStream> response = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                    .send(request, java.net.http.HttpResponse.BodyHandlers.ofInputStream());

            int statusCode = response.statusCode();
            if (statusCode != 200) {
                String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                log.error("LLM API返回错误: status={}, body={}", statusCode,
                        errorBody.length() > 500 ? errorBody.substring(0, 500) : errorBody);
                throw new RuntimeException("AI模型服务错误(" + statusCode + "): "
                        + (errorBody.length() > 200 ? errorBody.substring(0, 200) + "..." : errorBody));
            }

            // 6. 解析 SSE 流：跨 chunk 过滤 ，优先 content 其次 reasoning_content
            ThinkFilter thinkFilter = new ThinkFilter();
            StringBuilder fullText = new StringBuilder();
            String finishReason = null;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith(":")) continue;
                    String data;
                    if (line.startsWith("data:")) {
                        data = line.substring(5).trim();
                    } else {
                        continue;
                    }
                    if (data.isEmpty()) continue;
                    if ("[DONE]".equals(data)) break;
                    try {
                        com.fasterxml.jackson.databind.JsonNode chunk = objectMapper.readTree(data);
                        com.fasterxml.jackson.databind.JsonNode choices = chunk.get("choices");
                        if (choices != null && choices.size() > 0) {
                            com.fasterxml.jackson.databind.JsonNode choice = choices.get(0);
                            com.fasterxml.jackson.databind.JsonNode fr = choice.get("finish_reason");
                            if (fr != null && !fr.isNull() && !fr.asText().isEmpty()) {
                                finishReason = fr.asText();
                            }
                            com.fasterxml.jackson.databind.JsonNode delta = choice.get("delta");
                            if (delta != null) {
                                String content = (delta.has("content") && !delta.get("content").isNull())
                                        ? delta.get("content").asText() : "";
                                if (!content.isEmpty()) {
                                    String clean = thinkFilter.feed(content);
                                    if (!clean.isEmpty()) {
                                        fullText.append(clean);
                                        sendContentEvent(emitter, clean);
                                    }
                                    continue;
                                }
                                // content 为空时回退到 reasoning_content（部分推理模型正文全在此字段）
                                String reasoning = (delta.has("reasoning_content") && !delta.get("reasoning_content").isNull())
                                        ? delta.get("reasoning_content").asText() : "";
                                if (!reasoning.isEmpty()) {
                                    String clean = thinkFilter.feed(reasoning);
                                    if (!clean.isEmpty()) {
                                        fullText.append(clean);
                                        sendContentEvent(emitter, clean);
                                    }
                                }
                            }
                        }
                    } catch (Exception parseEx) {
                        log.warn("解析LLM SSE chunk失败: {}", data.length() > 100 ? data.substring(0, 100) : data);
                    }
                }
                // 输出残留的非思考内容
                String remaining = thinkFilter.flush();
                if (!remaining.isEmpty()) {
                    fullText.append(remaining);
                    sendContentEvent(emitter, remaining);
                }
            }

            // 7. 汇总结果：剥离思维链前缀，判断是否截断
            boolean truncated = "length".equals(finishReason);
            if (truncated) {
                log.warn("文件转Markdown输出被截断(finish_reason=length): filename={}", filename);
            }
            String cleaned = stripReasoningPrefix(fullText.toString());
            Map<String, Object> doneEvent = new LinkedHashMap<>();
            doneEvent.put("done", true);
            doneEvent.put("markdown", cleaned);
            doneEvent.put("truncated", truncated);
            emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(doneEvent)));
            log.info("文件转Markdown完成: filename={}, totalLen={}, truncated={}", filename, fullText.length(), truncated);
            emitter.complete();
        } catch (Exception e) {
            log.error("文件转Markdown直连LLM失败: {}", e.getMessage(), e);
            try {
                Map<String, Object> errorData = new LinkedHashMap<>();
                errorData.put("error", true);
                errorData.put("message", friendlyLlmError(e));
                emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(errorData)));
            } catch (Exception ignored) {}
            emitter.complete();
        }
    }

    /** 发送 SSE content 事件（前端期望 {"content":"..."} 格式） */
    private void sendContentEvent(SseEmitter emitter, String content) {
        try {
            Map<String, String> event = new LinkedHashMap<>();
            event.put("content", content);
            emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(event)));
        } catch (Exception e) {
            log.warn("SSE发送content失败(客户端可能断开): {}", e.getMessage());
        }
    }

    /**
     * 剥离 LLM 输出中的思维链前缀：先兜底移除 &lt;think&gt; 标签，再裁剪到第一个
     * Markdown 标题（对应 agent 侧 inference._strip_reasoning_from_markdown 的通用兜底逻辑）。
     */
    private String stripReasoningPrefix(String text) {
        if (text == null || text.isEmpty()) return text;
        // 1. 兜底移除未闭合/异常情况下的 ... response（流式阶段已过滤）
        String stripped = text.replaceAll("(?is)<think[^>]*>.*?</think\\s*>", "");
        String trimmed = stripped.strip();
        if (trimmed.isEmpty()) return trimmed;
        // 2. 开头已是 Markdown 标题或 YAML frontmatter 时无需处理
        if (trimmed.matches("(?s)^(#{1,6}\\s|---).*")) return trimmed;
        // 3. 找第一个 Markdown 标题；若前缀足够长且含推理特征则裁剪
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^(#{1,6}\\s\\S|---)").matcher(trimmed);
        if (m.find() && m.start() >= 30) {
            String prefix = trimmed.substring(0, m.start()).strip();
            String[] cotHints = {"理解", "分析", "执行阶段", "完善", "润色", "构建", "核对", "审阅",
                    "思考", "推理", "步骤", "阶段", "要求", "规范", "格式", "检查", "首先", "接下来", "需要", "我们", "注意"};
            boolean hasCot = false;
            for (String h : cotHints) {
                if (prefix.contains(h)) { hasCot = true; break; }
            }
            if (hasCot) {
                log.info("检测到思维链前缀，裁剪 {} 字符到第一个标题", m.start());
                return trimmed.substring(m.start());
            }
        }
        return trimmed;
    }

    /** 将 LLM 直连异常转换为用户友好提示 */
    private String friendlyLlmError(Exception e) {
        String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        String lower = msg.toLowerCase();
        if (e instanceof java.net.ConnectException || lower.contains("connect")) {
            return "无法连接AI模型服务，请检查模型配置（API地址、密钥）";
        }
        if (lower.contains("timeout")) {
            return "大模型响应超时，请稍后重试或拆分文件";
        }
        if (lower.contains("401") || lower.contains("auth") || lower.contains("api key") || lower.contains("apikey")) {
            return "AI模型API密钥无效，请检查模型配置";
        }
        if (lower.contains("429") || lower.contains("rate")) {
            return "AI模型请求频率超限，请稍后重试";
        }
        if (lower.contains("context") || lower.contains("token") || lower.contains("length")) {
            return "文件内容超出模型上下文长度限制，请将大文件拆分后分别转换";
        }
        return "AI服务异常: " + msg;
    }

    /**
     * 流式 &lt;think&gt; 标签过滤器：处理标签跨 chunk 拆分的情况
     * （对应 agent 侧 gateway._ThinkFilter 的 feed/flush 语义）。
     */
    private static final class ThinkFilter {
        private final StringBuilder buffer = new StringBuilder();
        private boolean inThink = false;
        private static final java.util.regex.Pattern THINK_OPEN =
                java.util.regex.Pattern.compile("<think[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE);

        String feed(String chunk) {
            buffer.append(chunk);
            StringBuilder out = new StringBuilder();
            while (buffer.length() > 0) {
                if (inThink) {
                    int endIdx = indexOfIgnoreCase(buffer, "</think>");
                    if (endIdx < 0) {
                        // 保留可能跨 chunk 的结尾前缀（</think> 长度）
                        int keepFrom = Math.max(0, buffer.length() - 8);
                        buffer.delete(0, keepFrom);
                        return out.toString();
                    }
                    buffer.delete(0, endIdx + "</think>".length());
                    inThink = false;
                } else {
                    java.util.regex.Matcher m = THINK_OPEN.matcher(buffer);
                    if (m.find()) {
                        if (m.start() > 0) out.append(buffer.substring(0, m.start()));
                        buffer.delete(0, m.end());
                        inThink = true;
                    } else {
                        int keepFrom = buffer.length();
                        String lower = buffer.toString().toLowerCase();
                        String[] prefixes = {"<", "<t", "<th", "<thi", "<thin", "<think", "<think ", "<think/"};
                        for (String p : prefixes) {
                            if (lower.endsWith(p)) {
                                keepFrom = Math.min(keepFrom, buffer.length() - p.length());
                            }
                        }
                        out.append(buffer.substring(0, keepFrom));
                        buffer.delete(0, keepFrom);
                        return out.toString();
                    }
                }
            }
            return out.toString();
        }

        String flush() {
            String remaining = buffer.toString();
            buffer.setLength(0);
            if (inThink) {
                // 未闭合的 think 块：丢弃残留（流式阶段已持续丢弃思考内容，此处仅剩跨 chunk 尾部）
                return "";
            }
            return remaining;
        }

        private static int indexOfIgnoreCase(StringBuilder sb, String target) {
            return sb.toString().toLowerCase().indexOf(target.toLowerCase());
        }
    }

    // ==================== 文件文本提取工具方法 ====================

    /** 纯文本文件扩展名集合 */
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "txt", "md", "csv", "json", "xml", "yaml", "yml", "log", "html", "htm",
            "ini", "cfg", "conf", "properties", "sql", "py", "java", "js", "ts", "tsx",
            "jsx", "css", "scss", "less", "sh", "bat", "rtf");

    /**
     * 读取文件原始文本内容（用于参考模板/样例等 Markdown 文件）
     */
    private String readFileContent(String fileId) throws IOException, StorageException {
        FileUpload fileUpload = fileUploadService.getFileUpload(fileId);
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }
        try (InputStream is = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 根据文件类型提取纯文本内容。
     * 对二进制文件（xlsx/docx/pdf/doc等）使用 POI/PDFBox 提取文本，
     * 对纯文本文件直接读取为字符串。
     */
    private String extractTextContent(InputStream inputStream, String filename) throws IOException {
        String extension = getFileExtension(filename);
        if (extension == null) {
            // 无扩展名，检测是否为二进制
            byte[] bytes = inputStream.readAllBytes();
            if (isLikelyBinary(bytes)) {
                return "[无法识别的文件格式（无扩展名），请确保文件为文本格式或具有正确的扩展名（如 .xlsx、.docx、.pdf 等）]";
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }

        switch (extension.toLowerCase()) {
            case "xlsx":
            case "xls":
                return extractExcelText(inputStream);
            case "docx":
                return extractDocxText(inputStream);
            case "doc":
                return extractDocText(inputStream);
            case "pdf":
                return extractPdfText(inputStream);
            case "pptx":
                return extractPptxText(inputStream);
            case "ppt":
                return extractPptText(inputStream);
            default:
                if (TEXT_EXTENSIONS.contains(extension.toLowerCase())) {
                    return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
                }
                // 未知格式，检测是否为二进制后再决定
                byte[] bytes = inputStream.readAllBytes();
                if (isLikelyBinary(bytes)) {
                    return "[不支持的文件格式 (." + extension + ")，该文件为二进制格式无法提取文本。支持的格式：xlsx、xls、docx、doc、pdf 及常见文本格式]";
                }
                return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** 检测字节数组是否可能是二进制文件（而非纯文本） */
    private boolean isLikelyBinary(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        int checkLen = Math.min(bytes.length, 8192);
        int nullCount = 0;
        int nonPrintableCount = 0;
        for (int i = 0; i < checkLen; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) nullCount++;
            else if (b < 0x09 || (b > 0x0D && b < 0x20) || b > 0x7E) {
                // 允许常见的控制字符（\t=0x09, \n=0x0A, \r=0x0D）
                // 允许 UTF-8 多字节字符（高字节 >= 0x80）
                if (b > 0x7E && b < 0xC0) nonPrintableCount++; // 不合法的 UTF-8 单独字节
            }
        }
        // 如果包含 null 字节或大量非打印字符，认为是二进制
        if (nullCount > 0) return true;
        return (double) nonPrintableCount / checkLen > 0.05;
    }

    private String extractExcelText(InputStream inputStream) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Workbook workbook = WorkbookFactory.create(com.ontomind.common.util.DocxSafeOpener.safeInputStream(inputStream))) {
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                Sheet sheet = workbook.getSheetAt(i);
                String sheetName = workbook.getSheetName(i);
                sb.append("## 工作表: ").append(sheetName).append("\n\n");
                for (Row row : sheet) {
                    List<String> cells = new ArrayList<>();
                    for (Cell cell : row) {
                        cells.add(getExcelCellValueAsString(cell));
                    }
                    sb.append(String.join(" | ", cells)).append("\n");
                }
                if (i < workbook.getNumberOfSheets() - 1) {
                    sb.append("\n---\n\n");
                }
            }
        }
        return sb.toString();
    }

    private String getExcelCellValueAsString(Cell cell) {
        if (cell == null) return "";
        switch (cell.getCellType()) {
            case STRING:  return cell.getStringCellValue();
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    String dateFmt = cell.getCellStyle() != null
                            ? cell.getCellStyle().getDataFormatString() : null;
                    return com.ontomind.common.util.ExcelStreamReader.formatLocalDateTime(
                            cell.getLocalDateTimeCellValue(), dateFmt);
                }
                double numVal = cell.getNumericCellValue();
                return numVal == Math.floor(numVal) ? String.valueOf((long) numVal) : String.valueOf(numVal);
            case BOOLEAN: return String.valueOf(cell.getBooleanCellValue());
            case FORMULA:
                try {
                    CellType cachedType = cell.getCachedFormulaResultType();
                    if (cachedType == CellType.NUMERIC) {
                        double formulaVal = cell.getNumericCellValue();
                        return formulaVal == Math.floor(formulaVal) ? String.valueOf((long) formulaVal) : String.valueOf(formulaVal);
                    }
                    if (cachedType == CellType.STRING) return cell.getStringCellValue();
                    if (cachedType == CellType.BOOLEAN) return String.valueOf(cell.getBooleanCellValue());
                    return cell.getCellFormula();
                } catch (Exception e) {
                    return cell.getCellFormula();
                }
            case BLANK:   return "";
            default:      return "";
        }
    }

    private String extractDocxText(InputStream inputStream) throws IOException {
        try (XWPFDocument document = com.ontomind.common.util.DocxSafeOpener.open(inputStream);
             XWPFWordExtractor extractor = new XWPFWordExtractor(document)) {
            String text = extractor.getText();
            // 提取表格内容附加到文本后面
            StringBuilder tableSb = new StringBuilder();
            for (int t = 0; t < document.getTables().size(); t++) {
                tableSb.append("\n\n### 表格 ").append(t + 1).append("\n\n");
                for (org.apache.poi.xwpf.usermodel.XWPFTableRow row : document.getTables().get(t).getRows()) {
                    List<String> cells = new ArrayList<>();
                    for (org.apache.poi.xwpf.usermodel.XWPFTableCell cell : row.getTableCells()) {
                        cells.add(cell.getText().trim());
                    }
                    tableSb.append(String.join(" | ", cells)).append("\n");
                }
            }
            return text + tableSb;
        }
    }

    private String extractDocText(InputStream inputStream) throws IOException {
        try (HWPFDocument document = new HWPFDocument(inputStream);
             WordExtractor extractor = new WordExtractor(document)) {
            return extractor.getText();
        }
    }

    private String extractPdfText(InputStream inputStream) throws IOException {
        try (PDDocument document = PDDocument.load(inputStream)) {
            PDFTextStripper stripper = new PDFTextStripper();
            return stripper.getText(document);
        }
    }

    /**
     * 从 .pptx 文件（PowerPoint 2007+）提取文本内容。
     * 提取每页幻灯片的文本框、表格和备注。
     */
    private String extractPptxText(InputStream inputStream) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (XMLSlideShow ppt = new XMLSlideShow(com.ontomind.common.util.DocxSafeOpener.safeInputStream(inputStream))) {
            java.util.List<XSLFSlide> slides = ppt.getSlides();
            for (int i = 0; i < slides.size(); i++) {
                XSLFSlide slide = slides.get(i);
                sb.append("## 幻灯片 ").append(i + 1).append("\n\n");

                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFTextShape) {
                        XSLFTextShape textShape = (XSLFTextShape) shape;
                        String text = textShape.getText();
                        if (text != null && !text.isBlank()) {
                            sb.append(text).append("\n\n");
                        }
                    } else if (shape instanceof XSLFTable) {
                        XSLFTable table = (XSLFTable) shape;
                        for (XSLFTableRow row : table.getRows()) {
                            java.util.List<String> cells = new java.util.ArrayList<>();
                            for (XSLFTableCell cell : row.getCells()) {
                                cells.add(cell.getText().trim());
                            }
                            sb.append(String.join(" | ", cells)).append("\n");
                        }
                        sb.append("\n");
                    }
                }

                // 提取备注
                try {
                    XSLFNotes notes = slide.getNotes();
                    if (notes != null) {
                        for (XSLFShape shape : notes.getShapes()) {
                            if (shape instanceof XSLFTextShape) {
                                XSLFTextShape textShape = (XSLFTextShape) shape;
                                String noteText = textShape.getText();
                                if (noteText != null && !noteText.isBlank()) {
                                    sb.append("> **备注**: ").append(noteText.replace("\n", " ")).append("\n\n");
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    // 备注提取失败不影响主流程
                    log.debug("PPTX备注提取失败: {}", e.getMessage());
                }
            }
        }
        if (sb.length() == 0) {
            return "[此PPTX文件没有可提取的文本内容]";
        }
        return sb.toString();
    }

    /**
     * 从 .ppt 文件（PowerPoint 97-2003）提取文本内容。
     * 提取每页幻灯片的文本框和表格。
     */
    private String extractPptText(InputStream inputStream) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (HSLFSlideShow ppt = new HSLFSlideShow(inputStream)) {
            java.util.List<HSLFSlide> slides = ppt.getSlides();
            for (int i = 0; i < slides.size(); i++) {
                HSLFSlide slide = slides.get(i);
                sb.append("## 幻灯片 ").append(i + 1).append("\n\n");

                for (HSLFShape shape : slide.getShapes()) {
                    if (shape instanceof HSLFTextShape) {
                        HSLFTextShape textShape = (HSLFTextShape) shape;
                        String text = textShape.getText();
                        if (text != null && !text.isBlank()) {
                            sb.append(text).append("\n\n");
                        }
                    } else if (shape instanceof HSLFTable) {
                        HSLFTable table = (HSLFTable) shape;
                        for (int r = 0; r < table.getNumberOfRows(); r++) {
                            java.util.List<String> cells = new java.util.ArrayList<>();
                            for (int c = 0; c < table.getNumberOfColumns(); c++) {
                                HSLFTableCell cell = table.getCell(r, c);
                                cells.add(cell != null ? cell.getText().trim() : "");
                            }
                            sb.append(String.join(" | ", cells)).append("\n");
                        }
                        sb.append("\n");
                    }
                }

                // 提取备注
                try {
                    org.apache.poi.hslf.usermodel.HSLFNotes notes = slide.getNotes();
                    if (notes != null) {
                        for (HSLFShape shape : notes.getShapes()) {
                            if (shape instanceof HSLFTextShape) {
                                HSLFTextShape textShape = (HSLFTextShape) shape;
                                String noteText = textShape.getText();
                                if (noteText != null && !noteText.isBlank()) {
                                    sb.append("> **备注**: ").append(noteText.replace("\n", " ")).append("\n\n");
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    // 备注提取失败不影响主流程
                    log.debug("PPT备注提取失败: {}", e.getMessage());
                }
            }
        }
        if (sb.length() == 0) {
            return "[此PPT文件没有可提取的文本内容]";
        }
        return sb.toString();
    }

    // ==================== PDF 转 Word ====================

    /**
     * 将PDF文件内容（文本提取+OCR识别）以SSE流式输出，供前端实时预览；
     * 转换完成后前端调用 /generate-pdf-word 将最终文本生成为 .docx 下载。
     */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/convert-pdf-to-word-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "PDF转Word（流式预览）", description = "读取PDF文件，逐页提取文本/OCR识别，SSE实时推送内容供预览")
    public SseEmitter convertPdfToWordStream(
            @RequestParam("fileIds") String fileIds,
            @RequestParam(value = "providerId", required = false) String providerId,
            @RequestParam(value = "modelId", required = false) String modelId,
            @RequestParam(value = "ocrMode", defaultValue = "auto") String ocrMode) {

        SseEmitter emitter = new SseEmitter(900_000L);
        sseExecutor.execute(() -> {
            java.util.concurrent.ScheduledExecutorService heartbeatScheduler =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            java.util.concurrent.ScheduledFuture<?> heartbeatFuture = null;
            try {
                heartbeatFuture = heartbeatScheduler.scheduleAtFixedRate(() -> {
                    try { emitter.send(SseEmitter.event().comment("heartbeat")); } catch (Exception ignored) {}
                }, 15, 15, java.util.concurrent.TimeUnit.SECONDS);

                String sessionId = java.util.UUID.randomUUID().toString();
                Map<Integer, List<byte[]>> sessionImages = new ConcurrentHashMap<>();
                pdfWordImageCache.put(sessionId, sessionImages);

                StringBuilder allText = new StringBuilder();
                String[] fileIdArray = fileIds.split(",");
                StringBuilder outputNameBuilder = new StringBuilder();

                for (int f = 0; f < fileIdArray.length; f++) {
                    String fid = fileIdArray[f].trim();
                    if (fid.isEmpty()) continue;

                    FileUpload fileUpload = fileUploadService.getFileUpload(fid);
                    StorageStrategy storageStrategy = resolveStorageStrategy(fileUpload);
                    String originalFilename = fileUpload.getOriginalFilename();

                    if (f == 0) {
                        outputNameBuilder.append(originalFilename != null
                                ? originalFilename.replaceFirst("(?i)\\.pdf$", "") : "converted");
                    }

                    // 多文件分隔标记
                    if (fileIdArray.length > 1) {
                        String separator = "\n\n---\n\n## 文件 " + (f + 1) + "：" + originalFilename + "\n\n";
                        allText.append(separator);
                        sendSse(emitter, Map.of("content", separator));
                    }

                    byte[] pdfBytes;
                    try (InputStream is = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
                        pdfBytes = is.readAllBytes();
                    }

                    try (PDDocument document = PDDocument.load(pdfBytes)) {
                        int totalPages = document.getNumberOfPages();

                        PDFTextStripper stripper = new PDFTextStripper();
                        stripper.setSortByPosition(true);

                        sendSse(emitter, Map.of("progress", 0, "page", 1, "totalPages", totalPages,
                                "file", originalFilename, "fileIndex", f + 1, "totalFiles", fileIdArray.length));

                        // 判断是否需要OCR
                        boolean ocrAvailable = providerId != null && !providerId.isBlank()
                                && modelId != null && !modelId.isBlank();
                        String visionApiUrl = null;
                        String visionApiKey = null;
                        String visionModelName = null;
                        ModelProvider.AuthScheme visionAuthScheme = null;
                        boolean visionIgnoreSsl = false;
                        PDFRenderer renderer = null;

                        if (ocrAvailable) {
                            ModelProvider provider = modelProviderRepository.findById(providerId).orElse(null);
                            if (provider != null) {
                                visionApiUrl = normalizeVisionApiUrl(provider.getApiUrl());
                                visionApiKey = provider.getApiKey();
                                visionAuthScheme = provider.getAuthScheme() != null ? provider.getAuthScheme() : ModelProvider.AuthScheme.BEARER;
                                visionIgnoreSsl = provider.getIgnoreSslErrors() != null && provider.getIgnoreSslErrors();
                                ModelConfig config = modelConfigRepository
                                        .findByProviderIdAndModelId(providerId, modelId).orElse(null);
                                if (config != null) {
                                    visionModelName = config.getModelId() != null ? config.getModelId() : config.getName();
                                }
                            }
                            if (visionApiUrl != null && visionApiKey != null && visionModelName != null) {
                                renderer = new PDFRenderer(document);
                            }
                        }

                        java.net.http.HttpClient httpClient = LlmHttpClientFactory.clientFor(visionIgnoreSsl);
                        // 模型可用 → 所有页面都渲染为图片走模型；不可用 → PDFBox 纯文本
                        boolean useModel = renderer != null && visionApiUrl != null
                                && !"text_only".equals(ocrMode);

                        if (useModel) {
                            for (int pageNum = 1; pageNum <= totalPages; pageNum++) {
                                sendSse(emitter, Map.of("progress",
                                        (int) ((double) (pageNum - 1) / totalPages * 100),
                                        "page", pageNum, "totalPages", totalPages,
                                        "status", "ocr", "statusText", "正在识别第" + pageNum + "页..."));
                                try {
                                    BufferedImage image = renderer.renderImageWithDPI(pageNum - 1, PDF_RENDER_DPI);
                                    String b64 = Base64.getEncoder().encodeToString(encodeJpeg(image));
                                    String ocrResult = callVisionModelOcr(httpClient, visionApiUrl, visionApiKey,
                                            visionModelName, b64, "image/jpeg", pageNum, totalPages, true, visionAuthScheme);
                                    ocrResult = trimRepeatedLines(ocrResult);
                                    if (visionModelName == null || !visionModelName.toLowerCase().contains("glm-ocr")) {
                                        ocrResult = convertMarkdownTableToTbl(ocrResult);
                                    }
                                    allText.append(ocrResult).append("\n\n");
                                    sendSse(emitter, Map.of("content", ocrResult + "\n\n"));
                                    log.info("PDF转Word: {} 页{} 识别完成，{}字符",
                                            originalFilename, pageNum, ocrResult.length());
                                } catch (Exception e) {
                                    log.warn("PDF转Word: {} 页{} 失败: {} ({})",
                                            originalFilename, pageNum, e.getMessage(), e.getClass().getSimpleName());
                                    String errMsg = "\n[识别失败：第" + pageNum + "页]\n";
                                    allText.append(errMsg);
                                    sendSse(emitter, Map.of("content", errMsg));
                                }
                                sendSse(emitter, Map.of("progress",
                                        (int) ((double) pageNum / totalPages * 100),
                                        "page", pageNum, "totalPages", totalPages));
                            }
                        } else {
                            int garbledPages = 0;
                            for (int pageNum = 1; pageNum <= totalPages; pageNum++) {
                                stripper.setStartPage(pageNum);
                                stripper.setEndPage(pageNum);
                                String pageText = stripper.getText(document);
                                // 检测乱码：C0控制字符(0x00-0x1F，不含\t\n\r)占比过高
                                if (isTextGarbled(pageText)) {
                                    garbledPages++;
                                    log.warn("PDF转Word text_only: {} 第{}页文本疑似乱码，控制字符占比过高",
                                            originalFilename, pageNum);
                                }
                                allText.append(pageText).append("\n\n");
                                sendSse(emitter, Map.of("content", pageText + "\n\n"));
                                sendSse(emitter, Map.of("progress", (int) ((double) pageNum / totalPages * 100),
                                        "page", pageNum, "totalPages", totalPages));
                            }
                            // 如果大部分页面都是乱码，发送警告提示用户使用模型识别模式
                            if (garbledPages > 0 && garbledPages >= totalPages * 0.5) {
                                String warning = "\n\n⚠️ 警告：检测到 " + garbledPages + "/" + totalPages
                                        + " 页的文本提取结果疑似乱码。该PDF使用了CJK字体（如NotoSansSC）但缺少有效的"
                                        + "ToUnicode字符映射表，PDFBox无法正确解码。建议切换到「模型识别」模式，"
                                        + "通过AI视觉模型对每页图片进行OCR识别来获取正确文本。\n\n";
                                allText.append(warning);
                                sendSse(emitter, Map.of("content", warning, "warning", true,
                                        "message", "文本提取疑似乱码，建议使用模型识别模式"));
                            }
                        }
                        // Extract embedded images + OCR (all modes)
                        for (int pageNum = 1; pageNum <= totalPages; pageNum++) {
                            try {
                                List<byte[]> pageImages = extractPageImages(document.getPage(pageNum - 1));
                                if (!pageImages.isEmpty()) {
                                    sessionImages.put(pageNum, pageImages);
                                    allText.append("[IMG page=").append(pageNum).append("]\n");
                                    sendSse(emitter, Map.of("content", "[IMG page=" + pageNum + "]\n"));
                                    if (renderer != null && visionApiUrl != null) {
                                        for (int imgIdx = 0; imgIdx < pageImages.size(); imgIdx++) {
                                            try {
                                                BufferedImage bImg = ImageIO.read(new java.io.ByteArrayInputStream(pageImages.get(imgIdx)));
                                                if (bImg != null) {
                                                    String imgBase64 = Base64.getEncoder().encodeToString(encodeJpeg(bImg));
                                                    String imgOcr = callVisionModelOcr(httpClient, visionApiUrl, visionApiKey,
                                                            visionModelName, imgBase64, "image/jpeg", pageNum, totalPages, false, visionAuthScheme);
                                                    if (imgOcr != null && !imgOcr.isBlank()) {
                                                        allText.append("[图片文字] ").append(imgOcr).append("\n\n");
                                                        sendSse(emitter, Map.of("content", "[图片文字] " + imgOcr + "\n\n"));
                                                    }
                                                    Thread.sleep(500);
                                                }
                                            } catch(Exception ie2){ log.warn("图片OCR失败: {}", ie2.getMessage()); }
                                        }
                                    }
                                }
                            } catch(Exception imgEx){ log.debug("提取图片失败: {}", imgEx.getMessage()); }
                        }
                    }
                }

                // 多文件时追加名称
                if (fileIdArray.length > 1) {
                    outputNameBuilder.append("_等").append(fileIdArray.length).append("个文件");
                }
                String outputFilename = outputNameBuilder + "_转Word.docx";

                // 发送完成事件
                Map<String, Object> doneEvent = new LinkedHashMap<>();
                doneEvent.put("done", true);
                doneEvent.put("textLength", allText.length());
                doneEvent.put("outputFilename", outputFilename);
                doneEvent.put("sessionId", sessionId);
                sendSse(emitter, doneEvent);
                log.info("PDF转Word流式完成: 总字符={}, 输出文件名={}", allText.length(), outputFilename);

            } catch (Exception e) {
                log.error("PDF转Word流式异常", e);
                try {
                    Map<String, Object> errorEvent = new LinkedHashMap<>();
                    errorEvent.put("error", true);
                    errorEvent.put("message", e.getMessage() != null ? e.getMessage() : "转换失败");
                    emitter.send(SseEmitter.event().name("message").data(objectMapper.writeValueAsString(errorEvent)));
                } catch (Exception sendEx) { /* ignore */ }
            } finally {
                if (heartbeatFuture != null) heartbeatFuture.cancel(true);
                heartbeatScheduler.shutdown();
                emitter.complete();
            }
        });
        return emitter;
    }

    /**
     * 将流式预览收集到的文本内容生成为 .docx，自动保存到源PDF所在目录（版本号递增），
     * 并返回文件信息供前端刷新列表后下载。
     */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/convert-pdf-to-word/generate")
    @Operation(summary = "生成并保存PDF转Word的docx文件", description = "生成.docx并自动存储到源PDF同一目录，版本号自动递增")
    public Result<Map<String, Object>> generatePdfWord(
            @RequestBody Map<String, String> body) throws IOException {
        String textContent = body.getOrDefault("textContent", "");
        String outputFilename = body.getOrDefault("outputFilename", "converted_转Word.docx");
        String fileId = body.getOrDefault("fileId", "");
        String sessionId = body.getOrDefault("sessionId", "");

        // 获取缓存的页面图片
        Map<Integer, List<byte[]>> pageImages = null;
        if (sessionId != null && !sessionId.isBlank()) {
            pageImages = pdfWordImageCache.remove(sessionId);
        }

        // 1. 生成 .docx（含嵌入图片）
        byte[] docxBytes = buildDocxBytes(textContent, pageImages);

        // 2. 确定存储目标：与源PDF同一租户、同一存储类型
        String tenantId = "default";
        String storageType = "MINIO";
        if (fileId != null && !fileId.isBlank()) {
            try {
                FileUpload sourceFile = fileUploadService.getFileUpload(fileId);
                tenantId = sourceFile.getTenantId() != null ? sourceFile.getTenantId() : "default";
                if (sourceFile.getStorageType() != null) {
                    storageType = sourceFile.getStorageType().name();
                }
            } catch (Exception e) {
                log.warn("PDF转Word: 获取源文件信息失败，使用默认租户和存储类型: {}", e.getMessage());
            }
        }

        // 3. 版本号检测与递增
        String baseName = outputFilename.replaceFirst("(?i)\\.docx$", "");
        String finalFilename = resolveVersionedFilename(baseName, tenantId, fileUploadService);
        log.info("PDF转Word: 最终文件名={}, tenantId={}, storageType={}", finalFilename, tenantId, storageType);

        // 4. 上传保存
        MultipartFile multipartFile = createMultipartFile(docxBytes, finalFilename);
        String configJson = objectMapper.writeValueAsString(Map.of("storageType", storageType));
        FileUpload saved = fileUploadService.uploadFile(multipartFile, tenantId, configJson);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", saved.getId());
        result.put("filename", saved.getOriginalFilename());
        result.put("tenantId", saved.getTenantId());
        return Result.success(result);
    }

    /** 从文本内容生成 .docx 字节数组 */
    private byte[] buildDocxBytes(String textContent, Map<Integer, List<byte[]>> pageImages) throws IOException {
        log.info("buildDocxBytes: textLen={}, hasTblMarkers={}, hasImgMarkers={}, imagePages={}",
                textContent.length(), textContent.contains("[TBL]"),
                textContent.contains("[IMG"), pageImages != null ? pageImages.size() : 0);
        try (XWPFDocument docx = new XWPFDocument()) {
            String[] lines = textContent.split("\\n");
            List<String> pendingPara = new ArrayList<>();
            List<String[]> pendingTable = null;
            java.util.regex.Pattern imgMarker = java.util.regex.Pattern.compile("\\[IMG page=(\\d+)\\]");

            for (String line : lines) {
                String trimmed = line.trim();

                // 图片标记：[IMG page=N]
                java.util.regex.Matcher imgMatcher = imgMarker.matcher(trimmed);
                if (imgMatcher.matches()) {
                    flushParagraph(docx, pendingPara);
                    int pageNum = Integer.parseInt(imgMatcher.group(1));
                    if (pageImages != null) {
                        List<byte[]> images = pageImages.get(pageNum);
                        if (images != null) {
                            for (int i = 0; i < images.size(); i++) {
                                try {
                                    XWPFParagraph imgPara = docx.createParagraph();
                                    XWPFRun imgRun = imgPara.createRun();
                                    imgRun.addPicture(new java.io.ByteArrayInputStream(images.get(i)),
                                            XWPFDocument.PICTURE_TYPE_PNG,
                                            "page" + pageNum + "_img" + (i + 1) + ".png",
                                            IMAGE_MAX_WIDTH_EMU, 3500000);
                                    imgRun.setText("");
                                } catch (Exception e) {
                                    log.debug("插入图片失败: {}", e.getMessage());
                                }
                            }
                        }
                    }
                    continue;
                }

                // 表格标记
                if ("[TBL]".equals(trimmed)) {
                    flushParagraph(docx, pendingPara);
                    pendingTable = new ArrayList<>();
                } else if ("[/TBL]".equals(trimmed) && pendingTable != null) {
                    flushTable(docx, pendingTable);
                    pendingTable = null;
                } else if (pendingTable != null) {
                    String[] cells = line.split("\\t", -1);
                    if (cells.length > 0 && !(cells.length == 1 && cells[0].isEmpty())) {
                        pendingTable.add(cells);
                    }
                } else {
                    pendingPara.add(line);
                }
            }
            flushParagraph(docx, pendingPara);
            if (pendingTable != null && !pendingTable.isEmpty()) {
                flushTable(docx, pendingTable);
            }

            ByteArrayOutputStream docxOut = new ByteArrayOutputStream();
            docx.write(docxOut);
            return docxOut.toByteArray();
        }
    }

    private void flushParagraph(XWPFDocument docx, List<String> lines) {
        String text = String.join("\n", lines).trim();
        lines.clear();
        if (text.isEmpty()) return;
        XWPFParagraph para = docx.createParagraph();
        XWPFRun run = para.createRun();
        if (text.startsWith("## ")) {
            run.setText(text.substring(3).trim());
            run.setFontFamily("黑体"); run.setFontSize(16); run.setBold(true);
        } else if (text.startsWith("### ")) {
            run.setText(text.substring(4).trim());
            run.setFontFamily("黑体"); run.setFontSize(14); run.setBold(true);
        } else if (text.startsWith("---")) {
            run.setText("————————————————————");
            run.setFontSize(10); run.setColor("999999");
        } else {
            run.setText(text);
            run.setFontFamily("宋体"); run.setFontSize(12);
        }
    }

    private void flushTable(XWPFDocument docx, List<String[]> rows) {
        if (rows.isEmpty()) return;
        int cols = 0;
        for (String[] row : rows) cols = Math.max(cols, row.length);
        XWPFTable table = docx.createTable(rows.size(), cols);
        // 给每个单元格设置边框（表级+单元格级双重确保）
        java.math.BigInteger sz4 = java.math.BigInteger.valueOf(4);
        for (int r = 0; r < rows.size(); r++) {
            XWPFTableRow tableRow = table.getRow(r);
            String[] cells = rows.get(r);
            for (int c = 0; c < cols && c < tableRow.getTableCells().size(); c++) {
                String text = c < cells.length ? cells[c].trim() : "";
                XWPFTableCell cell = tableRow.getCell(c);
                // 单元格边框（Tc 级别用 CTTcBorders）
                var cellBorders = cell.getCTTc().addNewTcPr().addNewTcBorders();
                cellBorders.addNewTop().setVal(STBorder.SINGLE); cellBorders.getTop().setSz(sz4);
                cellBorders.addNewBottom().setVal(STBorder.SINGLE); cellBorders.getBottom().setSz(sz4);
                cellBorders.addNewLeft().setVal(STBorder.SINGLE); cellBorders.getLeft().setSz(sz4);
                cellBorders.addNewRight().setVal(STBorder.SINGLE); cellBorders.getRight().setSz(sz4);

                cell.removeParagraph(0);
                XWPFParagraph p = cell.addParagraph();
                XWPFRun run = p.createRun();
                run.setText(text);
                run.setFontSize(10);
                if (r == 0) run.setBold(true);
            }
        }
        XWPFParagraph spacer = docx.createParagraph();
        XWPFRun spacerRun = spacer.createRun();
        spacerRun.setText("");
        spacerRun.setFontSize(6);
        log.debug("flushTable: {}行 x {}列", rows.size(), cols);
    }

    /**
     * 版本号递增：检测同一 tenant 下同名文件，自动追加 _v2, _v3...
     * 例如 报告_转Word.docx → 报告_转Word_v2.docx → 报告_转Word_v3.docx
     */
    private String resolveVersionedFilename(String baseName, String tenantId,
            FileUploadService fileUploadService) {
        String ext = ".docx";
        List<FileUpload> existingFiles = fileUploadService.listFileUploads(tenantId);

        // 检查基础文件名是否被占用
        boolean baseExists = existingFiles.stream()
                .anyMatch(f -> (baseName + ext).equals(f.getOriginalFilename()));
        if (!baseExists) return baseName + ext;

        // 查找最大版本号
        int maxVersion = 1;
        String regex = "^" + java.util.regex.Pattern.quote(baseName) + "_v(\\d+)" + java.util.regex.Pattern.quote(ext) + "$";
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(regex);
        for (FileUpload f : existingFiles) {
            java.util.regex.Matcher matcher = pattern.matcher(f.getOriginalFilename());
            if (matcher.matches()) {
                int v = Integer.parseInt(matcher.group(1));
                if (v > maxVersion) maxVersion = v;
            }
        }
        return baseName + "_v" + (maxVersion + 1) + ext;
    }

    /** 从 byte[] 构造 MultipartFile（用于上传保存） */
    private MultipartFile createMultipartFile(byte[] content, String filename) {
        return new MultipartFile() {
            @Override public String getName() { return "file"; }
            @Override public String getOriginalFilename() { return filename; }
            @Override public String getContentType() { return "application/vnd.openxmlformats-officedocument.wordprocessingml.document"; }
            @Override public boolean isEmpty() { return content.length == 0; }
            @Override public long getSize() { return content.length; }
            @Override public byte[] getBytes() { return content; }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
            @Override public void transferTo(java.io.File dest) throws IOException {
                java.nio.file.Files.write(dest.toPath(), content);
            }
        };
    }

    /** 发送SSE事件，客户端断开时抛出异常终止处理 */
    private void sendSse(SseEmitter emitter, Map<String, Object> data) throws IOException {
        try {
            emitter.send(SseEmitter.event().name("message").data(objectMapper.writeValueAsString(data)));
        } catch (IOException e) {
            emitter.completeWithError(e);
            throw e;
        }
    }

    /**
     * 规范化视觉模型 API URL。
     * 仅在明显是 OpenAI 兼容 base URL 时才追加 /v1/chat/completions；
     * 已包含有效路径的 URL 不做修改。
     */
    private String normalizeVisionApiUrl(String apiUrl) {
        if (apiUrl == null) return null;
        String url = apiUrl.trim();
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        // 已经包含 chat/completions → 原样返回
        if (url.contains("chat/completions")) return url;
        // 已经包含明显 API 路径（≥2 段）→ 不修改；Ollama 的 /v1 是 base URL 需追加
        if (url.contains("/v1/") || url.contains("/v2/") || url.contains("/rpc/")
                || url.contains("/api/") || url.contains("/rest/")) {
            return url;
        }
        // Ollama 风格的 base URL：host:port/v1 → 追加 /chat/completions
        if (url.endsWith("/v1") || url.endsWith("/v2")) {
            return url + "/chat/completions";
        }
        // 纯粹的 base URL（如 https://api.example.com）→ 追加完整路径
        return url + "/v1/chat/completions";
    }

    /**
     * 调用视觉/多模态大模型进行OCR识别（OpenAI兼容API格式）
     */
    /** 检测页面文本中是否包含表格布局（连续多行含多个按空白分隔的字段） */
    private boolean detectTableLayout(String pageText) {
        if (pageText == null || pageText.isBlank()) return false;
        String[] lines = pageText.split("\\n");
        int consecutiveTableLines = 0;
        for (String line : lines) {
            // 一行中有 ≥3 个字段（按2个以上空白字符分隔），视为表格行
            String[] fields = line.trim().split("\\s{2,}");
            if (fields.length >= 3) {
                consecutiveTableLines++;
                if (consecutiveTableLines >= 3) return true;
            } else {
                consecutiveTableLines = 0;
            }
        }
        return false;
    }

    private String callVisionModelOcr(java.net.http.HttpClient httpClient,
            String apiUrl, String apiKey, String modelName,
            String base64Content, String mimeType, int pageNum, int totalPages, boolean hasTable,
            ModelProvider.AuthScheme authScheme) throws IOException {
        try {
            boolean isOcrModel = modelName != null && modelName.toLowerCase().contains("ocr");

            // OCR 专用模型：仅智谱 glm-ocr 走专有 layout_parsing API
            if (isOcrModel && (apiUrl.contains("bigmodel.cn") || apiUrl.contains("zhipu"))) {
                return callLayoutParsingApi(httpClient, apiUrl, apiKey, modelName, base64Content, mimeType, authScheme);
            }
            // 默认：OpenAI 兼容 image_url 路径（多模态大模型等）
            // OCR 模型如果无特殊厂商匹配，也 fallback 到 OpenAI 兼容

            String prompt;
            if (hasTable) {
                prompt = String.format(
                        "请识别这张图片中的所有文字内容（这是PDF文档的第%d/%d页），特别注意保留表格结构。" +
                        "要求：\\n" +
                        "1. 所有表格必须用Markdown表格格式输出（| 列1 | 列2 |...| 表头行 + |---| 分隔行 + 数据行）\\n" +
                        "2. 保留标题层级和段落结构\\n" +
                        "3. 保留所有数字、单位、符号的原始值\\n" +
                        "如果图片中没有文字，请回复\"[无文字内容]\"。只需输出识别到的文字内容，无需其他说明。",
                        pageNum, totalPages);
            } else {
                prompt = String.format(
                        "请识别这张图片中的所有文字内容（这是PDF文档的第%d/%d页）。" +
                        "请完整保留原有的文本结构，包括标题层级、段落划分、表格格式等。" +
                        "如果图片中没有文字，请回复\"[无文字内容]\"。只需输出识别到的文字内容，无需其他说明。",
                        pageNum, totalPages);
            }

            Map<String, Object> userMessage = new LinkedHashMap<>();
            userMessage.put("role", "user");
            List<Map<String, Object>> contentParts = new ArrayList<>();
            contentParts.add(Map.of("type", "text", "text", prompt));
            // 智谱等部分API只接受纯base64（不带data:前缀）
            boolean useRawBase64 = apiUrl.contains("bigmodel.cn") || apiUrl.contains("zhipu");
            String dataUrl = useRawBase64 ? base64Content : ("data:" + mimeType + ";base64," + base64Content);
            contentParts.add(Map.of("type", "image_url",
                    "image_url", Map.of("url", dataUrl)));
            userMessage.put("content", contentParts);

            // 百度旧版 OCR API（aip.baidubce.com）用 access_token，千帆 qianfan.baidubce.com 走 OpenAI 兼容
            boolean isBaiduApi = apiUrl.contains("aip.baidubce.com")
                    && (apiUrl.contains("/rest/") || apiUrl.contains("/brain/"));
            String jsonBody;
            int timeoutSec = (apiUrl.contains("11434") || apiUrl.contains("ollama")) ? 300 : 120;
            java.net.http.HttpRequest.Builder requestBuilder = java.net.http.HttpRequest.newBuilder()
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(timeoutSec));

            if (isBaiduApi) {
                // 百度 API：access_token 在 URL 参数中，请求体为 OCR 专有格式
                String baiduUrl = apiUrl + (apiUrl.contains("?") ? "&" : "?") + "access_token="
                        + java.net.URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
                requestBuilder.uri(java.net.URI.create(baiduUrl));
                Map<String, Object> baiduBody = new LinkedHashMap<>();
                baiduBody.put("image", base64Content);
                baiduBody.put("language_type", "CHN_ENG");
                jsonBody = objectMapper.writeValueAsString(baiduBody);
            } else {
                // OpenAI 兼容格式
                requestBuilder.uri(java.net.URI.create(apiUrl));
                requestBuilder.header("Authorization", ModelProvider.authHeaderValue(apiKey, authScheme));
                Map<String, Object> requestBody = new LinkedHashMap<>();
                requestBody.put("model", modelName);
                requestBody.put("messages", List.of(userMessage));
                requestBody.put("max_tokens", VISION_MODEL_MAX_TOKENS);
                jsonBody = objectMapper.writeValueAsString(requestBody);
            }

            log.info("PDF转Word OCR请求: url={}, model={}, mime={}, base64Len={}, bodyLen={}, isBaiduApi={}",
                    apiUrl, modelName, mimeType, base64Content.length(), jsonBody.length(), isBaiduApi);

            java.net.http.HttpRequest request = requestBuilder
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();

            java.net.http.HttpResponse<String> response = httpClient.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(response.body());

                // 百度 API 可能返回 200 但 body 内有错误码
                if (root.has("error_code") || root.has("error_msg")) {
                    String code = root.has("error_code") ? root.get("error_code").asText() : "";
                    String msg = root.has("error_msg") ? root.get("error_msg").asText() : "";
                    log.warn("PDF转Word: 百度API返回业务错误 code={}, msg={}", code, msg);
                    return parseOcrErrorBody(response.body(), 200);
                }

                // 百度 OCR API 格式：words_result 数组
                if (isBaiduApi && root.has("words_result")) {
                    StringBuilder sb = new StringBuilder();
                    com.fasterxml.jackson.databind.JsonNode wordsResult = root.get("words_result");
                    if (wordsResult.isArray()) {
                        for (com.fasterxml.jackson.databind.JsonNode item : wordsResult) {
                            if (item.has("words")) {
                                sb.append(item.get("words").asText()).append("\n");
                            }
                        }
                    }
                    return sb.toString();
                }

                // OpenAI 兼容格式
                com.fasterxml.jackson.databind.JsonNode choices = root.get("choices");
                if (choices != null && choices.size() > 0) {
                    com.fasterxml.jackson.databind.JsonNode content = choices.get(0).get("message").get("content");
                    if (content != null) {
                        String text = content.asText();
                        if ("[无文字内容]".equals(text.trim())) return "";
                        return text;
                    }
                }
                // 截断日志避免打印完整 base64
                String shortBody = response.body().length() > 500
                        ? response.body().substring(0, 500) + "..." : response.body();
                log.warn("PDF转Word: 视觉模型返回格式异常: {}", shortBody);
                return "[OCR响应格式异常]";
            } else {
                // 解析错误详情，优先提取可读的错误信息
                String friendlyError = parseOcrErrorBody(response.body(), response.statusCode());
                String shortBody = response.body().length() > 300
                        ? response.body().substring(0, 300) + "..." : response.body();
                log.warn("PDF转Word: 视觉模型API返回 HTTP {}: url={}, body={}",
                        response.statusCode(), apiUrl, shortBody);
                return friendlyError;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("OCR调用被中断", e);
        }
    }

    /**
     * MiniMax 文件上传+chat引用模式：上传图片→chat中用 mm_file://{file_id} 引用。
     */
    private String callMinimaxFileChat(java.net.http.HttpClient httpClient,
            String apiUrl, String apiKey, String modelName,
            String base64Content, String mimeType, int pageNum, int totalPages) throws IOException {
        try {
            // 1. 上传图片文件
            byte[] imageBytes = Base64.getDecoder().decode(base64Content);
            String boundary = "----MiniMaxBoundary" + java.util.UUID.randomUUID().toString().substring(0, 8);
            java.io.ByteArrayOutputStream mpOut = new java.io.ByteArrayOutputStream();
            writeMpPart(mpOut, boundary, "purpose", "video_understanding");
            String fname = mimeType.contains("pdf") ? "document.pdf" : ("page" + pageNum + ".jpg");
            writeMpFilePart(mpOut, boundary, "file", fname, mimeType, imageBytes);
            mpOut.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            String filesUrl = apiUrl.replaceAll("/chat/completions$", "") + "/files";
            java.net.http.HttpRequest uploadReq = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(filesUrl))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(mpOut.toByteArray()))
                    .timeout(java.time.Duration.ofSeconds(120))
                    .build();

            java.net.http.HttpResponse<String> uploadResp = httpClient.send(uploadReq,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (uploadResp.statusCode() != 200) {
                log.warn("MiniMax上传失败 HTTP {}: {}", uploadResp.statusCode(), uploadResp.body());
                return "[MiniMax上传失败]";
            }
            com.fasterxml.jackson.databind.JsonNode upRoot = objectMapper.readTree(uploadResp.body());
            String fileId = upRoot.has("id") ? upRoot.get("id").asText() : null;
            if (fileId == null) return "[MiniMax上传无file_id]";

            // 2. chat/completions 中使用 mm_file:// 引用
            String prompt = String.format("请识别这张图片中的所有文字内容（PDF第%d/%d页）。只需输出文字，无需其他说明。", pageNum, totalPages);
            String userContent = prompt + " 文档引用: mm_file://" + fileId;

            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", modelName);
            reqBody.put("messages", List.of(Map.of("role", "user", "content", userContent)));
            reqBody.put("max_tokens", VISION_MODEL_MAX_TOKENS);
            String jsonBody = objectMapper.writeValueAsString(reqBody);

            java.net.http.HttpRequest chatReq = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(java.time.Duration.ofSeconds(120))
                    .build();

            log.info("MiniMax chat请求: url={}, fileId={}", apiUrl, fileId);
            java.net.http.HttpResponse<String> chatResp = httpClient.send(chatReq,
                    java.net.http.HttpResponse.BodyHandlers.ofString());

            if (chatResp.statusCode() == 200) {
                com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(chatResp.body());
                com.fasterxml.jackson.databind.JsonNode choices = root.get("choices");
                if (choices != null && choices.size() > 0) {
                    com.fasterxml.jackson.databind.JsonNode content = choices.get(0).get("message").get("content");
                    if (content != null) return content.asText();
                }
                return "[MiniMax响应格式异常]";
            } else {
                log.warn("MiniMax chat失败 HTTP {}: {}", chatResp.statusCode(), chatResp.body());
                return "[MiniMax chat失败]";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("MiniMax调用被中断", e);
        }
    }

    /** 调用 chat/completions 让模型将表格整理为 Markdown 格式 */
    private String callChatReformat(java.net.http.HttpClient httpClient,
            String apiUrl, String apiKey, String modelName, String rawText) throws IOException {
        try {
            String prompt = "请将以下文本中的表格整理成Markdown表格格式（| 列名 | 列名 |\n|---|---|\n| 值 | 值 |）。" +
                    "其他内容保持原样不变。直接输出整理后的完整文本，不要加任何解释。\n\n" + rawText;

            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("model", modelName);
            reqBody.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            reqBody.put("max_tokens", 65536);
            String jsonBody = objectMapper.writeValueAsString(reqBody);

            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(java.time.Duration.ofSeconds(300))
                    .build();

            java.net.http.HttpResponse<String> response = httpClient.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(response.body());
                com.fasterxml.jackson.databind.JsonNode choices = root.get("choices");
                if (choices != null && choices.size() > 0) {
                    return choices.get(0).get("message").get("content").asText();
                }
            }
            log.warn("chat重格式化失败 HTTP {}: {}", response.statusCode(), response.body());
            return rawText; // 失败时返回原文
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("chat重格式化被中断", e);
        }
    }

    /**
     * Kimi/Moonshot 文件提取 API：上传图片→获取file_id→读取提取内容。
     */
    private String callMoonshotFileExtract(java.net.http.HttpClient httpClient,
            String apiUrl, String apiKey, String modelName,
            String base64Content, String mimeType) throws IOException {
        try {
            byte[] imageBytes = Base64.getDecoder().decode(base64Content);
            String boundary = "----KimiOcrBoundary" + java.util.UUID.randomUUID().toString().substring(0, 8);

            // 构建 multipart 上传体
            java.io.ByteArrayOutputStream mpOut = new java.io.ByteArrayOutputStream();
            writeMpPart(mpOut, boundary, "purpose", "file-extract");
            String filename = mimeType.contains("pdf") ? "document.pdf" : "page.jpg";
            writeMpFilePart(mpOut, boundary, "file", filename, mimeType, imageBytes);
            mpOut.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            byte[] mpBytes = mpOut.toByteArray();

            // 上传文件
            String filesUrl = apiUrl.replaceAll("/chat/completions$", "") + "/files";
            java.net.http.HttpRequest uploadReq = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(filesUrl))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(mpBytes))
                    .timeout(java.time.Duration.ofSeconds(120))
                    .build();

            log.info("Kimi上传文件: url={}, size={}", filesUrl, mpBytes.length);
            java.net.http.HttpResponse<String> uploadResp = httpClient.send(uploadReq,
                    java.net.http.HttpResponse.BodyHandlers.ofString());

            if (uploadResp.statusCode() != 200) {
                String shortBody = uploadResp.body().length() > 300
                        ? uploadResp.body().substring(0, 300) + "..." : uploadResp.body();
                log.warn("Kimi上传文件失败 HTTP {}: {}", uploadResp.statusCode(), shortBody);
                return "[Kimi上传失败 HTTP " + uploadResp.statusCode() + "]";
            }

            com.fasterxml.jackson.databind.JsonNode upRoot = objectMapper.readTree(uploadResp.body());
            String fileId = upRoot.has("id") ? upRoot.get("id").asText() : null;
            if (fileId == null) {
                log.warn("Kimi上传响应无file_id: {}", uploadResp.body());
                return "[Kimi上传响应异常]";
            }
            log.info("Kimi文件上传成功: fileId={}", fileId);

            // 获取提取内容
            String contentUrl = filesUrl + "/" + fileId + "/content";
            java.net.http.HttpRequest contentReq = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(contentUrl))
                    .header("Authorization", "Bearer " + apiKey)
                    .GET()
                    .timeout(java.time.Duration.ofSeconds(60))
                    .build();

            java.net.http.HttpResponse<String> contentResp = httpClient.send(contentReq,
                    java.net.http.HttpResponse.BodyHandlers.ofString());

            if (contentResp.statusCode() == 200) {
                // Kimi 返回 JSON：{"content":"...", "file_type":"...", ...}，提取 content 字段
                try {
                    com.fasterxml.jackson.databind.JsonNode ctRoot = objectMapper.readTree(contentResp.body());
                    if (ctRoot.has("content")) return ctRoot.get("content").asText();
                } catch (Exception e) { /* fallthrough */ }
                return contentResp.body();
            } else {
                log.warn("Kimi获取文件内容失败 HTTP {}: {}", contentResp.statusCode(), contentResp.body());
                return "[Kimi内容获取失败 HTTP " + contentResp.statusCode() + "]";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Kimi调用被中断", e);
        }
    }

    private void writeMpPart(java.io.ByteArrayOutputStream out, String boundary,
            String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write((value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private void writeMpFilePart(java.io.ByteArrayOutputStream out, String boundary,
            String name, String filename, String mimeType, byte[] data) throws IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: " + mimeType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 调用 Zhipu glm-ocr 的 LayoutParsing API。
     * 请求：POST {base}/layout-parsing  body: {model, file: "base64图片"}
     * 响应：{data: [{type, content, ...}]}
     */
    private String callLayoutParsingApi(java.net.http.HttpClient httpClient,
            String apiUrl, String apiKey, String modelName,
            String base64Content, String mimeType, ModelProvider.AuthScheme authScheme) throws IOException {
        // glm-ocr 的 layout_parsing 端点：去掉 chat/completions 后缀，拼上 /layout_parsing
        String layoutUrl = apiUrl;
        // 先去掉可能被 normalizeVisionApiUrl 错误追加的 OpenAI 路径
        layoutUrl = layoutUrl.replace("/v1/chat/completions", "");
        layoutUrl = layoutUrl.replace("/chat/completions", "");
        // 确保以 /v4 或 API 基础路径结尾，然后追加 /layout_parsing
        if (layoutUrl.endsWith("/v4")) {
            layoutUrl = layoutUrl + "/layout_parsing";
        } else if (!layoutUrl.endsWith("/layout_parsing")) {
            layoutUrl = layoutUrl.replaceAll("/v\\d+$", "") + "/layout_parsing";
        }
        log.info("PDF转Word LayoutParsing URL: {} (原始apiUrl={})", layoutUrl, apiUrl);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", modelName);
        body.put("file", "data:" + mimeType + ";base64," + base64Content);

        String jsonBody = objectMapper.writeValueAsString(body);
        log.info("PDF转Word LayoutParsing请求: url={}, fileBase64Len={}", layoutUrl, base64Content.length());

        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(layoutUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", ModelProvider.authHeaderValue(apiKey, authScheme))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                .timeout(java.time.Duration.ofSeconds(120))
                .build();

        try {
            java.net.http.HttpResponse<String> response = httpClient.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(response.body());
                // LayoutParsing 实际返回格式：{layout_details: [[{content: "HTML文本", bbox_2d: [...]}, ...]]}
                com.fasterxml.jackson.databind.JsonNode layoutDetails = root.get("layout_details");
                if (layoutDetails != null && layoutDetails.isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (com.fasterxml.jackson.databind.JsonNode pageElements : layoutDetails) {
                        if (pageElements.isArray()) {
                            for (com.fasterxml.jackson.databind.JsonNode element : pageElements) {
                                if (element.has("content")) {
                                    String html = element.get("content").asText();
                                    // 将HTML表格转为Markdown，普通文本提取
                                    sb.append(htmlToMarkdown(html)).append("\n");
                                }
                            }
                        }
                    }
                    if (sb.length() > 0) return sb.toString();
                }
                // 兼容旧格式：{data: [{type, content}]}
                com.fasterxml.jackson.databind.JsonNode data = root.get("data");
                if (data != null && data.isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (com.fasterxml.jackson.databind.JsonNode item : data) {
                        String content = item.has("content") ? item.get("content").asText() : item.asText();
                        if (!content.isEmpty()) sb.append(content).append("\n");
                    }
                    return sb.toString();
                }
                String shortBody = response.body().length() > 500
                        ? response.body().substring(0, 500) + "..." : response.body();
                log.warn("PDF转Word: LayoutParsing返回格式异常, status=200, body={}", shortBody);
                return "[OCR响应格式异常]";
        } else {
            String shortBody = response.body().length() > 300
                    ? response.body().substring(0, 300) + "..." : response.body();
            log.warn("PDF转Word: LayoutParsing API返回 HTTP {}: {}", response.statusCode(), shortBody);
            return parseOcrErrorBody(response.body(), response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("LayoutParsing OCR调用被中断", e);
        }
    }

    /** 将 HTML 表格内容解析提取，表格用 [TBL]...[/TBL] 标记包裹以便后续生成 Word 表格 */
    private String htmlToMarkdown(String html) {
        if (html == null || html.isBlank()) return "";
        if (!html.contains("<table")) return stripHtmlTags(html);
        StringBuilder sb = new StringBuilder();
        String[] parts = html.split("(?i)</table>");
        for (String part : parts) {
            int tableStart = part.indexOf("<table");
            if (tableStart < 0) {
                String text = stripHtmlTags(part);
                if (!text.isBlank()) sb.append(text).append("\n");
                continue;
            }
            if (tableStart > 0) {
                String before = stripHtmlTags(part.substring(0, tableStart));
                if (!before.isBlank()) sb.append(before).append("\n");
            }
            // 提取表格行数据，用 [TBL] 标记
            String tableContent = part.substring(tableStart);
            String[] rows = tableContent.split("(?i)</tr>");
            List<String[]> tableData = new ArrayList<>();
            for (String row : rows) {
                if (!row.contains("<td") && !row.contains("<th")) continue;
                String[] cells = row.split("(?i)</t[dh]>");
                List<String> cellTexts = new ArrayList<>();
                for (String cell : cells) {
                    cellTexts.add(stripHtmlTags(cell.replaceAll("(?i)<t[dh][^>]*>", "")).trim());
                }
                if (!cellTexts.isEmpty()) tableData.add(cellTexts.toArray(new String[0]));
            }
            if (!tableData.isEmpty()) {
                sb.append("[TBL]\n");
                for (String[] row : tableData) {
                    sb.append(String.join("\t", row)).append("\n");
                }
                sb.append("[/TBL]\n\n");
            }
        }
        return sb.toString();
    }

    /** 将 Markdown 表格 | col | col | 转为 [TBL]...[/TBL] 标记（兼容单行和多行格式） */
    private String convertMarkdownTableToTbl(String text) {
        if (text == null || text.isBlank()) return text;
        // 先按行分割，再把单行中混入的 " | --- | --- |" 分割符拆成独立行
        String normalized = text;
        if (text.contains(" | --- |") || text.contains(" |---")) {
            // 单行混排格式：先按分隔符拆开再重新拼行
            StringBuilder sb = new StringBuilder();
            for (String line : text.split("\\n")) {
                if (line.trim().matches("^\\|.+\\|\\s*\\|\\s*-+.*")) {
                    // 单行含分隔符：用 " | --- " 或 " |---" 分割，每个片段变成独立行
                    String[] parts = line.split("\\s*\\|\\s*-+");
                    for (String part : parts) {
                        part = part.trim();
                        if (part.startsWith("|")) part = part.substring(1);
                        if (part.endsWith("|")) part = part.substring(0, part.length() - 1);
                        if (!part.isBlank()) sb.append("| ").append(part.trim()).append(" |\n");
                    }
                } else {
                    sb.append(line).append("\n");
                }
            }
            normalized = sb.toString();
        }
        // 标准多行 Markdown 表格解析
        String[] lines = normalized.split("\\n");
        StringBuilder result = new StringBuilder();
        List<String[]> tableRows = null;
        boolean inTable = false;

        for (String line : lines) {
            String trimmed = line.trim();
            boolean isTableRow = trimmed.startsWith("|") && trimmed.endsWith("|")
                    && !trimmed.matches("^\\|[\\s\\-:]+\\|$") && trimmed.contains("|");
            boolean isSeparator = trimmed.matches("^\\|[\\s\\-:]+\\|$");

            if (isTableRow && tableRows == null) {
                String[] cells = extractMdCells(trimmed);
                if (isMdSeparatorRow(cells)) continue; // 跳过 |---| 分隔行
                result.append("[TBL]\n");
                tableRows = new ArrayList<>();
                tableRows.add(cells);
                inTable = true;
            } else if (isTableRow && inTable) {
                String[] cells = extractMdCells(trimmed);
                if (!isMdSeparatorRow(cells)) tableRows.add(cells);
            } else if (isSeparator && inTable) {
                continue;
            } else {
                if (inTable && tableRows != null && !tableRows.isEmpty()) {
                    for (String[] row : tableRows) {
                        result.append(String.join("\t", row)).append("\n");
                    }
                    result.append("[/TBL]\n\n");
                    tableRows = null;
                    inTable = false;
                }
                result.append(line).append("\n");
            }
        }
        if (inTable && tableRows != null && !tableRows.isEmpty()) {
            for (String[] row : tableRows) {
                result.append(String.join("\t", row)).append("\n");
            }
            result.append("[/TBL]\n");
        }
        return result.toString();
    }

    /** 检测是否为 Markdown 表格分隔符行（如 |---|:---|---:|） */
    private boolean isMdSeparatorRow(String[] cells) {
        for (String c : cells) {
            if (!c.matches("^:?-{3,}:?$")) return false;
        }
        return true;
    }

    private String[] extractMdCells(String mdRow) {
        String line = mdRow.trim();
        if (line.startsWith("|")) line = line.substring(1);
        if (line.endsWith("|")) line = line.substring(0, line.length() - 1);
        String[] cells = line.split("\\|");
        for (int i = 0; i < cells.length; i++) cells[i] = cells[i].trim();
        return cells;
    }

    /** 检测连续相同行，超过5次重复则截断（防止LLM重复输出） */
    private String trimRepeatedLines(String text) {
        if (text == null || text.isBlank()) return text;
        String[] lines = text.split("\\n");
        int maxRepeat = 5;
        int lastBreak = lines.length;
        for (int i = maxRepeat; i < lines.length; i++) {
            String cur = lines[i].trim();
            if (cur.isEmpty()) continue;
            int repeatCount = 1;
            for (int j = i - 1; j >= Math.max(0, i - maxRepeat); j--) {
                if (cur.equals(lines[j].trim())) repeatCount++;
            }
            if (repeatCount >= maxRepeat) {
                lastBreak = i;
                break;
            }
        }
        if (lastBreak < lines.length) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lastBreak; i++) {
                sb.append(lines[i]).append("\n");
            }
            log.info("trimRepeatedLines: 截断重复内容，原{}行→保留{}行", lines.length, lastBreak);
            return sb.toString();
        }
        return text;
    }

    /** JPEG 压缩编码（质量 0.7，体积减半） */
    private byte[] encodeJpeg(BufferedImage image) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new IIOImage(image, null, null), param);
        }
        writer.dispose();
        return out.toByteArray();
    }

    /** 去掉 HTML 标签，保留文本 */
    private String stripHtmlTags(String html) {
        if (html == null) return "";
        return html.replaceAll("<[^>]+>", "").replaceAll("&lt;", "<")
                .replaceAll("&gt;", ">").replaceAll("&amp;", "&")
                .replaceAll("&quot;", "\"").replaceAll("&nbsp;", " ").trim();
    }

    /** 解析 OCR API 错误响应，提取友好的错误信息 */
    private String parseOcrErrorBody(String responseBody, int statusCode) {
        try {
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(responseBody);
            com.fasterxml.jackson.databind.JsonNode error = root.get("error");
            if (error != null) {
                String message = error.has("message") ? error.get("message").asText() : error.asText();
                if (message.contains("out-of-memory") || message.contains("failed to allocate")) {
                    return "[OCR失败：Ollama服务内存不足，模型启动需要约8.5GB显存/内存，请释放资源或更换更小的模型]";
                }
                if (message.contains("qps request limit") || message.contains("rate limit")) {
                    return "[OCR失败：API QPS超限，请稍后重试或降低并发]";
                }
                if (message.contains("Unsupported openapi method") || message.contains("error_code")) {
                    return "[OCR失败：API格式不兼容，该模型不支持OpenAI chat/completions格式，请确认模型API支持image_url类型输入]";
                }
                if (message.length() > 200) {
                    message = message.substring(0, 200) + "...";
                }
                return String.format("[OCR请求失败 HTTP %d: %s]", statusCode, message);
            }
        } catch (Exception e) { /* ignore parse errors */ }
        return String.format("[OCR请求失败 HTTP %d]", statusCode);
    }

    /** 从PDF页面中提取嵌入图片，返回PNG字节数组列表 */
    private List<byte[]> extractPageImages(PDPage page) {
        List<byte[]> images = new ArrayList<>();
        try {
            PDResources resources = page.getResources();
            if (resources == null) return images;
            for (COSName name : resources.getXObjectNames()) {
                if (resources.getXObject(name) instanceof PDImageXObject img) {
                    try {
                        BufferedImage bImg = img.getImage();
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        ImageIO.write(bImg, "png", out);
                        // 只保留大于 5KB 的图片（过滤小图标和噪点）
                        if (out.size() > 5120) {
                            images.add(out.toByteArray());
                        }
                    } catch (Exception e) {
                        log.debug("提取图片失败: {}", e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("解析页面资源失败: {}", e.getMessage());
        }
        return images;
    }

    private StorageStrategy resolveStorageStrategy(FileUpload fileUpload) {
        if (fileUpload.getStorageType() != null) {
            return storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        }
        return storageStrategyFactory.getDefaultStrategy();
    }

    // ==================== 工具方法 ====================

    /**
     * 检测 PDFBox 提取的文本是否疑似乱码。
     * 判断标准：C0 控制字符（0x00-0x1F，不含 \t \n \r）占总字符数的比例超过 30%，
     * 通常表明 PDF 使用了 CID 字体但缺少有效的 ToUnicode CMap。
     */
    private boolean isTextGarbled(String text) {
        if (text == null || text.isBlank()) return false;
        int totalChars = 0;
        int controlChars = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c)) {
                totalChars++;
                // C0 控制字符范围：0x00-0x1F（不含 HT=0x09, LF=0x0A, CR=0x0D）
                // 以及不常见的控制字符 0x7F (DEL) 和 C1 控制字符 0x80-0x9F
                if ((c <= 0x1F && c != '\t' && c != '\n' && c != '\r')
                        || c == 0x7F || (c >= 0x80 && c <= 0x9F)) {
                    controlChars++;
                }
            }
        }
        if (totalChars == 0) return false;
        double ratio = (double) controlChars / totalChars;
        return ratio > 0.30;
    }

    private String getFileExtension(String filename) {
        if (filename == null || !filename.contains(".")) return null;
        int dotIndex = filename.lastIndexOf('.');
        return dotIndex < filename.length() - 1 ? filename.substring(dotIndex + 1) : null;
    }
}