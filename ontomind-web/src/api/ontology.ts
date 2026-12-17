import client from './client';
import { getToken } from '@/utils/auth';
import type {
  Ontology,
  OntologyExtractionResult,
  SparqlQueryResult,
  ValidationReport,
} from '@/types';

/** 修复 JSON 尾部逗号等常见 LLM 输出问题 */
function fixTrailingCommas(s: string): string {
  return s.replace(/,\s*([}\]])/g, '$1');
}

/** 清理 LLM 生成的 TTL 内容：压缩连续空行，确保本体头部后无多余空行 */
function cleanTtlContent(ttl: string): string {
  if (!ttl) return ttl;
  // 1. 压缩连续空行：3+ 换行 → 2 换行（即 1 个空行）
  ttl = ttl.replace(/\n{3,}/g, '\n\n');
  // 2. 确保 : a owl:Ontology . 之后最多 1 个空行
  ttl = ttl.replace(/(:\s+a\s+owl:Ontology\s*\.)\s*\n{2,}/g, '$1\n\n');
  // 3. 去除首尾空白
  return ttl.trim();
}

/** 尝试解析 JSON，失败时返回 null */
function tryParse(s: string): any {
  try { return JSON.parse(s); } catch { return null; }
}

/** 尝试从文本中解析 JSON，支持纯JSON、markdown代码块、{}段落，自动修复尾部逗号等 */
function tryParseJson(text: string): any {
  if (!text) return null;

  // 1. 直接解析
  let result = tryParse(text) || tryParse(fixTrailingCommas(text));
  if (result) return result;

  // 2. 提取最后一个 markdown 代码块（贪婪匹配，避免内部嵌套 ``` 符号）
  const lastBlock = text.match(/```(?:json)?\s*\n?([\s\S]*)\n?```$/);
  if (lastBlock) {
    const trimmed = lastBlock[1].trim();
    result = tryParse(trimmed) || tryParse(fixTrailingCommas(trimmed));
    if (result) return result;
  }

  // 3. 匹配所有 markdown 代码块
  const lazyMatches = [...text.matchAll(/```(?:json)?\s*\n?([\s\S]*?)\n?```/g)];
  for (const m of lazyMatches) {
    const trimmed = m[1].trim();
    result = tryParse(trimmed) || tryParse(fixTrailingCommas(trimmed));
    if (result) return result;
  }

  // 4. 截取 { } 段落
  const s = text.indexOf('{'), e = text.lastIndexOf('}');
  if (s !== -1 && e > s) {
    const substr = text.substring(s, e + 1);
    result = tryParse(substr) || tryParse(fixTrailingCommas(substr));
    if (result) return result;
  }

  return null;
}

/**
 * 本体管理 API
 */

