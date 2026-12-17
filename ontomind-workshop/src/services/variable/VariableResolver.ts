/**
 * 变量解析器
 * 根据 WorkshopVariable 定义解析为运行时值
 * 每种变量类型有对应的解析策略
 */
import type {
  WorkshopVariable,
  ObjectSetVariableConfig,
  FilteredObjectSetVariableConfig,
  AggregateVariableConfig,
  ObjectPropertyVariableConfig,
  SelectedObjectVariableConfig,
  DerivedPropertyVariableConfig,
  FunctionVariableConfig,
} from '@workshop/types';
import {
  buildInstanceQuery,
  buildAggregateQuery,
  buildLinkedPropertyQuery,
} from './SparqlQueryBuilder';
import { buildQueryKey } from './QueryCache';
import type { QueryCache } from './QueryCache';

// ===== Types =====

/** SPARQL 执行结果 */
export interface SparqlQueryResult {
  variables: string[];
  bindings: Record<string, string>[];
  totalCount: number;
  success: boolean;
  error?: string;
}

/** 解析上下文：提供依赖访问和 SPARQL 执行能力 */
export interface ResolutionContext {
  ontologyModelId: string;
  graphUri: string;
  /** 获取已解析的变量值 */
  getVariableValue(varId: string): unknown;
  /** 获取 Widget 状态 */
  getWidgetState(widgetId: string): unknown;
  /** 执行 SPARQL 查询 */
  executeSparql(ontologyModelId: string, query: string): Promise<SparqlQueryResult>;
  /** 缓存访问 */
  cache: QueryCache;
}

/** 对象实例的扁平化表示 */
export interface OntologyInstance {
  id: string;
  type: string;
  properties: Record<string, unknown>;
}

// ===== Resolver =====

export class VariableResolver {

  /** 解析变量的依赖变量 ID 列表（用于 DAG 构建） */
  getDependencies(variable: WorkshopVariable): string[] {
    const config = variable.config as any;
    switch (variable.type) {
      case 'filtered-object-set':
        return config.sourceVariableId ? [config.sourceVariableId] : [];
      case 'aggregate':
        return config.sourceVariableId ? [config.sourceVariableId] : [];
      case 'object-property':
        return config.sourceVariableId ? [config.sourceVariableId] : [];
      case 'derived-property':
        return config.sourceVariableId ? [config.sourceVariableId] : [];
      case 'function':
        return config.inputVariableIds || [];
      default:
        return [];
    }
  }

  /** 解析变量值 */
  async resolve(variable: WorkshopVariable, ctx: ResolutionContext): Promise<unknown> {
    switch (variable.type) {
      case 'object-set':
        return this.resolveObjectSet(variable.config as ObjectSetVariableConfig, ctx);
      case 'filtered-object-set':
        return this.resolveFilteredObjectSet(variable.config as FilteredObjectSetVariableConfig, ctx);
      case 'aggregate':
        return this.resolveAggregate(variable.config as AggregateVariableConfig, ctx);
      case 'object-property':
        return this.resolveObjectProperty(variable.config as ObjectPropertyVariableConfig, ctx);
      case 'selected-object':
        return this.resolveSelectedObject(variable.config as SelectedObjectVariableConfig, ctx);
      case 'derived-property':
        return this.resolveDerivedProperty(variable.config as DerivedPropertyVariableConfig, ctx);
      case 'function':
        return this.resolveFunction(variable.config as FunctionVariableConfig, ctx);
      case 'string':
        return variable.defaultValue ?? '';
      case 'number':
        return variable.defaultValue ?? 0;
      case 'boolean':
        return variable.defaultValue ?? false;
      case 'date':
        return variable.defaultValue ?? null;
      default:
        console.warn(`[VariableResolver] Unknown variable type: ${(variable as any).type}`);
        return null;
    }
  }

  // ===== ObjectSet =====

