/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { describe, expect, it } from 'vitest';
import {
  findMarkPoint,
  roundedCenter,
  type MarkPointEnv,
} from './markPoint.js';

interface FakeMatrix {
  a: number;
  b: number;
  c: number;
  d: number;
  e: number;
  f: number;
  inverse(): FakeMatrix;
}

function affine(a = 1, b = 0, c = 0, d = 1, e = 0, f = 0): FakeMatrix {
  return {
    a,
    b,
    c,
    d,
    e,
    f,
    inverse() {
      const det = a * d - b * c;
      return affine(
        d / det,
        -b / det,
        -c / det,
        a / det,
        (c * f - d * e) / det,
        (b * e - a * f) / det,
      );
    },
  };
}

interface FakeStyle {
  fill: string;
  fillOpacity: string;
  stroke: string;
  strokeOpacity: string;
  strokeWidth: string;
  pointerEvents: string;
}

const DEFAULT_STYLE: FakeStyle = {
  fill: 'rgb(37, 99, 235)',
  fillOpacity: '1',
  stroke: 'none',
  strokeOpacity: '1',
  strokeWidth: '1px',
  pointerEvents: 'auto',
};

interface FakeGeometryOptions {
  box: { left: number; top: number; width: number; height: number };
  matrix?: FakeMatrix | null;
  style?: Partial<FakeStyle>;
  isPointInFill: (x: number, y: number) => boolean;
  isPointInStroke?: (x: number, y: number) => boolean;
  totalLength?: number;
  pointAtLength?: (distance: number) => { x: number; y: number };
}

interface FakeElement {
  __geometry: boolean;
  __style: FakeStyle;
  __svg: SVGSVGElement | null;
  getBoundingClientRect(): DOMRect;
  getScreenCTM?(): DOMMatrixReadOnly | null;
  isPointInFill?(point?: DOMPointInit): boolean;
  isPointInStroke?(point?: DOMPointInit): boolean;
  getTotalLength?(): number;
  getPointAtLength?(distance: number): DOMPoint;
}

function makeSvg(): SVGSVGElement {
  return { __geometry: false } as unknown as SVGSVGElement;
}

function makeGeometry(
  svg: SVGSVGElement,
  options: FakeGeometryOptions,
): Element {
  const { box } = options;
  const style: FakeStyle = { ...DEFAULT_STYLE, ...options.style };
  const matrix = options.matrix === undefined ? affine() : options.matrix;
  const el: FakeElement = {
    __geometry: true,
    __style: style,
    __svg: svg,
    getBoundingClientRect: () =>
      ({
        left: box.left,
        top: box.top,
        width: box.width,
        height: box.height,
        right: box.left + box.width,
        bottom: box.top + box.height,
      }) as DOMRect,
    getScreenCTM: () => matrix as unknown as DOMMatrixReadOnly | null,
    isPointInFill: point =>
      options.isPointInFill(point?.x ?? NaN, point?.y ?? NaN),
    isPointInStroke: point =>
      options.isPointInStroke?.(point?.x ?? NaN, point?.y ?? NaN) ?? false,
    getTotalLength: () => options.totalLength ?? 0,
    getPointAtLength: distance =>
      (options.pointAtLength?.(distance) ?? { x: 0, y: 0 }) as DOMPoint,
  };
  return el as unknown as Element;
}

function makeNonGeometry(
  svg: SVGSVGElement | null,
  box: { left: number; top: number; width: number; height: number },
  style: Partial<FakeStyle> = {},
): Element {
  const el: FakeElement = {
    __geometry: false,
    __style: { ...DEFAULT_STYLE, ...style },
    __svg: svg,
    getBoundingClientRect: () =>
      ({
        left: box.left,
        top: box.top,
        width: box.width,
        height: box.height,
        right: box.left + box.width,
        bottom: box.top + box.height,
      }) as DOMRect,
  };
  return el as unknown as Element;
}

