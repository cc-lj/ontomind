import type { WorkshopApp } from '@workshop/types';

const STORAGE_KEY = 'ontomind_workshop_apps';

// ===== localStorage 持久化 =====
function loadApps(): WorkshopApp[] {
  try {
    const stored = localStorage.getItem(STORAGE_KEY);
    if (stored) {
      const parsed = JSON.parse(stored);
      if (Array.isArray(parsed) && parsed.length > 0) return parsed;
    }
  } catch { /* ignore */ }
  return [];
}

function saveApps(apps: WorkshopApp[]) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(apps));
  } catch { /* ignore quota errors */ }
}

// 初始化
let apps = loadApps();

const MOCK_OBJECT_TYPES = [
  {
    id: 'FlightDelay',
    name: '航班延误',
    properties: [
      { id: 'flightNo', name: '航班号', type: 'string' },
      { id: 'departure', name: '起飞机场', type: 'string' },
      { id: 'destination', name: '目的地', type: 'string' },
      { id: 'scheduledTime', name: '计划时间', type: 'datetime' },
      { id: 'delayMinutes', name: '延误时长(分)', type: 'number' },
      { id: 'urgency', name: '紧急度', type: 'enum' },
      { id: 'status', name: '状态', type: 'enum' },
      { id: 'reason', name: '延误原因', type: 'string' },
      { id: 'passengerCount', name: '乘客数', type: 'number' },
    ],
  },
];

const MOCK_ACTIONS = [
  { id: 'sop_reduce_urgency', name: '降低紧急度', description: '将航班延误紧急度降低一个级别', parameters: [
    { name: 'newLevel', type: 'enum', required: true },
    { name: 'reason', type: 'string', required: true },
  ]},
  { id: 'sop_mark_resolved', name: '标记已处理', description: '将延误事件标记为已处理', parameters: [
    { name: 'resolution', type: 'string', required: true },
  ]},
  { id: 'sop_escalate', name: '升级告警', description: '升级延误事件为高级别告警', parameters: [
    { name: 'escalationReason', type: 'string', required: true },
  ]},
];

// Simple mock delay helper
const delay = (ms: number) => new Promise(resolve => setTimeout(resolve, ms));

// In-memory store (initialized from localStorage above)
// let apps = [...MOCK_APPS]; — replaced by localStorage persistence

export function setupMockApi() {
  const originalRequest = (window as any).__mockRequest;
  if (originalRequest) return; // already set up

  // Intercept workshop API calls
  const originalFetch = window.fetch;
  // We use a simple approach: patch the axios instance at module level
  console.log('[Mock API] Workshop mock data layer active');
}

export function getMockApps() {
  return apps;
}

export function getMockApp(id: string) {
  return apps.find(a => a.id === id) || null;
}

export function createMockApp(data: Partial<WorkshopApp>): WorkshopApp {
  const newApp: WorkshopApp = {
    id: `app-${Date.now()}`,
    name: data.name || '未命名应用',
    description: data.description || '',
    icon: data.icon || 'app',
    ontologyModelId: data.ontologyModelId || '',
    pages: [{
      id: 'page_default', title: '页面 1', sections: [
        { id: 'section_default', title: '默认区域', type: 'column', collapsible: false, defaultCollapsed: false, order: 0 },
      ], widgets: [], layout: { cols: 12, rowHeight: 30, layouts: {} }, order: 0,
    }],
    variables: [], layers: [], events: [], overlays: [],
    theme: 'light', status: 'draft',
    createdAt: new Date().toISOString(), updatedAt: new Date().toISOString(), createdBy: 'admin',
  };
  apps.unshift(newApp);
  saveApps(apps);
  return newApp;
}

export function updateMockApp(id: string, data: Partial<WorkshopApp>): WorkshopApp | null {
  const idx = apps.findIndex(a => a.id === id);
  if (idx === -1) return null;
  apps[idx] = { ...apps[idx], ...data, updatedAt: new Date().toISOString() };
  saveApps(apps);
  return apps[idx];
}

export function deleteMockApp(id: string): boolean {
  const idx = apps.findIndex(a => a.id === id);
  if (idx === -1) return false;
  apps.splice(idx, 1);
  saveApps(apps);
  return true;
}

export function publishMockApp(id: string): { slug: string } | null {
  const app = apps.find(a => a.id === id);
  if (!app) return null;
  // 用短 UUID 做 slug，防止 URL 被猜测
  const slug = 'pub-' + crypto.randomUUID().substring(0, 8);
  app.status = 'published';
  app.publishedSlug = slug;
  app.updatedAt = new Date().toISOString();
  saveApps(apps);
  return { slug };
}

export function getMockObjectTypes() {
  return MOCK_OBJECT_TYPES;
}

export function getMockActions() {
  return MOCK_ACTIONS;
}

export function getMockLinkTypes() {
  return [];
}

export function getMockInstances(_objectTypeId: string, _params?: Record<string, unknown>) {
  // Generate mock flight delay data
  const statuses = ['待处理', '处理中', '已处理'];
  const urgencies = ['High', 'Medium', 'Low'];
  const airports = ['PEK', 'SHA', 'CAN', 'CTU', 'SZX', 'HGH', 'WUH', 'CKG'];
  const reasons = ['天气原因', '航空管制', '机械故障', '机组调度', '旅客原因', '其他'];

  const data = Array.from({ length: 50 }, (_, i) => ({
    id: `FL${String(i + 1).padStart(4, '0')}`,
    flightNo: `CA${String(Math.floor(Math.random() * 9000) + 1000)}`,
    departure: airports[Math.floor(Math.random() * airports.length)],
    destination: airports[Math.floor(Math.random() * airports.length)],
    scheduledTime: new Date(Date.now() + Math.random() * 86400000).toISOString(),
    delayMinutes: Math.floor(Math.random() * 180),
    urgency: urgencies[Math.floor(Math.random() * urgencies.length)],
    status: statuses[Math.floor(Math.random() * statuses.length)],
    reason: reasons[Math.floor(Math.random() * reasons.length)],
    passengerCount: Math.floor(Math.random() * 300) + 50,
  }));

  // Apply simple filtering if params provided
  let filtered = data;
  if (_params) {
    Object.entries(_params).forEach(([key, value]) => {
      if (value && key !== 'page' && key !== 'pageSize') {
        filtered = filtered.filter(item => {
          const itemVal = (item as any)[key];
          if (typeof value === 'string') return String(itemVal).toLowerCase().includes(value.toLowerCase());
          return itemVal === value;
        });
      }
    });
  }

  return { data: filtered, total: filtered.length };
}

export function getMockInstance(_objectTypeId: string, instanceId: string) {
  // Return a single flight delay mock
  const urgencies = ['High', 'Medium', 'Low'];
  return {
    id: instanceId,
    flightNo: instanceId,
    departure: 'PEK',
    destination: 'SHA',
    scheduledTime: new Date().toISOString(),
    delayMinutes: 45,
    urgency: urgencies[Math.floor(Math.random() * 3)],
    status: '待处理',
    reason: '天气原因',
    passengerCount: 180,
  };
}

export function getMockAggregate(_objectTypeId: string, _params: { function: string; propertyId?: string }) {
  return { value: Math.floor(Math.random() * 500) };
}