/** 获取本体列表 */
export async function getOntologyList(): Promise<Ontology[]> {
  const res: any = await client.get('/ontologies');
  // 兼容新旧格式：新格式为 {content, totalElements, ...}, 旧格式为数组
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取单个本体 */
export async function getOntology(id: string): Promise<Ontology> {
  const res: any = await client.get(`/ontologies/${id}`);
  return res.data;
}

/** 创建本体 */
export async function createOntology(data: { name: string; description?: string; industryOntology?: string }): Promise<Ontology> {
  const res: any = await client.post('/ontologies', data);
  window.dispatchEvent(new CustomEvent('ontology-changed'));
  return res.data;
}

/** 更新本体 */
export async function updateOntology(id: string, data: Partial<{ name: string; description: string; status: string }>): Promise<Ontology> {
  const res: any = await client.put(`/ontologies/${id}`, data);
  return res.data;
}

/** 删除本体 */
export async function deleteOntology(id: string): Promise<void> {
  await client.delete(`/ontologies/${id}`);
  window.dispatchEvent(new CustomEvent('ontology-changed'));
}

/** 批量删除本体 */
export async function batchDeleteOntologies(ids: string[]): Promise<{
  total: number;
  deleted: number;
  failed: number;
  errors: { id: string; error: string }[];
}> {
  const res: any = await client.delete('/ontologies/batch', { data: ids });
  window.dispatchEvent(new CustomEvent('ontology-changed'));
  return res.data;
}

/** 从 done 事件中安全提取 result，确保所有字段都有默认值 */
function safeExtractResult(data: any): any {
  const result = data.result;

  // 找到任何包含 name 或 classes 或 ttlContent 的有效结果
  if (result && typeof result === 'object' && (result.name || result.classes || result.ttlContent)) {
    return {
      name: result.name || '',
      description: result.description || '',
      classes: Array.isArray(result.classes) ? result.classes : [],
      objectProperties: Array.isArray(result.objectProperties) ? result.objectProperties : [],
      dataProperties: Array.isArray(result.dataProperties) ? result.dataProperties : [],
      individuals: Array.isArray(result.individuals) ? result.individuals : [],
      rules: Array.isArray(result.rules) ? result.rules : [],
      ttlContent: cleanTtlContent(result.ttlContent || ''),
      shaclConstraints: Array.isArray(result.shaclConstraints) ? result.shaclConstraints : [],
      alignments: Array.isArray(result.alignments) ? result.alignments : [],
      axioms: Array.isArray(result.axioms) ? result.axioms : [],
    };
  }

  // 从 raw_text 尝试解析（Python 端解析失败时的兜底结果）
  const rawText = data.raw_text || '';
  if (rawText) {
    const parsed = tryParseJson(rawText);
    if (parsed && typeof parsed === 'object' && (parsed.name || parsed.classes || parsed.ttlContent)) {
      return {
        name: parsed.name || '',
        description: parsed.description || '',
        classes: Array.isArray(parsed.classes) ? parsed.classes : [],
        objectProperties: Array.isArray(parsed.objectProperties) ? parsed.objectProperties : [],
        dataProperties: Array.isArray(parsed.dataProperties) ? parsed.dataProperties : [],
        individuals: Array.isArray(parsed.individuals) ? parsed.individuals : [],
        rules: Array.isArray(parsed.rules) ? parsed.rules : [],
        ttlContent: cleanTtlContent(parsed.ttlContent || ''),
        shaclConstraints: Array.isArray(parsed.shaclConstraints) ? parsed.shaclConstraints : [],
        alignments: Array.isArray(parsed.alignments) ? parsed.alignments : [],
        axioms: Array.isArray(parsed.axioms) ? parsed.axioms : [],
      };
    }

    // JSON 完全无法解析时，尝试从 raw_text 中直接提取 TTL 内容
    const extractedTtl = extractTtlFromRawText(rawText);
    if (extractedTtl) {
      console.warn('结构化提取JSON解析失败，退回原始文本尝试提取TTL内容');
      return {
        name: '', description: '', classes: [],
        objectProperties: [], dataProperties: [], rules: [],
        ttlContent: cleanTtlContent(extractedTtl),
      };
    }
  }

  return null;
}

/** 从原始文本中尝试提取 TTL 内容 */
function extractTtlFromRawText(text: string): string {
  if (!text) return '';

  // 1. 尝试提取第一个 ```ttl ... ``` 代码块
  const ttlBlock = text.match(/```(?:ttl|turtle)?\s*\n?([\s\S]*?)\n?```/i);
  if (ttlBlock && ttlBlock[1].includes('@prefix')) {
    return cleanTtlContent(ttlBlock[1].trim());
  }

  // 2. 尝试提取最后一个 ```ttl ... ``` 代码块（贪婪匹配）
  const lastTtlBlock = text.match(/```(?:ttl|turtle)?\s*\n?([\s\S]*)\n?```$/i);
  if (lastTtlBlock && lastTtlBlock[1].includes('@prefix')) {
    return cleanTtlContent(lastTtlBlock[1].trim());
  }

  // 3. 尝试从 @prefix 开始到文本末尾
  const prefixIdx = text.indexOf('@prefix');
  if (prefixIdx >= 0) {
    // 取从 @prefix 到文本末尾，去除可能残留的 ``` 标记
    let ttl = text.substring(prefixIdx).replace(/```\s*$/g, '').trim();
    if (ttl.includes('owl:Class') || ttl.includes('owl:Ontology') || ttl.includes('rdfs:subClassOf')) {
      return cleanTtlContent(ttl);
    }
  }

  return '';
}

/** 流式导入 Markdown 并实时返回 LLM 提取结果 */
export async function importFromMarkdownStream(
  fileId: string,
  providerId: string,
  modelId: string,
  systemPrompt: string,
  domainId: string,
  onChunk: (content: string) => void,
  onDone: (result: OntologyExtractionResult) => void,
  onError: (error: string) => void,
  signal?: AbortSignal,
  onStatus?: (message: string) => void,
  onWarning?: (message: string) => void,
  onReasoning?: (chunk: string) => void,
): Promise<void> {
  const baseURL = '/ontomind/api/v1';
  const token = getToken();
  const headers: Record<string, string> = {};
  if (token) {
    headers['Authorization'] = `Bearer ${token}`;
  }

  // 使用 URL 参数传递 fileId 等参数（与 fileToMarkdownStream 相同的方式）
  const params = new URLSearchParams();
  if (fileId) params.append('fileId', fileId);
  if (providerId) params.append('providerId', providerId);
  if (modelId) params.append('modelId', modelId);
  if (domainId) params.append('domainId', domainId);

  // systemPrompt 可能很长，通过 POST body 传递
  const body = systemPrompt ? JSON.stringify({ systemPrompt }) : undefined;
  if (body) {
    headers['Content-Type'] = 'application/json';
  }

  const res = await fetch(`${baseURL}/ontologies/import-markdown-stream?${params.toString()}`, {
    method: 'POST',
    headers,
    body,
    signal,
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => '');
    onError(`HTTP ${res.status}: ${errText}`);
    return;
  }

  const reader = res.body!.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let fullContent = '';
  let doneReceived = false;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;

    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';

    for (const line of lines) {
      if (line.startsWith(':') || line.trim() === '') continue; // 跳过 SSE 注释和空行
      if (line.startsWith('data:')) {
        const jsonStr = line.slice(5).trim();
        try {
          const data = JSON.parse(jsonStr);
          // [DIAG] 收到SSE事件
          if (data.content && (fullContent.length < 300 || fullContent.length % 10000 < data.content.length)) {
            console.log('[SSE] chunk累计', fullContent.length + data.content.length, '字符');
          }
          if (data.error) {
            onError(data.message || '格式提取失败');
            return;
          }
          if (data.done) {
            console.log('[SSE] done事件到达, rawText长度:', data.raw_text?.length, 'result存在:', !!data.result);
            doneReceived = true;
            const result = safeExtractResult(data);
            if (result) {
              onDone(result as OntologyExtractionResult);
            } else {
              // 结构化解析失败，尝试从原始文本提取TTL
              const rawText = data.raw_text || fullContent || '';
              const hint = rawText.length > 200 ? rawText.substring(0, 200) + '...' : rawText;
              console.warn('结构化提取JSON解析失败，原始文本前200字:', hint);
              const extractedTtl = extractTtlFromRawText(rawText);
              onDone({
                name: '', description: '', classes: [],
                objectProperties: [], dataProperties: [], rules: [],
                ttlContent: extractedTtl || cleanTtlContent(rawText),
              } as OntologyExtractionResult);
            }
            return;
          }
          if (data.content) {
            fullContent += data.content;
            onChunk(data.content);
          }
          if (data.reasoning) {
            if (onReasoning) {
              onReasoning(data.reasoning);
            }
          }
          if (data.status) {
            if (onStatus) {
              onStatus(data.message || data.status);
            } else {
              console.log(`提取状态: ${data.message || data.status}`);
            }
          }
          if (data.warning) {
            if (onWarning) {
              onWarning(data.message || '');
            } else {
              console.warn(`提取警告: ${data.message || ''}`);
            }
          }
        } catch (e: any) {
          console.warn('[SSE] JSON parse或处理失败:', e?.message, 'jsonStr前100字:', jsonStr?.substring(0, 100));
        }
      }
    }
  }

  // 处理 buffer 中可能残留的最后一行
  if (buffer.trim().startsWith('data:')) {
    const jsonStr = buffer.trim().slice(5).trim();
    try {
      const data = JSON.parse(jsonStr);
      if (data.error) {
        onError(data.message || '格式提取失败');
        return;
      }
      if (data.done) {
        doneReceived = true;
        const result = safeExtractResult(data);
        if (result) {
          onDone(result as OntologyExtractionResult);
        } else {
          const rawText = data.raw_text || fullContent || '';
          console.warn('结构化提取JSON解析失败(buffer)');
          const extractedTtl = extractTtlFromRawText(rawText);
          onDone({
            name: '', description: '', classes: [],
            objectProperties: [], dataProperties: [], rules: [],
            ttlContent: extractedTtl || rawText,
          } as OntologyExtractionResult);
        }
        return;
      }
      if (data.content) {
        fullContent += data.content;
        onChunk(data.content);
      }
      if (data.status) {
        if (onStatus) {
          onStatus(data.message || data.status);
        } else {
          console.log(`提取状态: ${data.message || data.status}`);
        }
      }
      if (data.warning) {
        if (onWarning) {
          onWarning(data.message || '');
        } else {
          console.warn(`提取警告: ${data.message || ''}`);
        }
      }
    } catch {
      // 忽略
    }
  }

  // 格式异常（未收到 done 事件），尝试从累积内容中进行 JSON 解析
  if (!doneReceived && fullContent) {
    const result = tryParseJson(fullContent);
    if (result && typeof result === 'object') {
      const safeResult: any = {
        name: result.name || '',
        description: result.description || '',
        classes: Array.isArray(result.classes) ? result.classes : [],
        objectProperties: Array.isArray(result.objectProperties) ? result.objectProperties : [],
        dataProperties: Array.isArray(result.dataProperties) ? result.dataProperties : [],
        rules: Array.isArray(result.rules) ? result.rules : [],
        ttlContent: cleanTtlContent(result.ttlContent || ''),
        shaclConstraints: Array.isArray(result.shaclConstraints) ? result.shaclConstraints : [],
        alignments: Array.isArray(result.alignments) ? result.alignments : [],
        axioms: Array.isArray(result.axioms) ? result.axioms : [],
      };
      onDone(safeResult as OntologyExtractionResult);
    } else {
      onError('结构化提取完成的事件解析失败，LLM 输出格式不符合 JSON 规范');
    }
  } else if (!doneReceived) {
    onError('格式提取异常，连接未收到完成信号');
  }
}

/** 保存提取结果为本体（含 TTL 文件） */
export async function saveExtraction(ontologyId: string, data: OntologyExtractionResult): Promise<Ontology> {
  const res: any = await client.post(`/ontologies/${ontologyId}/save-extraction`, data);
  return res.data;
}

/** 获取本体 TTL 内容 */
export async function getTtlContent(ontologyId: string): Promise<string> {
  const res: any = await client.get(`/ontologies/${ontologyId}/ttl`);
  return res.data;
}

/** 更新本体 TTL 内容（后端会校验 TTL 合法性并同步 DB/TDB2） */
export async function updateTtlContent(ontologyId: string, content: string): Promise<void> {
  const res: any = await client.put(`/ontologies/${ontologyId}/ttl`, { content });
  // 拦截器只对 HTTP 4xx/5xx 抛错，Result.error 需要在此显式转异常，避免非法 TTL 被当成保存成功
  if (res && res.code != null && res.code !== 200) {
    throw new Error(res.message || 'TTL 保存失败');
  }
}

/** 检测 SWRL 原子撞车（同一 BuiltinAtom 有多份 swrl:builtin） */
export async function detectSwrlCollision(ontologyId: string): Promise<{ hasCollision: boolean; atoms: string[] }> {
  const res: any = await client.get(`/ontologies/${ontologyId}/swrl-collision`);
  return res.data;
}

/** 以 DB 规则为权威源重建 TTL 的 SWRL 段（清除撞车旧原子） */
export async function rebuildSwrlSection(ontologyId: string): Promise<{ rebuilt: boolean; remainingCollision: number; message?: string }> {
  const res: any = await client.post(`/ontologies/${ontologyId}/rebuild-swrl`);
  return res.data;
}

/** 执行 SPARQL 查询 */
export async function executeSparqlQuery(ontologyId: string, query: string): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/sparql`, { query });
  return res.data;
}

/** 本体知识库概览统计：读取加载时持久化的三元组/实例/类计数，缺失字段为 null。
 *  classStats 为按类实例统计（超大库在线 GROUP BY 会超时，故离线持久化），null 表示尚未回填。
 *  refresh=true 时后端强制重算全部统计（含按类统计），先标记陈旧返回 classStats=null，前端据此轮询新值。 */
export async function getOntologyOverviewStats(ontologyId: string, refresh?: boolean): Promise<{
  modelName?: string;
  triplesCount: number | null;
  /** 实例命名图占用磁盘空间（字节，后端按三元组总数估算；与「三元组总数」同步为 null） */
  storageSizeBytes: number | null;
  instanceCount: number | null;
  classCount: number | null;
  classStats?: Array<{ type: string; label: string; count: string | number }> | null;
} | null> {
  const res: any = await client.get(`/ontologies/${ontologyId}/overview-stats`, {
    params: refresh ? { refresh: true } : undefined,
  });
  return res.data ?? null;
}

/** 获取对象类型列表 */
export async function getObjectTypes(ontologyId: string): Promise<any[]> {
  const res: any = await client.get(`/ontologies/${ontologyId}/object-types`);
  return res.data || [];
}

/** 获取本体个体列表 */
export async function getIndividuals(ontologyId: string): Promise<any[]> {
  const res: any = await client.get(`/ontologies/${ontologyId}/individuals`);
  return res.data || [];
}

/** 创建对象类型 */
export async function createObjectType(ontologyId: string, data: { iri: string; label: string; parentIri?: string; description?: string; propertiesJson?: string }): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/object-types`, data);
  return res.data;
}

/** 更新对象类型 */
export async function updateObjectType(ontologyId: string, objectTypeId: string, data: { iri?: string; label?: string; parentIri?: string; description?: string; propertiesJson?: string }): Promise<any> {
  const res: any = await client.put(`/ontologies/${ontologyId}/object-types/${objectTypeId}`, data);
  return res.data;
}

/** 删除对象类型 */
export async function deleteObjectType(ontologyId: string, objectTypeId: string): Promise<void> {
  await client.delete(`/ontologies/${ontologyId}/object-types/${objectTypeId}`);
}

/** 更新对象类型位置 */
export async function updateObjectPosition(
  ontologyId: string,
  objectTypeId: string,
  position: { x: number; y: number }
): Promise<any> {
  const res: any = await client.put(`/ontologies/${ontologyId}/object-types/${objectTypeId}/position`, position);
  return res.data;
}

/** 获取关系类型列表 */
export async function getLinkTypes(ontologyId: string): Promise<any[]> {
  const res: any = await client.get(`/ontologies/${ontologyId}/link-types`);
  return res.data || [];
}

/** 获取 SWRL 规则构建词汇表（聚合类 + 对象属性 + 数据属性 + builtins），用于解析中文标签 */
export async function getSwrlVocabulary(ontologyId: string): Promise<{
  classes: any[];
  objectProperties: any[];
  dataProperties: any[];
  builtins: any[];
}> {
  const res: any = await client.get(`/ontologies/${ontologyId}/swrl-vocabulary`);
  return res.data || { classes: [], objectProperties: [], dataProperties: [], builtins: [] };
}

/** 获取对象属性/数据属性统计（与后端版本列表口径一致） */
export async function getPropertyStats(ontologyId: string): Promise<{ objectPropertyCount: number; dataPropertyCount: number }> {
  const res: any = await client.get(`/ontologies/${ontologyId}/property-stats`);
  return res.data || { objectPropertyCount: 0, dataPropertyCount: 0 };
}

/** 创建关系类型 */
export async function createLinkType(ontologyId: string, data: { iri: string; label: string; sourceType: string; targetType: string; description?: string }): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/link-types`, data);
  return res.data;
}

