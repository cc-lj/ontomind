import { useState, useCallback, useMemo } from 'react';
import { useWorkshop } from '@workshop/store/WorkshopContext';

// ---- 本体知识库信息 ----
export interface OntologyInfo {
  id: string;
  name: string;
  description?: string;
  ontologyId?: string;       // graph URI or ontology ID for SPARQL queries
  instanceId?: string;
  tenantId?: string;
  jenaModelName?: string;
}

// ---- 对象类型 ----
export interface OntologyObjectType {
  id: string;       // URI or type name
  label: string;    // human-readable label
  count: number;    // instance count
}

// ---- 对象实例 ----
export interface OntologyInstance {
  id: string;
  type: string;
  properties: Record<string, unknown>;
}

// ---- 聚合结果 ----
export interface AggregateResult {
  value: number;
}

// ---- Hook 返回类型 ----
interface UseOntologyDataReturn {
  ontologyInfo: OntologyInfo | null;
  objectTypes: OntologyObjectType[];
  loading: boolean;
  error: string | null;
  fetchInstances: (objectTypeId: string, filters?: Record<string, unknown>) => Promise<{ data: OntologyInstance[]; total: number }>;
  fetchInstance: (objectTypeId: string, instanceId: string) => Promise<OntologyInstance | null>;
  fetchAggregate: (objectTypeId: string, func: string, propertyId?: string) => Promise<AggregateResult>;
  refreshOntology: () => void;
}

// ===== 解析本体信息 =====
async function resolveOntologyInfo(modelId: string): Promise<OntologyInfo | null> {
  try {
    const { listPipelineTasks } = await import('@/api/instantiation');
    const tasksResult = await listPipelineTasks({ size: 10000 });
    const tasks = Array.isArray(tasksResult) ? tasksResult : (tasksResult?.content || []);
    const loaded = tasks.filter((t: any) => t.status === 'COMPLETED' || t.status === 'loaded');
    // 按 modelId 匹配 (可能是 instanceId 或 task id)
    const match = loaded.find((t: any) =>
      (t.instanceId || t.id) === modelId ||
      t.id === modelId
    );
    if (!match) return null;

    // SPARQL API 需要短标识符 (instanceId/ontologyId)，不是完整 URI
    const apiId = match.instanceId || match.ontologyId || match.id;
    return {
      id: match.instanceId || match.id,
      name: `${match.tenantName || ''} / ${match.instanceName || '未命名实例'}`,
      description: match.description,
      ontologyId: apiId,  // 用于 API 调用的短 ID
      instanceId: match.instanceId || match.id,
      tenantId: match.tenantId,
      jenaModelName: match.instanceGraphUri || match.jenaModelName,
    };
  } catch {
    return null;
  }
}

// ===== 查询对象类型列表 =====
async function fetchObjectTypes(ontologyId: string): Promise<OntologyObjectType[]> {
  try {
    const { executeSparqlQuery } = await import('@/api/ontology');
    const sparql = `
      PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
      PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>

      SELECT ?type ?label (COUNT(?instance) AS ?count) WHERE {
        ?instance a ?type .
        FILTER(!isBlank(?instance))
        OPTIONAL { ?type rdfs:label ?label . FILTER(LANG(?label) = '' || LANGMATCHES(LANG(?label), 'zh')) }
      }
      GROUP BY ?type ?label
      ORDER BY DESC(?count)
      LIMIT 50
    `;
    const result = await executeSparqlQuery(ontologyId, sparql);
    const bindings = result?.results?.bindings || result?.data?.results?.bindings || [];
    // 过滤掉 OWL/SWRL/RDF 内置类型和自动生成的无意义类型
    const BUILTIN_PREFIXES = [
      'http://www.w3.org/2002/07/owl#', 'http://www.w3.org/1999/02/22-rdf-syntax-ns#',
      'http://www.w3.org/2000/01/rdf-schema#', 'http://www.w3.org/2003/11/swrl#',
      'http://www.w3.org/2001/XMLSchema#',
    ];
    const filtered = bindings.filter((b: any) => {
      const typeUri = b.type || '';
      if (BUILTIN_PREFIXES.some(p => typeUri.startsWith(p))) return false;
      const shortName = typeUri.split('#').pop()?.split('/').pop() || '';
      if (/^Class\d+$/.test(shortName)) return false;
      return true;
    });
    return filtered.map((b: any) => ({
      id: b.type || '',
      label: b.label || b.type?.split('#').pop()?.split('/').pop() || 'Unknown',
      count: parseInt(b.count || '0', 10),
    }));
  } catch (err: any) {
    console.error('[Workshop] Failed to fetch object types:', err?.message || err);
    return [];
  }
}

