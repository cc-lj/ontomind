/**
 * 椭圆环上均匀取点（按弧长等分）。
 *
 * 用于把数据属性节点围绕类节点排成「射线状」：横向半径 rx 让气泡落在类方框外侧，
 * 纵向半径 ry 控制上下占用高度，避免相邻类的属性圆圈互相重叠。
 * 按弧长等分而不是按参数角等分，可以避免气泡在椭圆长轴两端扎堆。
 */
export interface EllipseRingOffset {
  dx: number;
  dy: number;
}

export function ellipseRingOffsets(
  count: number,
  rx: number,
  ry: number,
  /** 起始相位（以整圈弧长的比例表示），用于外层环与内层环错开半个槽位 */
  startFraction = 0,
): EllipseRingOffset[] {
  if (count <= 0) return [];
  // 单个属性放在正右方
  if (count === 1) return [{ dx: rx, dy: 0 }];

  const SAMPLES = 720;
  const points: EllipseRingOffset[] = [];
  const cumulative: number[] = [0];
  let total = 0;
  let prevX = rx;
  let prevY = 0;
  for (let i = 1; i <= SAMPLES; i++) {
    const t = (2 * Math.PI * i) / SAMPLES;
    const x = rx * Math.cos(t);
    const y = ry * Math.sin(t);
    total += Math.hypot(x - prevX, y - prevY);
    cumulative.push(total);
    points.push({ dx: x, dy: y });
    prevX = x;
    prevY = y;
  }

  const result: EllipseRingOffset[] = [];
  for (let k = 0; k < count; k++) {
    const target = (total * (k + startFraction)) / count;
    let seg = 1;
    while (seg < cumulative.length && cumulative[seg] < target) seg++;
    const lo = cumulative[seg - 1] ?? 0;
    const hi = cumulative[seg] ?? total;
    const ratio = hi > lo ? (target - lo) / (hi - lo) : 0;
    const p0 = seg - 1 === 0 ? { dx: rx, dy: 0 } : points[seg - 2];
    const p1 = points[seg - 1] ?? { dx: rx, dy: 0 };
    result.push({
      dx: p0.dx + (p1.dx - p0.dx) * ratio,
      dy: p0.dy + (p1.dy - p0.dy) * ratio,
    });
  }
  return result;
}

export interface EllipseRingItemSize {
  /** 气泡（属性节点）宽度，用于估算单圈容量与环间距 */
  width: number;
  /** 气泡高度 */
  height: number;
}

export interface EllipseMultiRingOptions {
  /** 内圈椭圆半径（紧贴类节点外侧） */
  rx: number;
  ry: number;
  /** 相邻两环之间的最小间隙 */
  gap?: number;
}

/**
 * 多圈椭圆环排布：属性较少时仍是一圈；一圈放不下时自动向外扩成两圈、三圈……
 *
 * 每圈按「周长 / (最大气泡宽度 + 间隙)」估算容量，属性按容量占比均衡分配到各圈；
 * 圈内按角度等分（射线均匀等距），外圈再搜索一个起始相位，使本圈射线与内圈尽量错开。
 * 环的纵横比与内圈一致，保证等角度排布在外圈同样均匀。返回的偏移与 items 顺序一一对应。
 */