/** 更新关系类型 */
export async function updateLinkType(ontologyId: string, linkTypeId: string, data: { iri?: string; label?: string; sourceType?: string; targetType?: string; description?: string }): Promise<any> {
  const res: any = await client.put(`/ontologies/${ontologyId}/link-types/${linkTypeId}`, data);
  return res.data;
}

/** 删除关系类型 */
export async function deleteLinkType(ontologyId: string, linkTypeId: string): Promise<void> {
  await client.delete(`/ontologies/${ontologyId}/link-types/${linkTypeId}`);
}

/** 验证本体一致性 */
export async function validateOntology(ontologyId: string): Promise<ValidationReport> {
  const res: any = await client.post(`/ontologies/${ontologyId}/validate`);
  return res.data;
}

/** 自动修复本体校验问题 */
export async function autoFixOntology(ontologyId: string, selectedErrorIndices: number[], selectedWarningIndices?: number[]): Promise<any> {
  const body: any = { selectedErrorIndices };
  if (selectedWarningIndices && selectedWarningIndices.length > 0) {
    body.selectedWarningIndices = selectedWarningIndices;
  }
  const res: any = await client.post(`/ontologies/${ontologyId}/auto-fix`, body);
  return res.data;
}

/** HermiT OWL 2 DL 推理验证 */
export async function hermitReason(ontologyId: string): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/hermit-reason`);
  if (res.code !== 200) {
    throw new Error(res.message || 'HermiT 推理失败');
  }
  return res.data;
}

/** Pellet OWL 2 DL 推理验证 */
export async function pelletReason(ontologyId: string): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/pellet-reason`);
  if (res.code !== 200) {
    throw new Error(res.message || 'Pellet 推理失败');
  }
  return res.data;
}