// ===== 查询实例列表 =====
async function queryInstances(
  ontologyId: string,
  objectTypeId: string,
  _filters?: Record<string, unknown>
): Promise<{ data: OntologyInstance[]; total: number }> {
  try {
    const { executeSparqlQuery } = await import('@/api/ontology');

    // 构建类型过滤 — 如果是完整 URI 直接用，否则用 CONTAINS
    let filterClause: string;
    if (objectTypeId.startsWith('http://') || objectTypeId.startsWith('https://')) {
      filterClause = `?instance a <${objectTypeId}> .`;
    } else {
      // 短 ID,用 STRSTARTS 或 CONTAINS 匹配
      filterClause = `?instance a ?type . FILTER(CONTAINS(STR(?type), "${objectTypeId.replace(/"/g, '')}"))`;
    }

    const sparql = `
      PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
      SELECT DISTINCT ?instance ?prop ?value WHERE {
        ${filterClause}
        ?instance ?prop ?value .
        FILTER(!isBlank(?instance))
        FILTER(isLiteral(?value))
      }
      LIMIT 500
    `;

    const result = await executeSparqlQuery(ontologyId, sparql);
    const bindings = result?.bindings || [];

    // 按 instance 分组（bindings 是扁平 key-value: {instance: "uri", prop: "uri", value: "literal"}）
    const instanceMap = new Map<string, OntologyInstance>();
    for (const b of bindings) {
      const instId = b.instance || '';
      if (!instId) continue;
      if (!instanceMap.has(instId)) {
        instanceMap.set(instId, { id: instId, type: objectTypeId, properties: {} });
      }
      const propUri = b.prop || '';
      const propName = propUri.split('#').pop()?.split('/').pop() || propUri;
      const val = b.value || '';
      const inst = instanceMap.get(instId)!;
      (inst.properties as any)[propName] = val;
    }

    const data = Array.from(instanceMap.values());
    return { data, total: data.length };
  } catch (err: any) {
    console.error('[Workshop] SPARQL query failed for', objectTypeId, err?.message || err);
    // 查询失败时返回空数据而非凭空捏造
    return { data: [], total: 0 };
  }
}

