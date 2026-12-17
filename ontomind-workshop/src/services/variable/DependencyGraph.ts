/**
 * 变量依赖图 (DAG)
 * 构建变量之间的依赖关系，支持拓扑排序和循环依赖检测
 */
import type { WorkshopVariable } from '@workshop/types';

export interface DependencyNode {
  variableId: string;
  /** 我依赖谁（上游） */
  dependencies: Set<string>;
  /** 谁依赖我（下游） */
  dependents: Set<string>;
  /** 拓扑排序中的层级 */
  level: number;
}

export class DependencyGraph {
  private nodes = new Map<string, DependencyNode>();
  private sorted: string[] = [];

  constructor(variables: WorkshopVariable[]) {
    this.build(variables);
  }

  /** 从变量配置构建 DAG */
  private build(variables: WorkshopVariable[]): void {
    // 初始化节点
    for (const v of variables) {
      this.nodes.set(v.id, {
        variableId: v.id,
        dependencies: new Set(),
        dependents: new Set(),
        level: 0,
      });
    }

    // 分析依赖关系
    for (const v of variables) {
      const deps = this.extractDependencies(v);
      const node = this.nodes.get(v.id)!;
      for (const depId of deps) {
        if (depId === v.id) continue; // 跳过自引用
        node.dependencies.add(depId);
        // 建立反向引用
        const depNode = this.nodes.get(depId);
        if (depNode) {
          depNode.dependents.add(v.id);
        }
      }
    }

    // 拓扑排序
    this.topologicalSort();
  }

  /** 提取变量的依赖（引用的其他变量 ID） */
  private extractDependencies(variable: WorkshopVariable): string[] {
    const config = variable.config as any;
    const deps: string[] = [];

    switch (variable.type) {
      case 'filtered-object-set':
        if (config.sourceVariableId) deps.push(config.sourceVariableId);
        break;
      case 'aggregate':
        if (config.sourceVariableId) deps.push(config.sourceVariableId);
        break;
      case 'object-property':
        if (config.sourceVariableId) deps.push(config.sourceVariableId);
        break;
      case 'derived-property':
        if (config.sourceVariableId) deps.push(config.sourceVariableId);
        break;
      case 'selected-object':
        // selected-object 依赖 sourceWidgetId（通过 widget 的 outputVariable 间接依赖）
        // 这里仅标记为无直接变量依赖
        break;
      case 'function':
        if (config.inputVariableIds) {
          deps.push(...config.inputVariableIds);
        }
        break;
      // object-set, string, number, boolean, date - no variable dependencies
    }

    return deps;
  }

  /** 拓扑排序（Kahn 算法） */
  private topologicalSort(): void {
    const inDegree = new Map<string, number>();
    const queue: string[] = [];

    // 计算入度
    for (const [id, node] of this.nodes) {
      inDegree.set(id, node.dependencies.size);
      if (node.dependencies.size === 0) {
        queue.push(id);
      }
    }

    const sorted: string[] = [];
    let level = 0;

    while (queue.length > 0) {
      const batchSize = queue.length;
      for (let i = 0; i < batchSize; i++) {
        const current = queue.shift()!;
        const node = this.nodes.get(current)!;
        node.level = level;
        sorted.push(current);

        for (const dependent of node.dependents) {
          const newDegree = (inDegree.get(dependent) || 1) - 1;
          inDegree.set(dependent, newDegree);
          if (newDegree === 0) {
            queue.push(dependent);
          }
        }
      }
      level++;
    }

    // 检测循环依赖
    if (sorted.length !== this.nodes.size) {
      const unresolved = [...this.nodes.keys()].filter(id => !sorted.includes(id));
      console.warn('[DependencyGraph] 检测到循环依赖:', unresolved.join(', '));
    }

    this.sorted = sorted;
  }

  /** 获取拓扑排序的变量 ID 列表 */
  getTopologicalOrder(): string[] {
    return this.sorted;
  }

  /** 获取直接依赖 */
  getDependencies(variableId: string): string[] {
    return [...(this.nodes.get(variableId)?.dependencies || [])];
  }

  /** 获取直接下游 */
  getDependents(variableId: string): string[] {
    return [...(this.nodes.get(variableId)?.dependents || [])];
  }

  /** 获取所有传递下游（包含间接依赖者） */
  getTransitiveDependents(variableId: string): string[] {
    const visited = new Set<string>();
    const queue = [variableId];
    while (queue.length > 0) {
      const current = queue.shift()!;
      const node = this.nodes.get(current);
      if (!node) continue;
      for (const dep of node.dependents) {
        if (!visited.has(dep)) {
          visited.add(dep);
          queue.push(dep);
        }
      }
    }
    return [...visited];
  }

  /** 验证是否存在循环依赖 */
  hasCycle(): boolean {
    return this.sorted.length !== this.nodes.size;
  }

  /** 获取所有根节点（无依赖的变量） */
  getRootVariables(): string[] {
    return this.sorted.filter(id => {
      const node = this.nodes.get(id);
      return node && node.dependencies.size === 0;
    });
  }

  /** 获取节点信息 */
  getNode(variableId: string): DependencyNode | undefined {
    return this.nodes.get(variableId);
  }

  /** 获取 DAG 的所有层级 */
  getLevels(): Map<number, string[]> {
    const levels = new Map<number, string[]>();
    for (const id of this.sorted) {
      const node = this.nodes.get(id);
      if (node) {
        const vars = levels.get(node.level) || [];
        vars.push(id);
        levels.set(node.level, vars);
      }
    }
    return levels;
  }
}
