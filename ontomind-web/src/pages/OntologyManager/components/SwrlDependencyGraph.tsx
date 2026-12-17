/**
 * SwrlDependencyGraph — SWRL 规则执行依赖 DAG
 *
 * 节点 = 一条 SWRL 规则，边 = 谓词级依赖：from=生产者规则、to=消费者规则，箭头方向 = 执行顺序
 * （前一条的结果被后一条 body 消费）。依赖口径与后端 ReasoningService.computeFcDependencyDepth 一致
 * （body 谓词 ∩ head 谓词）。
 *
 * 两种展示模式：
 * - 默认「依赖模式」：节点按 FC/BC 配色（蓝=FC / 紫=BC），显示执行层深度。
 * - 传入 execution 后切「执行情况模式」：节点按命中与否着色（绿=已执行命中 / 灰=未执行），
 *   显示 FC/BC 命中条数，用于「规则浏览」里看哪些规则执行了、命中多少、哪些没执行。
 */
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Empty, Modal, Space, Spin, Typography } from 'antd';
import { ReloadOutlined, ZoomInOutlined, ZoomOutOutlined, FullscreenOutlined, FullscreenExitOutlined } from '@ant-design/icons';
import { getRuleDependencyGraph } from '@/api/rule';
import type { RuleDependencyGraph } from '@/types';

const { Text } = Typography;

const FC_COLOR = '#1677ff';
const BC_COLOR = '#722ed1';
const EXEC_HIT_COLOR = '#52c41a';       // 已执行且命中
const EXEC_ZERO_HIT_COLOR = '#faad14';  // 执行了但 0 命中
const EXEC_MISS_COLOR = '#8c8c8c';      // 未执行

/** 转义 HTML，防止规则名/SWRL 文本注入破坏节点与 tooltip 结构 */
const escapeHtml = (s: string): string =>
  String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');

/** 规则名 sanitize（ASCII 版，去中文/特殊字符）——兜底匹配口径（OxiRS 侧偶发把规则名压成 ASCII 短名） */
const sanitizeAscii = (s: string): string =>
  (s || '').replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');

