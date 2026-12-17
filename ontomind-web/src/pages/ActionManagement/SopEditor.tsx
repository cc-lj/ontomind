/**
 * Action 编辑页（SOP + Skill 双视图）
 *
 * 导航流程：业务需求 → LLM生成SOP → 专家审核 → LLM生成Skill → 下载部署Agent
 *
 * 每个 Action 包含两个核心制品：
 * - 业务 SOP（WHEN/THEN 格式）
 * - Skill（SKILL.md 格式，生成后供 Agent 执行）
 *
 * 支持：
 * - Markdown 源码编辑 + 实时预览
 * - 流程图预览（Mermaid）
 * - LLM 流式生成 SOP + 流式生成 SKILL.md
 * - 模型选择器 + 系统提示词编辑
 */
import React, { useState, useEffect, useRef, useCallback } from 'react';
import {
  Layout, Button, Space, Typography, Input, message, Spin, Tabs,
  Tag, Tooltip, Segmented, Modal, Select, Col, Row, Table, Popconfirm,
  Form, Empty, Progress, Badge,
} from 'antd';
import {
  SaveOutlined, ThunderboltOutlined, DownloadOutlined,
  ArrowLeftOutlined, CodeOutlined,
  EyeOutlined, ReloadOutlined, RobotOutlined,
  CheckCircleOutlined, LoadingOutlined,
  FileTextOutlined, FileZipOutlined, DeleteOutlined,
  UploadOutlined, PlusOutlined, FolderOpenOutlined,
  EditOutlined, HistoryOutlined, MergeCellsOutlined,
} from '@ant-design/icons';
import { useParams, useNavigate, useSearchParams } from 'react-router-dom';
import ReactMarkdown from 'react-markdown';
import rehypeRaw from 'rehype-raw';
import {
  getSop, saveSopMarkdown, generateSkillFromSop, generateSopStream, generateSkillStream, getDefaultPrompt,
  saveSopRequirement, getRequirementVersions, getRequirementVersion, deleteRequirementVersion,
  getSopVersions, getSopVersion, deleteSopVersion, mergeSkillFromSop,
} from '@/api/sop';
import { saveSkillMarkdown, exportSkillPackage, getSkillVersions, getSkillVersion, deleteSkillVersion, getSkill,
  getSkillFiles, createSkillFile, uploadSkillFile, getSkillFile, renameSkillFile,
  deleteSkillFile, downloadSkillFile, getSkillFileVersions, getSkillFileVersion, deleteSkillFileVersion,
  updateSkillFileContent, getSkillVersionFiles,
} from '@/api/skill';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { getUsername, getToken } from '@/utils/auth';
import JSZip from 'jszip';
import SopFlowEditor from './flowEditors/SopFlowEditor';
import SkillFlowEditor from './flowEditors/SkillFlowEditor';
import type { SopDto, SopRequirementVersionDto, SopVersionDto } from '@/api/sop';
import type { SkillVersionDto, SkillFileDto, SkillFileVersionDto, SkillVersionFileDto } from '@/api/skill';
import type { ModelProvider } from '@/types';

const { Title, Text } = Typography;
const { TextArea } = Input;

type EditMode = 'markdown' | 'flow';
type SkillEditMode = 'files' | 'markdown' | 'flow';
type ConvertPhase = 'config' | 'streaming' | 'paused' | 'done';

