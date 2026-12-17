/**
 * 按内容包围盒裁剪画布，并以白色底补足到指定宽高比（默认 4:3，宽:高）。
 * 用于导出图谱图片：避免画布固定视口导致横向/纵向留白过多。
 *
 * @param source 已完成白底合成的内容画布
 * @param aspect 目标宽高比 width / height
 * @param padding 内容四周留白（与 source 相同的像素单位）
 */
export function cropCanvasToAspect(
  source: HTMLCanvasElement,
  aspect = 4 / 3,
  padding = 60,
): HTMLCanvasElement {
  const w = source.width;
  const h = source.height;

  const fallback = () => {
    const c = document.createElement('canvas');
    c.width = w;
    c.height = h;
    const cx = c.getContext('2d');
    if (cx) {
      cx.fillStyle = '#ffffff';
      cx.fillRect(0, 0, w, h);
      cx.drawImage(source, 0, 0);
    }
    return c;
  };

  let imgData: ImageData;
  try {
    const sx = source.getContext('2d');
    if (!sx) return fallback();
    imgData = sx.getImageData(0, 0, w, h);
  } catch {
    return fallback();
  }

  // 扫描非白色像素（白色背景为 #ffffff），得到内容包围盒
  const data = imgData.data;
  let minX = w;
  let minY = h;
  let maxX = -1;
  let maxY = -1;
  const WHITE_THRESHOLD = 250;
  for (let y = 0; y < h; y++) {
    const rowOffset = y * w * 4;
    for (let x = 0; x < w; x++) {
      const i = rowOffset + x * 4;
      if (data[i] < WHITE_THRESHOLD || data[i + 1] < WHITE_THRESHOLD || data[i + 2] < WHITE_THRESHOLD) {
        if (x < minX) minX = x;
        if (x > maxX) maxX = x;
        if (y < minY) minY = y;
        if (y > maxY) maxY = y;
      }
    }
  }
  if (maxX < 0 || maxY < 0) return fallback();

  const contentW = maxX - minX + 1;
  const contentH = maxY - minY + 1;

  // 内容 + 留白后，按目标宽高比放大短边一侧，使成品画幅固定为该比例
  let outW = contentW + padding * 2;
  let outH = contentH + padding * 2;
  if (outW / outH > aspect) outH = outW / aspect;
  else outW = outH * aspect;
  outW = Math.ceil(outW);
  outH = Math.ceil(outH);

  const out = document.createElement('canvas');
  out.width = outW;
  out.height = outH;
  const ctx = out.getContext('2d');
  if (!ctx) return fallback();
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(0, 0, outW, outH);
  // 内容包围盒相对成品画幅居中
  const dx = Math.round((outW - contentW) / 2) - minX;
  const dy = Math.round((outH - contentH) / 2) - minY;
  try {
    ctx.drawImage(source, dx, dy);
  } catch { /* ignore */ }
  return out;
}