/** 从数据库重新生成并下载 TTL 文件 */
export async function regenerateTtl(ontologyId: string): Promise<void> {
  const res: any = await client.post(`/ontologies/${ontologyId}/regenerate-ttl`);
  if (res.code !== undefined && res.code !== 200) {
    throw new Error(res.message || '重新生成 TTL 失败');
  }
}

/** 导出本体 Markdown 文档 */
export async function exportOntologyMarkdown(ontologyId: string): Promise<Blob> {
  const res = await client.get(`/ontologies/${ontologyId}/export-markdown`, {
    responseType: 'blob',
  });
  return res as unknown as Blob;
}

/** 重命名本体版本 */
export async function renameOntologyVersion(id: string, data: { name?: string; versionName?: string }): Promise<any> {
  const res: any = await client.put(`/ontologies/${id}/rename`, data);
  return res.data;
}

/** 导出本体 */
export async function exportOntology(ontologyId: string, format?: string): Promise<Blob> {
  // responseType: 'blob' 时，axios 拦截器返回的 response.data 就是 Blob 本身
  // 因此再返回 .data 会失败，Blob 没有 .data 属性，所以直接返回 res
  const res = await client.get(`/ontologies/${ontologyId}/export`, {
    params: { format: format || 'TURTLE' },
    responseType: 'blob',
  });
  // res 已经是 response.data，因此无需再取一层得到 Blob
  return res as unknown as Blob;
}

