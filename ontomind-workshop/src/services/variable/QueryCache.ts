/**
 * 查询缓存
 * 缓存 SPARQL/聚合查询结果，按查询键去重
 * 支持 TTL 过期和手动失效
 */
interface CacheEntry<T> {
  data: T;
  timestamp: number;
  ttl: number; // 毫秒
}

export class QueryCache {
  private cache = new Map<string, CacheEntry<any>>();
  private defaultTTL: number;

  constructor(defaultTTLMs: number = 30_000) { // 默认 30 秒
    this.defaultTTL = defaultTTLMs;
  }

  /** 获取缓存值，如果过期或不存在返回 undefined */
  get<T>(key: string): T | undefined {
    const entry = this.cache.get(key);
    if (!entry) return undefined;
    if (Date.now() - entry.timestamp > entry.ttl) {
      this.cache.delete(key);
      return undefined;
    }
    return entry.data as T;
  }

  /** 设置缓存 */
  set<T>(key: string, data: T, ttl?: number): void {
    this.cache.set(key, {
      data,
      timestamp: Date.now(),
      ttl: ttl ?? this.defaultTTL,
    });
  }

  /** 检查是否存在有效缓存 */
  has(key: string): boolean {
    return this.get(key) !== undefined;
  }

  /** 使指定前缀的缓存失效 */
  invalidateByPrefix(prefix: string): void {
    for (const key of this.cache.keys()) {
      if (key.startsWith(prefix)) {
        this.cache.delete(key);
      }
    }
  }

  /** 使指定键的缓存失效 */
  invalidate(key: string): void {
    this.cache.delete(key);
  }

  /** 清空所有缓存 */
  clear(): void {
    this.cache.clear();
  }

  /** 获取缓存统计 */
  stats(): { total: number; expired: number } {
    let expired = 0;
    const now = Date.now();
    for (const entry of this.cache.values()) {
      if (now - entry.timestamp > entry.ttl) expired++;
    }
    return { total: this.cache.size, expired };
  }
}

/**
 * 查询键构建器
 * 为不同的查询参数构建唯一的缓存键
 */
export function buildQueryKey(
  type: string,
  params: Record<string, unknown>,
): string {
  const sorted = Object.entries(params)
    .filter(([_, v]) => v !== undefined && v !== null)
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([k, v]) => `${k}=${JSON.stringify(v)}`)
    .join('&');
  return `${type}:${sorted}`;
}