  private async resolveObjectSet(
    config: ObjectSetVariableConfig,
    ctx: ResolutionContext,
  ): Promise<{ instances: OntologyInstance[]; total: number }> {
    const { objectTypeId } = config;
    if (!objectTypeId) return { instances: [], total: 0 };

    const query = buildInstanceQuery(config, ctx.graphUri);
    const cacheKey = buildQueryKey('object-set', { objectTypeId, filters: config.filters, graphUri: ctx.graphUri });

    // 检查缓存
    const cached = ctx.cache.get<{ instances: OntologyInstance[]; total: number }>(cacheKey);
    if (cached) return cached;

    try {
      const result = await ctx.executeSparql(ctx.ontologyModelId, query);

      if (!result.success) {
        console.warn('[VariableResolver] SPARQL query failed:', result.error);
        return { instances: [], total: 0 };
      }

      const bindings = result.bindings || [];
      // 转换为 OntologyInstance[]（按 instanceId 分组）
      const instanceMap = new Map<string, OntologyInstance>();
      for (const row of bindings) {
        const instanceId = row['instance'] || '';
        if (!instanceId) continue;

        if (!instanceMap.has(instanceId)) {
          instanceMap.set(instanceId, {
            id: instanceId,
            type: objectTypeId,
            properties: {},
          });
        }

        const propUri = row['prop'] || '';
        const propName = propUri.split('#').pop()?.split('/').pop() || propUri;
        const value = row['value'] || '';
        instanceMap.get(instanceId)!.properties[propName] = value;
      }

      const instances = Array.from(instanceMap.values());
      const resolved = { instances, total: instances.length };

      // 缓存结果
      ctx.cache.set(cacheKey, resolved);
      return resolved;
    } catch (err: any) {
      console.error('[VariableResolver] Failed to resolve object-set:', err?.message || err);
      return { instances: [], total: 0 };
    }
  }

  // ===== FilteredObjectSet =====

  private async resolveFilteredObjectSet(
    config: FilteredObjectSetVariableConfig,
    ctx: ResolutionContext,
  ): Promise<{ instances: OntologyInstance[]; total: number }> {
    // 获取源变量
    const sourceValue = ctx.getVariableValue(config.sourceVariableId) as
      { instances: OntologyInstance[]; total: number } | undefined;

    if (!sourceValue?.instances) {
      return { instances: [], total: 0 };
    }

    // 如果配置了 filterWidgetId，从该 widget 获取当前筛选状态
    // 筛选逻辑在 FilterBarWidget 中应用于前端
    // 这里直接返回源数据，筛选由 Widget 负责
    return sourceValue;
  }

  // ===== Aggregate =====

  private async resolveAggregate(
    config: AggregateVariableConfig,
    ctx: ResolutionContext,
  ): Promise<number> {
    const { sourceVariableId, function: aggFunc, propertyId } = config;

    // 尝试从源变量内存中计算
    if (sourceVariableId) {
      const sourceValue = ctx.getVariableValue(sourceVariableId) as
        { instances: OntologyInstance[] } | undefined;
      if (sourceValue?.instances) {
        return this.computeAggregate(sourceValue.instances, aggFunc, propertyId);
      }
    }

    return 0;
  }

  /** 内存中计算聚合值 */
  private computeAggregate(
    instances: OntologyInstance[],
    func: string,
    propertyId?: string,
  ): number {
    switch (func) {
      case 'count':
      case 'distinct-count':
        return instances.length;
      case 'sum':
        if (!propertyId) return 0;
        return instances.reduce((sum, inst) => {
          const val = parseFloat(String(inst.properties[propertyId] || '0'));
          return sum + (isNaN(val) ? 0 : val);
        }, 0);
      case 'avg':
        if (!propertyId || instances.length === 0) return 0;
        return this.computeAggregate(instances, 'sum', propertyId) / instances.length;
      case 'min':
        if (!propertyId) return 0;
        return instances.reduce((min, inst) => {
          const val = parseFloat(String(inst.properties[propertyId] || 'Infinity'));
          return isNaN(val) ? min : Math.min(min, val);
        }, Infinity);
      case 'max':
        if (!propertyId) return 0;
        return instances.reduce((max, inst) => {
          const val = parseFloat(String(inst.properties[propertyId] || '-Infinity'));
          return isNaN(val) ? max : Math.max(max, val);
        }, -Infinity);
      default:
        return instances.length;
    }
  }

  // ===== ObjectProperty =====

  private async resolveObjectProperty(
    config: ObjectPropertyVariableConfig,
    ctx: ResolutionContext,
  ): Promise<unknown> {
    if (!config.sourceVariableId || !config.propertyId) return null;

    const sourceValue = ctx.getVariableValue(config.sourceVariableId) as
      OntologyInstance | { instances: OntologyInstance[] } | undefined;

    if (!sourceValue) return null;

    // 单个对象实例
    if ('properties' in sourceValue) {
      return sourceValue.properties[config.propertyId] ?? null;
    }

    // ObjectSet：取第一个实例的属性
    if ('instances' in sourceValue && sourceValue.instances.length > 0) {
      return sourceValue.instances[0].properties[config.propertyId] ?? null;
    }

    return null;
  }