function makeEnv(
  elementsFromPoint: (clientX: number, clientY: number) => Element[],
): MarkPointEnv {
  return {
    isGeometry: (el): el is SVGGeometryElement =>
      Boolean((el as unknown as FakeElement).__geometry),
    ownerSvg: el => (el as unknown as FakeElement).__svg ?? null,
    computedStyle: el =>
      (el as unknown as FakeElement).__style ?? DEFAULT_STYLE,
    elementsFromPoint,
    transformPoint: (matrix, x, y) => ({
      x: matrix.a * x + matrix.c * y + matrix.e,
      y: matrix.b * x + matrix.d * y + matrix.f,
    }),
  };
}

/**
 * A donut sector centred at `(cx, cy)` with inner radius `rIn`, outer radius
 * `rOut`, spanning `[startRad, endRad]` in standard screen radians.
 */
function donutSliceGeometry(
  svg: SVGSVGElement,
  cx: number,
  cy: number,
  rIn: number,
  rOut: number,
  startRad: number,
  endRad: number,
  strokeWidth = 1,
) {
  const norm = (a: number) => {
    const twoPi = Math.PI * 2;
    return ((a % twoPi) + twoPi) % twoPi;
  };
  const span = endRad - startRad;
  const angleInSector = (a: number) => norm(a - startRad) <= span;
  const distToSegment = (
    px: number,
    py: number,
    ax: number,
    ay: number,
    bx: number,
    by: number,
  ) => {
    const vx = bx - ax;
    const vy = by - ay;
    const lenSq = vx * vx + vy * vy;
    const t =
      lenSq === 0
        ? 0
        : Math.max(0, Math.min(1, ((px - ax) * vx + (py - ay) * vy) / lenSq));
    return Math.hypot(px - (ax + t * vx), py - (ay + t * vy));
  };
  const inFill = (x: number, y: number) => {
    const r = Math.hypot(x - cx, y - cy);
    if (r < rIn || r > rOut) return false;
    return angleInSector(Math.atan2(y - cy, x - cx));
  };
  const inStroke = (x: number, y: number, halfWidth: number) => {
    const r = Math.hypot(x - cx, y - cy);
    const a = Math.atan2(y - cy, x - cx);
    if (
      angleInSector(a) &&
      (Math.abs(r - rOut) <= halfWidth || Math.abs(r - rIn) <= halfWidth)
    )
      return true;
    for (const rad of [startRad, endRad]) {
      const d = distToSegment(
        x,
        y,
        cx + rIn * Math.cos(rad),
        cy + rIn * Math.sin(rad),
        cx + rOut * Math.cos(rad),
        cy + rOut * Math.sin(rad),
      );
      if (d <= halfWidth) return true;
    }
    return false;
  };

  // Bounding box sampled densely along the boundary.
  let minX = Infinity;
  let maxX = -Infinity;
  let minY = Infinity;
  let maxY = -Infinity;
  const steps = 120;
  for (let i = 0; i <= steps; i += 1) {
    const rad = startRad + (span * i) / steps;
    for (const r of [rIn, rOut]) {
      const px = cx + r * Math.cos(rad);
      const py = cy + r * Math.sin(rad);
      if (px < minX) minX = px;
      if (px > maxX) maxX = px;
      if (py < minY) minY = py;
      if (py > maxY) maxY = py;
    }
  }

  // Approximate outline perimeter: outer arc + end radial + inner arc + start radial.
  const outerLen = rOut * span;
  const radialLen = rOut - rIn;
  const innerLen = rIn * span;
  const totalLength = outerLen + radialLen + innerLen + radialLen;
  const pointAtLength = (d: number) => {
    if (d <= outerLen) {
      const rad = startRad + (d / outerLen) * span;
      return { x: cx + rOut * Math.cos(rad), y: cy + rOut * Math.sin(rad) };
    }
    if (d <= outerLen + radialLen) {
      const r = rOut - (d - outerLen);
      return {
        x: cx + r * Math.cos(endRad),
        y: cy + r * Math.sin(endRad),
      };
    }
    if (d <= outerLen + radialLen + innerLen) {
      const rad = endRad - ((d - outerLen - radialLen) / innerLen) * span;
      return { x: cx + rIn * Math.cos(rad), y: cy + rIn * Math.sin(rad) };
    }
    const r = rIn + (d - outerLen - radialLen - innerLen);
    return {
      x: cx + r * Math.cos(startRad),
      y: cy + r * Math.sin(startRad),
    };
  };

  const el = makeGeometry(svg, {
    box: { left: minX, top: minY, width: maxX - minX, height: maxY - minY },
    style: {
      fill: 'rgb(59, 130, 246)',
      stroke: strokeWidth > 0 ? 'rgb(255, 255, 255)' : 'none',
      strokeWidth: `${strokeWidth}px`,
    },
    isPointInFill: inFill,
    // Browsers compute isPointInStroke with default 1px width even when stroke="none".
    isPointInStroke: (x, y) => inStroke(x, y, Math.max(strokeWidth, 1) / 2),
    totalLength,
    pointAtLength,
  });

  return { el, inFill, inStroke };
}

