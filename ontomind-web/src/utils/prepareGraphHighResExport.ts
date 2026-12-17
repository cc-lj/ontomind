/**
 * 导出前把 G6 画布调整为「固定物理分辨率」：按内容世界坐标包围盒计算画布尺寸，
 * 使每个世界坐标单位固定映射为 targetScale 个物理像素，而不是沿用当前视口 zoom
 * （大图 fitView 只有 20% 时，画布再放大 3 倍也仍然按 20% 绘制，文字会糊）。
 *
 * 返回实际使用的物理像素/世界单位比例 scale 与恢复函数 restore（恢复原尺寸、zoomRange 与视图）。
 */
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

export interface PreparedGraphExport {
  /** 物理像素 / 图世界坐标单位（用于图例、裁剪留白等按主体比例换算） */
  scale: number;
  restore: () => Promise<void>;
}

export async function prepareGraphHighResExport(
  graph: any,
  options: {
    /** 目标清晰度：每个世界坐标单位对应的物理像素数 */
    targetScale?: number;
    /** 物理画布单边上限 */
    maxSide?: number;
    /** 物理画布总面积上限 */
    maxArea?: number;
  } = {},
): Promise<PreparedGraphExport> {
  const dpr = (typeof window !== 'undefined' && window.devicePixelRatio) || 1;
  const targetScale = options.targetScale ?? 3;
  const maxSide = options.maxSide ?? 12000;
  const maxArea = options.maxArea ?? 32_000_000;

  const [origW, origH] = graph.getSize();
  const origZoomRange: [number, number] =
    (typeof graph.getZoomRange === 'function' ? graph.getZoomRange() : undefined) || [0.2, 3];

  const restore = async () => {
    try { graph.setSize(origW, origH); } catch { /* ignore */ }
    try { graph.setZoomRange(origZoomRange); } catch { /* ignore */ }
    try { await graph.fitView(); } catch { /* ignore */ }
  };

  // 世界坐标下的内容包围盒（与 G6 fitView 同源）
  let bounds: any = null;
  try {
    bounds = graph?.context?.canvas?.getBounds?.();
  } catch { /* ignore */ }

  const min = bounds?.min;
  const max = bounds?.max;
  let contentW = min && max ? Number(max[0]) - Number(min[0]) : 0;
  let contentH = min && max ? Number(max[1]) - Number(min[1]) : 0;

  if (!(contentW > 1 && contentH > 1)) {
    // 兜底：退化为旧的放大 3 倍 + fitView 方案
    try { graph.setSize(origW * 3, origH * 3); } catch { /* ignore */ }
    try { await graph.fitView(); } catch { /* ignore */ }
    await sleep(150);
    return { scale: 3 * dpr, restore };
  }

  // 固定物理分辨率，并按最终 4:3 裁剪画幅（含四周 40 世界单位留白）约束尺寸/面积，
  // 避免细长图被 4:3 补白后超出浏览器 canvas 限制
  const CROP_ASPECT = 4 / 3;
  const CROP_PADDING_WORLD = 40;
  const frameW0 = contentW + CROP_PADDING_WORLD * 2;
  const frameH0 = contentH + CROP_PADDING_WORLD * 2;
  let frameW = frameW0;
  let frameH = frameH0;
  if (frameW / frameH > CROP_ASPECT) frameH = frameW / CROP_ASPECT;
  else frameW = frameH * CROP_ASPECT;

  let scale = targetScale;
  scale = Math.min(
    scale,
    maxSide / frameW,
    maxSide / frameH,
    Math.sqrt(maxArea / (frameW * frameH)),
  );
  if (!Number.isFinite(scale) || scale <= 0) scale = 0.5;

  // 画布逻辑尺寸（CSS px）= 内容物理尺寸 / dpr，另加少量边距避免描边/阴影贴边被裁
  const PAD_LOGICAL = 16;
  const zoom = scale / dpr; // 世界坐标 → 画布逻辑坐标的缩放
  const logicalW = Math.ceil(contentW * zoom) + PAD_LOGICAL * 2;
  const logicalH = Math.ceil(contentH * zoom) + PAD_LOGICAL * 2;

  try { graph.setZoomRange([0.001, 100]); } catch { /* ignore */ }
  try { graph.setSize(logicalW, logicalH); } catch { /* ignore */ }
  try { await graph.fitView(); } catch { /* ignore */ }
  // 以画布中心为原点把缩放固定到目标值，保证物理分辨率精确等于 scale（fitView 会按画布尺寸重新取缩放）
  try { await graph.zoomTo(zoom, false, [logicalW / 2, logicalH / 2]); } catch { /* ignore */ }
  await sleep(150);

  return { scale, restore };
}
