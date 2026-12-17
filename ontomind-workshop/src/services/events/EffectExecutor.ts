/**
 * 效果执行器 (Effect Executor)
 * 执行 WorkshopEvent 中定义的 15 种效果类型
 */
import { message, notification } from 'antd';
import type { EventEffect } from '@workshop/types';
import { workshopDataApi } from '@workshop/api/index';

/** 效果执行上下文 */
export interface EffectContext {
  /** 获取变量值 */
  getVariableValue(varId: string): unknown;
  /** 设置变量值 */
  setVariableValue(varId: string, value: unknown): void;
  /** 刷新变量 */
  refreshVariable(varId: string): Promise<void>;
  /** 刷新所有变量 */
  refreshAll(): Promise<void>;
  /** 导航 */
  navigate(path: string): void;
  /** 打开 Overlay */
  openOverlay(overlayId: string): void;
  /** 关闭 Overlay */
  closeOverlay(overlayId: string): void;
  /** 切换 Layer */
  toggleLayer(layerId: string): void;
  /** 切换主题 */
  switchTheme(theme: 'light' | 'dark'): void;
  /** 切换布局 */
  switchLayout(layoutId: string): void;
  /** 打开另一个 App */
  openApp(appSlug: string): void;
  /** 关闭当前 App */
  closeApp(): void;
  /** 发送到 AIP Agent */
  sendToAip(agentId: string, prompt: string): void;
}

/**
 * 执行单个效果
 */
export async function executeEffect(
  effect: EventEffect,
  ctx: EffectContext,
): Promise<void> {
  switch (effect.type) {
    case 'set-variable': {
      let value = effect.value;
      // 支持表达式插值 ${varId}
      if (effect.expression) {
        value = resolveExpression(effect.expression, ctx.getVariableValue);
      }
      ctx.setVariableValue(effect.variableId, value);
      break;
    }

    case 'execute-action': {
      try {
        const params = resolveContextMapping(effect.contextMapping || {}, ctx.getVariableValue);
        const res = await workshopDataApi.executeAction(effect.actionId, params);
        const resultData = res.data;
        if (resultData?.success) {
          message.success(resultData.message || '操作执行成功');
        } else {
          message.error(resultData?.message || '操作执行失败');
        }
      } catch (err: any) {
        message.error(`操作执行失败: ${err?.message || '未知错误'}`);
        console.error('[EffectExecutor] execute-action failed:', err);
      }
      break;
    }

    case 'navigate': {
      switch (effect.target) {
        case 'page':
          ctx.navigate(effect.value);
          break;
        case 'overlay':
          ctx.openOverlay(effect.value);
          break;
        case 'url':
          window.open(effect.value, '_blank');
          break;
      }
      break;
    }

    case 'open-overlay':
      ctx.openOverlay(effect.overlayId);
      break;

    case 'close-overlay':
      ctx.closeOverlay(effect.overlayId);
      break;

    case 'toggle-layer':
      ctx.toggleLayer(effect.layerId);
      break;

    case 'switch-theme':
      ctx.switchTheme(effect.theme);
      break;

    case 'switch-layout':
      ctx.switchLayout(effect.layoutId);
      break;

    case 'refresh-variable':
      await ctx.refreshVariable(effect.variableId);
      break;

    case 'refresh-all':
      await ctx.refreshAll();
      break;

    case 'open-app':
      ctx.openApp(effect.appSlug);
      break;

    case 'close-app':
      ctx.closeApp();
      break;

    case 'send-to-aip':
      ctx.sendToAip(effect.agentId, effect.promptTemplate);
      break;

    case 'show-notification':
      notification[effect.notificationType || 'info']({
        message: effect.message,
      });
      break;

    case 'copy-to-clipboard': {
      const val = ctx.getVariableValue(effect.variableId);
      const text = typeof val === 'string' ? val : JSON.stringify(val);
      try {
        await navigator.clipboard.writeText(text);
        message.success('已复制到剪贴板');
      } catch {
        // Fallback for older browsers
        message.info('复制失败，请手动复制');
      }
      break;
    }

    default:
      console.warn(`[EffectExecutor] Unknown effect type: ${(effect as any).type}`);
  }
}

/**
 * 解析表达式中的变量引用 {{varId}}
 */
function resolveExpression(
  expression: string,
  getValue: (varId: string) => unknown,
): unknown {
  // 如果表达式是简单的变量引用 {{varId}}
  const simpleMatch = expression.match(/^\{\{(\w+)\}\}$/);
  if (simpleMatch) {
    return getValue(simpleMatch[1]);
  }
  // 复杂表达式：替换所有 {{varId}} 为实际值
  return expression.replace(/\{\{(\w+)\}\}/g, (_, varId) => {
    const val = getValue(varId);
    return val != null ? String(val) : `{{${varId}}}`;
  });
}

/**
 * 解析 contextMapping：将参数名映射到变量值
 */
function resolveContextMapping(
  mapping: Record<string, string>,
  getValue: (varId: string) => unknown,
): Record<string, unknown> {
  const params: Record<string, unknown> = {};
  for (const [paramName, varId] of Object.entries(mapping)) {
    params[paramName] = getValue(varId);
  }
  return params;
}