describe('findMarkPoint', () => {
  it('rounds fractional centres instead of truncating toward zero', () => {
    const svg = makeSvg();
    // Whisker centred at x = 104.95 (width 1.5 -> half-stroke 0.75):
    // truncating to 104 misses by 0.95px; rounding to 105 hits within 0.05px.
    const whisker = makeGeometry(svg, {
      box: { left: 104.2, top: 50, width: 1.5, height: 80 },
      style: { fill: 'none', stroke: 'rgb(30, 41, 59)', strokeWidth: '1.5px' },
      isPointInFill: () => false,
      isPointInStroke: (x, y) =>
        Math.abs(x - 104.95) <= 0.75 && y >= 50 && y <= 130,
      totalLength: 80,
      pointAtLength: d => ({ x: 104.95, y: 50 + d }),
    });
    const env = makeEnv((x, y) =>
      Math.abs(x - 104.95) <= 0.75 && y >= 50 && y <= 130
        ? [whisker, svg]
        : [svg],
    );

    expect(roundedCenter(whisker)).toEqual({ clientX: 105, clientY: 90 });
    expect(findMarkPoint(whisker, env)).toEqual({ clientX: 105, clientY: 90 });
  });

  it('lands strictly inside a donut slice and never hits a neighbouring slice on shared seams', () => {
    // Shipped donut settings (INNER 0.5, OUTER 0.72, 1px seam) in a 400x300 plot,
    // swept across 168 start rotations and weight splits, including [47, 31.8, 21.2].
    const cx = 200;
    const cy = 150;
    const radius = 150;
    const splits = [
      [47, 31.8, 21.2],
      [60, 25, 15],
      [50, 35, 15],
      [42, 38, 20],
    ];
    let slicesChecked = 0;

    for (const strokeWidth of [1, 0]) {
      const rIn = radius * 0.5;
      const rOut = radius * (strokeWidth > 0 ? 0.72 : 0.8);
      for (const weights of splits) {
        const total = weights.reduce((a, b) => a + b, 0);
        for (let rot = 0; rot < 21; rot += 1) {
          const svg = makeSvg();
          let angle = -Math.PI / 2 + (rot * Math.PI * 2) / 21;
          const slices = weights.map(w => {
            const next = angle + (w / total) * Math.PI * 2;
            const s = donutSliceGeometry(
              svg,
              cx,
              cy,
              rIn,
              rOut,
              angle,
              next,
              strokeWidth,
            );
            angle = next;
            return s;
          });
          // Later slices are drawn on top in SVG DOM order, as in ECharts.
          const env = makeEnv((x, y) => {
            const hits: Element[] = [];
            for (let i = slices.length - 1; i >= 0; i -= 1) {
              const s = slices[i]!;
              const hit =
                s.inFill(x, y) ||
                (strokeWidth > 0 && s.inStroke(x, y, strokeWidth / 2));
              if (hit) hits.push(s.el);
            }
            hits.push(svg);
            return hits;
          });

          for (const slice of slices) {
            slicesChecked += 1;
            const point = findMarkPoint(slice.el, env);
            expect(point).not.toBeNull();
            // Must land inside this slice's fill and be the topmost slice at that pixel.
            expect(slice.inFill(point!.clientX, point!.clientY)).toBe(true);
            const top = env.elementsFromPoint(
              point!.clientX,
              point!.clientY,
            )[0];
            expect(top).toBe(slice.el);
          }
        }
      }
    }

    expect(slicesChecked).toBe(504);
  });

  it('ignores isPointInFill on hollow fill="none" shapes and lands on the painted stroke', () => {
    const svg = makeSvg();
    const cx = 100;
    const cy = 100;
    const r = 40;
    // Browsers return true for isPointInFill inside a fill="none" circle.
    const ring = makeGeometry(svg, {
      box: { left: cx - r, top: cy - r, width: r * 2, height: r * 2 },
      style: { fill: 'none', stroke: 'rgb(15, 23, 42)', strokeWidth: '2px' },
      isPointInFill: (x, y) => Math.hypot(x - cx, y - cy) <= r,
      isPointInStroke: (x, y) => Math.abs(Math.hypot(x - cx, y - cy) - r) <= 1,
      totalLength: 2 * Math.PI * r,
      pointAtLength: d => {
        const theta = d / r;
        return { x: cx + r * Math.cos(theta), y: cy + r * Math.sin(theta) };
      },
    });
    const env = makeEnv((x, y) =>
      Math.abs(Math.hypot(x - cx, y - cy) - r) <= 1 ? [ring, svg] : [svg],
    );

    const point = findMarkPoint(ring, env);
    expect(point).not.toBeNull();
    // Must not return the empty centre (100, 100).
    expect(point).not.toEqual({ clientX: cx, clientY: cy });
    expect(
      Math.abs(Math.hypot(point!.clientX - cx, point!.clientY - cy) - r),
    ).toBeLessThanOrEqual(1);
  });

  it('ignores isPointInStroke on unstroked shapes and rejects points outside fill', () => {
    const svg = makeSvg();
    // C-shaped concave polygon whose box centre is in the notch; stroke is "none".
    const inCShape = (x: number, y: number) =>
      x >= 10 && x <= 90 && y >= 10 && y <= 90 && !(x > 35 && y > 30 && y < 70);
    const concave = makeGeometry(svg, {
      box: { left: 10, top: 10, width: 80, height: 80 },
      style: { fill: 'rgb(37, 99, 235)', stroke: 'none', strokeWidth: '1px' },
      isPointInFill: inCShape,
      // Even if isPointInStroke falsely claimed the notch centre, stroke is none.
      isPointInStroke: () => true,
      totalLength: 320,
      pointAtLength: () => ({ x: 9.6, y: 50 }),
    });
    const env = makeEnv((x, y) => (inCShape(x, y) ? [concave, svg] : [svg]));

    const point = findMarkPoint(concave, env);
    expect(point).not.toBeNull();
    expect(inCShape(point!.clientX, point!.clientY)).toBe(true);
  });

  it('prefers the filled IQR box over a 1.5px whisker on a skewed boxplot, and falls back to the whisker when collapsed', () => {
    const svg = makeSvg();
    // Skewed boxplot: whisker x=104.95 from y=10..190, IQR box x=90..120 y=140..180.
    // Box centre (105, 100) sits on the 1.5px whisker, not inside the IQR box.
    const inBox = (x: number, y: number) =>
      x >= 90 && x <= 120 && y >= 140 && y <= 180;
    const onWhisker = (x: number, y: number) =>
      Math.abs(x - 104.95) <= 0.75 && y >= 10 && y <= 190;
    const boxplot = makeGeometry(svg, {
      box: { left: 90, top: 10, width: 30, height: 180 },
      style: {
        fill: 'rgb(219, 234, 254)',
        stroke: 'rgb(37, 99, 235)',
        strokeWidth: '1.5px',
      },
      isPointInFill: inBox,
      isPointInStroke: onWhisker,
      totalLength: 300,
      pointAtLength: d => ({ x: 104.95, y: 10 + (d / 300) * 180 }),
    });
    const env = makeEnv((x, y) =>
      inBox(x, y) || onWhisker(x, y) ? [boxplot, svg] : [svg],
    );

    const point = findMarkPoint(boxplot, env);
    expect(point).not.toBeNull();
    // Lands strictly inside the wide filled IQR box with >=1px margin.
    expect(inBox(point!.clientX, point!.clientY)).toBe(true);
    expect(inBox(point!.clientX - 1, point!.clientY)).toBe(true);
    expect(inBox(point!.clientX + 1, point!.clientY)).toBe(true);

    // Collapsed boxplot (IQR height = 0): falls back to the stroked whisker.
    const collapsed = makeGeometry(svg, {
      box: { left: 104.2, top: 10, width: 1.5, height: 180 },
      style: {
        fill: 'rgb(219, 234, 254)',
        stroke: 'rgb(37, 99, 235)',
        strokeWidth: '1.5px',
      },
      isPointInFill: () => false,
      isPointInStroke: onWhisker,
      totalLength: 180,
      pointAtLength: d => ({ x: 104.95, y: 10 + d }),
    });
    const collapsedEnv = makeEnv((x, y) =>
      onWhisker(x, y) ? [collapsed, svg] : [svg],
    );
    expect(findMarkPoint(collapsed, collapsedEnv)).toEqual({
      clientX: 105,
      clientY: 100,
    });
  });

  it('allows overlaid text labels and marks scrolled outside the viewport', () => {
    const svg = makeSvg();
    const text = makeNonGeometry(svg, {
      left: 40,
      top: 40,
      width: 20,
      height: 12,
    });
    const bar = makeGeometry(svg, {
      box: { left: 20, top: 20, width: 60, height: 60 },
      isPointInFill: (x, y) => x >= 20 && x <= 80 && y >= 20 && y <= 80,
    });

    // Overlaid <text> (non-geometry) above bar does not occlude it.
    const withLabel = makeEnv(() => [text, bar, svg]);
    expect(findMarkPoint(bar, withLabel)).toEqual({ clientX: 50, clientY: 50 });

    // Scrolled out of viewport (elementsFromPoint returns []) still resolves.
    const offscreen = makeEnv(() => []);
    expect(findMarkPoint(bar, offscreen)).toEqual({ clientX: 50, clientY: 50 });
  });

  it('returns null when a geometry mark is unpainted, singular, or completely occluded', () => {
    const svg = makeSvg();
    const env = makeEnv(() => [svg]);

    const unpainted = makeGeometry(svg, {
      box: { left: 0, top: 0, width: 40, height: 40 },
      style: { fill: 'rgba(0, 0, 0, 0)', stroke: 'rgb(0 0 0 / 0%)' },
      isPointInFill: () => true,
    });
    expect(findMarkPoint(unpainted, env)).toBeNull();

    const zeroStroke = makeGeometry(svg, {
      box: { left: 0, top: 0, width: 40, height: 40 },
      style: { fill: 'none', stroke: 'rgb(0, 0, 0)', strokeWidth: '0px' },
      isPointInFill: () => false,
      isPointInStroke: () => true,
    });
    expect(findMarkPoint(zeroStroke, env)).toBeNull();

    const singular = makeGeometry(svg, {
      box: { left: 0, top: 0, width: 40, height: 40 },
      matrix: affine(0, 0, 0, 0, 0, 0),
      isPointInFill: () => true,
    });
    expect(findMarkPoint(singular, env)).toBeNull();

    const nullMatrix = makeGeometry(svg, {
      box: { left: 0, top: 0, width: 40, height: 40 },
      matrix: null,
      isPointInFill: () => true,
    });
    expect(findMarkPoint(nullMatrix, env)).toBeNull();

    const occluded = makeGeometry(svg, {
      box: { left: 0, top: 0, width: 40, height: 40 },
      isPointInFill: () => true,
    });
    const cover = makeGeometry(svg, {
      box: { left: 0, top: 0, width: 40, height: 40 },
      isPointInFill: () => true,
    });
    const occludedEnv = makeEnv(() => [cover, occluded, svg]);
    expect(findMarkPoint(occluded, occludedEnv)).toBeNull();
  });

  it('returns the rounded box centre for non-geometry elements such as SVG text', () => {
    const svg = makeSvg();
    const label = makeNonGeometry(svg, {
      left: 10.4,
      top: 20.6,
      width: 30,
      height: 10,
    });
    const env = makeEnv(() => [label, svg]);
    expect(findMarkPoint(label, env)).toEqual({ clientX: 25, clientY: 26 });
  });
});