const SopEditor: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();

  // 从 URL 读取当前 tab，默认 business-requirement
  const activeTab = searchParams.get('tab') || 'requirement';

  // 切换 tab 时同步到 URL
  const handleTabChange = (key: string) => {
    setSearchParams({ tab: key });
  };

  // SOP 数据
  const [sop, setSop] = useState<SopDto | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [savingReq, setSavingReq] = useState(false);
  const [savingReqNewVersion, setSavingReqNewVersion] = useState(true);
  const [savingSopNewVersion, setSavingSopNewVersion] = useState(true);
  const [savingSkillNewVersion, setSavingSkillNewVersion] = useState(true);
  const [savingSkill, setSavingSkill] = useState(false);
  // 保存锁 ref：ref 更新是同步的，能真正防止并发保存（state 更新是异步的，防不住双击）
  const savingSkillRef = useRef(false);
  const [markdownContent, setMarkdownContent] = useState('');
  // ref：绕过闭包过期，始终能读到 TextArea 最新值（与 genRequirementRef 同理）
  const markdownContentRef = useRef(markdownContent);
  markdownContentRef.current = markdownContent;
  const [editMode, setEditMode] = useState<EditMode>('markdown');

  // SOP 面板高度（可拖拽调整）
  const [sopPanelHeight, setSopPanelHeight] = useState(600);
  const sopPanelRef = useRef<HTMLDivElement>(null);
  const sopResizingRef = useRef(false);
  const sopStartYRef = useRef(0);
  const sopStartHeightRef = useRef(600);

  // SKILL.md
  const [skillMarkdown, setSkillMarkdown] = useState('');
  // ref：绕过闭包过期，始终能读到 skill TextArea 最新值
  const skillMarkdownRef = useRef(skillMarkdown);
  skillMarkdownRef.current = skillMarkdown;
  // 已保存的 SKILL.md 基准内容（列表接口不再返回正文，用此判断"已编辑未保存"）
  const savedSkillMarkdownRef = useRef('');
  const [skillId, setSkillId] = useState<string | null>(null);
  const [skillEditMode, setSkillEditMode] = useState<SkillEditMode>('files');

  // === 合流自演进技能 ===
  const [mergeModalOpen, setMergeModalOpen] = useState(false);
  const [mergeSkillName, setMergeSkillName] = useState('');
  const [mergeEvolvedContent, setMergeEvolvedContent] = useState('');
  const [merging, setMerging] = useState(false);
  const [mergeOwners, setMergeOwners] = useState<{ usernameKey: string; username: string; isSelf?: boolean; pending?: boolean }[]>([]);
  const [mergeOwnerKey, setMergeOwnerKey] = useState('');
  const [loadingMergeContent, setLoadingMergeContent] = useState(false);
  const [mergePendingCount, setMergePendingCount] = useState(0);

  // 模型选择
  const [providers, setProviders] = useState<ModelProvider[]>([]);
  const [genModelKey, setGenModelKey] = useState('');
  const [generateModelKey, setGenerateModelKey] = useState('');

  // 提示词
  const [genPrompt, setGenPrompt] = useState('');
  const [generatePrompt, setGeneratePrompt] = useState('');
  const [showGenPromptEditor, setShowGenPromptEditor] = useState(false);
  const [showGeneratePromptEditor, setShowGeneratePromptEditor] = useState(false);

  // LLM 生成状态
  const [genPhase, setGenPhase] = useState<ConvertPhase>('config');
  const [genStreamContent, setGenStreamContent] = useState('');

  // LLM 生成状态
  const [generatePhase, setGeneratePhase] = useState<ConvertPhase>('config');
  const [generateStreamContent, setGenerateStreamContent] = useState('');
  const [generateModalOpen, setGenerateModalOpen] = useState(false);

  const abortRef = useRef<AbortController | null>(null);
  const genContentRef = useRef('');
  const generateContentRef = useRef('');

  // 流式输出容器 DOM 引用，用于自动滚动
  const genOutputRef = useRef<HTMLDivElement>(null);
  const generateInlineOutputRef = useRef<HTMLDivElement>(null);
  const generateModalOutputRef = useRef<HTMLDivElement>(null);

  // SOP 面板拖拽调整高度
  const handleSopResizeStart = useCallback((e: React.MouseEvent) => {
    e.preventDefault();
    e.stopPropagation();
    sopResizingRef.current = true;
    sopStartYRef.current = e.clientY;
    sopStartHeightRef.current = sopPanelRef.current?.offsetHeight || sopPanelHeight;

    const handleMouseMove = (ev: MouseEvent) => {
      if (!sopResizingRef.current) return;
      const deltaY = ev.clientY - sopStartYRef.current;
      const newHeight = Math.max(300, sopStartHeightRef.current + deltaY);
      setSopPanelHeight(newHeight);
    };

    const handleMouseUp = () => {
      sopResizingRef.current = false;
      document.removeEventListener('mousemove', handleMouseMove);
      document.removeEventListener('mouseup', handleMouseUp);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };

    document.addEventListener('mousemove', handleMouseMove);
    document.addEventListener('mouseup', handleMouseUp);
    document.body.style.cursor = 'ns-resize';
    document.body.style.userSelect = 'none';
  }, [sopPanelHeight]);

  // 流式输出时自动滚动到底部（平滑跟随最新内容）
  useEffect(() => {
    if (genOutputRef.current) {
      genOutputRef.current.scrollTop = genOutputRef.current.scrollHeight;
    }
  }, [genStreamContent]);

  useEffect(() => {
    // inline 和 modal 区域共享 generateStreamContent 状态，同时滚动（只有可见的那个在 DOM 中）
    if (generateInlineOutputRef.current) {
      generateInlineOutputRef.current.scrollTop = generateInlineOutputRef.current.scrollHeight;
    }
    if (generateModalOutputRef.current) {
      generateModalOutputRef.current.scrollTop = generateModalOutputRef.current.scrollHeight;
    }
  }, [generateStreamContent]);

  // LLM 生成输入
  const [genRequirement, setGenRequirement] = useState('');
  // 使用 ref 始终跟踪 genRequirement 的最新值，避免闭包捕获过期状态
  const genRequirementRef = useRef(genRequirement);
  genRequirementRef.current = genRequirement;
  // 保存锁，防止保存过程中版本切换回调意外重置 genRequirement
  const savingReqRef = useRef(false);

  // 业务需求版本管理
  const [requirementVersions, setRequirementVersions] = useState<SopRequirementVersionDto[]>([]);
  const [selectedReqVersionId, setSelectedReqVersionId] = useState<string | null>(null);
  const [loadingReqVersions, setLoadingReqVersions] = useState(false);

  // SOP Markdown 版本管理
  const [sopVersions, setSopVersions] = useState<SopVersionDto[]>([]);
  const [selectedSopVersionId, setSelectedSopVersionId] = useState<string | null>(null);
  const [loadingSopVersions, setLoadingSopVersions] = useState(false);

  // Skill 版本管理
  const [skillVersions, setSkillVersions] = useState<SkillVersionDto[]>([]);
  const [selectedSkillVersionId, setSelectedSkillVersionId] = useState<string | null>(null);
  const [loadingSkillVersions, setLoadingSkillVersions] = useState(false);

  // === Skill 附属文件管理 ===
  const [skillFiles, setSkillFiles] = useState<SkillFileDto[]>([]);
  const [loadingSkillFiles, setLoadingSkillFiles] = useState(false);
  const [uploadProgress, setUploadProgress] = useState<number | null>(null); // 上传进度（null=空闲，0-100=上传中）
  const [selectedSkillFileId, setSelectedSkillFileId] = useState<string | null>(null); // 当前编辑的文件ID
  const [selectedSkillFileName, setSelectedSkillFileName] = useState('SKILL.md'); // 当前编辑的文件名

  // 新建/上传文件
  const [newFileModalOpen, setNewFileModalOpen] = useState(false);
  const [newFileName, setNewFileName] = useState('');
  const [newFileContent, setNewFileContent] = useState('');
  const [creatingFile, setCreatingFile] = useState(false);

  // 重命名
  const [renameModalOpen, setRenameModalOpen] = useState(false);
  const [renamingFileId, setRenamingFileId] = useState<string | null>(null);
  const [renameNewName, setRenameNewName] = useState('');
  const [renaming, setRenaming] = useState(false);

  // 文件版本管理
  const [fileVersionModalOpen, setFileVersionModalOpen] = useState(false);
  const [fileVersions, setFileVersions] = useState<SkillFileVersionDto[]>([]);
  const [loadingFileVersions, setLoadingFileVersions] = useState(false);
  const [selectedFileVersionId, setSelectedFileVersionId] = useState<string | null>(null);
  const [viewingFileVersionFileId, setViewingFileVersionFileId] = useState<string | null>(null);

  const fileInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    getProviderList()
      .then(list => {
        setProviders(Array.isArray(list) ? list : []);
        // 自动选择第一个活跃的非 embedding 模型
        if (list.length > 0) {
          const active = list.filter((p: ModelProvider) => p.status?.toUpperCase() === 'ACTIVE');
          const key = firstChatModelKey(active);
          if (key) {
            setGenModelKey(key);
            setGenerateModelKey(key);
          }
        }
      })
      .catch(() => {});
    getDefaultPrompt()
      .then(p => {
        setGenPrompt(p.sopGeneratePrompt || '');
        setGeneratePrompt(p.skillGeneratePrompt || '');
      })
      .catch(() => {});
  }, []);

  useEffect(() => {
    if (id) loadSop();
  }, [id]);

  // 当 skillId 变化时自动加载 Skill 版本列表和文件列表
  useEffect(() => {
    if (skillId) {
      loadSkillVersions();
      loadSkillFiles(skillId, skillMarkdown);
    }
  }, [skillId]);

  /** 从 markdown 中移除之前嵌入的业务需求块 */
  const stripRequirementBlock = (md: string): string => {
    if (!md) return md;
    // 匹配 "\n\n---\n\n## 📋 业务需求\n\n> ..." 及后续引用内容
    return md.replace(/\n\n---\n\n## 📋 业务需求\n\n(> .*\n?)+$/g, '').trimEnd();
  };

  const loadSop = async () => {
    setLoading(true);
    try {
      const data = await getSop(id!);
      setSop(data);
      markdownContentRef.current = stripRequirementBlock(data.markdownContent || '');
      setMarkdownContent(markdownContentRef.current);
      genRequirementRef.current = data.requirement || '';
      setGenRequirement(data.requirement || '');
      // 从 SOP 的 skillId 恢复 Skill 关联
      // 重置 Skill 相关的 UI 状态，防止不同 Action 间的状态泄漏
      console.log('[loadSop] 重置 selectedSkillVersionId 为 null, skillId=', data.skillId);
      setSelectedSkillVersionId(null);
      if (data.skillId) {
        setSkillId(data.skillId);
        loadSkillData(data.skillId);
      } else {
        setSkillId(null);
        skillMarkdownRef.current = '';
        setSkillMarkdown('');
        setSkillVersions([]);
        setSkillFiles([]);
        setSelectedSkillFileId(null);
        setSelectedSkillFileName('SKILL.md');
      }
      // 加载需求版本列表和SOP版本列表
      loadRequirementVersions();
      loadSopVersions();
    } catch {
      message.error('加载 SOP 失败');
    } finally {
      setLoading(false);
    }
  };

  /** 根据 skillId 加载 Skill 数据和文件列表 */
  const loadSkillData = async (sid: string) => {
    // 重置版本选择，确保保存按钮可用
    setSelectedSkillVersionId(null);
    try {
      const skill = await getSkill(sid);
      const content = skill.markdownContent || '';
      skillMarkdownRef.current = content;
      setSkillMarkdown(content);
      savedSkillMarkdownRef.current = content;
      loadSkillVersions(sid);
      // 传入 content 避免 loadSkillFiles 读到 setSkillMarkdown 前的旧 state
      loadSkillFiles(sid, content);
    } catch {
      // Skill 可能已被删除，清空状态
      skillMarkdownRef.current = '';
      setSkillMarkdown('');
      setSkillId(null);
      setSkillFiles([]);
      setSelectedSkillFileId(null);
      setSelectedSkillFileName('SKILL.md');
    }
  };

  const loadRequirementVersions = async () => {
    if (!id) return;
    setLoadingReqVersions(true);
    try {
      const versions = await getRequirementVersions(id);
      setRequirementVersions(Array.isArray(versions) ? versions : []);
    } catch {
      // 版本列表加载失败不影响主流程
    } finally {
      setLoadingReqVersions(false);
    }
  };

  const loadSopVersions = async () => {
    if (!id) return;
    setLoadingSopVersions(true);
    try {
      const versions = await getSopVersions(id);
      setSopVersions(Array.isArray(versions) ? versions : []);
    } catch {
      // ignore
    } finally {
      setLoadingSopVersions(false);
    }
  };

  const loadSkillVersions = async (overrideSkillId?: string) => {
    const targetSkillId = overrideSkillId || skillId;
    if (!targetSkillId) return;
    setLoadingSkillVersions(true);
    try {
      const versions = await getSkillVersions(targetSkillId);
      setSkillVersions(Array.isArray(versions) ? versions : []);
    } catch {
      // ignore
    } finally {
      setLoadingSkillVersions(false);
    }
  };

  // === Skill 附属文件管理函数 ===

  /** 加载 Skill 文件列表，兼容无 skillId 或空列表场景
   *  @param overrideSkillId 手动指定 skillId
   *  @param markdownContent  当前已知的 markdown 内容（避免依赖可能过期的 state 闭包）
   */
  const loadSkillFiles = async (overrideSkillId?: string, markdownContent?: string) => {
    const targetSkillId = overrideSkillId || skillId;
    if (!targetSkillId) {
      setSkillFiles([]);
      return;
    }
    // 使用传入参数优先，否则回退到 state（兼容非首次调用场景）
    const currentMarkdown = markdownContent !== undefined ? markdownContent : skillMarkdown;
    setLoadingSkillFiles(true);
    try {
      const files = await getSkillFiles(targetSkillId);
      const fileList = Array.isArray(files) ? files : [];
      // 兼容：如果文件列表为空但 markdown 有内容，自动创建 SKILL.md
      if (fileList.length === 0 && currentMarkdown?.trim()) {
        try {
          const created = await createSkillFile(targetSkillId, {
            fileName: 'SKILL.md',
            fileType: 'md',
            content: currentMarkdown,
          });
          fileList.push(created);
        } catch {
          // 创建失败不阻塞
        }
      }
      setSkillFiles(fileList);
      // 默认选中 SKILL.md
      if (!selectedSkillFileId && fileList.length > 0) {
        const skillMd = fileList.find(f => f.fileName === 'SKILL.md');
        if (skillMd) {
          setSelectedSkillFileId(skillMd.id);
          setSelectedSkillFileName('SKILL.md');
        }
      }
    } catch {
      setSkillFiles([]);
    } finally {
      setLoadingSkillFiles(false);
    }
  };

  /** 创建新文件 */
  const handleCreateFile = async () => {
    if (!skillId || !newFileName.trim()) {
      message.warning('请输入文件名');
      return;
    }
    setCreatingFile(true);
    try {
      const file = await createSkillFile(skillId, {
        fileName: newFileName.trim(),
        content: newFileContent,
      });
      message.success('文件已创建');
      setNewFileModalOpen(false);
      setNewFileName('');
      setNewFileContent('');
      await loadSkillFiles();
      // 自动选中新文件并切换到编辑视图
      setSelectedSkillFileId(file.id);
      setSelectedSkillFileName(file.fileName);
      setSkillMarkdown(file.content || '');
      setSkillEditMode('markdown');
    } catch {
      message.error('创建失败');
    } finally {
      setCreatingFile(false);
    }
  };

  /** 上传文件（带进度展示） */
  const handleUploadFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file || !skillId) return;
    setUploadProgress(0);
    try {
      await uploadSkillFile(skillId, file, (percent) => setUploadProgress(percent));
      message.success('文件已上传');
      await loadSkillFiles();
    } catch {
      message.error('上传失败');
    } finally {
      setUploadProgress(null);
      // reset input
      if (fileInputRef.current) fileInputRef.current.value = '';
    }
  };

  /** 删除文件 */
  const handleDeleteFile = async (fileId: string) => {
    if (!skillId) return;
    try {
      await deleteSkillFile(skillId, fileId);
      message.success('文件已删除');
      // 如果删除的是当前编辑的文件，切换到第一个其他文件
      if (selectedSkillFileId === fileId) {
        setSelectedSkillFileId(null);
        setSelectedSkillFileName('');
        setSkillMarkdown('');
      }
      await loadSkillFiles();
    } catch {
      message.error('删除失败');
    }
  };

  /** 打开重命名弹窗 */
  const handleOpenRename = (fileId: string, currentName: string) => {
    setRenamingFileId(fileId);
    setRenameNewName(currentName);
    setRenameModalOpen(true);
  };

  /** 确认重命名 */
  const handleConfirmRename = async () => {
    if (!skillId || !renamingFileId || !renameNewName.trim()) {
      message.warning('请输入新文件名');
      return;
    }
    setRenaming(true);
    try {
      const updated = await renameSkillFile(skillId, renamingFileId, renameNewName.trim());
      message.success('重命名成功');
      if (selectedSkillFileId === renamingFileId) {
        setSelectedSkillFileName(updated.fileName);
      }
      setRenameModalOpen(false);
      setRenamingFileId(null);
      await loadSkillFiles();
    } catch {
      message.error('重命名失败');
    } finally {
      setRenaming(false);
    }
  };

  /** 点击文件名 → 打开编辑 */
  const handleOpenFileEdit = async (file: SkillFileDto) => {
    // 二进制文件不进入文本编辑器（content 是 Base64），引导下载原始文件
    if (file.binary) {
      message.info('该文件为二进制文件，无法在线编辑，已开始下载');
      downloadSkillFile(file.skillId, file.id, file.fileName);
      return;
    }
    setSelectedSkillFileId(file.id);
    setSelectedSkillFileName(file.fileName);
    // 列表接口不返回正文，打开时按需拉取单个文件内容
    try {
      const full = await getSkillFile(file.skillId, file.id);
      skillMarkdownRef.current = full.content || '';
      setSkillMarkdown(full.content || '');
      if (file.fileName === 'SKILL.md') {
        savedSkillMarkdownRef.current = full.content || '';
      }
    } catch {
      message.error('加载文件内容失败');
    }
    setSkillEditMode('markdown');
  };

  /** 保存当前编辑的文件内容 */
  const handleSaveFileContent = async (createNewVersion: boolean) => {
    if (!skillId || !selectedSkillFileId) {
      // 如果没有选中的文件，回退到旧的保存逻辑
      handleSaveSkill(createNewVersion);
      return;
    }
    // 防重入：用 ref 同步锁，state 锁防不住双击（React state 更新是异步的）
    if (savingSkillRef.current) return;
    savingSkillRef.current = true;
    // 从 ref 读取最新值，绕过闭包过期（与 handleSave 一致）
    const contentToSave = skillMarkdownRef.current;
    // 保存到当前版本时，传递当前选中的 versionId；创建新版本时不传
    const targetVersionId = !createNewVersion && selectedSkillVersionId ? selectedSkillVersionId : null;
    // 创建新版本时清空版本选择；保存到当前版本时保持选中（用户停留在正在编辑的版本）
    if (createNewVersion && selectedSkillVersionId) {
      setSelectedSkillVersionId(null);
    }
    setSavingSkillNewVersion(createNewVersion);
    setSavingSkill(true);
    try {
      const username = getUsername() || '未知用户';
      if (selectedSkillFileName === 'SKILL.md') {
        // SKILL.md → 使用 saveSkillMarkdown，管理 SkillVersion（版本下拉框可见）
        const updatedSkill = await saveSkillMarkdown(
          skillId, contentToSave, '编辑保存', username, createNewVersion, targetVersionId,
        );
        // 同步更新编辑区内容（后端可能做了裁剪/清理等处理）
        if (updatedSkill?.markdownContent) {
          skillMarkdownRef.current = updatedSkill.markdownContent;
          setSkillMarkdown(updatedSkill.markdownContent);
          savedSkillMarkdownRef.current = updatedSkill.markdownContent;
        }
        // 同步更新本地 skill 关联
        if (sop?.skillId === skillId) {
          setSop(prev => prev ? { ...prev } : prev);
        }
        // 乐观更新版本列表，确保版本号标签立即显示正确
        if (createNewVersion) {
          const nextVer = (skillVersions[0]?.versionNumber || 0) + 1;
          setSkillVersions(prev => [{
            id: '',
            skillId: skillId!,
            versionNumber: nextVer,
            markdownSnapshot: contentToSave,
            changeDescription: '编辑保存',
            changedBy: username,
            createdAt: new Date().toISOString(),
          }, ...prev]);
        } else if (skillVersions.length > 0) {
          // 保存到当前版本：更新目标版本的快照内容
          const targetIdx = targetVersionId
            ? skillVersions.findIndex(v => v.id === targetVersionId)
            : 0;
          const updateIdx = targetIdx >= 0 ? targetIdx : 0;
          setSkillVersions(prev => prev.map((v, i) => (
            i === updateIdx ? { ...v, markdownSnapshot: contentToSave } : v
          )));
        }
      } else {
        // 非 SKILL.md 文件 → 使用 updateSkillFileContent，管理 SkillFileVersion
        const updated = await updateSkillFileContent(
          skillId, selectedSkillFileId, contentToSave, '编辑保存', username, createNewVersion, targetVersionId,
        );
        // 更新本地文件列表中的内容
        setSkillFiles(prev => prev.map(f => f.id === updated.id ? updated : f));
      }
      message.success(createNewVersion ? '已保存到新版本' : '已保存到当前版本');
      // 立即更新 skillFiles，避免 Skill 页签显示"已编辑未保存"
      // （非 SKILL.md 文件已在上面即时更新，这里处理 SKILL.md 和兜底刷新）
      if (selectedSkillFileName === 'SKILL.md') {
        setSkillFiles(prev => prev.map(f =>
          f.fileName === 'SKILL.md' ? { ...f, content: contentToSave } : f,
        ));
      }
      // 后台刷新获取真实数据（SKILL.md 刷新版本列表，所有文件刷新文件列表）
      if (selectedSkillFileName === 'SKILL.md') {
        loadSkillVersions(skillId!);
      }
      loadSkillFiles(skillId, contentToSave);
    } catch {
      message.error('保存失败');
    } finally {
      savingSkillRef.current = false;
      setSavingSkill(false);
    }
  };

  /** 打开文件版本管理弹窗 */
  const handleOpenFileVersions = async (fileId: string) => {
    if (!skillId) return;
    setViewingFileVersionFileId(fileId);
    setSelectedFileVersionId(null);
    setLoadingFileVersions(true);
    setFileVersionModalOpen(true);
    try {
      const versions = await getSkillFileVersions(skillId, fileId);
      setFileVersions(Array.isArray(versions) ? versions : []);
    } catch {
      setFileVersions([]);
    } finally {
      setLoadingFileVersions(false);
    }
  };

  /** 切换文件版本 */
  const handleFileVersionChange = async (versionId: string | null) => {
    if (!skillId || !viewingFileVersionFileId) return;
    if (!versionId) {
      setSelectedFileVersionId(null);
      // 恢复当前文件内容（列表接口不返回正文，按需拉取）
      try {
        const currentFile = await getSkillFile(skillId, viewingFileVersionFileId);
        skillMarkdownRef.current = currentFile.content || '';
        setSkillMarkdown(currentFile.content || '');
      } catch {
        message.error('加载文件内容失败');
      }
      setFileVersionModalOpen(false);
      return;
    }
    setSelectedFileVersionId(versionId);
    try {
      const version = await getSkillFileVersion(skillId, viewingFileVersionFileId, versionId);
      skillMarkdownRef.current = version.contentSnapshot || '';
      setSkillMarkdown(version.contentSnapshot || '');
      setSkillEditMode('markdown');
      setFileVersionModalOpen(false);
      message.info(`已切换到 v${version.versionNumber}`);
    } catch {
      message.error('加载版本内容失败');
    }
  };

  /** 删除文件版本 */
  const handleDeleteFileVersion = async (versionId: string) => {
    if (!skillId || !viewingFileVersionFileId) return;
    try {
      await deleteSkillFileVersion(skillId, viewingFileVersionFileId, versionId);
      message.success('版本已删除');
      // 刷新版本列表
      const versions = await getSkillFileVersions(skillId, viewingFileVersionFileId);
      setFileVersions(Array.isArray(versions) ? versions : []);
    } catch {
      message.error('删除版本失败');
    }
  };

  const handleSave = async (createNewVersion: boolean, content?: string) => {
    if (!id || !sop) return;
    // 优先使用传入的 content，否则从 ref 读取最新值（绕过闭包过期，与 handleSaveRequirement 一致）
    const md = content ?? markdownContentRef.current;
    // 保存到当前版本时，传递当前选中的 versionId；创建新版本时不传
    const targetVersionId = !createNewVersion && selectedSopVersionId ? selectedSopVersionId : null;
    // 创建新版本时切回当前版本；保存到当前版本时保持选中（用户停留在正在编辑的版本）
    if (createNewVersion && selectedSopVersionId) {
      setSelectedSopVersionId(null);
    }
    setSavingSopNewVersion(createNewVersion);
    setSaving(true);
    try {
      const username = getUsername() || '未知用户';
      const updatedSop = await saveSopMarkdown(id, md, '编辑器编辑', username, createNewVersion, targetVersionId);
      // 更新本地 SOP 状态，防止清除版本选择器后回退到旧内容
      if (updatedSop) {
        // 使用统一值更新 sop.markdownContent 和 markdownContent，避免两者不一致导致"已编辑未保存"
        const savedContent = updatedSop.markdownContent || md;
        setSop(prev => prev ? { ...prev, markdownContent: savedContent } : prev);
        if (createNewVersion) {
          // 保存到新版本时同步更新编辑区内容（后端可能做了裁剪等处理）
          markdownContentRef.current = savedContent;
          setMarkdownContent(savedContent);
        }
      }
      message.success(createNewVersion ? '已保存到新版本' : '已保存到当前版本');
      // 刷新版本列表，确保版本号标签立即显示正确：
      // - 保存到新版本：乐观插入新版本条目 + 后台刷新
      // - 保存到当前版本：乐观更新目标版本条目内容 + 后台刷新
      if (updatedSop) {
        if (createNewVersion) {
          const nextVer = (sopVersions[0]?.versionNumber || 0) + 1;
          setSopVersions(prev => [{
            id: '',
            sopId: id,
            versionNumber: nextVer,
            markdownSnapshot: updatedSop.markdownContent || '',
            changeDescription: '编辑器编辑',
            changedBy: username,
            createdAt: new Date().toISOString(),
          }, ...prev]);
        } else if (sopVersions.length > 0) {
          // 保存到当前版本：更新目标版本的快照内容（优先匹配 versionId，否则更新第一个即最新）
          const targetIdx = targetVersionId
            ? sopVersions.findIndex(v => v.id === targetVersionId)
            : 0;
          const updateIdx = targetIdx >= 0 ? targetIdx : 0;
          setSopVersions(prev => prev.map((v, i) => i === updateIdx ? { ...v, markdownSnapshot: updatedSop.markdownContent || '' } : v));
        }
        loadSopVersions(); // 后台刷新获取真实数据
      }
    } catch {
      message.error('保存失败');
      // 保存失败时也要确保清空版本选择，使按钮恢复可用
      setSelectedSopVersionId(null);
    } finally {
      setSaving(false);
    }
  };

  const handleSaveRequirement = async (createNewVersion: boolean) => {
    if (!id || !sop) return;
    // 从 ref 读取 TextArea 的最新值，彻底绕过闭包过期问题
    const requirementText = genRequirementRef.current;
    console.log('[handleSaveRequirement] 准备保存, requirementText=', requirementText, 'genRequirement状态=', genRequirement);
    if (!requirementText.trim()) {
      message.warning('请输入业务需求描述');
      return;
    }
    // 保存到当前版本时，传递当前选中的 versionId；创建新版本时不传
    const targetVersionId = !createNewVersion && selectedReqVersionId ? selectedReqVersionId : null;
    savingReqRef.current = true;
    setSavingReqNewVersion(createNewVersion);
    setSavingReq(true);
    try {
      const username = getUsername() || '未知用户';
      console.log('[handleSaveRequirement] 发送API请求, body.requirement=', requirementText);
      const updatedSop = await saveSopRequirement(id, requirementText, '保存业务需求', username, createNewVersion, targetVersionId);
      console.log('[handleSaveRequirement] API返回, updatedSop.requirement=', updatedSop?.requirement);
      // 更新本地状态，确保 UI 与后端一致
      if (updatedSop) {
        genRequirementRef.current = updatedSop.requirement || '';
        setGenRequirement(updatedSop.requirement || '');
        setSop(prev => prev ? { ...prev, requirement: updatedSop.requirement } : prev);
      }
      message.success(createNewVersion ? '已保存到新版本' : '已保存到当前版本');
      // 创建新版本时清空版本选择；保存到当前版本时保持选中（用户停留在正在编辑的版本）
      if (createNewVersion) {
        setSelectedReqVersionId(null);
      }
      // 刷新版本列表，确保版本号标签立即显示正确：
      // - 保存到新版本：乐观插入新版本条目 + 后台刷新
      // - 保存到当前版本：乐观更新目标版本条目内容 + 后台刷新
      if (updatedSop) {
        if (createNewVersion) {
          const nextVer = (requirementVersions[0]?.versionNumber || 0) + 1;
          setRequirementVersions(prev => [{
            id: '',
            sopId: id,
            versionNumber: nextVer,
            requirement: updatedSop.requirement || '',
            changeDescription: '保存业务需求',
            changedBy: username,
            createdAt: new Date().toISOString(),
          }, ...prev]);
        } else if (requirementVersions.length > 0) {
          // 保存到当前版本：更新目标版本的快照内容（优先匹配 versionId，否则更新第一个即最新）
          const targetIdx = targetVersionId
            ? requirementVersions.findIndex(v => v.id === targetVersionId)
            : 0;
          const updateIdx = targetIdx >= 0 ? targetIdx : 0;
          setRequirementVersions(prev => prev.map((v, i) => i === updateIdx ? { ...v, requirement: updatedSop.requirement || '' } : v));
        }
        loadRequirementVersions(); // 后台刷新获取真实数据
      }
    } catch {
      message.error('保存失败');
      setSelectedReqVersionId(null);
    } finally {
      savingReqRef.current = false;
      setSavingReq(false);
    }
  };

  /** 切换需求版本 */
  const handleRequirementVersionChange = async (versionId: string | null) => {
    if (!id) return;
    if (!versionId) {
      // 切回当前版本
      setSelectedReqVersionId(null);
      // 如果正在保存中，不要重置 genRequirement（防止竞态覆盖用户输入）
      if (!savingReqRef.current) {
        console.log('[handleRequirementVersionChange] 切回当前版本, sop.requirement=', sop?.requirement);
        genRequirementRef.current = sop?.requirement || '';
        setGenRequirement(sop?.requirement || '');
      } else {
        console.log('[handleRequirementVersionChange] 保存中，跳过 genRequirement 重置');
      }
      return;
    }
    setSelectedReqVersionId(versionId);
    try {
      const version = await getRequirementVersion(id, versionId);
      console.log('[handleRequirementVersionChange] 切换到历史版本 v' + version.versionNumber + ', requirement=', version.requirement?.substring(0, 50));
      genRequirementRef.current = version.requirement || '';
      setGenRequirement(version.requirement || '');
    } catch {
      message.error('加载版本内容失败');
    }
  };

  /** 删除需求版本 */
  const handleDeleteRequirementVersion = async (versionId: string) => {
    if (!id) return;
    try {
      await deleteRequirementVersion(id, versionId);
      message.success('需求版本已删除');
      // 如果删除的是当前查看的版本，切回当前版本
      if (selectedReqVersionId === versionId) {
        setSelectedReqVersionId(null);
        genRequirementRef.current = sop?.requirement || '';
        setGenRequirement(sop?.requirement || '');
      }
      await loadRequirementVersions();
    } catch {
      message.error('删除失败');
    }
  };

  /** 切换 SOP Markdown 版本 */
  const handleSopVersionChange = async (versionId: string | null) => {
    if (!id) return;
    if (!versionId) {
      setSelectedSopVersionId(null);
      const restored = stripRequirementBlock(sop?.markdownContent || '');
      markdownContentRef.current = restored;
      setMarkdownContent(restored);
      return;
    }
    setSelectedSopVersionId(versionId);
    try {
      const version = await getSopVersion(id, versionId);
      markdownContentRef.current = version.markdownSnapshot || '';
      setMarkdownContent(version.markdownSnapshot || '');
    } catch {
      message.error('加载 SOP 版本内容失败');
    }
  };

  /** 删除 SOP Markdown 版本 */
  const handleDeleteSopVersion = async (versionId: string) => {
    if (!id) return;
    try {
      await deleteSopVersion(id, versionId);
      message.success('SOP 版本已删除');
      if (selectedSopVersionId === versionId) {
        setSelectedSopVersionId(null);
        markdownContentRef.current = stripRequirementBlock(sop?.markdownContent || '');
        setMarkdownContent(markdownContentRef.current);
      }
      await loadSopVersions();
    } catch {
      message.error('删除失败');
    }
  };

  /** 切换 Skill 版本 */
  const handleSkillVersionChange = async (versionId: string | null) => {
    if (!skillId) return;
    if (!versionId) {
      setSelectedSkillVersionId(null);
      // 回到当前 skill markdown 并重新加载当前文件列表
      loadSkillFromSop();
      return;
    }
    setSelectedSkillVersionId(versionId);
    try {
      const version = await getSkillVersion(skillId, versionId);
      skillMarkdownRef.current = version.markdownSnapshot || '';
      setSkillMarkdown(version.markdownSnapshot || '');
      // 切换到 markdown 视图查看历史版本内容
      setSkillEditMode('markdown');

      // 加载该版本对应的文件列表
      try {
        const versionFiles: SkillVersionFileDto[] = await getSkillVersionFiles(skillId, versionId);
        if (versionFiles.length > 0) {
          // 映射为 SkillFileDto 兼容结构
          const mappedFiles: SkillFileDto[] = versionFiles.map(vf => ({
            id: vf.skillFileId,
            skillId,
            fileName: vf.fileName,
            fileType: vf.fileType,
            content: vf.contentSnapshot,
            createdAt: vf.createdAt,
            updatedAt: vf.createdAt,
          }));
          setSkillFiles(mappedFiles);
          // 自动选中第一个文件（SKILL.md 内容的权威来源是 SkillVersion.markdownSnapshot，
          // 不要用 SkillFileVersion.contentSnapshot 覆盖，因为后者可能因 upsertSkillFile 时序问题比版本快照旧）
          const skillMd = mappedFiles.find(f => f.fileName === 'SKILL.md');
          if (skillMd) {
            setSelectedSkillFileId(skillMd.id);
            setSelectedSkillFileName('SKILL.md');
          } else if (mappedFiles.length > 0) {
            setSelectedSkillFileId(mappedFiles[0].id);
            setSelectedSkillFileName(mappedFiles[0].fileName);
            skillMarkdownRef.current = mappedFiles[0].content || '';
            setSkillMarkdown(mappedFiles[0].content || '');
          }
        } else {
          // 该版本没有文件快照（历史版本），保留当前文件列表
          message.info('该版本暂无文件快照，显示当前文件列表');
        }
      } catch {
        // 加载版本文件失败不阻塞主流程
        message.warning('加载版本文件列表失败');
      }
    } catch {
      message.error('加载 Skill 版本内容失败');
    }
  };

  /** 删除 Skill 版本 */
  const handleDeleteSkillVersion = async (versionId: string) => {
    if (!skillId) return;
    try {
      await deleteSkillVersion(skillId, versionId);
      message.success('Skill 版本已删除');
      if (selectedSkillVersionId === versionId) {
        setSelectedSkillVersionId(null);
        loadSkillFromSop();
      }
      await loadSkillVersions();
    } catch {
      message.error('删除失败');
    }
  };

  /** 从 SOP 中重新加载当前 Skill Markdown */
  const loadSkillFromSop = () => {
    if (!skillId) return;
    loadSkillData(skillId);
  };

  // 流式生成 SOP
  const handleGenStream = async () => {
    if (!genModelKey) { message.warning('请先选择模型'); return; }
    // 创建新的 AbortController
    const controller = new AbortController();
    abortRef.current = controller;
    setGenPhase('streaming');
    setGenStreamContent('');
    genContentRef.current = '';
    try {
      await generateSopStream(
        genRequirement || '请根据通用的业务风险管理场景生成 SOP',
        sop?.name || '业务流程',
        sop?.ontologyId || '',
        genPrompt,
        genModelKey,
        (content) => {
          genContentRef.current += content;
          setGenStreamContent(genContentRef.current);
        },
        () => {
          setGenPhase('done');
          abortRef.current = null;
          console.log('[SOP生成完成] 完整内容:\n', genContentRef.current);
          message.success('生成完成，请点击"生成结果保存到 SOP"保存');
        },
        (error) => {
          if (error !== '已取消') {
            setGenPhase('paused');
            message.error('生成失败: ' + error);
          } else {
            setGenPhase('paused');
            message.info('已停止生成');
          }
          abortRef.current = null;
        },
        controller.signal,
      );
    } catch (err: any) {
      if (err?.name !== 'AbortError') {
        setGenPhase('paused');
      } else {
        setGenPhase('paused');
        message.info('已停止生成');
      }
      abortRef.current = null;
    }
  };

  // 停止 SOP 生成
  const handleStopGen = () => {
    if (abortRef.current) {
      abortRef.current.abort();
      abortRef.current = null;
    }
  };

  // 流式生成 SKILL.md
  const handleGenerateStream = async () => {
    if (!id) return;
    if (!generateModelKey) { message.warning('请先选择模型'); return; }
    const controller = new AbortController();
    abortRef.current = controller;
    setGeneratePhase('streaming');
    setGenerateStreamContent('');
    generateContentRef.current = '';
    try {
      await generateSkillStream(
        id,
        generatePrompt,
        generateModelKey,
        sop?.ontologyId || '',
        (content) => {
          generateContentRef.current += content;
          setGenerateStreamContent(generateContentRef.current);
        },
        () => {
          setGeneratePhase('done');
          skillMarkdownRef.current = generateContentRef.current;
          setSkillMarkdown(generateContentRef.current);
          abortRef.current = null;
          console.log('[SKILL生成完成] 完整内容:\n', generateContentRef.current);
          message.success('生成完成');
        },
        (error) => {
          if (error !== '已取消') {
            setGeneratePhase('paused');
            message.error('生成失败: ' + error);
          } else {
            setGeneratePhase('paused');
            message.info('已停止生成');
          }
          abortRef.current = null;
        },
        controller.signal,
      );
    } catch (err: any) {
      if (err?.name !== 'AbortError') {
        setGeneratePhase('paused');
      } else {
        setGeneratePhase('paused');
        message.info('已停止生成');
      }
      abortRef.current = null;
    }
  };

  /**
   * 保存 SKILL.md 内容
   * @param createNewVersion 是否创建新版本
   * @param contentOverride 可选的内容覆盖参数，避免 React 状态异步更新导致的闭包过期问题
   */
  const handleSaveSkill = async (createNewVersion: boolean, contentOverride?: string) => {
    // 优先使用传入的 contentOverride，否则从 ref 读取最新值（绕过闭包过期）
    const contentToSave = contentOverride !== undefined ? contentOverride : skillMarkdownRef.current;
    if (!skillId) {
      // 首次保存：将流式生成结果传入 generateSkillFromSop，后端直接保存并创建版本（避免重复 LLM 调用）
      try {
        const result = await generateSkillFromSop(id!, contentToSave, getUsername() || '未知用户',
          sop?.ontologyId || '');
        if (result.success) {
          setSkillId(result.skillId);
          // 同步更新本地 SOP 状态中的 skillId
          setSop(prev => prev ? { ...prev, skillId: result.skillId } : prev);
          skillMarkdownRef.current = result.markdown || '';
          setSkillMarkdown(result.markdown || '');
          // 立即更新 skillFiles，避免 Skill 页签显示"已编辑未保存"
          setSkillFiles([{
            id: '',
            skillId: result.skillId,
            fileName: 'SKILL.md',
            fileType: 'md',
            content: result.markdown || '',
          }]);
          setSelectedSkillFileId('');
          setSelectedSkillFileName('SKILL.md');
          message.success('SKILL.md 已保存');
          loadSkillVersions(result.skillId);
          loadSkillFiles(result.skillId, result.markdown || '');
        }
      } catch {
        message.error('保存失败');
      }
      return;
    }
    // 防重入：用 ref 同步锁，state 锁防不住双击
    if (savingSkillRef.current) return;
    savingSkillRef.current = true;
    // 保存到当前版本时，传递当前选中的 versionId；创建新版本时不传
    const targetVersionId = !createNewVersion && selectedSkillVersionId ? selectedSkillVersionId : null;
    // 创建新版本时清空版本选择；保存到当前版本时保持选中（用户停留在正在编辑的版本）
    if (createNewVersion && selectedSkillVersionId) {
      setSelectedSkillVersionId(null);
    }
    setSavingSkillNewVersion(createNewVersion);
    setSavingSkill(true);
    try {
      const updatedSkill = await saveSkillMarkdown(
        skillId, contentToSave, '编辑保存', getUsername() || '未知', createNewVersion, targetVersionId,
      );
      // 同步更新编辑区内容（后端可能做了裁剪清理等处理）
      if (updatedSkill?.markdownContent) {
        skillMarkdownRef.current = updatedSkill.markdownContent;
        setSkillMarkdown(updatedSkill.markdownContent);
      }
      // 更新已保存基准内容，避免 Skill 页签显示"已编辑未保存"（列表接口已不再返回正文）
      savedSkillMarkdownRef.current = updatedSkill?.markdownContent || contentToSave;
      message.success(createNewVersion ? '已保存到新版本' : '已保存到当前版本');
      // 乐观更新版本列表，确保版本号标签立即显示正确
      if (createNewVersion) {
        const nextVer = (skillVersions[0]?.versionNumber || 0) + 1;
        setSkillVersions(prev => [{
          id: '',
          skillId,
          versionNumber: nextVer,
          markdownSnapshot: contentToSave,
          changeDescription: '编辑保存',
          changedBy: getUsername() || '未知',
          createdAt: new Date().toISOString(),
        }, ...prev]);
      } else if (skillVersions.length > 0) {
        const targetIdx = targetVersionId
          ? skillVersions.findIndex(v => v.id === targetVersionId)
          : 0;
        const updateIdx = targetIdx >= 0 ? targetIdx : 0;
        setSkillVersions(prev => prev.map((v, i) => (
          i === updateIdx ? { ...v, markdownSnapshot: contentToSave } : v
        )));
      }
      loadSkillVersions(); // 后台刷新获取真实数据
      loadSkillFiles(skillId, contentToSave);
    } catch {
      message.error('保存失败');
    } finally {
      savingSkillRef.current = false;
      setSavingSkill(false);
    }
  };

  /** 找到 frontmatter 的闭合 ---（必须是独立行，前后为换行或字符串边界） */
  const findClosingDash = (text: string, fromIndex: number): number => {
    let searchFrom = fromIndex;
    while (true) {
      const dash = text.indexOf('---', searchFrom);
      if (dash < 0) return -1;
      // 前面必须是换行符
      if (dash > 0 && text.charAt(dash - 1) !== '\n') {
        searchFrom = dash + 3;
        continue;
      }
      // 后面必须是换行符或字符串结束
      const after = dash + 3;
      if (after < text.length && text.charAt(after) !== '\n' && text.charAt(after) !== '\r') {
        searchFrom = dash + 3;
        continue;
      }
      return dash;
    }
  };

  /** 无闭合 --- 时，提取从 start 到第一个非 YAML 行的内容 */
  const extractYamlLinesUntilBlank = (text: string, start: number): string => {
    const lines: string[] = [];
    let pos = start;
    while (pos < text.length) {
      let lineEnd = text.indexOf('\n', pos);
      if (lineEnd < 0) lineEnd = text.length;
      const line = text.substring(pos, lineEnd).trim();
      if (line === '') break;
      if (!/^[a-zA-Z_][a-zA-Z0-9_-]*\s*:/.test(line)) break;
      lines.push(line);
      if (lineEnd >= text.length) break;
      pos = lineEnd + 1;
    }
    return lines.join('\n').trim();
  };

  /** 提取 Markdown 中 YAML frontmatter 的内容（--- ... --- 之间的部分）
   *  容错：处理 BOM 头、--- 不在首行、缺少闭合 --- 等情况 */
  const extractFrontmatter = (md: string): string | null => {
    // 去除 BOM（﻿）和首尾空白
    const trimmed = md.replace('﻿', '').trim();
    // 查找第一个 "---"（必须紧跟在行首或换行符后）
    const firstDash = trimmed.indexOf('---');
    if (firstDash < 0) return null;
    if (firstDash > 0 && trimmed.charAt(firstDash - 1) !== '\n') return null;
    // 跳过 "---" 行（含紧随的换行符）
    const afterOpen = trimmed.indexOf('\n', firstDash);
    if (afterOpen < 0) return null;
    const start = afterOpen + 1;
    // 查找闭合 "---"
    const end = findClosingDash(trimmed, start);
    if (end < 0) {
      return extractYamlLinesUntilBlank(trimmed, start);
    }
    return trimmed.substring(start, end).trim();
  };

  /** 从 SKILL.md 的 YAML frontmatter 中提取字段值
   *  优先在 --- ... --- 区域内搜索，若无定界符则搜索文档前 500 字符 */
  const extractYamlField = (md: string, key: string): string | null => {
    const frontmatter = extractFrontmatter(md);
    const searchText = frontmatter || md.substring(0, 500);
    const m = searchText.match(new RegExp(`^${key}\\s*:\\s*(.+)$`, 'm'));
    if (m) {
      let value = m[1].trim();
      // 去掉可能的引号（双引号和单引号）
      if ((value.startsWith('"') && value.endsWith('"'))
          || (value.startsWith("'") && value.endsWith("'"))) {
        value = value.slice(1, -1);
      }
      // 去掉行尾 YAML 注释
      const commentIdx = value.indexOf(' #');
      if (commentIdx >= 0) {
        value = value.substring(0, commentIdx).trim();
      }
      return value;
    }
    return null;
  };

  /** 从 SKILL.md 的 frontmatter 提取导出文件名（name + version） */
  const getExportFileName = (): string => {
    let name = extractYamlField(skillMarkdown, 'name');
    const version = extractYamlField(skillMarkdown, 'version');
    if (!name) name = sop?.name || 'skill';
    return version ? `${name}_v${version}` : name;
  };

  /** 客户端打包文件列表中的文件为 zip 并下载（无需后端 Skill 记录） */
  const downloadZipFromFiles = async () => {
    const zip = new JSZip();
    const folderName = getExportFileName();

    // 优先使用 skillFiles 列表中的所有文件
    // 文件直接放在 zip 根目录，zip 文件名本身已标识 skill，避免解压后多嵌套一层目录
    if (skillFiles.length > 0) {
      for (const file of skillFiles) {
        if (file.binary) {
          // 二进制文件：content 是 Base64，用 base64 模式解码后打包
          if (file.content) {
            zip.file(file.fileName, file.content, { base64: true });
          }
        } else if (file.content?.trim()) {
          zip.file(file.fileName, file.content);
        }
      }
    } else {
      // 兼容：无文件记录时回退到 skillMarkdown
      if (skillMarkdown?.trim()) {
        zip.file('SKILL.md', skillMarkdown);
      }
    }

    // 生成 zip 二进制
    const blob = await zip.generateAsync({ type: 'blob' });
    const filename = `${folderName}.zip`;

    // 优先用 File System Access API 直接写文件，规避 blob:/data: URL 的
    // 安全扫描拦截与 data: URL 2MB 大小上限（skill zip 可能超过 2MB）
    const showSaveFilePicker = (window as any).showSaveFilePicker;
    if (typeof showSaveFilePicker === 'function') {
      try {
        const handle = await showSaveFilePicker({
          suggestedName: filename,
          types: [{ description: 'ZIP 压缩包', accept: { 'application/zip': ['.zip'] } }],
        });
        const writable = await handle.createWritable();
        await writable.write(blob);
        await writable.close();
        return;
      } catch (err: any) {
        if (err?.name === 'AbortError') return; // 用户取消，静默返回
        // 其他错误（非 secure context / 手势丢失等）回退到 blob 下载
      }
    }

    // 回退：blob: URL 下载（兼容不支持 File System Access API 的浏览器）
    const url = window.URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.setAttribute('download', filename);
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.URL.revokeObjectURL(url);
  };

  /** 根据文件类型返回对应图标 */
  const getFileIcon = (fileType?: string) => {
    switch (fileType?.toLowerCase()) {
      case 'py': return <span style={{ color: '#3572A5', fontWeight: 'bold', fontSize: 14 }}>🐍</span>;
      case 'md': return <FileTextOutlined style={{ color: '#1677ff' }} />;
      case 'txt': return <FileTextOutlined style={{ color: '#666' }} />;
      case 'json': return <span style={{ color: '#f1c40f', fontWeight: 'bold' }}>{'{}'}</span>;
      case 'yaml':
      case 'yml': return <span style={{ color: '#e67e22', fontWeight: 'bold' }}>Y</span>;
      case 'js':
      case 'ts': return <span style={{ color: '#f0db4f', fontWeight: 'bold' }}>JS</span>;
      case 'java': return <span style={{ color: '#b07219', fontWeight: 'bold' }}>☕</span>;
      case 'xml': return <span style={{ color: '#e67e22' }}>{'</>'}</span>;
      case 'sh': return <span style={{ color: '#2ecc71' }}>{'$'}</span>;
      case 'html': return <span style={{ color: '#e44d26' }}>{'<>'}</span>;
      case 'css': return <span style={{ color: '#264de4' }}>#</span>;
      default: return <FileTextOutlined style={{ color: '#999' }} />;
    }
  };

  const handleExport = async () => {
    const skillName = getExportFileName();
    if (!skillId) {
      // 无后端 Skill 记录时，直接将文件列表中的内容打包为 zip 下载
      try {
        await downloadZipFromFiles();
        message.success('浏览器开始下载');
      } catch {
        message.error('导出失败');
      }
      return;
    }
    try {
      await exportSkillPackage(skillId);
      message.success('浏览器开始下载');
    } catch {
      message.error('导出失败');
    }
  };

  /** 拉取指定归属人（username_key）的自演进 SKILL.md 原文 */
  const fetchOwnerContent = async (ownerKey: string, skillName: string) => {
    setLoadingMergeContent(true);
    try {
      const token = getToken();
      const res = await fetch(
        `/ontomind/agent/hermes/skills/${encodeURIComponent(skillName)}/content?owner=${encodeURIComponent(ownerKey)}`,
        { headers: token ? { Authorization: `Bearer ${token}` } : {} },
      );
      if (!res.ok) {
        message.error(`拉取副本内容失败（HTTP ${res.status}）`);
        setMergeEvolvedContent('');
        return;
      }
      const data = await res.json();
      setMergeEvolvedContent(data?.content || '');
    } catch {
      message.error('拉取副本内容失败，请确认 Agent 服务可用');
      setMergeEvolvedContent('');
    } finally {
      setLoadingMergeContent(false);
    }
  };

  /** 拉取该技能的演进副本列表（含 pending 标记），返回归属人数组，并更新待合流角标 */
  const refreshMergeCandidates = async (skillName: string): Promise<{ usernameKey: string; username: string; isSelf?: boolean; pending?: boolean }[]> => {
    try {
      const token = getToken();
      const res = await fetch(
        `/ontomind/agent/hermes/skills/${encodeURIComponent(skillName)}/owners`,
        { headers: token ? { Authorization: `Bearer ${token}` } : {} },
      );
      if (!res.ok) {
        setMergeOwners([]);
        setMergePendingCount(0);
        return [];
      }
      const data = await res.json();
      const owners: { usernameKey: string; username: string; isSelf?: boolean; pending?: boolean }[] = data?.owners || [];
      setMergeOwners(owners);
      setMergePendingCount(owners.filter(o => o.pending).length);
      return owners;
    } catch {
      setMergeOwners([]);
      setMergePendingCount(0);
      return [];
    }
  };

  // Skill 加载后异步拉取待合流候选数量，用于「合流自演进版本」按钮角标
  // 依赖技能名（而非 skillMarkdown 全文），避免编辑正文时每次击键都触发一次拉取
  const currentSkillName = extractYamlField(skillMarkdown, 'name') || sop?.name || '';
  useEffect(() => {
    if (!skillId || !currentSkillName) {
      setMergeOwners([]);
      setMergePendingCount(0);
      return;
    }
    refreshMergeCandidates(currentSkillName);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [skillId, currentSkillName]);

  /** 合流自演进技能：列出该技能的演进副本归属人，管理员可跨用户选择，回写为新版本快照 */
  const handleMergeSkill = async () => {
    if (!id || !skillId) {
      message.warning('请先生成并保存 SKILL.md，再执行合流');
      return;
    }
    const name = extractYamlField(skillMarkdown, 'name') || sop?.name;
    if (!name) {
      message.warning('无法从 SKILL.md 识别技能名称');
      return;
    }
    const owners = await refreshMergeCandidates(name);
    if (owners.length === 0) {
      message.info('没有用户演进过该技能，暂无可合流的个人版本');
      return;
    }
    const self = owners.find(o => o.isSelf) || owners[0];
    setMergeSkillName(name);
    setMergeOwnerKey(self.usernameKey);
    setMergeEvolvedContent('');
    setMergeModalOpen(true);
    await fetchOwnerContent(self.usernameKey, name);
  };

  const handleMergeConfirm = async () => {
    if (!id || !mergeEvolvedContent) return;
    setMerging(true);
    try {
      // 归属口径：changedBy 记操作人（当前登录者），原作者记入 sourceUser（管理员代合流他人副本时保留）
      const owner = mergeOwners.find(o => o.usernameKey === mergeOwnerKey);
      const operator = getUsername() || '未知用户';
      const sourceUser = owner?.username || operator;
      await mergeSkillFromSop(id, mergeEvolvedContent, operator, sourceUser);
      message.success('已合流为共享 Skill 的新版本快照');
      setMergeModalOpen(false);
      // 清除该归属人的待合流候选，并刷新角标
      try {
        const token = getToken();
        await fetch(
          `/ontomind/agent/hermes/skills/${encodeURIComponent(mergeSkillName)}/owners/${encodeURIComponent(mergeOwnerKey)}`,
          { method: 'DELETE', headers: token ? { Authorization: `Bearer ${token}` } : {} },
        );
      } catch { /* 清除候选失败不阻塞合流结果 */ }
      refreshMergeCandidates(mergeSkillName);
      // 刷新 Skill 版本列表和正文，展示新版本
      if (skillId) {
        loadSkillVersions(skillId);
        loadSkillFiles(skillId, mergeEvolvedContent);
      }
    } catch {
      message.error('合流失败');
    } finally {
      setMerging(false);
    }
  };

  // 快捷键
  useEffect(() => {
    const handler = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key === 's') {
        e.preventDefault();
        // 根据当前 tab 决定保存目标（Ctrl+S 默认保存到新版本）
        if (activeTab === 'requirement') {
          handleSaveRequirement(true);
        } else if (activeTab === 'skill' && selectedSkillFileId && skillEditMode === 'markdown') {
          handleSaveFileContent(true);
        } else {
          handleSave(true);
        }
      }
    };
    window.addEventListener('keydown', handler);
    return () => window.removeEventListener('keydown', handler);
  }, [markdownContent, id, activeTab, genRequirement, savingReq, selectedSkillFileId, skillEditMode, skillMarkdown]);

  const activeProviders = providers.filter(p => p.status?.toUpperCase() === 'ACTIVE');

  if (loading) {
    return (
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', height: '100%' }}>
        <Spin size="large" tip="加载中..." />
      </div>
    );
  }

  if (!sop) {
    return (
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', height: '100%' }}>
        <Text type="danger">Action 未找到</Text>
      </div>
    );
  }

  return (
    <div style={{ height: 'calc(100vh - 64px)', display: 'flex', flexDirection: 'column' }}>
      {/* 顶部工具栏 */}
      <div style={{
        padding: '8px 24px',
        borderBottom: '1px solid #f0f0f0',
        display: 'flex',
        justifyContent: 'space-between',
        alignItems: 'center',
      }}>
        <Space>
          <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/action-management')} type="text">返回</Button>
          <Title level={5} style={{ margin: 0 }}>{sop.name}</Title>
          {sop.ontologyId && <Tag color="blue">{sop.ontologyId}</Tag>}
        </Space>
      </div>

      {/* 主内容 */}
      <div style={{ flex: 1, overflow: 'auto', padding: '0' }}>
        <Tabs activeKey={activeTab} onChange={handleTabChange} style={{ padding: '0 24px' }} items={[
          {
            key: 'requirement',
            label: '业务需求',
            children: (
              <div style={{ maxWidth: 960 }}>
                {/* 业务需求输入 */}
                <div style={{ marginBottom: 16 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 4 }}>
                    <Text strong>
                      业务流程描述 <span style={{ color: '#ff4d4f' }}>*</span>
                    </Text>
                    <Space>
                      <Button
                        type="primary"
                        size="small"
                        icon={<SaveOutlined />}
                        onClick={() => handleSaveRequirement(false)}
                        loading={savingReq && !savingReqNewVersion}
                      >
                        保存到当前版本
                      </Button>
                      <Button
                        type="primary"
                        size="small"
                        icon={<SaveOutlined />}
                        onClick={() => handleSaveRequirement(true)}
                        loading={savingReq && savingReqNewVersion}
                      >
                        保存到新版本
                      </Button>
                    </Space>
                  </div>
                  {/* 版本选择器 */}
                  <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', gap: 8 }}>
                    {/* 当前版本号：TextArea 内容与已保存的 requirement 不一致时显示"已编辑未保存" */}
                    {(() => {
                      const selectedVer = selectedReqVersionId
                        ? requirementVersions.find(v => v.id === selectedReqVersionId)
                        : null;
                      // 查看历史版本时，显示"查看历史版本"；仅当前版本才做脏检查
                      const hasUnsavedEdits = !selectedReqVersionId && genRequirement !== sop?.requirement;
                      return (
                        <Tag color={selectedVer ? 'blue' : hasUnsavedEdits ? 'orange' : 'green'} style={{ fontSize: 12 }}>
                          {selectedVer
                            ? `查看历史版本 v${selectedVer.versionNumber}`
                            : hasUnsavedEdits
                              ? '已编辑未保存'
                              : requirementVersions[0]
                                ? `当前 v${requirementVersions[0].versionNumber}`
                                : '当前（无历史版本）'}
                        </Tag>
                      );
                    })()}
                    <Select
                      size="small"
                      style={{ width: 260 }}
                      placeholder="选择历史版本..."
                      value={selectedReqVersionId}
                      onChange={handleRequirementVersionChange}
                      allowClear
                      loading={loadingReqVersions}
                      notFoundContent="暂无历史版本"
                      options={requirementVersions.map(v => ({
                        label: `v${v.versionNumber} · ${v.changedBy || '未知'} · ${v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}`,
                        value: v.id,
                      }))}
                    />
                    {selectedReqVersionId && (
                      <>
                        <Text type="secondary" style={{ fontSize: 12 }}>
                          查看历史版本，保存将覆盖为当前版本
                        </Text>
                        <Popconfirm
                          title="确定删除此需求版本？"
                          onConfirm={() => handleDeleteRequirementVersion(selectedReqVersionId)}
                          okText="确定"
                          cancelText="取消"
                        >
                          <Button size="small" danger icon={<DeleteOutlined />} type="text" />
                        </Popconfirm>
                      </>
                    )}
                  </div>
                  <Input.TextArea
                    rows={5}
                    value={genRequirement}
                    onChange={e => {
                      genRequirementRef.current = e.target.value;
                      setGenRequirement(e.target.value);
                    }}
                    placeholder="描述业务需求，例如：供应商存在经营异常、失信等情况时需要触发风险管控流程..."
                    style={{ fontSize: 13 }}
                  />
                </div>

                {/* 模型选择 + 提示词 */}
                <Row gutter={16} style={{ marginBottom: 16 }}>
                  <Col span={8}>
                    <Text strong style={{ display: 'block', marginBottom: 4 }}>
                      选择模型 <span style={{ color: '#ff4d4f' }}>*</span>
                    </Text>
                    <Select
                      style={{ width: '100%' }}
                      placeholder="选择生成模型"
                      value={genModelKey || undefined}
                      onChange={setGenModelKey}
                      allowClear showSearch
                      optionFilterProp="label"
                      notFoundContent={activeProviders.length === 0 ? '暂无可用的模型供应商' : '无匹配模型'}
                      options={activeProviders.flatMap(p =>
                        (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                          value: `${p.id}::${m.modelId}`,
                          label: `${m.name} · ${p.name}`,
                        })),
                      )}
                    />
                  </Col>
                  <Col span={16}>
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 4 }}>
                      <Text strong>系统提示词</Text>
                      <Button type="link" size="small" onClick={() => setShowGenPromptEditor(!showGenPromptEditor)}>
                        {showGenPromptEditor ? '收起' : '展开编辑'}
                      </Button>
                    </div>
                    {showGenPromptEditor ? (
                      <TextArea rows={6} value={genPrompt} onChange={e => setGenPrompt(e.target.value)}
                        style={{ fontFamily: 'monospace', fontSize: 12 }} />
                    ) : (
                      <div
                        style={{ padding: 8, background: '#fff', border: '1px solid #d9d9d9', borderRadius: 6, fontSize: 12, color: '#666', cursor: 'pointer', maxHeight: 60, overflow: 'hidden' }}
                        onClick={() => setShowGenPromptEditor(true)}
                      >
                        {genPrompt || '点击展开编辑提示词'}
                      </div>
                    )}
                  </Col>
                </Row>

                {/* 生成按钮 + 状态 */}
                <div style={{ marginBottom: 16 }}>
                  <Space>
                    {genPhase !== 'streaming' ? (
                      <Button
                        type="primary"
                        icon={<ThunderboltOutlined />}
                        onClick={handleGenStream}
                        disabled={!genRequirement.trim()}
                      >
                        AI 生成 SOP
                      </Button>
                    ) : (
                      <Button
                        danger
                        onClick={handleStopGen}
                      >
                        停止生成
                      </Button>
                    )}
                    {genPhase === 'done' && (
                      <Button
                        type="primary"
                        ghost
                        icon={<CheckCircleOutlined />}
                        onClick={() => {
                          markdownContentRef.current = genStreamContent;
                          setMarkdownContent(genStreamContent);
                          handleSave(true, genStreamContent);
                        }}
                      >
                        生成结果保存到 SOP
                      </Button>
                    )}
                    {(genPhase === 'streaming' || genPhase === 'done' || genPhase === 'paused') && (
                      <Button onClick={() => { setGenPhase('config'); setGenStreamContent(''); }}>
                        重置
                      </Button>
                    )}
                  </Space>
                </div>

                {/* 流式输出区域 */}
                {(genPhase === 'streaming' || genPhase === 'done' || genPhase === 'paused') && (
                  <div>
                    <div style={{ marginBottom: 8 }}>
                      {genPhase === 'streaming' && <Tag icon={<LoadingOutlined spin />} color="processing">生成中...</Tag>}
                      {genPhase === 'done' && <Tag icon={<CheckCircleOutlined />} color="success">生成完成</Tag>}
                      {genPhase === 'paused' && <Tag color="warning">已停止</Tag>}
                    </div>
                    <div ref={genOutputRef} style={{
                      background: '#f5f5f5', borderRadius: 8, padding: 16, maxHeight: 500, overflow: 'auto',
                      fontFamily: 'monospace', fontSize: 13, whiteSpace: 'pre-wrap', border: '1px solid #e8e8e8',
                    }}>
                      {genStreamContent || (genPhase === 'streaming' && (
                        <span style={{ borderRight: '2px solid #1677ff', animation: 'blink 1s infinite' }}> </span>
                      ))}
                    </div>
                  </div>
                )}

                {/* 空状态提示 */}
                {genPhase === 'config' && !genStreamContent && (
                  <div style={{ textAlign: 'center', padding: 40, color: '#999' }}>
                    <RobotOutlined style={{ fontSize: 48, marginBottom: 16 }} />
                    <div>输入业务需求描述，选择合适的模型，点击"AI 生成 SOP"开始</div>
                  </div>
                )}
              </div>
            ),
          },
          {
            key: 'sop',
            label: 'SOP 业务流程',
            children: (
              <div>
                {/* SOP 版本选择器 */}
                <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', gap: 8 }}>
                  {/* 当前版本号：TextArea 内容与已保存的 markdownContent 不一致时显示"已编辑未保存" */}
                  {(() => {
                    const selectedVer = selectedSopVersionId
                      ? sopVersions.find(v => v.id === selectedSopVersionId)
                      : null;
                    // 查看历史版本时，显示"查看历史版本"；仅当前版本才做脏检查
                    // 注意：markdownContent 经过 stripRequirementBlock，对比时基线也需同样处理
                    const hasUnsavedEdits = !selectedSopVersionId && markdownContent !== stripRequirementBlock(sop?.markdownContent || '');
                    return (
                      <Tag color={selectedVer ? 'blue' : hasUnsavedEdits ? 'orange' : 'green'} style={{ fontSize: 12 }}>
                        {selectedVer
                          ? `查看历史版本 v${selectedVer.versionNumber}`
                          : hasUnsavedEdits
                            ? '已编辑未保存'
                            : sopVersions[0]
                              ? `当前 v${sopVersions[0].versionNumber}`
                              : '当前（无历史版本）'}
                      </Tag>
                    );
                  })()}
                  <Select
                    size="small"
                    style={{ width: 280 }}
                    placeholder="选择 SOP 历史版本..."
                    value={selectedSopVersionId}
                    onChange={handleSopVersionChange}
                    allowClear
                    loading={loadingSopVersions}
                    notFoundContent="暂无历史版本"
                    options={sopVersions.map(v => ({
                      label: `v${v.versionNumber} · ${v.changedBy || '未知'} · ${v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}`,
                      value: v.id,
                    }))}
                  />
                  {selectedSopVersionId && (
                    <>
                      <Text type="secondary" style={{ fontSize: 12 }}>查看历史版本，保存将覆盖为当前版本</Text>
                      <Popconfirm
                        title="确定删除此 SOP 版本？"
                        onConfirm={() => handleDeleteSopVersion(selectedSopVersionId)}
                        okText="确定"
                        cancelText="取消"
                      >
                        <Button size="small" danger icon={<DeleteOutlined />} type="text" />
                      </Popconfirm>
                    </>
                  )}
                </div>
                <div style={{ marginBottom: 8 }}>
                  <Segmented value={editMode} onChange={val => setEditMode(val as EditMode)}
                    options={[
                      { label: <><CodeOutlined /> Markdown</>, value: 'markdown' },
                      { label: <><EyeOutlined /> 流程图</>, value: 'flow' },
                    ]}
                  />
                </div>
                {editMode === 'markdown' ? (
                  <div ref={sopPanelRef} style={{ height: sopPanelHeight, position: 'relative' }}>
                    <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 4 }}>
                      <Space>
                        <Button
                          type="primary"
                          size="small"
                          icon={<SaveOutlined />}
                          onClick={() => handleSave(false)}
                          loading={saving && !savingSopNewVersion}
                        >
                          保存到当前版本
                        </Button>
                        <Button
                          type="primary"
                          size="small"
                          icon={<SaveOutlined />}
                          onClick={() => handleSave(true)}
                          loading={saving && savingSopNewVersion}
                        >
                          保存到新版本
                        </Button>
                      </Space>
                    </div>
                    <TextArea
                      value={markdownContent}
                      onChange={e => {
                        markdownContentRef.current = e.target.value;
                        setMarkdownContent(e.target.value);
                      }}
                      style={{ height: 'calc(100% - 32px)', fontFamily: 'monospace', fontSize: 13, resize: 'none' }}
                      placeholder={`---
name: 流程名称
version: 1.0.0
...
`}
                    />
                    {/* 拖拽调整高度手柄 */}
                    <div
                      onMouseDown={handleSopResizeStart}
                      style={{
                        position: 'absolute',
                        bottom: 0,
                        left: 0,
                        right: 0,
                        height: 8,
                        cursor: 'ns-resize',
                        background: 'linear-gradient(to bottom, transparent, #d9d9d9 40%, #bfbfbf 60%, transparent)',
                        borderRadius: '0 0 4px 4px',
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'center',
                        transition: 'background 0.2s',
                      }}
                      onMouseEnter={(e) => {
                        (e.target as HTMLElement).style.background = 'linear-gradient(to bottom, transparent, #bae7ff 40%, #69b1ff 60%, transparent)';
                      }}
                      onMouseLeave={(e) => {
                        (e.target as HTMLElement).style.background = 'linear-gradient(to bottom, transparent, #d9d9d9 40%, #bfbfbf 60%, transparent)';
                      }}
                    >
                      <div style={{
                        width: 40,
                        height: 4,
                        borderRadius: 2,
                        background: '#bfbfbf',
                      }} />
                    </div>
                  </div>
                ) : (
                  <div ref={sopPanelRef} style={{ height: sopPanelHeight, position: 'relative' }}>
                    <SopFlowEditor markdownContent={markdownContent}
                      onMarkdownChange={() => {}} />
                    {/* 拖拽调整高度手柄 */}
                    <div
                      onMouseDown={handleSopResizeStart}
                      style={{
                        position: 'absolute',
                        bottom: 0,
                        left: 0,
                        right: 0,
                        height: 8,
                        cursor: 'ns-resize',
                        background: 'linear-gradient(to bottom, transparent, #d9d9d9 40%, #bfbfbf 60%, transparent)',
                        borderRadius: '0 0 4px 4px',
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'center',
                        transition: 'background 0.2s',
                        zIndex: 10,
                      }}
                      onMouseEnter={(e) => {
                        (e.target as HTMLElement).style.background = 'linear-gradient(to bottom, transparent, #bae7ff 40%, #69b1ff 60%, transparent)';
                      }}
                      onMouseLeave={(e) => {
                        (e.target as HTMLElement).style.background = 'linear-gradient(to bottom, transparent, #d9d9d9 40%, #bfbfbf 60%, transparent)';
                      }}
                    >
                      <div style={{
                        width: 40,
                        height: 4,
                        borderRadius: 2,
                        background: '#bfbfbf',
                      }} />
                    </div>
                  </div>
                )}

                {/* === AI 生成 SKILL.md 内联区域 === */}
                <div style={{
                  marginTop: 12,
                  padding: '12px 16px',
                  border: '1px solid #d9d9d9',
                  borderRadius: 8,
                  background: '#fafafa',
                }}>
                  <Text strong style={{ display: 'block', marginBottom: 8 }}>
                    <RobotOutlined style={{ marginRight: 6 }} />
                    AI 生成 SKILL.md
                  </Text>

                  {/* 模型选择 + 提示词 */}
                  <Row gutter={16} style={{ marginBottom: 12 }}>
                    <Col span={8}>
                      <Text strong style={{ display: 'block', marginBottom: 4 }}>
                        选择模型 <span style={{ color: '#ff4d4f' }}>*</span>
                      </Text>
                      <Select
                        style={{ width: '100%' }}
                        placeholder="选择生成模型"
                        value={generateModelKey || undefined}
                        onChange={setGenerateModelKey}
                        allowClear showSearch
                        optionFilterProp="label"
                        notFoundContent={activeProviders.length === 0 ? '暂无可用的模型供应商' : '无匹配模型'}
                        options={activeProviders.flatMap(p =>
                          (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                            value: `${p.id}::${m.modelId}`,
                            label: `${m.name} · ${p.name}`,
                          })),
                        )}
                      />
                    </Col>
                    <Col span={16}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 4 }}>
                        <Text strong>生成提示词</Text>
                        <Button type="link" size="small" onClick={() => setShowGeneratePromptEditor(!showGeneratePromptEditor)}>
                          {showGeneratePromptEditor ? '收起' : '展开编辑'}
                        </Button>
                      </div>
                      {showGeneratePromptEditor ? (
                        <TextArea rows={4} value={generatePrompt} onChange={e => setGeneratePrompt(e.target.value)}
                          style={{ fontFamily: 'monospace', fontSize: 12 }} />
                      ) : (
                        <div
                          style={{ padding: 8, background: '#fff', border: '1px solid #d9d9d9', borderRadius: 6, fontSize: 12, color: '#666', cursor: 'pointer', maxHeight: 40, overflow: 'hidden' }}
                          onClick={() => setShowGeneratePromptEditor(true)}
                        >
                          {generatePrompt || '点击展开编辑提示词'}
                        </div>
                      )}
                    </Col>
                  </Row>

                  {/* 生成按钮 + 状态 */}
                  <div style={{ marginBottom: 12 }}>
                    <Space>
                      {generatePhase !== 'streaming' ? (
                        <Button
                          type="primary"
                          icon={<RobotOutlined />}
                          onClick={handleGenerateStream}
                          disabled={!markdownContent}
                        >
                          AI 自动生成业务 Skill
                        </Button>
                      ) : (
                        <Button
                          danger
                          onClick={handleStopGen}
                        >
                          停止生成
                        </Button>
                      )}
                      {generatePhase === 'done' && (
                        <Button
                          type="primary"
                          ghost
                          icon={<CheckCircleOutlined />}
                          onClick={() => {
                            skillMarkdownRef.current = generateStreamContent;
                            setSkillMarkdown(generateStreamContent);
                            handleSaveSkill(true, generateStreamContent);
                          }}
                        >
                          生成结果保存到 Skill
                        </Button>
                      )}
                      {(generatePhase === 'streaming' || generatePhase === 'done' || generatePhase === 'paused') && (
                        <Button onClick={() => { setGeneratePhase('config'); setGenerateStreamContent(''); }}>
                          重置
                        </Button>
                      )}
                    </Space>
                  </div>

                  {/* 流式输出区域 */}
                  {(generatePhase === 'streaming' || generatePhase === 'done' || generatePhase === 'paused') && (
                    <div>
                      <div style={{ marginBottom: 8 }}>
                        {generatePhase === 'streaming' && <Tag icon={<LoadingOutlined spin />} color="processing">生成中...</Tag>}
                        {generatePhase === 'done' && <Tag icon={<CheckCircleOutlined />} color="success">生成完成</Tag>}
                        {generatePhase === 'paused' && <Tag color="warning">已停止</Tag>}
                      </div>
                      <div ref={generateInlineOutputRef} style={{
                        background: '#f5f5f5', borderRadius: 8, padding: 16, maxHeight: 300, overflow: 'auto',
                        fontFamily: 'monospace', fontSize: 13, whiteSpace: 'pre-wrap', border: '1px solid #e8e8e8',
                      }}>
                        {generateStreamContent || (generatePhase === 'streaming' && (
                          <span style={{ borderRight: '2px solid #1677ff', animation: 'blink 1s infinite' }}> </span>
                        ))}
                      </div>
                    </div>
                  )}
                </div>
              </div>
            ),
          },
          {
            key: 'skill',
            label: 'Skill 业务技能',
            children: (
              <div>
                {/* Skill 版本选择器 */}
                <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', gap: 8 }}>
                  {/* 当前版本号：与需求/SOP版本标签一致，支持三态：历史版本(蓝) / 已编辑未保存(橙) / 当前(绿) */}
                  {(() => {
                    const selectedVer = selectedSkillVersionId
                      ? skillVersions.find(v => v.id === selectedSkillVersionId)
                      : null;
                    const hasUnsavedEdits = !selectedSkillVersionId
                      && skillMarkdown !== savedSkillMarkdownRef.current;
                    return (
                      <Tag color={selectedVer ? 'blue' : hasUnsavedEdits ? 'orange' : 'green'} style={{ fontSize: 12 }}>
                        {selectedVer
                          ? `查看历史版本 v${selectedVer.versionNumber}`
                          : hasUnsavedEdits
                            ? '已编辑未保存'
                            : skillVersions[0]
                              ? `当前 v${skillVersions[0].versionNumber}`
                              : '当前（无历史版本）'}
                      </Tag>
                    );
                  })()}
                  <Select
                    size="small"
                    style={{ width: skillVersions.length > 0 ? 260 : 300 }}
                    placeholder="选择 Skill 历史版本..."
                    value={selectedSkillVersionId}
                    onChange={handleSkillVersionChange}
                    allowClear
                    loading={loadingSkillVersions}
                    notFoundContent={skillId ? '暂无历史版本' : '请先生成 Skill'}
                    options={skillVersions.map(v => ({
                      label: `v${v.versionNumber} · ${v.changedBy || '未知'} · ${v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}`,
                      value: v.id,
                    }))}
                  />
                  {selectedSkillVersionId && (
                    <>
                      <Text type="secondary" style={{ fontSize: 12 }}>查看历史版本，保存将覆盖为当前版本</Text>
                      <Popconfirm
                        title="确定删除此 Skill 版本？"
                        onConfirm={() => handleDeleteSkillVersion(selectedSkillVersionId)}
                        okText="确定"
                        cancelText="取消"
                      >
                        <Button size="small" danger icon={<DeleteOutlined />} type="text" />
                      </Popconfirm>
                    </>
                  )}
                </div>
                <div style={{ marginBottom: 8 }}>
                  <Segmented value={skillEditMode} onChange={val => setSkillEditMode(val as SkillEditMode)}
                    options={[
                      { label: <><FileTextOutlined /> 文件列表</>, value: 'files' },
                      { label: <><CodeOutlined /> Markdown</>, value: 'markdown' },
                      { label: <><EyeOutlined /> 流程图</>, value: 'flow' },
                    ]}
                  />
                </div>

                {/* 文件列表视图 */}
                {skillEditMode === 'files' && (
                  <div style={{ height: 'calc(100vh - 465px)', display: 'flex', flexDirection: 'column' }}>
                    {/* 工具栏 */}
                    <div style={{ marginBottom: 8, display: 'flex', gap: 8 }}>
                      <Button size="small" icon={<PlusOutlined />} onClick={() => {
                        setNewFileName('');
                        setNewFileContent('');
                        setNewFileModalOpen(true);
                      }}>
                        新建文件
                      </Button>
                      <Button size="small" icon={<UploadOutlined />} onClick={() => fileInputRef.current?.click()}>
                        上传文件
                      </Button>
                      <input
                        ref={fileInputRef}
                        type="file"
                        style={{ display: 'none' }}
                        onChange={handleUploadFile}
                      />
                      {skillId && (
                        <Text type="secondary" style={{ fontSize: 12, lineHeight: '24px' }}>
                          支持文本与二进制文件
                        </Text>
                      )}
                      {uploadProgress !== null && (
                        uploadProgress >= 100 ? (
                          // 上传字节已全部发送，但后端仍在 Base64 编码 + 写库，需等待响应后才刷新列表
                          <Space size={4} align="center">
                            <Spin size="small" />
                            <Text type="secondary" style={{ fontSize: 12 }}>文件已上传，服务器处理中…</Text>
                          </Space>
                        ) : (
                          <Progress
                            percent={uploadProgress}
                            size="small"
                            status="active"
                            style={{ width: 200, alignSelf: 'center' }}
                          />
                        )
                      )}
                    </div>
                    {/* 文件表格 */}
                    <div style={{ flex: 1, overflow: 'auto' }}>
                      <Table
                        dataSource={skillFiles.slice().sort((a, b) =>
                          String(a.fileName || '').localeCompare(String(b.fileName || '')))}
                        rowKey="id"
                        loading={loadingSkillFiles}
                        columns={[
                          {
                            title: '文件名',
                            dataIndex: 'fileName',
                            key: 'fileName',
                            render: (name: string, record: SkillFileDto) => (
                              <Space>
                                {getFileIcon(record.fileType)}
                                <a onClick={() => handleOpenFileEdit(record)} style={{ cursor: 'pointer' }}>
                                  {name}
                                </a>
                                {selectedSkillFileId === record.id && (
                                  <Tag color="blue" style={{ fontSize: 10 }}>当前编辑</Tag>
                                )}
                              </Space>
                            ),
                          },
                          {
                            title: '类型',
                            dataIndex: 'fileType',
                            key: 'fileType',
                            width: 90,
                            render: (type: string) => <Tag>{type?.toUpperCase() || 'TXT'}</Tag>,
                          },
                          {
                            title: '更新时间',
                            dataIndex: 'updatedAt',
                            key: 'updatedAt',
                            width: 160,
                            render: (t: string) => t ? new Date(t).toLocaleString('zh-CN') : '-',
                          },
                          {
                            title: '操作',
                            key: 'action',
                            width: 240,
                            render: (_: any, record: SkillFileDto) => (
                              <Space size={0}>
                                <Button type="link" size="small"
                                  onClick={() => downloadSkillFile(record.skillId, record.id, record.fileName)}
                                >
                                  下载
                                </Button>
                                <Button type="link" size="small"
                                  onClick={() => handleOpenFileEdit(record)}
                                >
                                  编辑
                                </Button>
                                <Button type="link" size="small"
                                  onClick={() => handleOpenRename(record.id, record.fileName)}
                                >
                                  重命名
                                </Button>
                                <Popconfirm
                                  title="确定删除此文件？"
                                  onConfirm={() => handleDeleteFile(record.id)}
                                  okText="确定"
                                  cancelText="取消"
                                >
                                  <Button type="link" size="small" danger>删除</Button>
                                </Popconfirm>
                              </Space>
                            ),
                          },
                        ]}
                        pagination={false}
                        size="middle"
                        locale={{ emptyText: '暂无文件，点击上方按钮新建或上传' }}
                      />
                    </div>
                  </div>
                )}

                {/* Markdown 编辑器视图 */}
                {skillEditMode === 'markdown' && (
                  <div style={{ height: 'calc(100vh - 465px)', display: 'flex', flexDirection: 'column' }}>
                    <div style={{ marginBottom: 4, display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexShrink: 0 }}>
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        正在编辑：{selectedSkillFileName || '未选择文件'}
                      </Text>
                      <Space>
                        <Button
                          type="primary"
                          size="small"
                          icon={<SaveOutlined />}
                          onClick={() => handleSaveFileContent(false)}
                          loading={savingSkill && !savingSkillNewVersion}
                          disabled={!skillId || !selectedSkillFileId}
                        >
                          保存到当前版本
                        </Button>
                        <Button
                          type="primary"
                          size="small"
                          icon={<SaveOutlined />}
                          onClick={() => handleSaveFileContent(true)}
                          loading={savingSkill && savingSkillNewVersion}
                          disabled={!skillId || !selectedSkillFileId}
                        >
                          保存到新版本
                        </Button>
                      </Space>
                    </div>
                    <TextArea
                      value={skillMarkdown}
                      onChange={e => {
                        skillMarkdownRef.current = e.target.value;
                        setSkillMarkdown(e.target.value);
                      }}
                      style={{ flex: 1, fontFamily: 'monospace', fontSize: 13, resize: 'none' }}
                      placeholder="请先在 SOP 业务流程页签中生成 SKILL.md，或在此手动编写..."
                    />
                  </div>
                )}

                {/* 流程图视图 */}
                {skillEditMode === 'flow' && (
                  <div style={{ height: 'calc(100vh - 465px)' }}>
                    <SkillFlowEditor markdownContent={skillMarkdown}
                      onMarkdownChange={() => {}} />
                  </div>
                )}

                {/* 下载区域 */}
                <div style={{
                  marginTop: 16,
                  padding: '12px 16px',
                  border: '1px solid #d9d9d9',
                  borderRadius: 8,
                  background: '#fafafa',
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                }}>
                  <div>
                    <Text strong>
                      <FileZipOutlined style={{ marginRight: 6 }} />
                      Skill 包下载
                    </Text>
                    <Text type="secondary" style={{ marginLeft: 12, fontSize: 12 }}>
                      包含 SKILL.md 和 examples.md，打包为 .zip 文件供 Hermes Agent 部署使用
                    </Text>
                  </div>
                  <Space>
                    <Badge count={mergePendingCount} size="small" offset={[6, -2]}>
                      <Button
                        icon={<MergeCellsOutlined />}
                        onClick={handleMergeSkill}
                        disabled={!skillId}
                      >
                        合流自演进版本
                      </Button>
                    </Badge>
                    <Button
                      type="primary"
                      icon={<DownloadOutlined />}
                      onClick={handleExport}
                      disabled={!skillMarkdown}
                    >
                      下载 .zip
                    </Button>
                  </Space>
                </div>
              </div>
            ),
          },
        ]} />
      </div>

      {/* === 新建 Skill 文件弹窗 === */}
      <Modal
        title="新建文件"
        open={newFileModalOpen}
        onOk={handleCreateFile}
        onCancel={() => { setNewFileModalOpen(false); setNewFileName(''); setNewFileContent(''); }}
        confirmLoading={creatingFile}
        okText="创建"
        cancelText="取消"
      >
        <Form layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="文件名" required>
            <Input
              placeholder="如 config.py, utils.py, data.txt"
              value={newFileName}
              onChange={e => setNewFileName(e.target.value)}
              onPressEnter={handleCreateFile}
            />
          </Form.Item>
          <Form.Item label="初始内容（可选）">
            <TextArea
              rows={4}
              placeholder="文件初始内容..."
              value={newFileContent}
              onChange={e => setNewFileContent(e.target.value)}
            />
          </Form.Item>
        </Form>
      </Modal>

      {/* === 重命名文件弹窗 === */}
      <Modal
        title="重命名文件"
        open={renameModalOpen}
        onOk={handleConfirmRename}
        onCancel={() => { setRenameModalOpen(false); setRenamingFileId(null); }}
        confirmLoading={renaming}
        okText="确定"
        cancelText="取消"
      >
        <Form layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="新文件名" required>
            <Input
              value={renameNewName}
              onChange={e => setRenameNewName(e.target.value)}
              onPressEnter={handleConfirmRename}
            />
          </Form.Item>
        </Form>
      </Modal>

      {/* === 文件版本历史弹窗 === */}
      <Modal
        title="文件版本历史"
        open={fileVersionModalOpen}
        onCancel={() => { setFileVersionModalOpen(false); setSelectedFileVersionId(null); }}
        footer={null}
        width={600}
      >
        {loadingFileVersions ? (
          <Spin style={{ display: 'block', textAlign: 'center', padding: 24 }} />
        ) : fileVersions.length === 0 ? (
          <Empty description="暂无版本历史，保存文件后将自动创建版本快照" image={Empty.PRESENTED_IMAGE_SIMPLE} />
        ) : (
          <div>
            <Select
              style={{ width: '100%', marginBottom: 8 }}
              placeholder="选择版本查看内容..."
              value={selectedFileVersionId}
              onChange={handleFileVersionChange}
              allowClear
              options={fileVersions.map(v => ({
                label: `v${v.versionNumber} · ${v.changedBy || '未知'} · ${v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}`,
                value: v.id,
              }))}
            />
            <Table
              dataSource={fileVersions}
              rowKey="id"
              size="small"
              pagination={false}
              columns={[
                { title: '版本', dataIndex: 'versionNumber', key: 'versionNumber', width: 60,
                  render: (v: number) => <Tag>v{v}</Tag> },
                { title: '变更说明', dataIndex: 'changeDescription', key: 'changeDescription', ellipsis: true },
                { title: '变更人', dataIndex: 'changedBy', key: 'changedBy', width: 80 },
                { title: '时间', dataIndex: 'createdAt', key: 'createdAt', width: 140,
                  render: (t: string) => t ? new Date(t).toLocaleString('zh-CN') : '-' },
                { title: '操作', key: 'action', width: 60,
                  render: (_: any, record: SkillFileVersionDto) => (
                    <Popconfirm
                      title="确定删除此版本？"
                      onConfirm={() => handleDeleteFileVersion(record.id)}
                      okText="确定"
                      cancelText="取消"
                    >
                      <Button size="small" danger type="text" icon={<DeleteOutlined />} />
                    </Popconfirm>
                  ),
                },
              ]}
            />
          </div>
        )}
      </Modal>

      {/* === AI 生成 SKILL.md 弹窗 === */}
      <Modal
        title="生成 SKILL.md"
        open={generateModalOpen}
        onCancel={() => { setGenerateModalOpen(false); setGeneratePhase('config'); setGenerateStreamContent(''); }}
        width={800}
        footer={generatePhase === 'config' ? [
          <Button key="cancel" onClick={() => setGenerateModalOpen(false)}>取消</Button>,
          <Button key="compile" type="primary" icon={<RobotOutlined />} onClick={handleGenerateStream}>开始生成</Button>,
        ] : [
          <Button key="close" onClick={() => {
            setGenerateModalOpen(false);
            setGeneratePhase('config');
            setGenerateStreamContent('');
          }}>关闭</Button>,
          (generatePhase === 'done' || generatePhase === 'paused') && (
            <Button key="apply" type="primary" onClick={() => {
              skillMarkdownRef.current = generateStreamContent;
              setSkillMarkdown(generateStreamContent);
              handleSaveSkill(true, generateStreamContent);
              setGenerateModalOpen(false);
              setGeneratePhase('config');
              setGenerateStreamContent('');
            }}>应用结果并保存</Button>
          ),
        ]}
      >
        {generatePhase === 'config' && (
          <>
            <Row gutter={16} style={{ marginBottom: 12 }}>
              <Col span={8}>
                <Text strong>选择模型 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <Select
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder="选择生成模型"
                  value={generateModelKey || undefined}
                  onChange={setGenerateModelKey}
                  allowClear showSearch
                  optionFilterProp="label"
                  notFoundContent={activeProviders.length === 0 ? '暂无可用的模型供应商，请先在模型管理中配置' : '无匹配模型'}
                  options={activeProviders.flatMap(p =>
                    (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                      value: `${p.id}::${m.modelId}`,
                      label: `${m.name} · ${p.name}`,
                    })),
                  )}
                />
              </Col>
              <Col span={16}>
                <Text strong>SOP 预览</Text>
                <div style={{ marginTop: 4, padding: 8, background: '#f9f9f9', borderRadius: 6, fontSize: 12, maxHeight: 100, overflow: 'auto', fontFamily: 'monospace', whiteSpace: 'pre-wrap' }}>
                  {markdownContent?.substring(0, 500)}{(markdownContent?.length || 0) > 500 ? '...' : ''}
                </div>
              </Col>
            </Row>
            <div>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <Text strong>生成提示词</Text>
                <Button type="link" size="small" onClick={() => setShowGeneratePromptEditor(!showGeneratePromptEditor)}>
                  {showGeneratePromptEditor ? '收起' : '展开编辑'}
                </Button>
              </div>
              {showGeneratePromptEditor ? (
                <TextArea rows={8} value={generatePrompt} onChange={e => setGeneratePrompt(e.target.value)}
                  style={{ marginTop: 4, fontFamily: 'monospace', fontSize: 12 }} />
              ) : (
                <div style={{ marginTop: 4, padding: 8, background: '#fff', border: '1px solid #d9d9d9', borderRadius: 6, fontSize: 12, color: '#666', cursor: 'pointer', maxHeight: 60, overflow: 'hidden' }}
                  onClick={() => setShowGeneratePromptEditor(true)}>
                  {generatePrompt || '点击展开编辑提示词'}
                </div>
              )}
            </div>
          </>
        )}
        {(generatePhase === 'streaming' || generatePhase === 'done' || generatePhase === 'paused') && (
          <div>
            <div style={{ marginBottom: 8 }}>
              {generatePhase === 'streaming' && <Tag icon={<LoadingOutlined spin />} color="processing">生成中...</Tag>}
              {generatePhase === 'done' && <Tag icon={<CheckCircleOutlined />} color="success">生成完成</Tag>}
              {generatePhase === 'paused' && <Tag color="warning">已停止</Tag>}
            </div>
            <div ref={generateModalOutputRef} style={{
              background: '#f5f5f5', borderRadius: 8, padding: 16, maxHeight: 400, overflow: 'auto',
              fontFamily: 'monospace', fontSize: 13, whiteSpace: 'pre-wrap',
            }}>
              {generateStreamContent || (generatePhase === 'streaming' && <span style={{ borderRight: '2px solid #1677ff' }}> </span>)}
            </div>
          </div>
        )}
      </Modal>

      {/* === 合流自演进技能确认弹窗 === */}
      <Modal
        title="合流自演进版本"
        open={mergeModalOpen}
        onOk={handleMergeConfirm}
        onCancel={() => setMergeModalOpen(false)}
        confirmLoading={merging}
        okText="合流为共享新版本"
        cancelText="取消"
        width={720}
        okButtonProps={{ disabled: !mergeEvolvedContent }}
      >
        <div style={{ marginBottom: 8 }}>
          <Text strong>技能：</Text>
          <Text code>{mergeSkillName}</Text>
        </div>
        <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center' }}>
          <Text type="secondary" style={{ fontSize: 12 }}>选择要合流的用户副本：</Text>
          <Select
            style={{ width: 260, marginLeft: 8 }}
            value={mergeOwnerKey || undefined}
            onChange={(v: string) => {
              setMergeOwnerKey(v);
              setMergeEvolvedContent('');
              fetchOwnerContent(v, mergeSkillName);
            }}
            options={mergeOwners.map(o => ({
              value: o.usernameKey,
              label: `${o.isSelf ? `${o.username}（本人）` : o.username}${o.pending ? ' · 待合流' : ''}`,
            }))}
            placeholder="选择用户"
          />
          <Text type="secondary" style={{ marginLeft: 12, fontSize: 12 }}>
            将回写为共享 Skill 的新版本快照
          </Text>
        </div>
        <div style={{
          background: '#fafafa', border: '1px solid #e5e5e5', borderRadius: 8,
          padding: 12, maxHeight: 400, overflow: 'auto',
          fontFamily: 'monospace', fontSize: 12, whiteSpace: 'pre-wrap',
        }}>
          {loadingMergeContent ? <Spin /> : mergeEvolvedContent}
        </div>
      </Modal>
    </div>
  );
};

export default SopEditor;
