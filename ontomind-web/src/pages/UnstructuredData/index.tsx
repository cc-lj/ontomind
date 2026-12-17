import { useState, useEffect, useCallback, useMemo, useRef } from 'react';
import {
  Typography,
  Upload,
  Table,
  Button,
  Space,
  Modal,
  message,
  Card,
  Tag,
  Progress,
  Row,
  Col,
  Input,
  Select,
  TreeSelect,
  Spin,
  Alert,
  Tooltip,
  Breadcrumb,
} from 'antd';
import {
  UploadOutlined,
  EyeOutlined,
  DownloadOutlined,
  DeleteOutlined,
  FileOutlined,
  FileImageOutlined,
  FilePdfOutlined,
  FileExcelOutlined,
  FileTextOutlined,
  FileMarkdownOutlined,
  FileWordOutlined,
  FilePptOutlined,
  FolderAddOutlined,
  FolderOutlined,
  EditOutlined,
  ArrowLeftOutlined,
  HomeOutlined,
  SwapOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  SaveOutlined,
  CloseOutlined,
  CodeOutlined,
  CommentOutlined,
  RobotOutlined,
  ExperimentOutlined,
  DatabaseOutlined,
} from '@ant-design/icons';
import type { UploadFile, UploadProps } from 'antd/es/upload/interface';
import type { ColumnsType } from 'antd/es/table';
import type { ModelProvider } from '@/types';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { uploadFile, listFileUploads, listAllCompletedFiles, deleteFileUpload, batchDeleteFileUploads, downloadFileBlob, fileToMarkdownStream, listFolders, createFolder, renameFolder, renameFileUpload, deleteFolder as deleteFolderApi, fetchDefaultFileToMarkdownPrompt, updateFileContent, convertPdfToWordStream, generatePdfWordAndSave, type FolderRecord } from '@/api/fileUpload';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';
import mammoth from 'mammoth';
import JSZip from 'jszip';
import AceEditor from 'react-ace';

// Ace Editor 语言模式
import 'ace-builds/src-noconflict/mode-plain_text';
import 'ace-builds/src-noconflict/mode-markdown';
import 'ace-builds/src-noconflict/mode-json';
import 'ace-builds/src-noconflict/mode-xml';
import 'ace-builds/src-noconflict/mode-html';
import 'ace-builds/src-noconflict/mode-css';
import 'ace-builds/src-noconflict/mode-javascript';
import 'ace-builds/src-noconflict/mode-typescript';
import 'ace-builds/src-noconflict/mode-python';
import 'ace-builds/src-noconflict/mode-java';
import 'ace-builds/src-noconflict/mode-sql';
import 'ace-builds/src-noconflict/mode-yaml';
import 'ace-builds/src-noconflict/mode-sh';
import 'ace-builds/src-noconflict/mode-properties';
import 'ace-builds/src-noconflict/mode-scss';
import 'ace-builds/src-noconflict/mode-turtle';
import 'ace-builds/src-noconflict/mode-sparql';
import 'ace-builds/src-noconflict/theme-github';

const { Title, Text } = Typography;
const { Option } = Select;

// 各模式的默认提示词已统一由后端管理（FileUploadController 按 mode 提供，
// 资源文件位于 ontomind-server/src/main/resources/prompts/ 下），前端打开转换弹窗时按 mode 拉取
/** 支持转 Markdown 的文件格式 */
const CONVERTIBLE_EXTENSIONS = [
  '.docx', '.doc', '.xlsx', '.xls', '.pdf', '.html', '.htm',
  '.pptx', '.ppt', '.txt', '.csv', '.json', '.xml', '.yaml', '.yml',
  '.log', '.rtf', '.md', '.markdown',
];

// 在线预览/编辑的体积上限：超过此值的文件不 fetch 到浏览器内存，
// 直接走原生下载（避免 3GB 级别文件 fetch→blob 导致标签页 OOM 崩溃）
const MAX_INLINE_PREVIEW_BYTES = 100 * 1024 * 1024; // 100MB

// Markdown 预览统一样式（供 notebook / chat 预览复用）
const MARKDOWN_PREVIEW_CSS = `
  .markdown-preview { font-size: 14px; line-height: 1.7; color: #333; }
  .markdown-preview h1 { font-size: 20px; font-weight: 700; border-bottom: 1px solid #e8e8e8; padding-bottom: 6px; margin: 16px 0 10px; }
  .markdown-preview h2 { font-size: 18px; font-weight: 600; border-bottom: 1px solid #f0f0f0; padding-bottom: 5px; margin: 14px 0 10px; }
  .markdown-preview h3 { font-size: 16px; font-weight: 600; margin: 12px 0 6px; }
  .markdown-preview p { margin: 6px 0; }
  .markdown-preview ul, .markdown-preview ol { padding-left: 20px; margin: 6px 0; }
  .markdown-preview li { margin: 2px 0; }
  .markdown-preview code { background: #f5f5f5; padding: 2px 5px; border-radius: 3px; font-size: 13px; color: #c7254e; }
  .markdown-preview pre { background: #f5f5f5; padding: 12px; border-radius: 6px; overflow-x: auto; }
  .markdown-preview pre code { background: none; color: inherit; padding: 0; }
  .markdown-preview blockquote { border-left: 4px solid #d9d9d9; padding: 6px 12px; margin: 6px 0; color: #666; background: #fafafa; border-radius: 0 4px 4px 0; }
  .markdown-preview table { border-collapse: collapse; width: 100%; margin: 10px 0; }
  .markdown-preview th, .markdown-preview td { border: 1px solid #e8e8e8; padding: 6px 10px; text-align: left; }
  .markdown-preview th { background: #fafafa; font-weight: 600; }
  .markdown-preview a { color: #1890ff; }
  .markdown-preview img { max-width: 100%; border-radius: 4px; }
`;

interface FileUploadRecord {
  id: string;
  tenantId: string;
  filename: string;
  originalFilename: string;
  fileType: string;
  fileSize: number;
  filePath: string;
  storageType: string;
  storagePath: string;
  status: string;
  createdAt: string;
  updatedAt: string;
}

