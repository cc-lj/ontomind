import type { ModelConfig, ModelProvider } from '@/types';

/** 判断模型是否为 embedding 模型：能力标签含 embedding，或 name/modelId 含 embed。
 * 与后端 hermes._is_embedding_model 保持一致，避免 embedding 模型被误选为对话模型。
 * capabilities 后端存 JSON 字符串（TEXT 列），前端类型声明为数组，这里两种形态都兼容。 */
export function isEmbeddingModel(m: ModelConfig): boolean {
  const raw: unknown = m.capabilities;
  const caps: string[] = [];
  if (Array.isArray(raw)) {
    caps.push(...raw.map(c => String(c).toLowerCase()));
  } else if (typeof raw === 'string' && raw.trim()) {
    try {
      const parsed = JSON.parse(raw);
      if (Array.isArray(parsed)) caps.push(...parsed.map((c: unknown) => String(c).toLowerCase()));
      else caps.push(raw.trim().toLowerCase());
    } catch {
      caps.push(raw.trim().toLowerCase());
    }
  }
  if (caps.includes('embedding')) return true;
  return `${m.name || ''} ${m.modelId || ''}`.toLowerCase().includes('embed');
}

/** 从模型列表里取第一个非 embedding 的对话模型。 */
export function firstChatModel(models: ModelConfig[] | null | undefined): ModelConfig | undefined {
  return (models || []).find(m => !isEmbeddingModel(m));
}

/** 遍历供应商列表，返回第一个非 embedding 对话模型对应的 key（providerId::modelId），找不到返回 undefined。 */
export function firstChatModelKey(providers: ModelProvider[] | null | undefined): string | undefined {
  for (const p of providers || []) {
    const chatModel = firstChatModel(p.models);
    if (chatModel) return `${p.id}::${chatModel.modelId}`;
  }
  return undefined;
}
