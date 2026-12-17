/**
 * Workshop Runtime Services
 *
 * 导出所有运行时引擎的核心模块
 */

// Variable Resolution Engine
export { VariableEngine } from './variable/VariableEngine';
export { VariableResolver } from './variable/VariableResolver';
export { DependencyGraph } from './variable/DependencyGraph';
export { QueryCache, buildQueryKey } from './variable/QueryCache';
export {
  buildInstanceQuery,
  buildAggregateQuery,
  buildLinkedPropertyQuery,
  isBuiltinType,
  shortenUri,
} from './variable/SparqlQueryBuilder';

// Event Dispatch Engine
export { EventDispatcher } from './events/EventDispatcher';
export { executeEffect } from './events/EffectExecutor';

// Runtime - React Integration
export { VariableProvider, useVariableEngine, useResolvedVariable } from './runtime/VariableContext';
export { useWorkshopEvents, createEffectContext } from './runtime/useWorkshopEvents';

// Types
export type { VariableState, VariableStatus, ChangeCallback } from './variable/VariableEngine';
export type { SparqlQueryResult, ResolutionContext, OntologyInstance } from './variable/VariableResolver';
export type { EffectContext } from './events/EffectExecutor';