/** 规则名 sanitize（Unicode 版，保留中文）——后端 ProvenanceService.sanitizeRuleName 同口径，FC/BC 命中键主匹配 */
const sanitizeUnicode = (s: string): string =>
  (s || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');

/** 查 FC 命中数：后端 FC 溯源图名按 \p{L}\p{N}_ sanitize（保留中文），须 raw → unicode → ascii 三级回退，
 *  否则含特殊字符的中文规则名既不能原样命中、又被 ASCII 消毒洗丢，FC 命中恒为 0。 */
const lookupFcHit = (fcHits: Record<string, number> | undefined, label: string): number =>
  (fcHits ? (fcHits[label] ?? fcHits[sanitizeUnicode(label)] ?? fcHits[sanitizeAscii(label)] ?? 0) : 0);

type DepNode = RuleDependencyGraph['nodes'][number];

export interface SwrlExecutionStats {
  /** 规则名 → FC 前向命中数 */
  fcHits: Record<string, number>;
  /** 规则名 → BC 反向命中数 */
  bcHits: Record<string, number>;
  /** 执行了但 0 命中的规则名清单（sanitize 后可读名） */
  zeroHit: string[];
}

interface Props {
  ontologyId: string;
  open: boolean;
  onClose: () => void;
  /** 点击节点（参数 = 完整节点数据：id/label/swrl/depth/fcBc...） */
  onSelectRule?: (node: DepNode) => void;
  /** 传入后切换为「执行情况」模式：节点按命中与否着色、显示 FC/BC 命中条数 */
  execution?: SwrlExecutionStats;
}

const SwrlDependencyGraph: React.FC<Props> = ({ ontologyId, open, onClose, onSelectRule, execution }) => {
  const containerRef = useRef<HTMLDivElement>(null);
  const graphRef = useRef<any>(null);
  const [loading, setLoading] = useState(false);
  const [data, setData] = useState<RuleDependencyGraph | null>(null);
  const [error, setError] = useState('');
  const [fullscreen, setFullscreen] = useState(false);

  // 关闭弹窗时退出全屏，保证下次打开为普通尺寸（覆盖 onCancel 与父组件直接 setOpen(false) 两条关闭路径）
  useEffect(() => {
    if (!open) setFullscreen(false);
  }, [open]);

  // 始终持有最新的回调/统计，避免图实例回调捕获过期闭包（父组件每次渲染都可能重建这些对象）
  const onSelectRuleRef = useRef(onSelectRule);
  onSelectRuleRef.current = onSelectRule;
  const executionRef = useRef(execution);
  executionRef.current = execution;

  const load = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      setData(await getRuleDependencyGraph(ontologyId));
    } catch (e: any) {
      setError(e?.message || '加载依赖图失败');
      setData(null);
    } finally {
      setLoading(false);
    }
  }, [ontologyId]);

  useEffect(() => {
    if (open) void load();
  }, [open, load]);

  // 渲染图
  useEffect(() => {
    const container = containerRef.current;
    if (!container || loading) return;
    if (graphRef.current) {
      graphRef.current.destroy();
      graphRef.current = null;
    }
    container.innerHTML = '';
    if (!data || !data.nodes?.length) return;

    let disposed = false;
    const byId = new Map(data.nodes.map((n) => [n.id, n]));

    (async () => {
      const { Graph } = await import('@antv/g6');
      if (disposed || !containerRef.current) return;

      const exec = executionRef.current;
      const zeroHitSet = exec ? new Set(exec.zeroHit || []) : null;
      const isZeroHit = (label: string) => !!zeroHitSet
        && (zeroHitSet.has(label) || zeroHitSet.has(sanitizeAscii(label)) || zeroHitSet.has(sanitizeUnicode(label)));

      const gNodes = data.nodes.map((n) => {
        const fc = exec ? lookupFcHit(exec.fcHits, n.label) : 0;
        const bc = exec ? (exec.bcHits[n.label] ?? exec.bcHits[sanitizeUnicode(n.label)] ?? 0) : 0;
        const hit = fc > 0 || bc > 0;
        const zeroHit = exec ? isZeroHit(n.label) : false;
        let c: string;
        if (exec) c = hit ? EXEC_HIT_COLOR : (zeroHit ? EXEC_ZERO_HIT_COLOR : EXEC_MISS_COLOR);
        else c = n.fcBc === 'BC' ? BC_COLOR : FC_COLOR;

        let subHtml: string;
        if (exec) {
          if (hit) {
            const parts: string[] = [];
            if (fc > 0) parts.push(`FC ${fc} 条`);
            if (bc > 0) parts.push(`BC ${bc} 条`);
            subHtml = `<span>命中 ${parts.join(' · ')}</span>`;
          } else if (zeroHit) {
            subHtml = `<span style="color:#d48806;">执行了 · 0 命中</span>`;
          } else {
            subHtml = `<span style="color:#999;">未执行</span>`;
          }
        } else {
          subHtml = `<span>${n.fcBc === 'BC' ? 'BC 反向链' : 'FC 前向链'}</span><span>第 ${n.depth ?? 1} 层</span>`;
        }

        const html =
          `<div style="width:100%;height:100%;background:#fff;border-radius:8px;overflow:hidden;box-shadow:0 2px 8px rgba(0,0,0,0.08);border:1.5px solid ${c};box-sizing:border-box;">` +
          `<div style="background:${c};color:#fff;padding:6px 12px;font-size:13px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${escapeHtml(n.label)}</div>` +
          `<div style="padding:4px 12px;font-size:11px;color:#666;display:flex;justify-content:space-between;">${subHtml}</div>` +
          `</div>`;
        return { id: n.id, data: { ...n }, type: 'html', style: { size: [200, 56] as [number, number], dx: -100, dy: -28, innerHTML: html } };
      });

      const gEdges = data.edges.map((e, i) => ({
        id: `dep-${i}`,
        source: e.from,
        target: e.to,
        data: { ...e },
        style: {
          stroke: '#999',
          lineWidth: 1.2,
          opacity: 0.85,
          endArrow: true,
          endArrowSize: 8,
          endArrowFill: '#999',
          labelText: e.label,
          labelFill: '#666',
          labelFontSize: 10,
          labelAutoRotate: true,
          labelBackground: true,
          labelBackgroundFill: '#fff',
          labelBackgroundOpacity: 0.92,
          labelPadding: [2, 4, 2, 4],
          labelBackgroundRadius: 3,
        },
      }));

      const graph: any = new Graph({
        container,
        width: container.offsetWidth || 800,
        height: container.offsetHeight || 520,
        autoFit: 'view',
        animation: false,
        data: { nodes: gNodes, edges: gEdges },
        layout: {
          type: 'dagre',
          rankdir: 'LR',
          nodesep: 40,
          ranksep: 100,
          preventOverlap: true,
          animate: false,
        },
        node: { type: 'html', style: { cursor: 'pointer' } },
        edge: { type: 'quadratic', style: { endArrow: true } },
        behaviors: [
          'drag-canvas',
          { type: 'zoom-canvas', sensitivity: 2, trigger: 'wheel' },
          { type: 'drag-element', key: 'drag-element', enable: (evt: any) => evt.targetType === 'node' },
          'click-select',
        ],
        plugins: [
          {
            type: 'tooltip',
            key: 'tooltip',
            getContent: (evt: any, items: any[]) => {
              if (!items || items.length === 0) return '';
              const item = items[0];
              const d = item.data || {};
              if (evt.targetType === 'edge') {
                const fromName = byId.get(d.from)?.label || d.from;
                const toName = byId.get(d.to)?.label || d.to;
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8;max-width:340px;">
                  <b>${escapeHtml(fromName)}</b> → <b>${escapeHtml(toName)}</b><br/>
                  <span style="color:#666">共享谓词：<b>${escapeHtml(d.label || '')}</b></span><br/>
                  <span style="color:#999">前者 head 产出的该谓词，被后者 body 消费</span>
                </div>`;
              }
              if (evt.targetType === 'node') {
                const swrl = d.swrl || '';
                const desc = d.description || '';
                let hitLine = '';
                if (exec) {
                  const fc = lookupFcHit(exec.fcHits, d.label);
                  const bc = exec.bcHits[d.label] ?? exec.bcHits[sanitizeUnicode(d.label)] ?? 0;
                  const parts: string[] = [];
                  if (fc > 0) parts.push(`FC ${fc}`);
                  if (bc > 0) parts.push(`BC ${bc}`);
                  if (parts.length) {
                    hitLine = `<span style="color:#52c41a">命中：${parts.join(' · ')}</span><br/>`;
                  } else if (isZeroHit(d.label)) {
                    hitLine = `<span style="color:#d48806">执行了 · 0 命中</span><br/>`;
                  } else {
                    hitLine = `<span style="color:#999">未执行</span><br/>`;
                  }
                }
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8;max-width:380px;">
                  <b>${escapeHtml(d.label || '')}</b>
                  <span style="color:#888">（${d.fcBc === 'BC' ? 'BC' : 'FC'} · 第 ${d.depth ?? 1} 层）</span><br/>
                  ${hitLine}
                  ${desc ? `<span style="color:#555">${escapeHtml(desc)}</span><br/>` : ''}
                  <span style="color:#bbb;font-family:monospace;font-size:11px;word-break:break-all;">${escapeHtml(swrl)}</span>
                </div>`;
              }
              return '';
            },
          },
        ],
      });

      await graph.render();
      if (disposed) {
        graph.destroy();
        return;
      }
      graphRef.current = graph;

      // 单击节点 → 回调完整节点数据（依赖模式跳编辑器 / 执行模式看命中详情，由父组件决定）
      graph.on('node:click', (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const node = nodeId ? byId.get(nodeId) : undefined;
        if (node) onSelectRuleRef.current?.(node);
      });
    })().catch((e) => console.error('SWRL 依赖图渲染失败:', e));

    return () => {
      disposed = true;
      if (graphRef.current) {
        graphRef.current.destroy();
        graphRef.current = null;
      }
    };
  }, [data, loading, execution, fullscreen]);

  const zoom = (f: number) => {
    const g = graphRef.current;
    if (g) g.zoomTo(Math.min(Math.max(g.getZoom() * f, 0.2), 3));
  };
  const reset = () => {
    const g = graphRef.current;
    if (g) {
      g.zoomTo(1);
      g.fitView(40);
    }
  };

  const nodes = data?.nodes || [];
  const edges = data?.edges || [];
  const zeroHitSet = execution ? new Set(execution.zeroHit || []) : null;
  const isZeroHitNode = (label: string) => !!zeroHitSet
    && (zeroHitSet.has(label) || zeroHitSet.has(sanitizeAscii(label)) || zeroHitSet.has(sanitizeUnicode(label)));
  const executedCount = execution
    ? nodes.filter((n) => {
        const fc = lookupFcHit(execution.fcHits, n.label);
        const bc = execution.bcHits[n.label] ?? execution.bcHits[sanitizeUnicode(n.label)] ?? 0;
        return fc > 0 || bc > 0;
      }).length
    : 0;
  const zeroHitCount = execution
    ? nodes.filter((n) => {
        const fc = lookupFcHit(execution.fcHits, n.label);
        const bc = execution.bcHits[n.label] ?? execution.bcHits[sanitizeUnicode(n.label)] ?? 0;
        return fc === 0 && bc === 0 && isZeroHitNode(n.label);
      }).length
    : 0;
  const missedCount = nodes.length - executedCount - zeroHitCount;

  return (
    <Modal
      title={execution ? 'SWRL 规则执行依赖图' : 'SWRL 执行依赖图（DAG）'}
      open={open}
      onCancel={onClose}
      footer={null}
      width={fullscreen ? '100vw' : 900}
      style={fullscreen ? { top: 0, maxWidth: '100vw', paddingBottom: 0 } : undefined}
      styles={{
        content: fullscreen ? { height: '100vh', display: 'flex', flexDirection: 'column' } : undefined,
        body: fullscreen ? { flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' } : undefined,
      }}
      maskClosable={false}
    >
      <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
        <Text type="secondary" style={{ fontSize: 12 }}>
          {nodes.length
            ? (execution
                ? `共 ${nodes.length} 条规则：命中 ${executedCount} · 执行了但 0 命中 ${zeroHitCount} · 未执行 ${missedCount}；箭头方向 = 执行顺序，点击节点查看详情`
                : `共 ${nodes.length} 条规则（FC ${data?.fcCount ?? 0} · BC ${data?.bcCount ?? 0}），${edges.length} 条依赖边；箭头方向 = 执行顺序，点击节点可编辑该规则`)
            : ''}
        </Text>
        <Space size={4}>
          <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={load}>刷新</Button>
          <Button size="small" icon={<ZoomInOutlined />} onClick={() => zoom(1.2)} title="放大" />
          <Button size="small" icon={<ZoomOutOutlined />} onClick={() => zoom(1 / 1.2)} title="缩小" />
          <Button size="small" onClick={reset}>重置</Button>
          <Button
            size="small"
            icon={fullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
            onClick={() => setFullscreen((v) => !v)}
            title={fullscreen ? '退出全屏' : '全屏展示'}
          />
        </Space>
      </div>

      {/* 图例 */}
      {execution ? (
        <div style={{ marginBottom: 8, display: 'flex', gap: 16, fontSize: 12, color: '#555', flexWrap: 'wrap' }}>
          <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: EXEC_HIT_COLOR }} />命中
          </span>
          <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: EXEC_ZERO_HIT_COLOR }} />执行了但 0 命中
          </span>
          <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: EXEC_MISS_COLOR }} />未执行
          </span>
        </div>
      ) : (
        <div style={{ marginBottom: 8, display: 'flex', gap: 16, fontSize: 12, color: '#555' }}>
          <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: FC_COLOR }} />FC 前向链（物化）
          </span>
          <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: BC_COLOR }} />BC 反向链（查询时求值）
          </span>
        </div>
      )}

      <div style={{ position: 'relative', height: fullscreen ? undefined : 520, flex: fullscreen ? 1 : undefined, minHeight: fullscreen ? 0 : undefined, border: '1px solid #f0f0f0', borderRadius: 8, background: '#fafafa', overflow: 'hidden' }}>
        {loading && (
          <div style={{ position: 'absolute', inset: 0, zIndex: 5, display: 'flex', alignItems: 'center', justifyContent: 'center', background: 'rgba(250,250,250,0.6)' }}>
            <Spin tip="正在加载依赖图..." />
          </div>
        )}
        {!loading && error && (
          <div style={{ position: 'absolute', inset: 0, zIndex: 5, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={error} />
          </div>
        )}
        {!loading && !error && nodes.length === 0 && (
          <div style={{ position: 'absolute', inset: 0, zIndex: 5, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无 SWRL 规则" />
          </div>
        )}
        <div ref={containerRef} style={{ width: '100%', height: '100%' }} />
      </div>
    </Modal>
  );
};

export default SwrlDependencyGraph;
