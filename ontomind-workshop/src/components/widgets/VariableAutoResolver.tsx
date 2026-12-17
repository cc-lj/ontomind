/**
 * VariableAutoResolver — 自动解析 Widget 绑定的 object-set 变量
 *
 * 当 Widget 通过 inputVariableId 绑定了一个 object-set 变量，
 * 且该变量尚未被解析（variableValues 中无值），自动执行 SPARQL 查询
 * 并将结果存入 variableValues，使绑定生效。
 */
import { useEffect, useRef } from 'react';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import type { WorkshopVariable, ObjectSetVariableConfig, AggregateVariableConfig } from '@workshop/types';

export const VariableAutoResolver: React.FC = () => {
  const { state, dispatch } = useWorkshop();
  const resolvingRef = useRef<Set<string>>(new Set());
  const lastOntologyIdRef = useRef<string | undefined>();

  useEffect(() => {
    const app = state.app;
    const ontologyId = state.ontologyInfo?.ontologyId;
    if (!app) return;

    // ontologyId 未就绪或发生变化时，跳过（等就绪后重新触发）
    if (!ontologyId) return;

    // ontologyId 变化时清空已解析缓存，强制重新解析
    if (lastOntologyIdRef.current && lastOntologyIdRef.current !== ontologyId) {
      resolvingRef.current.clear();
    }
    lastOntologyIdRef.current = ontologyId;

    // 收集所有 widget 引用的变量 ID
    const referencedVarIds = new Set<string>();
    for (const page of app.pages) {
      for (const widget of page.widgets) {
        widget.inputVariables.forEach(id => referencedVarIds.add(id));
        widget.outputVariables.forEach(id => referencedVarIds.add(id));
        const config = widget.config as any;
        if (config.inputVariableId) referencedVarIds.add(config.inputVariableId);
        if (config.outputVariableId) referencedVarIds.add(config.outputVariableId);
        if (config.contextVariableId) referencedVarIds.add(config.contextVariableId);
      }
    }

    // 对每个引用的 object-set/aggregate 变量，未解析或解析为空时触发
    for (const varId of referencedVarIds) {
      if (resolvingRef.current.has(varId)) continue;
      const existing = state.variableValues[varId] as any;
      // 如果已有非空数据，跳过（避免重复解析）
      if (existing !== undefined && existing !== null) {
        if (Array.isArray(existing?.instances) && existing.instances.length > 0) continue;
        if (typeof existing === 'number' && existing > 0) continue;
        if (typeof existing === 'object' && existing.id) continue; // selected-object 已有值
      }

      const variable = app.variables.find(v => v.id === varId);
      if (!variable) continue;

      if (variable.type === 'object-set') {
        resolvingRef.current.add(varId);
        resolveObjectSet(variable, ontologyId).then(result => {
          dispatch({ type: 'SET_VARIABLE_VALUE', variableId: varId, value: result });
          resolvingRef.current.delete(varId);
        }).catch(() => {
          resolvingRef.current.delete(varId);
        });
      } else if (variable.type === 'aggregate') {
        resolvingRef.current.add(varId);
        resolveAggregate(variable, ontologyId).then(result => {
          dispatch({ type: 'SET_VARIABLE_VALUE', variableId: varId, value: result });
          resolvingRef.current.delete(varId);
        }).catch(() => {
          resolvingRef.current.delete(varId);
        });
      }
    }
  }, [state.app?.variables, state.ontologyInfo?.ontologyId, state.variableValues]);

  return null; // 纯逻辑组件，不渲染 UI
};

/** 解析 object-set 变量 → 执行 SPARQL 查询 → 返回 { instances, total } */
async function resolveObjectSet(
  variable: WorkshopVariable,
  ontologyId?: string,
): Promise<{ instances: any[]; total: number }> {
  const config = variable.config as ObjectSetVariableConfig;
  const objectTypeId = config.objectTypeId;
  if (!objectTypeId || !ontologyId) return { instances: [], total: 0 };

  const { executeSparqlQuery } = await import('@/api/ontology');

  // 构建 SPARQL 查询
  let typeFilter: string;
  if (objectTypeId.startsWith('http://') || objectTypeId.startsWith('https://')) {
    typeFilter = `?instance a <${objectTypeId}> .`;
  } else {
    typeFilter = `?instance a ?type . FILTER(CONTAINS(STR(?type), "${objectTypeId.replace(/"/g, '')}"))`;
  }

  const sparql = `
    PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
    SELECT DISTINCT ?instance ?prop ?value WHERE {
      ${typeFilter}
      ?instance ?prop ?value .
      FILTER(!isBlank(?instance))
      FILTER(isLiteral(?value))
    }
    LIMIT 500
  `;

  const result = await executeSparqlQuery(ontologyId, sparql);
  const bindings = result?.bindings || [];

  // 按 instance 分组
  const instanceMap = new Map<string, any>();
  for (const b of bindings) {
    const instId = b.instance || '';
    if (!instId) continue;
    if (!instanceMap.has(instId)) {
      instanceMap.set(instId, { id: instId, type: objectTypeId, properties: {} });
    }
    const propUri = b.prop || '';
    const propName = propUri.split('#').pop()?.split('/').pop() || propUri;
    const val = b.value || '';
    instanceMap.get(instId)!.properties[propName] = val;
  }

  const instances = Array.from(instanceMap.values());
  return { instances, total: instances.length };
}

/** 解析 aggregate 变量 → 返回数值 */
async function resolveAggregate(
  variable: WorkshopVariable,
  ontologyId?: string,
): Promise<number> {
  const config = variable.config as AggregateVariableConfig;
  if (!ontologyId || !config.sourceVariableId) return 0;

  // Aggregate 依赖 sourceVariable，先等它解析完成...
  // 简化实现：直接用 SPARQL COUNT
  const { executeSparqlQuery } = await import('@/api/ontology');
  const sparql = `SELECT (COUNT(?s) AS ?value) WHERE { ?s ?p ?o . FILTER(!isBlank(?s)) }`;
  const result = await executeSparqlQuery(ontologyId, sparql);
  const bindings = result?.bindings || [];
  return parseInt(bindings[0]?.value || '0', 10);
}

export default VariableAutoResolver;