/** 获取本体版本列表 */
export async function getOntologyVersions(ontologyId: string): Promise<any[]> {
  const res: any = await client.get(`/ontologies/${ontologyId}/versions`);
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取所有本体版本（可按名称过滤） */
export async function getAllOntologyVersions(name?: string): Promise<any[]> {
  const res: any = await client.get('/ontologies/versions', { params: name ? { name } : {} });
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 保存提取结果为新版本 */
export async function saveOntologyVersion(data: {
  name: string;
  versionName?: string;
  description?: string;
  classes: any[];
  objectProperties: any[];
  dataProperties: any[];
  individuals?: any[];
  rules?: any[];
  ttlContent?: string;
  sourceMdFileName?: string;
  sourceMdFileId?: string;
  sourceModelName?: string;
  /** 增量合并来源（基线版本 + 增量版本） */
  mergeSource?: string;
  providerId?: string;
  modelId?: string;
  domainId?: string;
  shaclConstraints?: any[];
  alignments?: any[];
  axioms?: string[];
}): Promise<any> {
  const res: any = await client.post('/ontologies/save-version', data);
  if (res.code && res.code !== 200) {
    throw new Error(res.message || '保存失败');
  }
  window.dispatchEvent(new CustomEvent('ontology-changed'));
  return res.data;
}

/** 直接导入 TTL 本体模型文件 */
export async function importTtlFile(fileId: string, name: string, versionName?: string): Promise<any> {
  const params = new URLSearchParams();
  params.append('fileId', fileId);
  params.append('name', name);
  if (versionName) params.append('versionName', versionName);
  const res: any = await client.post(`/ontologies/import-ttl?${params.toString()}`);
  if (res.code && res.code !== 200) {
    throw new Error(res.message || '导入失败');
  }
  window.dispatchEvent(new CustomEvent('ontology-changed'));
  return res.data;
}

// ==================== 业务规则 API ====================

/** 获取指定本体的业务规则列表 */
export async function getRulesByOntology(ontologyId: string): Promise<any[]> {
  const res: any = await client.get(`/rules/ontology/${ontologyId}?size=1000`);
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 从 TTL 同步 SWRL 规则 */
export async function syncSwrlRules(ontologyId: string): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/sync-swrl-rules`);
  return res.data;
}

/** 从 DB 同步规则到 TTL 文件 */
export async function syncRulesToTtl(ontologyId: string): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/sync-rules-to-ttl`);
  return res.data;
}

/** 创建业务规则 */
export async function createRule(data: any): Promise<any> {
  const res: any = await client.post('/rules', data);
  return res.data;
}

/** 更新业务规则 */
export async function updateRule(id: string, data: any): Promise<any> {
  const res: any = await client.put(`/rules/${id}`, data);
  return res.data;
}

/** 删除业务规则 */
export async function deleteRule(id: string): Promise<void> {
  await client.delete(`/rules/${id}`);
}

/** 启用规则 */
export async function activateRule(id: string): Promise<any> {
  const res: any = await client.post(`/rules/${id}/activate`);
  return res.data;
}

/** 停用规则 */
export async function deactivateRule(id: string): Promise<any> {
  const res: any = await client.post(`/rules/${id}/deactivate`);
  return res.data;
}

/** 获取后端统一管理的默认本体提取系统提示词 */
export async function fetchDefaultOntologyExtractionPrompt(): Promise<string> {
  const res: any = await client.get('/ontologies/extraction-default-prompt');
  return res?.data?.prompt || '';
}