// ===== Mock 降级数据 =====
function getMockData(objectTypeId: string): { data: OntologyInstance[]; total: number } {
  const mockMap: Record<string, () => OntologyInstance[]> = {
    FlightDelay: () => {
      const statuses = ['待处理', '处理中', '已处理'];
      const urgencies = ['High', 'Medium', 'Low'];
      const airports = ['PEK', 'SHA', 'CAN', 'CTU', 'SZX', 'HGH'];
      return Array.from({ length: 50 }, (_, i) => ({
        id: `FL${String(i + 1).padStart(4, '0')}`,
        type: 'FlightDelay',
        properties: {
          flightNo: `CA${1000 + i}`,
          departure: airports[i % airports.length],
          destination: airports[(i + 3) % airports.length],
          delayMinutes: Math.floor(Math.random() * 180),
          urgency: urgencies[i % 3],
          status: statuses[i % 3],
          reason: ['天气原因', '航空管制', '机械故障', '机组调度', '旅客原因'][i % 5],
          passengerCount: Math.floor(Math.random() * 300) + 50,
        },
      }));
    },
    Airport: () => Array.from({ length: 15 }, (_, i) => ({
      id: `AP${i + 1}`,
      type: 'Airport',
      properties: {
        code: ['PEK', 'SHA', 'CAN', 'CTU', 'SZX'][i % 5],
        name: ['北京首都', '上海虹桥', '广州白云', '成都天府', '深圳宝安'][i % 5],
        city: ['北京', '上海', '广州', '成都', '深圳'][i % 5],
        capacity: Math.floor(Math.random() * 10000) + 5000,
      },
    })),
    Airline: () => Array.from({ length: 8 }, (_, i) => ({
      id: `AL${i + 1}`,
      type: 'Airline',
      properties: {
        code: ['CA', 'MU', 'CZ', 'HU', '3U', 'ZH', 'MF', 'SC'][i],
        name: ['国航', '东航', '南航', '海航', '川航', '深航', '厦航', '山航'][i],
        fleetSize: Math.floor(Math.random() * 200) + 50,
      },
    })),
  };

  // Generic fallback
  const gen = mockMap[objectTypeId];
  if (gen) return { data: gen(), total: gen().length };

  // Generate generic mock data
  const generic = Array.from({ length: 20 }, (_, i) => ({
    id: `${objectTypeId}_${i + 1}`,
    type: objectTypeId,
    properties: {
      name: `${objectTypeId} ${i + 1}`,
      status: ['active', 'inactive', 'pending'][i % 3],
      createdAt: new Date(Date.now() - i * 86400000).toISOString(),
      value: Math.floor(Math.random() * 1000),
    },
  }));
  return { data: generic, total: generic.length };
}

// ===== Hook 实现 =====
// 从 WorkshopContext 读取已解析的本体信息（由编辑器加载时解析一次）
// 不再重复调用 listPipelineTasks，避免每个 Widget 都发起请求
export function useOntologyData(): UseOntologyDataReturn {
  const { state } = useWorkshop();
  const [loading, setLoading] = useState(false);

  // 从 Context 读取（编辑器启动时已解析），useMemo 防止每次渲染创建新引用→触发无限刷新
  const ontologyInfo = useMemo<OntologyInfo | null>(() =>
    state.ontologyInfo
      ? { ...state.ontologyInfo, ontologyId: state.ontologyInfo.ontologyId } as OntologyInfo
      : null,
    [state.ontologyInfo]
  );
  const objectTypes = useMemo<OntologyObjectType[]>(() =>
    (state.objectTypes || []) as OntologyObjectType[],
    [state.objectTypes]
  );
  const ontologyId = ontologyInfo?.ontologyId;

  const fetchInstances = useCallback(async (objectTypeId: string, _filters?: Record<string, unknown>) => {
    if (ontologyId) {
      return queryInstances(ontologyId, objectTypeId);
    }
    return { data: [], total: 0 };
  }, [ontologyId]);

  const fetchInstance = useCallback(async (_objectTypeId: string, instanceId: string) => {
    const { data } = await fetchInstances(_objectTypeId);
    return data.find(i => i.id === instanceId) || null;
  }, [fetchInstances]);

  const fetchAggregate = useCallback(async (objectTypeId: string, func: string, _propertyId?: string) => {
    if (ontologyId) {
      try {
        const { executeSparqlQuery } = await import('@/api/ontology');
        const sparql = `
          PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
          SELECT (COUNT(?instance) AS ?value) WHERE {
            ?instance a ?type .
            FILTER(CONTAINS(STR(?type), "${objectTypeId.replace(/"/g, '')}"))
            FILTER(!isBlank(?instance))
          }
        `;
        const result = await executeSparqlQuery(ontologyId, sparql);
        const bindings = result?.bindings || [];
        return { value: parseInt(bindings[0]?.value || '0', 10) };
      } catch { return { value: 0 }; }
    }
    return { value: 0 };
  }, [ontologyId]);

  return {
    ontologyInfo,
    objectTypes,
    loading,
    error: null,
    fetchInstances,
    fetchInstance,
    fetchAggregate,
    refreshOntology: () => {},
  };
}
