import dayjs from 'dayjs';

/**
 * 格式化日期时间
 * @param dateStr ISO 日期字符串
 * @param format 格式模板，默认 'YYYY-MM-DD HH:mm:ss'
 */
export function formatDateTime(dateStr?: string, format = 'YYYY-MM-DD HH:mm:ss'): string {
  if (!dateStr) return '-';
  return dayjs(dateStr).format(format);
}

/**
 * 格式化日期（不含时间）
 */
export function formatDate(dateStr?: string): string {
  return formatDateTime(dateStr, 'YYYY-MM-DD');
}

/**
 * 格式化文件大小
 * @param bytes 字节数
 */
export function formatFileSize(bytes?: number): string {
  if (!bytes || bytes === 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const k = 1024;
  const i = Math.floor(Math.log(bytes) / Math.log(k));
  return parseFloat((bytes / Math.pow(k, i)).toFixed(2)) + ' ' + units[i];
}

/**
 * 格式化持续时间（毫秒 → 可读字符串）
 */
export function formatDuration(ms?: number): string {
  if (!ms) return '-';
  if (ms < 1000) return `${ms}ms`;
  if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`;
  if (ms < 3600000) {
    const min = Math.floor(ms / 60000);
    const sec = Math.floor((ms % 60000) / 1000);
    return `${min}m ${sec}s`;
  }
  const hour = Math.floor(ms / 3600000);
  const min = Math.floor((ms % 3600000) / 60000);
  return `${hour}h ${min}m`;
}

/**
 * 截断文本
 */
export function truncateText(text: string, maxLength: number): string {
  if (text.length <= maxLength) return text;
  return text.slice(0, maxLength) + '...';
}

/**
 * 展示用命名图 URI：剥掉「换图不删图」清空/覆盖数据时追加的 __v<时间戳> 内部版本指纹，
 * 避免 UI 出现 http://…/实例名__v179…__v179… 这类噪声。仅作用于展示层，不改后端存储的真实 graph_uri。
 */
export function displayGraphUri(graphUri?: string): string {
  if (!graphUri) return '';
  return graphUri.replace(/(__v\d+)+$/, '');
}

/**
 * 数据源类型中文映射
 */
export const dataSourceTypeMap: Record<string, string> = {
  MYSQL: 'MySQL',
  POSTGRESQL: 'PostgreSQL',
  ORACLE: 'Oracle',
  GAUSSDB: 'GaussDB',
  DAMENG: '达梦 DM',
  DORIS: 'Apache Doris',
  STARROCKS: 'StarRocks',
  OCEANBASE: 'OceanBase',
  CLICKHOUSE: 'ClickHouse',
  HIVE: 'Hive',
  SQLSERVER: 'SQL Server',
  CSV: 'CSV 文件',
  EXCEL: 'Excel 文件',
  API: 'REST API',
};

/**
 * 构建任务状态中文映射
 */
export const buildStatusMap: Record<string, { text: string; color: string }> = {
  PENDING: { text: '等待中', color: 'default' },
  INITIALIZING: { text: '初始化中', color: 'processing' },
  PLANNING: { text: '规划中', color: 'processing' },
  EXECUTING: { text: '执行中', color: 'processing' },
  VERIFYING: { text: '验证中', color: 'processing' },
  COMPLETED: { text: '已完成', color: 'success' },
  FAILED: { text: '失败', color: 'error' },
  CANCELLED: { text: '已取消', color: 'warning' },
};

/**
 * 规则状态中文映射
 */
export const ruleStatusMap: Record<string, { text: string; color: string }> = {
  DRAFT: { text: '草稿', color: 'default' },
  ACTIVE: { text: '已激活', color: 'success' },
  INACTIVE: { text: '已停用', color: 'warning' },
  DEPRECATED: { text: '已废弃', color: 'error' },
};