const UnstructuredDataPage: React.FC = () => {
  // 目录导航
  const [currentPath, setCurrentPath] = useState('/');

  // 新建文件夹
  const [folderModalVisible, setFolderModalVisible] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');

  // 重命名（统一处理文件和文件夹）
  const [renameModalVisible, setRenameModalVisible] = useState(false);
  const [renameTarget, setRenameTarget] = useState<any>(null);
  const [renameType, setRenameType] = useState<'file' | 'folder'>('folder');
  const [renameNewName, setRenameNewName] = useState('');

  const [folders, setFolders] = useState<FolderRecord[]>(() => {
    // 尝试从 localStorage 恢复，作为后端加载前的临时数据
    try {
      const saved = localStorage.getItem('ontomind_folders');
      return saved ? JSON.parse(saved) : [];
    } catch {
      return [];
    }
  });

  const [fileList, setFileList] = useState<UploadFile[]>([]);
  const [uploading, setUploading] = useState(false);
  const [uploadProgress, setUploadProgress] = useState(0);
  const [downloadingFile, setDownloadingFile] = useState<{ id: string; name: string; progress: number } | null>(null);
  const [files, setFiles] = useState<FileUploadRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [fileSearch, setFileSearch] = useState('');
  const [previewVisible, setPreviewVisible] = useState(false);
  const [previewUrl, setPreviewUrl] = useState('');
  const [previewTitle, setPreviewTitle] = useState('');
  const [previewContent, setPreviewContent] = useState<string>('');
  const [previewHtml, setPreviewHtml] = useState<string>('');
  const [previewLoading, setPreviewLoading] = useState(false);
  // Notebook (.ipynb) 解析结果 与 聊天记录 (.chat) 解析结果
  const [previewNotebookData, setPreviewNotebookData] = useState<any>(null);
  const [previewChatMessages, setPreviewChatMessages] = useState<any[] | null>(null);
  // 存储方式已统一为 MinIO 对象存储（本地存储已下线）
  const storageType = 'minio';

  // 在线编辑
  const [editModalVisible, setEditModalVisible] = useState(false);
  const [editFile, setEditFile] = useState<FileUploadRecord | null>(null);
  const [editContent, setEditContent] = useState('');
  const [editSaving, setEditSaving] = useState(false);
  const [editLoading, setEditLoading] = useState(false);
  const editOriginalContentRef = useRef('');

  // 文件转 Markdown 对话框
  const [convertModalVisible, setConvertModalVisible] = useState(false);
  const [convertPhase, setConvertPhase] = useState<'config' | 'converting' | 'paused' | 'done'>('config');
  const [convertMode, setConvertMode] = useState<'standard' | 'ontology' | 'onto_template' | 'onto_sql'>('standard');
  const [convertFileIds, setConvertFileIds] = useState<string[]>([]); // 支持多文件选择
  const [convertStreamContent, setConvertStreamContent] = useState('');
  const [convertSystemPrompt, setConvertSystemPrompt] = useState('');
  const [showPromptEditor, setShowPromptEditor] = useState(false);
  const [convertModelKey, setConvertModelKey] = useState('');
  const [activeProviders, setActiveProviders] = useState<ModelProvider[]>([]);
  const [convertSaving, setConvertSaving] = useState(false);
  const convertStreamEndRef = useRef<HTMLDivElement>(null);
  const abortControllerRef = useRef<AbortController | null>(null);

  // PDF转Word 状态
  const [pdfWordModalVisible, setPdfWordModalVisible] = useState(false);
  const [pdfWordPhase, setPdfWordPhase] = useState<'config' | 'converting' | 'paused' | 'done'>('config');
  const [pdfWordFileIds, setPdfWordFileIds] = useState<string[]>([]);
  const [pdfWordModelKey, setPdfWordModelKey] = useState('');
  const [pdfWordOcrMode, setPdfWordOcrMode] = useState<string>('force_ocr');
  const [pdfWordStreamContent, setPdfWordStreamContent] = useState('');
  const [pdfWordProgress, setPdfWordProgress] = useState(0);
  const [pdfWordPage, setPdfWordPage] = useState(0);
  const [pdfWordTotalPages, setPdfWordTotalPages] = useState(0);
  const [pdfWordOcrStatus, setPdfWordOcrStatus] = useState('');
  const [pdfWordOutputFilename, setPdfWordOutputFilename] = useState('');
  const [pdfWordSessionId, setPdfWordSessionId] = useState('');
  const [pdfWordGenerating, setPdfWordGenerating] = useState(false);
  const pdfWordAbortRef = useRef<AbortController | null>(null);
  const pdfWordContentRef = useRef(''); // 累积完整的文本内容，用于生成Word
  const pdfWordStreamEndRef = useRef<HTMLDivElement>(null);

  // 自动滚动到底部（流式输出时跟随内容）
  useEffect(() => {
    convertStreamEndRef.current?.scrollIntoView({ behavior: 'instant' });
  }, [convertStreamContent]);
  // 跨文件夹文件列表（用于转换对话框的文件选择）
  const [allCompletedFiles, setAllCompletedFiles] = useState<FileUploadRecord[]>([]);
  // MD转图本体MD - 参考模板和参考样例
  const [refTemplateFileId, setRefTemplateFileId] = useState<string>('');
  const [refExampleFileId, setRefExampleFileId] = useState<string>('');

  // 转义正则表达式特殊字符
  const escapeRegExp = (str: string) => str.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

  const buildFileTreeData = useCallback((files: FileUploadRecord[]) => {
    if (!files || files.length === 0) {
      return [];
    }

    const folderMap = new Map<string, { title: string; value: string; key: string; selectable: boolean; children: any[] }>();
    files.forEach(f => {
      const folderKey = f.tenantId && f.tenantId !== 'default' ? f.tenantId : 'default';
      const folderLabel = f.tenantId && f.tenantId !== 'default' ? f.tenantId : '根目录';
      if (!folderMap.has(folderKey)) {
        folderMap.set(folderKey, {
          title: folderLabel,
          value: `__folder_${folderKey}`,
          key: `__folder_${folderKey}`,
          selectable: false,
          children: [],
        });
      }
      folderMap.get(folderKey)!.children.push({
        title: `${f.originalFilename} (${formatFileSize(f.fileSize)})`,
        value: f.id,
        key: f.id,
      });
    });

    // 按名称字母序排序：每个文件夹下的文件
    folderMap.forEach(node => {
      node.children.sort((a, b) => String(a.title).localeCompare(String(b.title)));
    });

    // 只有一个文件夹（default）时，直接平铺文件，避免无意义的嵌套
    if (folderMap.size === 1 && folderMap.has('default')) {
      return folderMap.get('default')!.children;
    }

    // 多个文件夹时，按文件夹分组显示
    const rootFiles: any[] = [];
    folderMap.forEach(node => rootFiles.push(node));
    // default 放第一个，其余按文件夹名字母序排序
    rootFiles.sort((a, b) => {
      const aDefault = a.key === '__folder_default' ? 0 : 1;
      const bDefault = b.key === '__folder_default' ? 0 : 1;
      if (aDefault !== bDefault) return aDefault - bDefault;
      return String(a.title).localeCompare(String(b.title));
    });
    return rootFiles;
  }, []);

  // 加载文件列表
  const loadFiles = async () => {
    setLoading(true);
    try {
      console.log('正在加载文件列表，currentPath:', currentPath, 'storageType:', storageType);
      const files = await listFileUploads(currentPath === '/' ? 'default' : currentPath, storageType);
      console.log('加载到的文件:', files);
      setFiles(files);
    } catch (error: any) {
      console.error('加载文件列表失败:', error);
      console.error('错误详情:', error.response || error.message || error);
      message.error(`加载文件列表失败: ${error.message || '未知错误'}`);
    } finally {
      setLoading(false);
    }
  };

  // 从后端加载文件夹列表（主数据源），失败时保留 localStorage 数据
  const loadFolders = async () => {
    try {
      const backendFolders = await listFolders('default', storageType);
      if (backendFolders && backendFolders.length > 0) {
        setFolders(backendFolders);
      }
    } catch (error) {
      console.warn('从后端加载文件夹列表失败，使用 localStorage 数据:', error);
    }
  };

  // 文件夹变化时同步到 localStorage（作为后端不可用时的备份）
  useEffect(() => {
    localStorage.setItem('ontomind_folders', JSON.stringify(folders));
  }, [folders]);

  useEffect(() => {
    loadFolders();
    loadFiles();
    // 切换目录时清空搜索条件，避免上一级目录的搜索关键词
    // 过滤掉当前目录下的文件（导致看不到文件夹内文件）
    setFileSearch('');
    setSelectedRowKeys([]);
  }, [currentPath, storageType]);

  // 上传处理
  const handleUpload = async () => {
    if (fileList.length === 0) {
      message.warning('请选择要上传的文件');
      return;
    }

    // 前端预检同名文件（大小写不敏感）：当前目录已存在 / 本次批量选择中重复（含同级文件夹同名冲突）
    const existingNames = new Set([
      ...files.map(f => f.originalFilename.toLowerCase()),
      ...currentSubFolders.map(f => f.name.toLowerCase()),
    ]);
    const batchNames = new Set<string>();
    const existingDuplicates: string[] = [];
    const batchDuplicates: string[] = [];
    for (const file of fileList) {
      const raw = (file as any).originFileObj || file;
      const name: string | undefined = raw?.name;
      if (!name) continue;
      const lowerName = name.toLowerCase();
      if (existingNames.has(lowerName)) {
        if (!existingDuplicates.includes(name)) existingDuplicates.push(name);
      }
      if (batchNames.has(lowerName)) {
        if (!batchDuplicates.includes(name)) batchDuplicates.push(name);
      }
      batchNames.add(lowerName);
    }
    let autoRename = false;
    if (existingDuplicates.length > 0 || batchDuplicates.length > 0) {
      const conflictNames = Array.from(new Set([...existingDuplicates, ...batchDuplicates]));
      const conflictDesc = [
        existingDuplicates.length > 0 ? `当前目录已存在同名文件或文件夹：${existingDuplicates.join('、')}` : '',
        batchDuplicates.length > 0 ? `本次选择中有重名文件：${batchDuplicates.join('、')}` : '',
      ].filter(Boolean).join('；');
      // 提醒冲突并询问用户是否愿意自动追加序号继续上传
      const autoRenameConfirmed = await new Promise<boolean>((resolve) => {
        Modal.confirm({
          title: '存在同名文件',
          content: (
            <div>
              <div style={{ marginBottom: 8 }}>{conflictDesc}</div>
              <div style={{ marginBottom: 8, wordBreak: 'break-all' }}>
                冲突文件：<Text strong>{conflictNames.join('、')}</Text>
              </div>
              <div>是否自动为同名文件追加序号（如 名称_1、名称_2）后继续上传？</div>
            </div>
          ),
          okText: '自动重命名并上传',
          cancelText: '取消上传',
          onOk: () => resolve(true),
          onCancel: () => resolve(false),
        });
      });
      if (!autoRenameConfirmed) {
        return;
      }
      autoRename = true;
    }

    setUploading(true);
    setUploadProgress(0);

    try {
      // 逐个上传文件（串行，每个文件一次 HTTP 请求）
      let successCount = 0;
      let failCount = 0;
      let renamedCount = 0;

      // 计算有效文件数量，用于把单文件进度换算成总进度
      const totalFiles = fileList.filter(f => {
        const raw = (f as any).originFileObj || f;
        return raw instanceof File || raw instanceof Blob;
      }).length;

      let fileIndex = 0; // 已完成（含成功/失败）的文件数

      for (const file of fileList) {
        // beforeUpload 直接存入的是 RcFile（原生 File），不是 UploadFile 包装对象，没有 originFileObj
        const rawFile = (file as any).originFileObj || file;
        if (rawFile instanceof File || rawFile instanceof Blob) {
          const formData = new FormData();
          formData.append('file', rawFile);
          formData.append('tenantId', currentPath === '/' ? 'default' : currentPath);
          // 将存储类型作为配置参数传递
          const configJson = JSON.stringify({ storageType });
          formData.append('configJson', configJson);
          // 同名冲突时由后端自动追加序号（用户已确认）
          formData.append('autoRename', autoRename ? 'true' : 'false');
          console.log('正在上传文件:', (rawFile as File).name, 'currentPath:', currentPath, 'storageType:', storageType);
          try {
            // 真实进度：已完成文件的基准进度 + 当前文件按已上传字节换算的进度
            const baseProgress = totalFiles > 0 ? (fileIndex / totalFiles) * 100 : 0;
            const result = await uploadFile(formData, (percent) => {
              const overall = totalFiles > 0 ? baseProgress + percent / totalFiles : percent;
              setUploadProgress(Math.min(99, Math.round(overall)));
            });
            console.log('文件上传成功:', result);
            if (result?.originalFilename && result.originalFilename !== (rawFile as File).name) {
              renamedCount++;
            }
            successCount++;
          } catch (uploadError: any) {
            console.error('单个文件上传失败:', uploadError);
            console.error('上传错误详情:', uploadError.response || uploadError.message || uploadError);
            failCount++;
            message.error(`文件 ${(rawFile as File).name} 上传失败: ${uploadError.message || '未知错误'}`);
          }
          fileIndex++;
          // 该文件结束后，进度推进到当前文件边界
          if (totalFiles > 0) {
            setUploadProgress(Math.min(99, Math.round((fileIndex / totalFiles) * 100)));
          }
        }
      }

      // 有成功文件才展示完成态 100%，并短暂停留让用户看到，再复位进度条
      const showComplete = successCount > 0;
      setUploadProgress(showComplete ? 100 : 0);

      // 根据上传结果显示不同的消息
      const renamedHint = renamedCount > 0 ? `（其中 ${renamedCount} 个同名文件已自动重命名）` : '';
      if (successCount > 0 && failCount === 0) {
        message.success(`文件上传成功，共上传 ${successCount} 个文件${renamedHint}`);
      } else if (successCount > 0 && failCount > 0) {
        message.warning(`部分文件上传成功，成功 ${successCount} 个，失败 ${failCount} 个${renamedHint}`);
      } else {
        message.error('文件上传失败，请检查网络连接或服务器配置');
      }

      setFileList([]);
      console.log('开始重新加载文件列表...');
      loadFiles();

      if (showComplete) {
        // 短暂停留显示 100%，避免进度条一闪而过直接消失
        await new Promise((resolve) => setTimeout(resolve, 500));
      }
    } catch (error) {
      message.error('文件上传失败');
      console.error(error);
    } finally {
      setUploading(false);
      setUploadProgress(0);
    }
  };

  // 上传属性配置
  const uploadProps: UploadProps = {
    onRemove: (file) => {
      setFileList((prev) => {
        const index = prev.indexOf(file);
        const newFileList = prev.slice();
        newFileList.splice(index, 1);
        return newFileList;
      });
    },
    beforeUpload: (file) => {
      setFileList((prev) => [...prev, file]);
      return false; // 手动上传
    },
    fileList,
    multiple: true,
  };

  // 删除文件
  const handleDelete = async (id: string) => {
    Modal.confirm({
      title: '确认删除',
      content: '确定要删除这个文件吗？',
      okText: '确认',
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteFileUpload(id);
          message.success('删除成功');
          loadFiles();
          loadAllCompletedFiles(); // 同步刷新转换功能下拉框的文件列表
        } catch (error) {
          message.error('删除失败');
        }
      },
    });
  };

  // 批量删除文件和文件夹
  const handleBatchDelete = () => {
    const FOLDER_PREFIX = 'folder_';
    const FILE_PREFIX = 'file_';
    const folderIds: string[] = [];
    const fileIds: string[] = [];
    selectedRowKeys.forEach(key => {
      const keyStr = String(key);
      if (keyStr.startsWith(FOLDER_PREFIX)) {
        folderIds.push(keyStr.substring(FOLDER_PREFIX.length));
      } else if (keyStr.startsWith(FILE_PREFIX)) {
        fileIds.push(keyStr.substring(FILE_PREFIX.length));
      }
    });

    if (folderIds.length === 0 && fileIds.length === 0) {
      message.warning('请选择要删除的文件或文件夹');
      return;
    }

    const parts: string[] = [];
    if (folderIds.length > 0) parts.push(`${folderIds.length} 个文件夹`);
    if (fileIds.length > 0) parts.push(`${fileIds.length} 个文件`);

    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${parts.join(' 和 ')} 吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        let ok = 0, fail = 0;
        // 批量删除文件
        if (fileIds.length > 0) {
          try {
            await batchDeleteFileUploads(fileIds);
            ok += fileIds.length;
          } catch {
            fail += fileIds.length;
          }
        }
        // 逐个删除文件夹
        for (const fid of folderIds) {
          try {
            await deleteFolderApi(fid);
            ok++;
          } catch {
            fail++;
          }
        }
        if (fail === 0) {
          message.success(`成功删除 ${ok} 项`);
        } else {
          message.warning(`删除完成：成功 ${ok}，失败 ${fail}`);
        }
        setSelectedRowKeys([]);
        setFolders(prev => prev.filter(f => !folderIds.includes(f.id)));
        loadFiles();
        loadAllCompletedFiles();
        loadFolders();
      },
    });
  };

  // 新建文件夹
  const handleCreateFolder = async () => {
    const trimmed = newFolderName.trim();
    if (!trimmed) {
      message.warning('请输入文件夹名称');
      return;
    }
    // 安全检查：拒绝路径穿越和 shell 特殊字符
    if (trimmed === '.' || trimmed === '..' || trimmed.includes('/') || trimmed.includes('\\')) {
      message.warning('文件夹名称包含非法字符');
      return;
    }
    if (/[;&|$`]/.test(trimmed)) {
      message.warning('文件夹名称包含非法字符');
      return;
    }
    const folderPath = currentPath === '/' ? `/${newFolderName.trim()}` : `${currentPath}/${newFolderName.trim()}`;
    // 检查重名（大小写不敏感；同名文件冲突由后端统一校验）
    const exists = folders.some(f => f.path.toLowerCase() === folderPath.toLowerCase());
    if (exists) {
      message.warning('已存在同名文件夹');
      return;
    }
    try {
      // 调用后端 API 创建文件夹（持久化到数据库）
      const created = await createFolder(newFolderName.trim(), folderPath, 'default', storageType);
      setFolders(prev => [...prev, created]);
      message.success(`文件夹「${newFolderName.trim()}」创建成功`);
    } catch (error: any) {
      message.error(error?.message || '创建文件夹失败');
      return;
    }
    setFolderModalVisible(false);
    setNewFolderName('');
  };

  // 进入文件夹
  const handleEnterFolder = (folderPath: string) => {
    setCurrentPath(folderPath);
  };

  // 返回上级目录
  const handleGoBack = () => {
    if (currentPath === '/') return;
    const parts = currentPath.split('/').filter(Boolean);
    parts.pop();
    setCurrentPath(parts.length === 0 ? '/' : '/' + parts.join('/'));
  };

  // 面包屑导航
  const breadcrumbItems = currentPath === '/'
    ? [{ name: '根目录', path: '/' }]
    : [
        { name: '根目录', path: '/' },
        ...currentPath.split('/').filter(Boolean).map((segment, idx, arr) => ({
          name: segment,
          path: '/' + arr.slice(0, idx + 1).join('/'),
        })),
      ];

  // 删除文件夹
  const handleDeleteFolder = (folderId: string) => {
    Modal.confirm({
      title: '确认删除',
      content: '确定要删除这个文件夹吗？文件夹内的文件不会被删除。',
      okText: '确认',
      cancelText: '取消',
      onOk: async () => {
        try {
          // 调用后端 API 删除
          await deleteFolderApi(folderId);
        } catch (error: any) {
          message.error(error?.message || '删除文件夹失败');
          return;
        }
        setFolders(prev => prev.filter(f => f.id !== folderId));
        loadFiles();
        loadAllCompletedFiles(); // 同步刷新转换功能下拉框的文件列表
        message.success('文件夹删除成功');
      },
    });
  };

  // 重命名（统一处理文件和文件夹）
  const handleRename = async () => {
    if (!renameTarget) return;
    if (!renameNewName.trim()) {
      message.warning(renameType === 'folder' ? '请输入文件夹名称' : '请输入文件名称');
      return;
    }
    const currentName = renameType === 'folder' ? renameTarget.name : renameTarget.originalFilename;
    if (renameNewName.trim() === currentName) {
      setRenameModalVisible(false);
      return;
    }

    if (renameType === 'folder') {
      const oldPath = renameTarget.path;
      try {
        const updated = await renameFolder(renameTarget.id, renameNewName.trim());
        setFolders(prev => prev.map(f => f.id === updated.id ? updated : f));
        if (currentPath.startsWith(oldPath)) {
          const newFullPath = currentPath === oldPath
            ? updated.path
            : updated.path + currentPath.substring(oldPath.length);
          setCurrentPath(newFullPath);
        }
        loadFolders();
        loadFiles();
        loadAllCompletedFiles();
        message.success('文件夹重命名成功');
      } catch (error: any) {
        // 后端校验失败（重名/与同名文件冲突）直接提示，不再本地兜底改写，避免掩盖错误
        message.error(error?.message || '文件夹重命名失败');
        return;
      }
    } else {
      // 重命名文件：同目录下不允许重名（大小写不敏感）
      const targetFile = renameTarget as FileUploadRecord;
      const targetDir = targetFile.tenantId || 'default';
      const newName = renameNewName.trim();
      const conflict = [...allCompletedFiles, ...files].find(f =>
        f.id !== targetFile.id
        && (f.tenantId || 'default') === targetDir
        && f.originalFilename.toLowerCase() === newName.toLowerCase()
      );
      if (conflict) {
        message.warning(`当前目录已存在同名文件：${newName}`);
        return;
      }
      try {
        await renameFileUpload(renameTarget.id, newName);
        loadFiles();
        loadAllCompletedFiles();
        message.success('文件重命名成功');
      } catch (error: any) {
        // 后端校验失败（如重名冲突）直接提示，不再本地兜底改写，避免掩盖错误
        message.error(error?.message || '文件重命名失败');
        return;
      }
    }
    setRenameModalVisible(false);
    setRenameTarget(null);
    setRenameNewName('');
  };

  // 判断是否为文本类型（可内容预览）
  const isTextPreviewType = (filename: string) => {
    if (!filename) return false;
    const lower = filename.toLowerCase();
    return /\.(txt|md|csv|json|xml|log|html|htm|yaml|yml|properties|ini|cfg|conf|sh|bat|sql|java|py|js|ts|tsx|jsx|css|scss|less|ttl|rdf|owl|nt|nq|n3|trig|sparql|rq)$/i.test(lower);
  };

  // 判断是否为 Excel 类型
  const isExcelType = (fileType: string, filename: string) => {
    if (!filename) return false;
    const lower = filename.toLowerCase();
    return /EXCEL/i.test(fileType) || /\.(xlsx|xls)$/i.test(lower);
  };

  // 判断是否为 Word 类型
  const isWordType = (fileType: string, filename: string) => {
    if (!filename) return false;
    const lower = filename.toLowerCase();
    return /WORD|DOCUMENT/i.test(fileType) || /\.(docx|doc)$/i.test(lower);
  };

  // 判断是否为 PPT 类型
  const isPptType = (fileType: string, filename: string) => {
    if (!filename) return false;
    const lower = filename.toLowerCase();
    return /PPT|PRESENTATION/i.test(fileType) || /\.(pptx|ppt)$/i.test(lower);
  };

  // 判断是否为 Markdown 类型
  const isMarkdownType = (filename: string) => {
    if (!filename) return false;
    return /\.(md|markdown)$/i.test(filename);
  };

  // 判断是否为 Jupyter Notebook (.ipynb，JSON 格式)
  const isNotebookType = (filename: string) => {
    if (!filename) return false;
    return /\.ipynb$/i.test(filename);
  };

  // 判断是否为 Jupyter AI 聊天记录 (.chat，jupyterlab-chat 的 Y-Doc 二进制格式)
  const isChatType = (filename: string) => {
    if (!filename) return false;
    return /\.chat$/i.test(filename);
  };

  // 判断文件是否可在线编辑（仅文本类文件）
  const isEditableFileType = (filename: string) => {
    if (!filename) return false;
    const lower = filename.toLowerCase();
    return /\.(txt|md|markdown|json|xml|html|htm|css|js|ts|tsx|jsx|py|java|sql|yaml|yml|log|sh|bat|properties|ini|cfg|conf|scss|less|csv|ttl|rdf|owl|nt|nq|n3|trig|sparql|rq)$/i.test(lower);
  };

  // 根据文件扩展名获取 Ace Editor 语言模式
  const getAceMode = (filename: string): string => {
    if (!filename) return 'plain_text';
    const lower = filename.toLowerCase();
    if (/\.md$|\.markdown$/i.test(lower)) return 'markdown';
    if (/\.json$/i.test(lower)) return 'json';
    if (/\.xml$/i.test(lower)) return 'xml';
    if (/\.html$|\.htm$/i.test(lower)) return 'html';
    if (/\.css$/i.test(lower)) return 'css';
    if (/\.js$/i.test(lower)) return 'javascript';
    if (/\.tsx$/i.test(lower)) return 'typescript';
    if (/\.ts$/i.test(lower)) return 'typescript';
    if (/\.jsx$/i.test(lower)) return 'javascript';
    if (/\.py$/i.test(lower)) return 'python';
    if (/\.java$/i.test(lower)) return 'java';
    if (/\.sql$/i.test(lower)) return 'sql';
    if (/\.yaml$|\.yml$/i.test(lower)) return 'yaml';
    if (/\.sh$|\.bat$/i.test(lower)) return 'sh';
    if (/\.properties$|\.ini$|\.cfg$|\.conf$/i.test(lower)) return 'properties';
    if (/\.scss$/i.test(lower)) return 'scss';
    if (/\.less$/i.test(lower)) return 'css';
    // 本体/RDF 相关格式
    if (/\.ttl$/i.test(lower)) return 'turtle';
    if (/\.nt$|\.nq$|\.n3$|\.trig$/i.test(lower)) return 'turtle';
    if (/\.sparql$|\.rq$/i.test(lower)) return 'sparql';
    if (/\.rdf$|\.owl$/i.test(lower)) return 'xml'; // RDF/XML 和 OWL 用 XML 高亮
    return 'plain_text';
  };

  // 打开在线编辑
  const handleOpenEdit = async (record: FileUploadRecord) => {
    // 大文件不 fetch 进内存，直接下载（避免标签页 OOM）
    if (record.fileSize > MAX_INLINE_PREVIEW_BYTES) {
      message.info('文件过大，无法在线编辑，已开始下载');
      handleDownload(record);
      return;
    }
    try {
      setEditLoading(true);
      setEditFile(record);
      const blob = await downloadFileBlob(record.id);
      const text = await blob.text();
      setEditContent(text);
      editOriginalContentRef.current = text;
      setEditModalVisible(true);
    } catch (error) {
      message.error('加载文件内容失败');
      console.error(error);
    } finally {
      setEditLoading(false);
    }
  };

  // 保存在线编辑
  const handleSaveEdit = async () => {
    if (!editFile) return;
    try {
      setEditSaving(true);
      await updateFileContent(editFile.id, editContent);
      message.success('文件保存成功');
      setEditModalVisible(false);
      setEditFile(null);
      setEditContent('');
      editOriginalContentRef.current = '';
      loadFiles();
      loadAllCompletedFiles();
    } catch (error: any) {
      message.error('保存失败: ' + (error.message || '未知错误'));
    } finally {
      setEditSaving(false);
    }
  };

  // 获取预览类型
  const getPreviewType = (filename: string, contentType: string, fileType: string): string => {
    if (!filename) return 'unknown';
    if (isNotebookType(filename)) return 'notebook';
    if (isChatType(filename)) return 'chat';
    if (contentType.startsWith('image/')) return 'image';
    if (contentType === 'application/pdf') return 'pdf';
    if (isMarkdownType(filename)) return 'markdown';
    if (isWordType(fileType, filename)) return 'word';
    if (isPptType(fileType, filename)) return 'pptx';
    if (isExcelType(fileType, filename)) return 'excel';
    if (contentType.startsWith('text/') || contentType.includes('json') || contentType.includes('xml') || contentType.includes('csv')
      || isTextPreviewType(filename)) return 'text';
    return 'unknown';
  };

  // HTML 转义
  const escapeHtml = (text: string) => {
    const div = document.createElement('div');
    div.textContent = text;
    return div.innerHTML;
  };

  // 提取 PPTX 文本内容
  const extractPptxContent = async (arrayBuffer: ArrayBuffer): Promise<string> => {
    const zip = await JSZip.loadAsync(arrayBuffer);
    const slides: string[] = [];

    const slideFiles = Object.keys(zip.files)
      .filter(name => /^ppt\/slides\/slide\d+\.xml$/i.test(name))
      .sort((a, b) => {
        const numA = parseInt(a.match(/slide(\d+)/i)?.[1] || '0');
        const numB = parseInt(b.match(/slide(\d+)/i)?.[1] || '0');
        return numA - numB;
      });

    for (const slideFile of slideFiles) {
      const xml = await zip.file(slideFile)!.async('text');
      const textMatches = xml.match(/<a:t>([^<]*)<\/a:t>/g);
      if (textMatches) {
        const slideText = textMatches
          .map(match => match.replace(/<\/?a:t>/g, ''))
          .join(' ');
        if (slideText.trim()) {
          slides.push(slideText);
        }
      }
    }

    if (slides.length === 0) {
      return '<p style="color:#999;text-align:center;padding:40px;">此PPT文件没有可提取的文本内容</p>';
    }

    return slides.map((text, index) => `
      <div style="border:1px solid #e8e8e8;border-radius:8px;padding:16px 20px;margin-bottom:12px;background:linear-gradient(135deg,#fafafa,#fff);">
        <div style="font-weight:600;color:#999;margin-bottom:8px;font-size:12px;">幻灯片 ${index + 1} / ${slides.length}</div>
        <div style="font-size:14px;line-height:1.8;color:#333;white-space:pre-wrap;">${escapeHtml(text)}</div>
      </div>
    `).join('');
  };

  // 解析 Jupyter AI 的 .chat 文件（jupyterlab-chat 0.23.2）
  // 该文件由 YChat.get() 落盘，内容是 JSON（不是 Y-Doc 二进制）：
  //   { messages: [{ id, body, time, sender, raw_time, ... }], users: {...}, attachments: {...}, metadata: {...} }
  // 其中 messages 是 Y.Array，每条消息含 id/body/time/sender/raw_time 等字段。
  const parseChatFile = async (arrayBuffer: ArrayBuffer): Promise<any[]> => {
    // 主路径：.chat 文件为 JSON
    try {
      const text = new TextDecoder().decode(arrayBuffer);
      const data = JSON.parse(text);
      const list = Array.isArray(data?.messages) ? data.messages : [];
      return list
        .filter((m: any) => m && !m.deleted)
        .map((m: any) => ({
          id: m.id ?? '',
          body: m.body ?? '',
          sender: m.sender ?? '',
          time: typeof m.time === 'number' ? m.time : 0,
          raw: m.raw_time,
        }))
        .sort((a: any, b: any) => (a.time ?? 0) - (b.time ?? 0));
    } catch (e) {
      console.warn('解析 .chat 文件 JSON 失败，回退 Y-Doc 二进制解码:', e);
    }

    // 兜底：若文件直接存了 Y.js 文档 state。
    // 正确结构：根 Y.Doc 下 messages 为 Y.Array（每项为含 id/body/time/sender 的 Y.Map），
    // 而非早期误判的「ychat → messages」Y.Map 嵌套。
    const Y = await import('yjs');
    const doc = new Y.Doc();
    try {
      Y.applyUpdate(doc, new Uint8Array(arrayBuffer));
    } catch (e) {
      console.warn('解析 .chat 文件失败（Y-Doc 无法解码）:', e);
      return [];
    }
    const messagesArray = doc.getArray('messages');
    const messages: any[] = [];
    for (let i = 0; i < messagesArray.length; i++) {
      const v: any = messagesArray.get(i);
      if (v && typeof v.get === 'function') {
        messages.push({
          id: v.get('id') ?? i,
          body: v.get('body') ?? '',
          sender: v.get('sender') ?? '',
          time: v.get('time'),
          raw: v.get('raw_time'),
        });
      }
    }
    messages.sort((a: any, b: any) => (a.time ?? 0) - (b.time ?? 0));
    return messages;
  };

  // 预览文件
  const handlePreview = async (record: FileUploadRecord) => {
    // 大文件不 fetch 进内存，直接下载（避免标签页 OOM）
    if (record.fileSize > MAX_INLINE_PREVIEW_BYTES) {
      message.info('文件过大，无法在线预览，已开始下载');
      handleDownload(record);
      return;
    }
    try {
      setPreviewLoading(true);
      setPreviewTitle(record.originalFilename);
      setPreviewContent('');
      setPreviewUrl('');
      setPreviewHtml('');
      setPreviewNotebookData(null);
      setPreviewChatMessages(null);

      const blob = await downloadFileBlob(record.id);
      const contentType = blob.type || '';
      const previewType = getPreviewType(record.originalFilename, contentType, record.fileType);

      switch (previewType) {
        case 'notebook': {
          const text = await blob.text();
          let nb: any;
          try {
            nb = JSON.parse(text);
          } catch (e) {
            console.error('解析 .ipynb 失败:', e);
            message.error('Notebook 文件解析失败');
            return;
          }
          setPreviewNotebookData(nb);
          setPreviewVisible(true);
          break;
        }
        case 'chat': {
          const arrayBuffer = await blob.arrayBuffer();
          const messages = await parseChatFile(arrayBuffer);
          setPreviewChatMessages(messages);
          setPreviewVisible(true);
          break;
        }
        case 'image':
        case 'pdf': {
          const objectUrl = URL.createObjectURL(blob);
          setPreviewUrl(objectUrl);
          setPreviewVisible(true);
          break;
        }
        case 'markdown': {
          const text = await blob.text();
          setPreviewContent(text);
          setPreviewVisible(true);
          break;
        }
        case 'word': {
          const arrayBuffer = await blob.arrayBuffer();
          const result = await mammoth.convertToHtml({ arrayBuffer });
          if (result.value.trim()) {
            setPreviewHtml(result.value);
          } else {
            setPreviewHtml('<p style="color:#999;text-align:center;padding:40px;">此Word文档没有可提取的文本内容</p>');
          }
          setPreviewVisible(true);
          break;
        }
        case 'pptx': {
          const arrayBuffer = await blob.arrayBuffer();
          const html = await extractPptxContent(arrayBuffer);
          setPreviewHtml(html);
          setPreviewVisible(true);
          break;
        }
        case 'excel': {
          try {
            const { previewFileContent } = await import('@/api/fileUpload');
            const rows = await previewFileContent(record.id, 100);
            setPreviewContent(JSON.stringify(rows));
            setPreviewVisible(true);
          } catch {
            message.info('该文件类型暂不支持在线预览，已开始下载');
            handleDownload(record);
          }
          break;
        }
        case 'text': {
          const text = await blob.text();
          setPreviewContent(text);
          setPreviewVisible(true);
          break;
        }
        default: {
          message.info('该文件类型暂不支持在线预览，已开始下载');
          handleDownload(record);
          break;
        }
      }
    } catch (error) {
      message.error('文件预览失败');
      console.error(error);
    } finally {
      setPreviewLoading(false);
    }
  };

  // 下载文件：直接走浏览器原生下载，不经过 fetch() + JS 流，
  // 避免浏览器内部对 ReadableStream 的大缓冲区导致内存压力 → 标签页崩溃 → RST
  const handleDownload = async (record: FileUploadRecord) => {
    try {
      const token = (await import('@/utils/auth')).getToken();
      const url = `/ontomind/api/v1/file-uploads/${record.id}/download?token=${encodeURIComponent(token || '')}`;
      const link = document.createElement('a');
      link.href = url;
      link.download = record.originalFilename;
      document.body.appendChild(link);
      link.click();
      document.body.removeChild(link);
      message.success('下载已开始');
    } catch (error: any) {
      message.error('文件下载失败: ' + (error.message || '未知错误'));
    }
  };

  // 加载可用模型列表
  const loadActiveProviders = async () => {
    try {
      const allProviders = await getProviderList();
      const active = (allProviders || []).filter(p => p.status?.toUpperCase() === 'ACTIVE');
      setActiveProviders(active);
      if (active.length > 0 && !convertModelKey) {
        const key = firstChatModelKey(active);
        if (key) setConvertModelKey(key);
      }
    } catch { /* silent */ }
  };

  // 加载所有已完成的文件（跨文件夹，用于转换对话框的文件选择）
  const loadAllCompletedFiles = async () => {
    try {
      const allFiles = await listAllCompletedFiles(storageType);
      setAllCompletedFiles(allFiles || []);
    } catch (error) {
      console.error('加载所有已完成文件失败:', error);
      message.error('加载文件列表失败');
    }
  };

  // 页面加载时预取所有已完成文件（跨文件夹），供全局搜索使用
  useEffect(() => {
    loadAllCompletedFiles();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [storageType]);

  // 判断文件是否支持转换为 Markdown
  const isConvertibleFile = (filename: string) => {
    if (!filename) return false;
    const lower = filename.toLowerCase();
    return CONVERTIBLE_EXTENSIONS.some(ext => lower.endsWith(ext));
  };

  // 打开文件转 Markdown 对话框
  const openConvertModal = async (mode: 'standard' | 'ontology' | 'onto_template' | 'onto_sql', fileIds?: string[]) => {
    loadActiveProviders();
    loadAllCompletedFiles();
    setConvertMode(mode);
    setConvertFileIds(fileIds || []);
    setConvertPhase('config');
    setConvertStreamContent('');

    // 所有模式统一从后端获取默认提示词（后端按 mode 内置：standard/ontology/onto_template/onto_sql）
    setConvertSystemPrompt(''); // 先置空
    try {
      const defaultPrompt = await fetchDefaultFileToMarkdownPrompt(mode);
      if (defaultPrompt) setConvertSystemPrompt(defaultPrompt);
    } catch { /* 获取失败则留空，后端会按 mode 兜底 */ }

    setShowPromptEditor(false);
    setRefTemplateFileId('');
    setRefExampleFileId('');
    setConvertModalVisible(true);
  };

  const handleOpenConvertModal = (record: FileUploadRecord) => {
    if (!isConvertibleFile(record.originalFilename)) {
      message.warning('该文件格式不支持转换为 Markdown');
      return;
    }
    openConvertModal('standard', [record.id]);
  };

  const handleOpenOntologyConvertModal = (record: FileUploadRecord) => {
    if (!isConvertibleFile(record.originalFilename)) {
      message.warning('该文件格式不支持转换为 Markdown');
      return;
    }
    openConvertModal('ontology', [record.id]);
  };

  // 启动转换
  const handleStartConvert = async () => {
    if (convertFileIds.length === 0) { message.warning('未选择文件'); return; }
    if (!convertModelKey) { message.warning('请先选择转换模型'); return; }
    if (convertMode === 'onto_template' && !refTemplateFileId) { message.warning('请选择参考模板文件'); return; }
    if (convertMode === 'onto_template' && !refExampleFileId) { message.warning('请选择参考样例文件'); return; }

    setConvertPhase('converting');
    setConvertStreamContent('');

    try {
      const [providerId, modelId] = convertModelKey.split('::');
      const abortController = new AbortController();
      abortControllerRef.current = abortController;

      // MD转图本体MD模式：将参考文件 ID 传给后端，由后端读取文件内容拼接到 systemPrompt
      // （避免在前端下载大文件内容后通过 HTTP body 传输，可能触发 HTTP 431 错误）
      let finalSystemPrompt = convertSystemPrompt.trim();
      console.log('转换模式:', convertMode, '提示词长度:', finalSystemPrompt.length, '提示词前100字符:', finalSystemPrompt.substring(0, 100));

      await fileToMarkdownStream(
        convertFileIds, // 传递多个文件ID
        providerId || '',
        modelId || '',
        finalSystemPrompt,
        convertMode, // 转换模式，后端按此兜底内置提示词
        (content: string) => { setConvertStreamContent(prev => prev + content); },
        (markdown: string, truncated?: boolean) => {
          setConvertStreamContent(markdown);
          setConvertPhase('done');
          if (truncated) {
            message.warning('文件转换完成，但模型输出可能被截断，部分内容未完全生成。建议将大文件拆分后分别转换。');
          } else {
            message.success('文件转换完成');
          }
        },
        (error: string) => {
          message.error('转换失败: ' + error);
          setConvertPhase('paused');
        },
        abortController.signal,
        convertMode === 'onto_template' ? refTemplateFileId : undefined,
        convertMode === 'onto_template' ? refExampleFileId : undefined,
      );
    } catch (error: any) {
      if (error.name !== 'AbortError') {
        message.error('转换失败: ' + (error.message || '未知错误'));
        setConvertPhase('paused');
      }
    } finally {
      abortControllerRef.current = null;
    }
  };

  // 暂停转换
  const handlePauseConvert = () => {
    if (abortControllerRef.current) {
      abortControllerRef.current.abort();
      setConvertPhase('paused');
      message.info('已暂停转换');
    }
  };

  // 重新开始转换
  const handleRetryConvert = () => {
    handleStartConvert();
  };

  // ==================== PDF 转 Word ====================

  // 滚动到流式输出底部
  useEffect(() => {
    pdfWordStreamEndRef.current?.scrollIntoView({ behavior: 'instant' });
  }, [pdfWordStreamContent]);

  // 打开PDF转Word对话框
  const openPdfToWordModal = (fileIds?: string[]) => {
    loadActiveProviders();
    loadAllCompletedFiles();
    setPdfWordFileIds(fileIds || []);
    setPdfWordPhase('config');
    setPdfWordStreamContent('');
    setPdfWordProgress(0);
    setPdfWordPage(0);
    setPdfWordTotalPages(0);
    setPdfWordOcrStatus('');
    setPdfWordOutputFilename('');
    pdfWordContentRef.current = '';
    setPdfWordModalVisible(true);
  };

  // 从文件操作列打开
  const handleOpenPdfToWordModal = (record: FileUploadRecord) => {
    if (!record.originalFilename.toLowerCase().endsWith('.pdf')) {
      message.warning('仅支持PDF文件转Word');
      return;
    }
    openPdfToWordModal([record.id]);
  };

  // 启动PDF转Word
  const handleStartPdfToWord = async () => {
    if (pdfWordFileIds.length === 0) { message.warning('未选择文件'); return; }
    // text_only 模式不使用模型，无需校验
    if (pdfWordOcrMode !== 'text_only' && !pdfWordModelKey) { message.warning('请选择OCR/多模态模型'); return; }

    setPdfWordPhase('converting');
    setPdfWordStreamContent('');
    pdfWordContentRef.current = '';

    try {
      // text_only 模式不使用模型，传空字符串避免后台误用旧模型配置
      const isTextOnly = pdfWordOcrMode === 'text_only';
      const [providerId, modelId] = isTextOnly ? ['', ''] : pdfWordModelKey.split('::');
      const abortController = new AbortController();
      pdfWordAbortRef.current = abortController;

      await convertPdfToWordStream(
        pdfWordFileIds,
        providerId || '',
        modelId || '',
        pdfWordOcrMode,
        (content: string) => {
          pdfWordContentRef.current += content;
          setPdfWordStreamContent(prev => prev + content);
        },
        (progress: number, page: number, totalPages: number, status?: string, statusText?: string) => {
          setPdfWordProgress(progress);
          setPdfWordPage(page);
          setPdfWordTotalPages(totalPages);
          if (status) setPdfWordOcrStatus(statusText || status);
        },
        (textLength: number, outputFilename: string, sessionId?: string) => {
          setPdfWordPhase('done');
          setPdfWordOutputFilename(outputFilename);
          if (sessionId) setPdfWordSessionId(sessionId);
          setPdfWordProgress(100);
          message.success(`PDF转Word识别完成，共 ${textLength} 字符，可生成Word下载`);
        },
        (error: string) => {
          message.error('PDF转Word失败: ' + error);
          setPdfWordPhase('paused');
        },
        abortController.signal,
        (warning: string) => {
          message.warning(warning, 10); // 乱码警告持续显示10秒
        },
      );
    } catch (error: any) {
      if (error.name !== 'AbortError') {
        message.error('转换失败: ' + (error.message || '未知错误'));
        setPdfWordPhase('paused');
      }
    } finally {
      pdfWordAbortRef.current = null;
    }
  };

  // 暂停转换
  const handlePausePdfToWord = () => {
    if (pdfWordAbortRef.current) {
      pdfWordAbortRef.current.abort();
      setPdfWordPhase('paused');
      message.info('已暂停转换');
    }
  };

  // 重新开始
  const handleRetryPdfToWord = () => {
    handleStartPdfToWord();
  };

  // 生成Word并保存到源PDF同目录
  const handleGenerateWord = async () => {
    const textContent = pdfWordContentRef.current || pdfWordStreamContent;
    if (!textContent) {
      message.warning('没有可生成的文本内容');
      return;
    }
    setPdfWordGenerating(true);
    try {
      const firstFileId = pdfWordFileIds.length > 0 ? pdfWordFileIds[0] : undefined;
      const result = await generatePdfWordAndSave(textContent, pdfWordOutputFilename || 'converted_转Word.docx', firstFileId, pdfWordSessionId);
      message.success(`Word文件「${result.filename}」已保存，可在文件列表中下载`);
      // 刷新文件列表
      loadFiles();
      loadAllCompletedFiles();
      setPdfWordModalVisible(false);
    } catch (error: any) {
      message.error('生成Word失败: ' + (error.message || '未知错误'));
    } finally {
      setPdfWordGenerating(false);
    }
  };

  // 去除 LLM 输出中的思考内容（思维链），仅保留正式的 Markdown 正文。
  // 推理模型可能在正文前输出一段纯文本思维链前缀（reasoning_content 泄漏到 content 字段）。
  // 结构化输出（本体/图本体）应从 Markdown 标题开始，标题之前的文本视为思考前缀。
  const stripThinkingContent = (text: string, mode: string): string => {
    if (!text) return text;
    let result = text;
    // 1. 移除 <think> / <thinking> / <thought> 标签包裹的思考块（跨行、忽略大小写）
    result = result.replace(/<think[^>]*>[\s\S]*?<\/think\s*>/gi, '');
    result = result.replace(/<thinking[^>]*>[\s\S]*?<\/thinking\s*>/gi, '');
    result = result.replace(/<thought[^>]*>[\s\S]*?<\/thought\s*>/gi, '');
    // 2. 裁剪到第一个 Markdown 标题（# ~ ######）：标题前的纯文本视为思考前缀
    let headingIdx = result.search(/^#{1,6}\s/m);
    if (headingIdx < 0) {
      // 推理模型思考末尾常与正文标题连在一起（"…最终答案。# 标题"无换行），
      // 行首匹配不到时退化为任意位置找第一个标题
      headingIdx = result.search(/#{1,6}\s\S/);
    }
    if (headingIdx > 0) {
      const preamble = result.slice(0, headingIdx);
      // 结构化模式（本体/图本体）输出必然以标题开头，直接裁剪；
      // 标准模式正文可能是任意内容，仅在前缀明显为思考特征时才裁剪，避免误删正文
      const isStructured = mode === 'ontology' || mode === 'onto_template';
      const looksLikeCoT = /理解|分析|扫描|转换|阶段|自检|首先|接下来|我将|让我|好的|以下是|如下|执行/.test(preamble);
      if (isStructured || looksLikeCoT) {
        result = result.slice(headingIdx);
      }
    }
    return result.trim();
  };

  // 保存转换结果为 Markdown/SQL 文件
  const handleSaveConvertResult = async () => {
    if (!convertStreamContent) return;
    setConvertSaving(true);
    try {
      const isSqlMode = convertMode === 'onto_sql';
      // ★ 保存前去除思考内容：三种 Markdown 模式（标准/本体/图本体）统一清洗，SQL 模式不动
      const contentToSave = isSqlMode ? convertStreamContent : stripThinkingContent(convertStreamContent, convertMode);
      const blob = new Blob([contentToSave], { type: isSqlMode ? 'text/x-sql;charset=utf-8' : 'text/markdown;charset=utf-8' });
      const formData = new FormData();
      // 获取第一个源文件名作为基础名，或使用"多文件合并"标识
      const firstFileId = convertFileIds[0];
      const firstFileName = allCompletedFiles.find(f => f.id === firstFileId)?.originalFilename || files.find(f => f.id === firstFileId)?.originalFilename || 'document';
      const baseName = convertFileIds.length > 1
        ? `${firstFileName.replace(/\.[^.]+$/, '')}_等${convertFileIds.length}个文件合并`
        : firstFileName.replace(/\.[^.]+$/, '');
      const suffix = convertMode === 'onto_template' ? '(图本体)' : convertMode === 'ontology' ? '(本体)' : convertMode === 'onto_sql' ? '(建表SQL)' : '(标准)';
      // 检查是否已存在同名文件，自动递增版本号
      const prefix = `${baseName}${suffix}`;
      const ext = isSqlMode ? '.sql' : '.md';
      const tenantId = currentPath === '/' ? 'default' : currentPath;

      // 直接从API获取最新文件列表，确保版本号检测总是基于最新的服务端数据
      const [allCompleted, currentDirFiles] = await Promise.all([
        listAllCompletedFiles().catch(() => []),
        listFileUploads(tenantId).catch(() => []),
      ]);
      const uniqueFiles = Array.from(
        new Map([...allCompleted, ...currentDirFiles].map(f => [f.id, f])).values(),
      );

      // 精确匹配：只匹配 prefix.ext 或 prefix_v数字.ext 格式的文件
      const versionRegex = new RegExp(`^${escapeRegExp(prefix)}(_v(\\d+))?\\${ext}$`);
      const existingVersions = uniqueFiles
        .filter(f => versionRegex.test(f.originalFilename))
        .map(f => {
          const match = f.originalFilename.match(versionRegex);
          return match && match[2] ? parseInt(match[2], 10) : 1;
        });
      const maxVersion = existingVersions.length > 0 ? Math.max(...existingVersions) : 0;
      const saveFileName = maxVersion <= 0 ? `${prefix}${ext}` : `${prefix}_v${maxVersion + 1}${ext}`;
      formData.append('file', new File([blob], saveFileName, { type: isSqlMode ? 'text/x-sql' : 'text/markdown' }));
      formData.append('tenantId', tenantId);
      formData.append('configJson', JSON.stringify({ storageType }));
      await uploadFile(formData);
      message.success(isSqlMode ? 'SQL 文件已保存' : 'Markdown 文件已保存');
      // 刷新前端文件列表缓存
      await Promise.allSettled([loadAllCompletedFiles(), loadFiles()]);
      setConvertModalVisible(false);
    } catch (error: any) {
      message.error('保存失败: ' + (error.message || '未知错误'));
    } finally {
      setConvertSaving(false);
    }
  };

  // 获取文件图标
  const getFileIcon = (fileType: string, filename: string) => {
    const lower = (filename || '').toLowerCase();
    if (/\.(md|markdown)$/i.test(lower)) return <FileMarkdownOutlined style={{ color: '#8B4513' }} />;
    if (/\.ipynb$/i.test(lower)) return <CodeOutlined style={{ color: '#ff8f00' }} />;
    if (/\.chat$/i.test(lower)) return <CommentOutlined style={{ color: '#722ed1' }} />;
    if (isWordType(fileType, filename)) return <FileWordOutlined style={{ color: '#2b579a' }} />;
    if (isPptType(fileType, filename)) return <FilePptOutlined style={{ color: '#d24726' }} />;
    switch (fileType.toUpperCase()) {
      case 'CSV':
      case 'EXCEL':
        return <FileExcelOutlined style={{ color: '#1d9149' }} />;
      case 'JSON':
      case 'XML':
        return <FileTextOutlined style={{ color: '#faad14' }} />;
      case 'IMAGE':
      case 'JPG':
      case 'PNG':
      case 'GIF':
      case 'BMP':
        return <FileImageOutlined style={{ color: '#52c41a' }} />;
      case 'PDF':
        return <FilePdfOutlined style={{ color: '#f5222d' }} />;
      default:
        return <FileOutlined />;
    }
  };

  // 格式化文件大小
  const formatFileSize = (bytes: number) => {
    if (bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return `${(bytes / Math.pow(k, i)).toFixed(2)} ${sizes[i]}`;
  };

  // 表格统一数据类型
  type TableRecord = { _type: 'file'; data: FileUploadRecord; _location?: string } | { _type: 'folder'; data: { id: string; name: string; path: string; createdAt: string }; _location?: string };

  // 筛选当前目录下的子文件夹（父路径为 currentPath 的文件夹）
  const currentSubFolders = folders.filter(f => {
    if (currentPath === '/') return !f.path.includes('/') || f.path.split('/').filter(Boolean).length === 1;
    // 父路径匹配：folder 的 path 去掉最后一段后等于 currentPath
    const parts = f.path.split('/').filter(Boolean);
    const parentParts = currentPath.split('/').filter(Boolean);
    return parts.length === parentParts.length + 1 && parts.slice(0, parentParts.length).join('/') === parentParts.join('/');
  }).sort((a, b) => {
    // agent-chat 目录下的子文件夹按生成时间倒序（最新在前），其余按名称字母序
    if (currentPath === '/agent-chat' || currentPath.startsWith('/agent-chat/')) {
      return new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime();
    }
    return a.name.localeCompare(b.name);
  });

  // 根据当前选择的存储类型过滤文件列表，按文件名字母序排序
  const filteredFiles = files.filter(f => {
    const fileStorageType = (f.storageType || 'LOCAL').toUpperCase();
    return fileStorageType === storageType.toUpperCase();
  }).sort((a, b) => a.originalFilename.localeCompare(b.originalFilename));

  // 调试：打印过滤信息
  console.log(`[存储过滤] storageType=${storageType}, 总文件=${files.length}, 过滤后=${filteredFiles.length}`);
  if (files.length > 0) {
    console.log('[存储过滤] 文件storageType分布:',
      files.reduce((acc: Record<string, number>, f) => {
        const t = f.storageType || 'LOCAL';
        acc[t] = (acc[t] || 0) + 1;
        return acc;
      }, {}));
  }

  // 合并文件夹和文件列表，文件夹排在前面
  const tableData: TableRecord[] = [
    ...currentSubFolders.map(f => ({ _type: 'folder' as const, data: f })),
    ...filteredFiles.map(f => ({ _type: 'file' as const, data: f })),
  ];

  // 计算父路径（用于搜索结果展示「所在目录」）
  const parentPathOf = (path: string) => {
    const parts = path.split('/').filter(Boolean);
    return parts.length <= 1 ? '/' : '/' + parts.slice(0, -1).join('/');
  };

  // 全局搜索（跨所有文件夹，含嵌套目录）：
  // 搜索框有关键词时，不再只搜索当前目录，而是搜索所有文件夹与所有文件
  const searchResults: TableRecord[] = (() => {
    const kw = fileSearch.trim().toLowerCase();
    if (!kw) return [];
    const result: TableRecord[] = [];

    // 1. 搜索文件夹（所有层级）
    for (const folder of folders) {
      if (folder.name.toLowerCase().includes(kw)) {
        result.push({ _type: 'folder', data: folder, _location: parentPathOf(folder.path) });
      }
    }

    // 2. 搜索文件（跨所有文件夹，含当前目录）
    //    合并 allCompletedFiles（跨文件夹已完成文件）与 files（当前目录，含未完成状态），按 id 去重
    const mergedFiles = new Map<string, FileUploadRecord>();
    (allCompletedFiles || []).forEach(f => mergedFiles.set(f.id, f));
    files.forEach(f => mergedFiles.set(f.id, f));
    for (const f of mergedFiles.values()) {
      if (f.originalFilename && f.originalFilename.toLowerCase().includes(kw)) {
        result.push({
          _type: 'file',
          data: f,
          _location: f.tenantId && f.tenantId !== 'default' ? f.tenantId : '/',
        });
      }
    }
    // 按名称字母序排序搜索结果
    const nameOf = (r: TableRecord) => r._type === 'folder' ? r.data.name : r.data.originalFilename;
    result.sort((a, b) => nameOf(a).localeCompare(nameOf(b)));
    return result;
  })();

  // 文件名搜索过滤：有搜索词时用全局搜索结果，否则显示当前目录内容
  const filteredTableData = fileSearch.trim() ? searchResults : tableData;

  // 表格列定义
  // 搜索模式下额外展示「所在目录」列，让用户明确每个结果位于哪个文件夹
  const locationColumn: ColumnsType<TableRecord>[number] = {
    title: '所在目录',
    key: 'location',
    width: 200,
    render: (_, record) => (
      <Text type="secondary" style={{ fontSize: 12 }}>{record._location || '/'}</Text>
    ),
  };

  const columns: ColumnsType<TableRecord> = [
    ...(fileSearch.trim() ? [locationColumn] : []),
    {
      title: '文件名',
      key: 'name',
      render: (_, record) => {
        if (record._type === 'folder') {
          return (
            <Space>
              <FolderOutlined style={{ color: '#faad14', fontSize: 18 }} />
              <span
                style={{ fontWeight: 500, color: '#1890ff', cursor: 'pointer' }}
                onClick={() => handleEnterFolder(record.data.path)}
              >
                {record.data.name}
              </span>
            </Space>
          );
        }
        const f = record.data;
        return (
          <Space>
            {getFileIcon(f.fileType, f.originalFilename)}
            <span>{f.originalFilename}</span>
          </Space>
        );
      },
    },
    {
      title: '文件类型',
      key: 'fileType',
      render: (_, record) => record._type === 'folder' ? '文件夹' : record.data.fileType,
    },
    {
      title: '文件大小',
      key: 'fileSize',
      render: (_, record) => record._type === 'folder' ? '-' : formatFileSize(record.data.fileSize),
    },
    {
      title: '状态',
      key: 'status',
      render: (_, record) => {
        if (record._type === 'folder') return <Tag color="default">-</Tag>;
        const status = record.data.status;
        let color = 'default';
        switch (status) {
          case 'COMPLETED': color = 'success'; break;
          case 'PROCESSING': color = 'processing'; break;
          case 'FAILED': color = 'error'; break;
        }
        return <Tag color={color}>{status}</Tag>;
      },
    },
    {
      title: '上传时间',
      key: 'createdAt',
      render: (_, record) => new Date(record.data.createdAt).toLocaleString(),
    },
    {
      title: '操作',
      key: 'action',
      render: (_, record) => {
        if (record._type === 'folder') {
          return (
            <Space size="middle">
              <Button type="link" icon={<EditOutlined />} onClick={() => {
                setRenameType('folder');
                setRenameTarget(record.data as any);
                setRenameNewName(record.data.name);
                setRenameModalVisible(true);
              }}>
                重命名
              </Button>
              <Button type="link" danger icon={<DeleteOutlined />} onClick={() => handleDeleteFolder(record.data.id)}>
                删除
              </Button>
            </Space>
          );
        }
        const f = record.data;
        return (
          <Space size="middle">
            <Button type="link" icon={<EyeOutlined />} onClick={() => handlePreview(f)} disabled={f.status !== 'COMPLETED'}>
              预览
            </Button>
            <Button type="link" icon={<DownloadOutlined />} onClick={() => handleDownload(f)} disabled={f.status !== 'COMPLETED'}>
              下载
            </Button>
            {/\.pdf$/i.test(f.originalFilename) && (
              <Button type="link" icon={<FileWordOutlined />} onClick={() => handleOpenPdfToWordModal(f)} disabled={f.status !== 'COMPLETED'} style={{ color: '#eb2f96' }}>
                转Word
              </Button>
            )}
            {isConvertibleFile(f.originalFilename) && (
              <Button type="link" icon={<SwapOutlined />} onClick={() => handleOpenConvertModal(f)} disabled={f.status !== 'COMPLETED'} style={{ color: '#722ed1' }}>
                转标准MD
              </Button>
            )}
            {isConvertibleFile(f.originalFilename) && (
              <Button type="link" icon={<RobotOutlined />} onClick={() => handleOpenOntologyConvertModal(f)} disabled={f.status !== 'COMPLETED'} style={{ color: '#13c2c2' }}>
                转本体MD
              </Button>
            )}
            {(/\.md$/i.test(f.originalFilename) || /\.markdown$/i.test(f.originalFilename)) && (
              <Button type="link" icon={<DatabaseOutlined />} onClick={() => openConvertModal('onto_sql', [f.id])} disabled={f.status !== 'COMPLETED'} style={{ color: '#fa8c16' }}>
                转建表SQL
              </Button>
            )}
            {isEditableFileType(f.originalFilename) && (
              <Button type="link" icon={<EditOutlined />} onClick={() => handleOpenEdit(f)} disabled={f.status !== 'COMPLETED'} style={{ color: '#52c41a' }}>
                编辑
              </Button>
            )}
            <Button type="link" icon={<EditOutlined />} onClick={() => {
              setRenameType('file');
              setRenameTarget(f);
              setRenameNewName(f.originalFilename);
              setRenameModalVisible(true);
            }}>
              重命名
            </Button>
            <Button type="link" danger icon={<DeleteOutlined />} onClick={() => handleDelete(f.id)}>
              删除
            </Button>
          </Space>
        );
      },
    },
  ];

  // Notebook (.ipynb) 预览渲染：Markdown cell 走 ReactMarkdown，code cell 展示代码 + 文本输出
  const renderNotebookPreview = () => {
    const nb = previewNotebookData;
    if (!nb || !Array.isArray(nb.cells) || nb.cells.length === 0) {
      return <div style={{ padding: 24, textAlign: 'center', color: '#999' }}>该 Notebook 无可用内容</div>;
    }
    return (
      <div style={{ maxHeight: '60vh', overflow: 'auto', padding: '12px 16px' }}>
        <style>{MARKDOWN_PREVIEW_CSS}</style>
        {nb.cells.map((cell: any, idx: number) => {
          const source = Array.isArray(cell.source) ? cell.source.join('') : (cell.source || '');
          if (cell.cell_type === 'markdown') {
            return (
              <div key={idx} style={{ padding: '4px 12px', borderLeft: '3px solid #e8e8e8', marginBottom: 12 }}>
                <div className="markdown-preview">
                  <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw]}>{source}</ReactMarkdown>
                </div>
              </div>
            );
          }
          // code cell
          const outputs = Array.isArray(cell.outputs) ? cell.outputs : [];
          const plainText = outputs
            .map((o: any) => {
              if (o && o.data && o.data['text/plain']) {
                return Array.isArray(o.data['text/plain']) ? o.data['text/plain'].join('') : o.data['text/plain'];
              }
              if (o && o.text) return Array.isArray(o.text) ? o.text.join('') : o.text;
              return '';
            })
            .filter((s: string) => s)
            .join('\n');
          return (
            <div key={idx} style={{ marginBottom: 12 }}>
              <div style={{ fontSize: 12, color: '#999', marginBottom: 4, fontWeight: 600 }}>
                In [{cell.execution_count ?? ' '}]
              </div>
              <pre style={{
                background: '#f6f8fa', padding: 12, borderRadius: 6, fontSize: 13, lineHeight: 1.6,
                whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0, overflowX: 'auto',
              }}>{source}</pre>
              {plainText && (
                <pre style={{
                  background: '#fff', padding: 12, borderRadius: 6, border: '1px solid #f0f0f0',
                  fontSize: 13, lineHeight: 1.6, whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: '6px 0 0', overflowX: 'auto',
                }}>{plainText}</pre>
              )}
            </div>
          );
        })}
      </div>
    );
  };

  // 聊天记录 (.chat) 预览渲染：助手消息靠左（Markdown），用户消息靠右
  const renderChatPreview = () => {
    const msgs = previewChatMessages || [];
    if (msgs.length === 0) {
      return <div style={{ padding: 24, textAlign: 'center', color: '#999' }}>该 .chat 文件暂无聊天消息，或格式无法识别。</div>;
    }
    return (
      <div style={{ maxHeight: '60vh', overflow: 'auto', padding: '12px 16px' }}>
        <style>{MARKDOWN_PREVIEW_CSS}</style>
        {msgs.map((m: any, idx: number) => {
          const isAssistant = /jupyter-ai/i.test(String(m.sender || ''));
          const timeLabel = m.time ? new Date(Number(m.time) * 1000).toLocaleString() : '';
          return (
            <div key={m.id || idx} style={{ display: 'flex', justifyContent: isAssistant ? 'flex-start' : 'flex-end', marginBottom: 12 }}>
              <div style={{ maxWidth: '78%' }}>
                <div style={{ fontSize: 12, color: '#999', marginBottom: 2, textAlign: isAssistant ? 'left' : 'right' }}>
                  {isAssistant ? 'AI 助手' : (m.sender || '用户')}{timeLabel ? ` · ${timeLabel}` : ''}
                </div>
                <div style={{
                  background: isAssistant ? '#f6f8fa' : '#e6f4ff',
                  border: `1px solid ${isAssistant ? '#e8e8e8' : '#91caff'}`,
                  borderRadius: 8, padding: '8px 12px', fontSize: 14, lineHeight: 1.7,
                }}>
                  {isAssistant ? (
                    <div className="markdown-preview">
                      <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw]}>{String(m.body ?? '')}</ReactMarkdown>
                    </div>
                  ) : (
                    <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>{String(m.body ?? '')}</div>
                  )}
                </div>
              </div>
            </div>
          );
        })}
      </div>
    );
  };

  // ==================== 转换/PDF 弹窗的文件树（useMemo + 虚拟滚动优化） ====================
  // 这些 TreeSelect 使用 treeDefaultExpandAll + 全量文件列表，若不缓存、不开虚拟滚动，
  // 每次渲染（含流式输出每个 chunk）都会重建整棵树并一次性把所有节点塞进 DOM，
  // 大文件量下会阻塞主线程，导致弹窗打开慢、关闭按钮点不动。
  const completedFilesByStorage = useMemo(
    () => allCompletedFiles.filter(f => (f.storageType || 'LOCAL').toUpperCase() === storageType.toUpperCase()),
    [allCompletedFiles, storageType],
  );

  // 转换源文件树（onto_template / onto_sql 模式只列 Markdown，其余模式列所有可转换格式）
  const convertSourceTreeData = useMemo(
    () => buildFileTreeData(
      completedFilesByStorage.filter(f => convertMode === 'onto_template' || convertMode === 'onto_sql'
        ? (/\.md$/i.test(f.originalFilename) || /\.markdown$/i.test(f.originalFilename))
        : isConvertibleFile(f.originalFilename)),
    ),
    [completedFilesByStorage, convertMode, buildFileTreeData],
  );

  // 参考模板 / 参考样例树（只列 Markdown 文件）
  const mdRefTreeData = useMemo(
    () => buildFileTreeData(
      completedFilesByStorage.filter(f => /\.md$/i.test(f.originalFilename) || /\.markdown$/i.test(f.originalFilename)),
    ),
    [completedFilesByStorage, buildFileTreeData],
  );

  // PDF 转 Word 源文件树（只列 PDF 文件）
  const pdfTreeData = useMemo(
    () => buildFileTreeData(
      completedFilesByStorage.filter(f => /\.pdf$/i.test(f.originalFilename)),
    ),
    [completedFilesByStorage, buildFileTreeData],
  );

  return (
    <div style={{ marginTop: -12 }}>
      <Title level={4}>非结构化数据管理</Title>
      <Text type="secondary">管理文档、图片、音视频等非结构化数据，存储在MinIO对象存储中。</Text>

      <Card title="文件上传" style={{ marginTop: 8 }}>
        <Row gutter={[16, 16]} align="middle">
          <Col span={8}>
            <Upload {...uploadProps}>
              <Button icon={<UploadOutlined />}>选择文件</Button>
            </Upload>
            <div style={{ marginTop: 8 }}>
              <Text type="secondary">支持多文件上传，无文件大小限制</Text>
            </div>
          </Col>
          <Col span={12}>
            <Select
              value={currentPath}
              onChange={setCurrentPath}
              style={{ width: '100%' }}
              placeholder="上传目标文件夹"
            >
              <Option value="/">/ (根目录)</Option>
              {folders.slice().sort((a, b) => a.path.localeCompare(b.path)).map(f => (
                <Option key={f.path} value={f.path}>{f.path}</Option>
              ))}
            </Select>
          </Col>
          <Col span={4}>
            <Button
              type="primary"
              onClick={handleUpload}
              loading={uploading}
              disabled={fileList.length === 0}
              block
            >
              {uploading ? '上传中' : '开始上传'}
            </Button>
          </Col>
        </Row>
        {uploading && (
          <div style={{ marginTop: 16 }}>
            <Progress percent={uploadProgress} status="active" />
          </div>
        )}
      </Card>

      <Card
        className="unstructured-data-card"
        title={
          <Space wrap>
            <Text strong>文件列表</Text>
            {currentPath !== '/' && (
              <Button size="small" icon={<ArrowLeftOutlined />} onClick={handleGoBack}>
                返回上级
              </Button>
            )}
          </Space>
        }
        style={{ marginTop: 8 }}
        extra={
          <Space wrap>
            {selectedRowKeys.length > 0 && (
              <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
                批量删除 ({selectedRowKeys.length})
              </Button>
            )}
            <Button icon={<FolderAddOutlined />} onClick={() => { setNewFolderName(''); setFolderModalVisible(true); }}>
              新建文件夹
            </Button>
            <Tooltip title="将已上传的文件通过AI大模型自动转换为标准Markdown格式">
            <Button icon={<SwapOutlined />} onClick={() => openConvertModal('standard')}>
              文件自动转标准Markdown
            </Button>
          </Tooltip>
            <Tooltip title="将PDF文件通过OCR/多模态模型识别并转换为Word文档">
            <Button icon={<FileWordOutlined />} onClick={() => openPdfToWordModal()}>
              PDF转Word
            </Button>
          </Tooltip>
            <Tooltip title="将已上传的文件通过AI大模型自动提取本体对象并转换为Markdown格式">
            <Button icon={<RobotOutlined />} onClick={() => openConvertModal('ontology')}>
              文件自动转本体对象Markdown
            </Button>
          </Tooltip>
            <Tooltip title="基于参考模板和参考样例，将Markdown文件转换为图本体Markdown格式">
            <Button icon={<ExperimentOutlined />} onClick={() => openConvertModal('onto_template')}>
              MD转图本体MD
            </Button>
          </Tooltip>
            <Tooltip title="基于本体模型Markdown文件，自动生成PostgreSQL建表SQL语句">
            <Button icon={<DatabaseOutlined />} onClick={() => openConvertModal('onto_sql')}>
              本体MD转表SQL
            </Button>
          </Tooltip>
          </Space>
        }
      >
        <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
          <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 4 }}>
            <Breadcrumb
              items={[
                { title: <span><HomeOutlined /> 根目录</span>, onClick: () => setCurrentPath('/') },
                ...breadcrumbItems.slice(1).map(item => ({
                  title: <span style={item.path === currentPath ? { fontWeight: 600 } : {}}>{item.name}</span>,
                  onClick: () => setCurrentPath(item.path),
                })),
              ]}
            />
            <Text type="secondary" style={{ marginLeft: 12, fontSize: 12 }}>
              当前路径: {currentPath}
            </Text>
          </div>
          <Input.Search
            placeholder="搜索文件/文件夹..."
            allowClear
            size="small"
            style={{ width: 240 }}
            value={fileSearch}
            onChange={(e) => setFileSearch(e.target.value)}
            onSearch={(v) => setFileSearch(v)}
          />
        </div>
        {downloadingFile && (
          <div style={{ marginBottom: 12, padding: '8px 12px', background: '#f6f8fa', borderRadius: 6, border: '1px solid #e8e8e8' }}>
            <Space direction="vertical" style={{ width: '100%' }} size={4}>
              <Text type="secondary" style={{ fontSize: 12 }}>
                正在下载: {downloadingFile.name}
              </Text>
              <Progress percent={downloadingFile.progress} status="active" size="small" />
            </Space>
          </div>
        )}
        <Table<TableRecord>
          columns={columns}
          dataSource={filteredTableData}
          rowKey={(record) => `${record._type}_${record.data.id}`}
          loading={loading}
          rowSelection={{
            selectedRowKeys,
            onChange: setSelectedRowKeys,
          }}
          pagination={{
            defaultPageSize: 10,
            showTotal: (total) => `共 ${total} 条`,
            showSizeChanger: true,
            pageSizeOptions: ['10', '20', '50', '100'],
          }}
        />
      </Card>

      <Modal
        open={previewVisible}
        title={previewTitle}
        footer={null}
        onCancel={() => { setPreviewVisible(false); if (previewUrl) URL.revokeObjectURL(previewUrl); setPreviewHtml(''); setPreviewNotebookData(null); setPreviewChatMessages(null); }}
        width="80%"
        style={{ top: 20 }}
      >
        {previewLoading ? (
          <div style={{ textAlign: 'center', padding: 40 }}>
            <Spin size="large" tip="加载中..." />
          </div>
        ) : previewNotebookData ? (
          renderNotebookPreview()
        ) : previewChatMessages ? (
          renderChatPreview()
        ) : previewUrl ? (
          <div style={{ textAlign: 'center' }}>
            {previewUrl.startsWith('blob:') && /\.pdf$/i.test(previewTitle) ? (
              <embed src={previewUrl} type="application/pdf" width="100%" height="600px" />
            ) : (
              <img src={previewUrl} alt={previewTitle} style={{ maxWidth: '100%' }} />
            )}
          </div>
        ) : previewHtml ? (
          <div style={{ maxHeight: '60vh', overflow: 'auto', padding: '8px 16px' }}>
            <div
              className="preview-html-content"
              dangerouslySetInnerHTML={{ __html: previewHtml }}
            />
            <style>{`
              .preview-html-content table { border-collapse: collapse; width: 100%; margin: 12px 0; }
              .preview-html-content th, .preview-html-content td { border: 1px solid #d9d9d9; padding: 8px 12px; text-align: left; }
              .preview-html-content th { background: #fafafa; font-weight: 600; }
              .preview-html-content tr:nth-child(even) { background: #fafafa; }
            `}</style>
          </div>
        ) : previewContent ? (
          (() => {
            // 判断是否为 Excel/CSV JSON 数据
            try {
              const parsed = JSON.parse(previewContent);
              if (Array.isArray(parsed) && parsed.length > 0 && Array.isArray(parsed[0])) {
                // 第一行作为表头，其余行作为数据
                const headerRow = parsed[0];
                const dataRows = parsed.slice(1);
                return (
                  <div style={{ maxHeight: '60vh', overflow: 'auto' }}>
                    <Table
                      dataSource={dataRows.map((row: string[], idx) => ({ key: idx, ...Object.fromEntries(row.map((cell, i) => [`col_${i}`, cell])) }))}
                      columns={headerRow.map((cell: string, i) => ({ title: cell || `列 ${i + 1}`, dataIndex: `col_${i}`, key: `col_${i}`, ellipsis: true }))}
                      pagination={{ defaultPageSize: 20 }}
                      size="small"
                      bordered
                      scroll={{ x: 'max-content' }}
                    />
                  </div>
                );
              }
            } catch { /* 不是 JSON，当纯文本处理 */ }

            // Markdown 渲染
            if (/\.md$/i.test(previewTitle)) {
              return (
                <div style={{ maxHeight: '60vh', overflow: 'auto', padding: '16px 24px' }}>
                  <div className="markdown-preview">
                    <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw]}>{previewContent}</ReactMarkdown>
                  </div>
                  <style>{`
                    .markdown-preview { font-size: 14px; line-height: 1.8; color: #333; }
                    .markdown-preview h1 { font-size: 24px; font-weight: 700; border-bottom: 1px solid #e8e8e8; padding-bottom: 8px; margin: 24px 0 16px; }
                    .markdown-preview h2 { font-size: 20px; font-weight: 600; border-bottom: 1px solid #f0f0f0; padding-bottom: 6px; margin: 20px 0 12px; }
                    .markdown-preview h3 { font-size: 16px; font-weight: 600; margin: 16px 0 8px; }
                    .markdown-preview p { margin: 8px 0; }
                    .markdown-preview ul, .markdown-preview ol { padding-left: 24px; margin: 8px 0; }
                    .markdown-preview li { margin: 4px 0; }
                    .markdown-preview code { background: #f5f5f5; padding: 2px 6px; border-radius: 3px; font-size: 13px; color: #c7254e; }
                    .markdown-preview pre { background: #f5f5f5; padding: 16px; border-radius: 6px; overflow-x: auto; }
                    .markdown-preview pre code { background: none; color: inherit; padding: 0; }
                    .markdown-preview blockquote { border-left: 4px solid #d9d9d9; padding: 8px 16px; margin: 8px 0; color: #666; background: #fafafa; border-radius: 0 4px 4px 0; }
                    .markdown-preview table { border-collapse: collapse; width: 100%; margin: 12px 0; }
                    .markdown-preview th, .markdown-preview td { border: 1px solid #e8e8e8; padding: 8px 12px; text-align: left; }
                    .markdown-preview th { background: #fafafa; font-weight: 600; }
                    .markdown-preview a { color: #1890ff; }
                    .markdown-preview img { max-width: 100%; border-radius: 4px; }
                    .markdown-preview hr { border: none; border-top: 1px solid #e8e8e8; margin: 16px 0; }
                  `}</style>
                </div>
              );
            }

            // CSV/文本
            return (
              <div style={{ maxHeight: '60vh', overflow: 'auto' }}>
                <pre style={{
                  background: '#f5f5f5', padding: 16, borderRadius: 6,
                  fontSize: 13, lineHeight: 1.6, whiteSpace: 'pre-wrap', wordBreak: 'break-all',
                }}>
                  {previewContent}
                </pre>
              </div>
            );
          })()
        ) : null}
      </Modal>

      {/* 文件转 Markdown 对话框（标准/本体/MD转图本体MD/本体MD转表SQL） */}
      <Modal
        open={convertModalVisible}
        title={
          <Space>
            {convertMode === 'onto_template' ? <ExperimentOutlined /> : convertMode === 'onto_sql' ? <DatabaseOutlined /> : <RobotOutlined />}
            <span>{convertMode === 'onto_template' ? 'MD转图本体MD' : convertMode === 'ontology' ? '文件自动转本体对象Markdown' : convertMode === 'onto_sql' ? '本体MD转表SQL' : '文件自动转标准Markdown'}</span>
          </Space>
        }
        width="70%"
        style={{ top: 20 }}
        footer={null}
        onCancel={() => {
          if (convertPhase === 'converting') {
            Modal.confirm({
              title: '转换进行中',
              content: '转换正在进行，确定要关闭吗？',
              okText: '确定关闭',
              cancelText: '继续转换',
              onOk: () => {
                handlePauseConvert();
                setConvertModalVisible(false);
              },
            });
          } else {
            setConvertModalVisible(false);
          }
        }}
        destroyOnClose
      >
        <Space direction="vertical" style={{ width: '100%' }} size="middle">
          {/* 配置区域 */}
          <Card size="small" title="转换配置">
            <Row gutter={16}>
              <Col span={12}>
                <Text strong>选择源文件 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <TreeSelect
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder={convertMode === 'onto_template' || convertMode === 'onto_sql' ? '选择Markdown源文件（含所有子文件夹，可多选）' : '选择已上传的文件（含所有子文件夹，可多选）'}
                  value={convertFileIds.length > 0 ? convertFileIds : undefined}
                  onChange={(value) => setConvertFileIds(Array.isArray(value) ? value : (value ? [value] : []))}
                  showSearch
                  treeNodeFilterProp="title"
                  disabled={convertPhase === 'converting'}
                  treeData={convertSourceTreeData}
                  multiple
                  treeCheckable
                  showCheckedStrategy={TreeSelect.SHOW_CHILD}
                  listHeight={400}
                  treeDefaultExpandAll
                />
              </Col>
              <Col span={12}>
                <Text strong>选择转换模型 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <Select
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder="选择用于转换的 AI 模型"
                  value={convertModelKey || undefined}
                  onChange={setConvertModelKey}
                  disabled={convertPhase === 'converting'}
                  allowClear
                  showSearch
                  optionFilterProp="label"
                  options={activeProviders.flatMap(p =>
                    (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                      value: `${p.id}::${m.modelId}`,
                      label: `${m.name} · ${p.name}`,
                    })),
                  )}
                />
              </Col>
            </Row>

            {/* MD转图本体MD - 参考模板和参考样例 */}
            {convertMode === 'onto_template' && (
              <Row gutter={16} style={{ marginTop: 12 }}>
                <Col span={12}>
                  <Text strong>参考模板 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                  <TreeSelect
                    style={{ width: '100%', marginTop: 4 }}
                    placeholder="选择参考模板文件"
                    value={refTemplateFileId || undefined}
                    onChange={setRefTemplateFileId}
                    showSearch
                    treeNodeFilterProp="title"
                    disabled={convertPhase === 'converting'}
                    treeData={mdRefTreeData}
                    allowClear
                    listHeight={400}
                    treeDefaultExpandAll
                  />
                </Col>
                <Col span={12}>
                  <Text strong>参考样例 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                  <TreeSelect
                    style={{ width: '100%', marginTop: 4 }}
                    placeholder="选择参考样例文件"
                    value={refExampleFileId || undefined}
                    onChange={setRefExampleFileId}
                    showSearch
                    treeNodeFilterProp="title"
                    disabled={convertPhase === 'converting'}
                    treeData={mdRefTreeData}
                    allowClear
                    listHeight={400}
                    treeDefaultExpandAll
                  />
                </Col>
              </Row>
            )}

            {/* 提示词编辑 */}
            <div style={{ marginTop: 12 }}>
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <Text strong>系统提示词 (System Prompt)</Text>
                <Button type="link" size="small" onClick={() => setShowPromptEditor(!showPromptEditor)} disabled={convertPhase === 'converting'}>
                  {showPromptEditor ? '收起' : '展开编辑'}
                </Button>
              </div>
              {showPromptEditor ? (
                <Input.TextArea
                  style={{ marginTop: 4 }}
                  rows={4}
                  value={convertSystemPrompt}
                  onChange={e => setConvertSystemPrompt(e.target.value)}
                  disabled={convertPhase === 'converting'}
                  placeholder="输入自定义系统提示词"
                />
              ) : (
                <div
                  style={{
                    marginTop: 4, padding: '8px 12px', background: '#fff',
                    border: '1px solid #d9d9d9', borderRadius: 6, color: '#666',
                    fontSize: 13, cursor: 'pointer', whiteSpace: 'nowrap',
                    overflow: 'hidden', textOverflow: 'ellipsis',
                  }}
                  onClick={() => setShowPromptEditor(true)}
                >
                  {convertSystemPrompt || '点击展开编辑提示词'}
                </div>
              )}
              {showPromptEditor && (
                <Button size="small" style={{ marginTop: 4 }} onClick={async () => {
                  setConvertSystemPrompt('');
                  try {
                    const defaultPrompt = await fetchDefaultFileToMarkdownPrompt(convertMode);
                    if (defaultPrompt) setConvertSystemPrompt(defaultPrompt);
                  } catch { /* 留空，后端按 mode 兜底 */ }
                }} disabled={convertPhase === 'converting'}>
                  恢复默认
                </Button>
              )}
            </div>

            {/* 操作按钮 */}
            <div style={{ marginTop: 12, display: 'flex', gap: 8 }}>
              {convertPhase === 'config' && (
                <Button type="primary" icon={<PlayCircleOutlined />} onClick={handleStartConvert} disabled={convertFileIds.length === 0 || !convertModelKey}>
                  开始转换
                </Button>
              )}
              {convertPhase === 'converting' && (
                <Button icon={<PauseCircleOutlined />} onClick={handlePauseConvert}>
                  暂停
                </Button>
              )}
              {convertPhase === 'paused' && (
                <Button type="primary" icon={<PlayCircleOutlined />} onClick={handleRetryConvert}>
                  重新开始
                </Button>
              )}
            </div>
          </Card>

          {/* 初始提示 */}
          {convertPhase === 'config' && (
            <Alert type="info" showIcon message={convertMode === 'onto_template'
              ? '请选择源Markdown文件、参考模板、参考样例和AI模型，点击「开始转换」。系统将基于参考模板和样例的格式，将源文件转换为图本体Markdown格式。'
              : convertMode === 'ontology'
              ? '请选择一个或多个源文件（可多选，文件格式不限）和AI转换模型，点击「开始转换」按钮。多个文件的内容将合并后一次性给大模型处理。'
              : convertMode === 'onto_sql'
              ? '请选择本体模型Markdown文件和AI转换模型，点击「开始转换」按钮。系统将基于本体模型自动生成PostgreSQL建表SQL语句。'
              : '请选择一个或多个源文件（可多选，文件格式不限）和AI转换模型，点击「开始转换」按钮。多个文件的内容将合并后一次性给大模型处理。'}
            />
          )}

          {/* 流式输出区域 */}
          {(convertPhase === 'converting' || convertPhase === 'done' || convertPhase === 'paused') && (
            <div>
              <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <Text strong>转换结果</Text>
                {convertPhase === 'done' && (
                  <Tag color="success" style={{ fontSize: 12 }}>转换完成 ({convertStreamContent.length} 字符)</Tag>
                )}
                {convertPhase === 'paused' && (
                  <Tag color="warning" style={{ fontSize: 12 }}>已暂停</Tag>
                )}
                {convertPhase === 'converting' && (
                  <Tag color="processing" style={{ fontSize: 12 }}>转换中...</Tag>
                )}
              </div>
              {convertPhase === 'done' ? (
                convertMode === 'onto_sql' ? (
                  <pre style={{ background: '#f5f5f5', padding: '16px 24px', border: '1px solid #e8e8e8', borderRadius: 8, maxHeight: '50vh', overflow: 'auto', fontFamily: 'Consolas, Monaco, "Courier New", monospace', fontSize: 13, lineHeight: 1.7, whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0 }}>
                    {convertStreamContent}
                  </pre>
                ) : (
                  <div style={{ maxHeight: '50vh', overflow: 'auto', padding: '16px 24px', border: '1px solid #e8e8e8', borderRadius: 8 }}>
                    <div className="markdown-preview">
                      <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw]}>{convertStreamContent}</ReactMarkdown>
                    </div>
                    <style>{`
                      .markdown-preview { font-size: 14px; line-height: 1.8; color: #333; }
                      .markdown-preview h1 { font-size: 24px; font-weight: 700; border-bottom: 1px solid #e8e8e8; padding-bottom: 8px; margin: 24px 0 16px; }
                      .markdown-preview h2 { font-size: 20px; font-weight: 600; border-bottom: 1px solid #f0f0f0; padding-bottom: 6px; margin: 20px 0 12px; }
                      .markdown-preview h3 { font-size: 16px; font-weight: 600; margin: 16px 0 8px; }
                      .markdown-preview p { margin: 8px 0; }
                      .markdown-preview ul, .markdown-preview ol { padding-left: 24px; margin: 8px 0; }
                      .markdown-preview li { margin: 4px 0; }
                      .markdown-preview code { background: #f5f5f5; padding: 2px 6px; border-radius: 3px; font-size: 13px; color: #c7254e; }
                      .markdown-preview pre { background: #f5f5f5; padding: 16px; border-radius: 6px; overflow-x: auto; }
                      .markdown-preview pre code { background: none; color: inherit; padding: 0; }
                      .markdown-preview blockquote { border-left: 4px solid #d9d9d9; padding: 8px 16px; margin: 8px 0; color: #666; background: #fafafa; border-radius: 0 4px 4px 0; }
                      .markdown-preview table { border-collapse: collapse; width: 100%; margin: 12px 0; }
                      .markdown-preview th, .markdown-preview td { border: 1px solid #e8e8e8; padding: 8px 12px; text-align: left; }
                      .markdown-preview th { background: #fafafa; font-weight: 600; }
                      .markdown-preview a { color: #1890ff; }
                      .markdown-preview hr { border: none; border-top: 1px solid #e8e8e8; margin: 16px 0; }
                    `}</style>
                  </div>
                )
              ) : (
                <div style={{
                  background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 8,
                  fontSize: 13, lineHeight: 1.7, maxHeight: '50vh', overflow: 'auto',
                  fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                  whiteSpace: 'pre-wrap', wordBreak: 'break-all',
                }}>
                  {convertStreamContent || <span style={{ color: '#888' }}>等待 AI 模型响应...</span>}
                  {convertPhase === 'converting' && <span style={{ borderRight: '2px solid #1677ff', marginLeft: 2 }}>&nbsp;</span>}
                  <div ref={convertStreamEndRef} />
                </div>
              )}
              {convertPhase === 'done' && (
                <div style={{ marginTop: 12, display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
                  <Button type="primary" icon={<SaveOutlined />} onClick={handleSaveConvertResult} loading={convertSaving}>
                    {convertMode === 'onto_sql' ? '保存SQL文件' : '保存Markdown文件'}
                  </Button>
                  <Button icon={<CloseOutlined />} onClick={() => setConvertModalVisible(false)}>
                    关闭
                  </Button>
                </div>
              )}
            </div>
          )}
        </Space>
      </Modal>

      {/* PDF 转 Word 对话框 */}
      <Modal
        open={pdfWordModalVisible}
        title={
          <Space>
            <FileWordOutlined style={{ color: '#eb2f96' }} />
            <span>PDF转Word</span>
          </Space>
        }
        width="70%"
        style={{ top: 20 }}
        footer={null}
        onCancel={() => {
          if (pdfWordPhase === 'converting') {
            Modal.confirm({
              title: '转换进行中',
              content: '转换正在进行，确定要关闭吗？',
              okText: '确定关闭',
              cancelText: '继续转换',
              onOk: () => {
                handlePausePdfToWord();
                setPdfWordModalVisible(false);
              },
            });
          } else {
            setPdfWordModalVisible(false);
          }
        }}
        destroyOnClose
      >
        <Space direction="vertical" style={{ width: '100%' }} size="middle">
          {/* 配置区域 */}
          <Card size="small" title="转换配置">
            <Row gutter={16}>
              <Col span={8}>
                <Text strong>选择PDF文件 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <TreeSelect
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder="选择已上传的PDF文件（可多选）"
                  value={pdfWordFileIds.length > 0 ? pdfWordFileIds : undefined}
                  onChange={(value) => setPdfWordFileIds(Array.isArray(value) ? value : (value ? [value] : []))}
                  showSearch
                  treeNodeFilterProp="title"
                  disabled={pdfWordPhase === 'converting'}
                  treeData={pdfTreeData}
                  multiple
                  treeCheckable
                  showCheckedStrategy={TreeSelect.SHOW_CHILD}
                  listHeight={400}
                  treeDefaultExpandAll
                />
              </Col>
              <Col span={8}>
                <Text strong>
                  选择OCR/多模态模型
                  {pdfWordOcrMode !== 'text_only' && <span style={{ color: '#ff4d4f' }}> *</span>}
                  {pdfWordOcrMode === 'text_only' && <span style={{ color: '#999', fontSize: 12 }}> (可选)</span>}
                </Text>
                <Select
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder={pdfWordOcrMode === 'text_only' ? '文本提取模式无需选择模型' : '选择用于识别扫描件的视觉模型'}
                  value={pdfWordModelKey || undefined}
                  onChange={setPdfWordModelKey}
                  disabled={pdfWordPhase === 'converting' || pdfWordOcrMode === 'text_only'}
                  allowClear
                  showSearch
                  optionFilterProp="label"
                  options={activeProviders.flatMap(p =>
                    (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                      value: `${p.id}::${m.modelId}`,
                      label: `${m.name} · ${p.name}`,
                    })),
                  )}
                />
              </Col>
              <Col span={8}>
                <Text strong>识别方式</Text>
                <Select
                  style={{ width: '100%', marginTop: 4 }}
                  value={pdfWordOcrMode}
                  onChange={setPdfWordOcrMode}
                  disabled={pdfWordPhase === 'converting'}
                >
                  <Option value="force_ocr">模型识别（每页渲染为图片给AI识别）</Option>
                  <Option value="text_only">仅文本提取（不用模型，PDFBox直接提取）</Option>
                </Select>
              </Col>
            </Row>

            {/* 操作按钮 */}
            <div style={{ marginTop: 12, display: 'flex', gap: 8 }}>
              {pdfWordPhase === 'config' && (
                <Button type="primary" icon={<PlayCircleOutlined />} onClick={handleStartPdfToWord} disabled={pdfWordFileIds.length === 0 || (pdfWordOcrMode !== 'text_only' && !pdfWordModelKey)}>
                  开始转换
                </Button>
              )}
              {pdfWordPhase === 'converting' && (
                <Button icon={<PauseCircleOutlined />} onClick={handlePausePdfToWord}>
                  暂停
                </Button>
              )}
              {pdfWordPhase === 'paused' && (
                <Button type="primary" icon={<PlayCircleOutlined />} onClick={handleRetryPdfToWord}>
                  重新开始
                </Button>
              )}
            </div>
          </Card>

          {/* 初始提示 */}
          {pdfWordPhase === 'config' && (
            <Alert type="info" showIcon
              message="请选择PDF文件和识别模式，点击「开始转换」。模型识别模式需要选择OCR/多模态模型，系统将逐页渲染为图片交AI识别；仅文本提取模式无需模型，直接用PDFBox提取文本（适合标准编码的PDF，CJK字体的扫描件PDF建议使用模型识别）。"
            />
          )}

          {/* 进度条 */}
          {(pdfWordPhase === 'converting' || pdfWordPhase === 'done') && pdfWordTotalPages > 0 && (
            <div style={{ marginBottom: 4 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 4 }}>
                <Text type="secondary">
                  {pdfWordPhase === 'converting'
                    ? `${pdfWordOcrStatus || '正在处理...'} (第${pdfWordPage}/${pdfWordTotalPages}页)`
                    : `处理完成，共 ${pdfWordTotalPages} 页`}
                </Text>
                <Text type="secondary">{pdfWordProgress}%</Text>
              </div>
              <Progress percent={pdfWordProgress} status={pdfWordPhase === 'done' ? 'success' : 'active'} />
            </div>
          )}

          {/* 流式输出区域 */}
          {(pdfWordPhase === 'converting' || pdfWordPhase === 'done' || pdfWordPhase === 'paused') && (
            <div>
              <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <Text strong>识别预览</Text>
                {pdfWordPhase === 'done' && (
                  <Tag color="success" style={{ fontSize: 12 }}>识别完成 ({pdfWordStreamContent.length} 字符)</Tag>
                )}
                {pdfWordPhase === 'paused' && (
                  <Tag color="warning" style={{ fontSize: 12 }}>已暂停</Tag>
                )}
                {pdfWordPhase === 'converting' && (
                  <Tag color="processing" style={{ fontSize: 12 }}>识别中...</Tag>
                )}
              </div>
              <div style={{
                background: pdfWordPhase === 'converting' ? '#1e1e1e' : '#f5f5f5',
                color: pdfWordPhase === 'converting' ? '#d4d4d4' : '#333',
                padding: 16, borderRadius: 8,
                fontSize: 13, lineHeight: 1.7, maxHeight: '45vh', overflow: 'auto',
                fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                whiteSpace: 'pre-wrap', wordBreak: 'break-all',
                border: pdfWordPhase !== 'converting' ? '1px solid #e8e8e8' : undefined,
              }}>
                {pdfWordStreamContent || <span style={{ color: '#888' }}>等待识别结果...</span>}
                {pdfWordPhase === 'converting' && <span style={{ borderRight: '2px solid #1677ff', marginLeft: 2 }}>&nbsp;</span>}
                <div ref={pdfWordStreamEndRef} />
              </div>
              {pdfWordPhase === 'done' && (
                <div style={{ marginTop: 12, display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
                  <Button type="primary" icon={<SaveOutlined />} onClick={handleGenerateWord} loading={pdfWordGenerating}>
                    生成Word并保存到当前目录
                  </Button>
                  <Button icon={<CloseOutlined />} onClick={() => setPdfWordModalVisible(false)}>
                    关闭
                  </Button>
                </div>
              )}
            </div>
          )}
        </Space>
      </Modal>

      {/* 新建文件夹对话框 */}
      <Modal
        open={folderModalVisible}
        title="新建文件夹"
        okText="确定"
        cancelText="取消"
        onOk={handleCreateFolder}
        onCancel={() => { setFolderModalVisible(false); setNewFolderName(''); }}
        destroyOnClose
      >
        <Input
          placeholder="请输入文件夹名称"
          value={newFolderName}
          onChange={e => setNewFolderName(e.target.value)}
          onPressEnter={handleCreateFolder}
          prefix={<FolderOutlined />}
          autoFocus
        />
      </Modal>

      {/* 重命名对话框（统一处理文件和文件夹） */}
      <Modal
        open={renameModalVisible}
        title={renameType === 'folder' ? '重命名文件夹' : '重命名文件'}
        okText="确定"
        cancelText="取消"
        onOk={handleRename}
        onCancel={() => { setRenameModalVisible(false); setRenameTarget(null); setRenameNewName(''); }}
        destroyOnClose
      >
        <Input
          placeholder={renameType === 'folder' ? '请输入新的文件夹名称' : '请输入新的文件名称'}
          value={renameNewName}
          onChange={e => setRenameNewName(e.target.value)}
          onPressEnter={handleRename}
          prefix={renameType === 'folder' ? <FolderOutlined /> : <FileOutlined />}
          autoFocus
        />
      </Modal>

      {/* 在线编辑对话框 */}
      <Modal
        open={editModalVisible}
        title={
          <Space>
            <FileTextOutlined />
            <span>在线编辑 - {editFile?.originalFilename}</span>
          </Space>
        }
        width="90%"
        style={{ top: 20 }}
        footer={
          <Space>
            <Button onClick={() => {
              if (editContent !== editOriginalContentRef.current) {
                Modal.confirm({
                  title: '确认关闭',
                  content: '您有未保存的修改，确定要关闭吗？',
                  okText: '确定关闭',
                  cancelText: '继续编辑',
                  onOk: () => {
                    setEditModalVisible(false);
                    setEditFile(null);
                    setEditContent('');
                    editOriginalContentRef.current = '';
                  },
                });
              } else {
                setEditModalVisible(false);
                setEditFile(null);
                setEditContent('');
                editOriginalContentRef.current = '';
              }
            }}>
              取消
            </Button>
            <Button type="primary" icon={<SaveOutlined />} onClick={handleSaveEdit} loading={editSaving}>
              保存
            </Button>
          </Space>
        }
        onCancel={() => {
          setEditModalVisible(false);
          setEditFile(null);
          setEditContent('');
          editOriginalContentRef.current = '';
        }}
        destroyOnClose
      >
        {editLoading ? (
          <div style={{ textAlign: 'center', padding: 40 }}>
            <Spin size="large" tip="加载文件内容..." />
          </div>
        ) : (
          <div style={{ border: '1px solid #d9d9d9', borderRadius: 6, overflow: 'hidden' }}>
            <AceEditor
              mode={getAceMode(editFile?.originalFilename || '')}
              theme="github"
              name="file-editor"
              value={editContent}
              onChange={setEditContent}
              width="100%"
              height="65vh"
              fontSize={14}
              showPrintMargin={false}
              showGutter={true}
              highlightActiveLine={true}
              setOptions={{
                showLineNumbers: true,
                tabSize: 2,
                useWorker: false,
              }}
            />
          </div>
        )}
      </Modal>
    </div>
  );
};

export default UnstructuredDataPage;