export function ellipseMultiRingOffsets(
  items: EllipseRingItemSize[],
  options: EllipseMultiRingOptions,
): EllipseRingOffset[] {
  const count = items.length;
  if (count <= 0) return [];
  const gap = Math.max(0, options.gap ?? 6);
  const maxW = Math.max(...items.map((it) => it.width), 1);
  const maxH = Math.max(...items.map((it) => it.height), 1);
  // 相邻环的径向步长：在外圈射线已错开的前提下，横向压紧 5%；
  // 纵向步长按内圈纵横比缩放，使各圈形状保持一致。
  const stepX = maxW * 0.95 + gap;
  const aspect = options.rx > 0 ? options.ry / options.rx : 0.75;
  const stepY = stepX * aspect;
  // 圈上相邻两个气泡沿切线方向的占位
  const pitch = Math.max(maxW, maxH) + gap;

  // 先确定需要几圈：每圈容量按椭圆周长 / 单个气泡占位估算
  const rings: Array<{ rx: number; ry: number; capacity: number }> = [];
  let totalCapacity = 0;
  for (let ring = 0; totalCapacity < count; ring++) {
    const rx = options.rx + ring * stepX;
    const ry = options.ry + ring * stepY;
    // 拉马努金近似椭圆周长（a、b 为半轴）
    const a = Math.max(rx, ry);
    const b = Math.min(rx, ry);
    const circumference = Math.PI * (3 * (a + b) - Math.sqrt((3 * a + b) * (a + 3 * b)));
    const capacity = Math.max(1, Math.floor(circumference / pitch));
    rings.push({ rx, ry, capacity });
    totalCapacity += capacity;
  }

  // 按容量占比把属性均衡分配到各圈：避免内圈塞满、最外圈只剩几个气泡拉出大片空隙
  const alloc = rings.map((r) => Math.min(r.capacity, Math.floor((count * r.capacity) / totalCapacity)));
  let remain = count - alloc.reduce((sum, n) => sum + n, 0);
  if (remain > 0) {
    const order = rings
      .map((r, i) => ({
        i,
        frac: (count * r.capacity) / totalCapacity - Math.floor((count * r.capacity) / totalCapacity),
      }))
      .filter(({ i }) => alloc[i] < rings[i].capacity)
      .sort((a, b) => b.frac - a.frac);
    let k = 0;
    while (remain > 0 && order.length > 0 && k < order.length * 3) {
      alloc[order[k % order.length].i] += 1;
      remain -= 1;
      k += 1;
    }
  }

  // 每圈按角度等分：同一圈内的射线角度间隔完全一致
  const angles: number[][] = rings.map((_, ringIndex) => {
    const n = alloc[ringIndex];
    return Array.from({ length: n }, (_, m) => (m * 2 * Math.PI) / Math.max(1, n));
  });
  // 外层环搜索起始相位，使本圈射线与其它圈的角度尽量错开；两轮迭代让内圈也能避开后放置的外圈
  const PHASE_STEPS = 48;
  const minGapToOthers = (ringIndex: number, phase: number): number => {
    const n = alloc[ringIndex];
    let minDiff = Math.PI;
    for (let m = 0; m < n; m++) {
      const angle = phase + (m * 2 * Math.PI) / n;
      for (let j = 0; j < rings.length; j++) {
        if (j === ringIndex) continue;
        for (const other of angles[j]) {
          let diff = Math.abs(angle - other);
          if (diff > Math.PI) diff = Math.PI * 2 - diff;
          if (diff < minDiff) minDiff = diff;
        }
      }
    }
    return minDiff;
  };
  for (let pass = 0; pass < 2; pass++) {
    for (let ringIndex = 1; ringIndex < rings.length; ringIndex++) {
      const n = alloc[ringIndex];
      if (n <= 0) continue;
      let bestPhase = 0;
      let bestScore = -1;
      for (let s = 0; s < PHASE_STEPS; s++) {
        const phase = (s * 2 * Math.PI) / (PHASE_STEPS * n);
        const score = minGapToOthers(ringIndex, phase);
        if (score > bestScore) {
          bestScore = score;
          bestPhase = phase;
        }
      }
      angles[ringIndex] = Array.from({ length: n }, (_, m) => bestPhase + (m * 2 * Math.PI) / n);
    }
  }

  const result: EllipseRingOffset[] = new Array(count);
  let index = 0;
  rings.forEach((ring, ringIndex) => {
    for (const angle of angles[ringIndex]) {
      result[index++] = { dx: ring.rx * Math.cos(angle), dy: ring.ry * Math.sin(angle) };
    }
  });
  return result;
}