  // ===== SelectedObject =====

  private async resolveSelectedObject(
    config: SelectedObjectVariableConfig,
    ctx: ResolutionContext,
  ): Promise<OntologyInstance | null> {
    if (!config.sourceWidgetId) return null;
    const state = ctx.getWidgetState(config.sourceWidgetId);
    // Widget 状态应该包含 selectedRow 或 selectedRows
    if (state && typeof state === 'object' && 'selectedRow' in (state as any)) {
      return (state as any).selectedRow as OntologyInstance;
    }
    return null;
  }

  // ===== DerivedProperty =====

  private async resolveDerivedProperty(
    config: DerivedPropertyVariableConfig,
    ctx: ResolutionContext,
  ): Promise<unknown> {
    const { sourceVariableId, derivedType, linkTypeId, linkedPropertyId,
            aggregateFunction, aggregatePropertyId, expression } = config;

    if (!sourceVariableId) return null;

    const sourceValue = ctx.getVariableValue(sourceVariableId);

    switch (derivedType) {
      case 'linked-property': {
        // 遍历链接到关联对象，获取其属性
        if (!linkTypeId || !linkedPropertyId) return null;
        const instance = sourceValue as OntologyInstance | null;
        if (!instance?.id) return null;

        const cacheKey = buildQueryKey('linked-property', {
          instanceId: instance.id, linkTypeId, linkedPropertyId, graphUri: ctx.graphUri,
        });
        const cached = ctx.cache.get<unknown>(cacheKey);
        if (cached !== undefined) return cached;

        try {
          const query = buildLinkedPropertyQuery(instance.id, linkTypeId, linkedPropertyId, ctx.graphUri);
          const result = await ctx.executeSparql(ctx.ontologyModelId, query);

          let resolved: unknown = null;
          if (result.success && result.bindings.length > 0) {
            resolved = result.bindings[0]['value'] || null;
          }
          ctx.cache.set(cacheKey, resolved);
          return resolved;
        } catch {
          return null;
        }
      }

      case 'aggregation': {
        // 对 sourceVariable（ObjectSet）通过链接聚合
        const objectSet = sourceValue as { instances: OntologyInstance[] } | undefined;
        if (!objectSet?.instances) return 0;
        return this.computeAggregate(objectSet.instances, aggregateFunction || 'count', aggregatePropertyId);
      }

      case 'column-math': {
        // 表达式计算：e.g. "${delayMinutes} / ${passengerCount}"
        if (!expression) return null;
        const instance = sourceValue as OntologyInstance | null;
        if (!instance?.properties) return null;
        return this.evaluateExpression(expression, instance.properties);
      }

      case 'function-backed': {
        // 函数后端：调用 function execution endpoint
        // Phase 4 实现
        console.warn('[VariableResolver] function-backed not yet implemented');
        return null;
      }

      default:
        return null;
    }
  }

  /** 简单的表达式求值器：替换 ${prop} → 实际值 → eval */
  private evaluateExpression(expression: string, properties: Record<string, unknown>): number {
    let expr = expression;
    // 替换 ${propertyName} 为实际值
    for (const [key, val] of Object.entries(properties)) {
      const numVal = parseFloat(String(val));
      if (!isNaN(numVal)) {
        expr = expr.replace(new RegExp(`\\$\\{${escapeRegex(key)}\\}`, 'g'), String(numVal));
      }
    }
    // 安全求值（仅允许数学表达式）
    try {
      const sanitized = expr.replace(/[^0-9+\-*/().%\s]/g, '');
      if (sanitized.length === 0) return NaN;
      const result = new Function(`return (${sanitized})`)();
      return typeof result === 'number' && !isNaN(result) ? result : NaN;
    } catch {
      return NaN;
    }
  }

  // ===== Function =====

  private async resolveFunction(
    config: FunctionVariableConfig,
    ctx: ResolutionContext,
  ): Promise<unknown> {
    // Phase 4: 实现 TypeScript/Python 函数执行
    console.warn('[VariableResolver] Function variable type not yet implemented');
    return null;
  }
}

/** 正则转义 */
function escapeRegex(str: string): string {
  return str.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}
