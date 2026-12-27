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

export interface ViewportPoint {
  clientX: number;
  clientY: number;
}

/**
 * Browser hooks injected in unit tests; in a browser, callers omit this and
 * the defaults read live DOM globals.
 */
export interface MarkPointEnv {
  isGeometry: (el: Element) => el is SVGGeometryElement;
  ownerSvg: (el: Element) => SVGSVGElement | null;
  computedStyle: (
    el: Element,
  ) => Pick<
    CSSStyleDeclaration,
    | 'fill'
    | 'fillOpacity'
    | 'stroke'
    | 'strokeOpacity'
    | 'strokeWidth'
    | 'pointerEvents'
  >;
  elementsFromPoint: (clientX: number, clientY: number) => Element[];
  transformPoint: (
    matrix: DOMMatrixReadOnly,
    x: number,
    y: number,
  ) => { x: number; y: number };
}

const DEFAULT_ENV: MarkPointEnv = {
  isGeometry: (el): el is SVGGeometryElement =>
    typeof SVGGeometryElement !== 'undefined' &&
    el instanceof SVGGeometryElement,
  ownerSvg: el =>
    typeof SVGElement !== 'undefined' && el instanceof SVGElement
      ? el.ownerSVGElement
      : null,
  computedStyle: el => getComputedStyle(el),
  elementsFromPoint: (clientX, clientY) =>
    typeof document !== 'undefined' && document.elementsFromPoint
      ? document.elementsFromPoint(clientX, clientY)
      : [],
  transformPoint: (matrix, x, y) => new DOMPoint(x, y).matrixTransform(matrix),
};

const GRID_FRACTIONS = [0.5, 0.25, 0.75, 0.125, 0.375, 0.625, 0.875] as const;
const PATH_FRACTIONS = [0.5, 0.25, 0.75, 0.1, 0.9, 0] as const;
const INWARD_OFFSETS: readonly (readonly [number, number])[] = [
  [2, 0],
  [-2, 0],
  [0, 2],
  [0, -2],
  [2, 2],
  [-2, -2],
  [2, -2],
  [-2, 2],
  [1, 0],
  [-1, 0],
  [0, 1],
  [0, -1],
];

const ZERO_ALPHA_RGBA =
  /^rgba\(\s*\d+(?:\.\d+)?\s*,\s*\d+(?:\.\d+)?\s*,\s*\d+(?:\.\d+)?\s*,\s*0(?:\.0+)?\s*\)$/;
const ZERO_ALPHA_SLASH = /^rgba?\([^/)]*\/\s*0(?:\.0+)?%?\s*\)$/;

function isPainted(
  paint: string | undefined,
  opacity: string | undefined,
): boolean {
  const value = (paint ?? '').trim().toLowerCase();
  if (
    !value ||
    value === 'none' ||
    value === 'transparent' ||
    ZERO_ALPHA_RGBA.test(value) ||
    ZERO_ALPHA_SLASH.test(value)
  )
    return false;
  const rawOpacity = (opacity ?? '').trim();
  if (rawOpacity === '') return true;
  const alpha = Number(rawOpacity);
  return !Number.isNaN(alpha) && alpha > 0;
}

function hasPaintedStroke(
  style: Pick<CSSStyleDeclaration, 'stroke' | 'strokeOpacity' | 'strokeWidth'>,
): boolean {
  if (!isPainted(style.stroke, style.strokeOpacity)) return false;
  const rawWidth = (style.strokeWidth ?? '').trim();
  if (rawWidth === '') return true;
  const width = parseFloat(rawWidth);
  return !Number.isNaN(width) && width > 0;
}

/**
 * The rounded viewport-pixel centre of `mark`'s bounding box.
 *
 * `MouseEventInit.clientX` and `clientY` are WebIDL `long`s, so browsers
 * truncate fractional coordinates toward zero rather than rounding; rounding
 * keeps viewport-pixel error within 0.5px instead of up to 1px.
 */
export function roundedCenter(mark: Element): ViewportPoint {
  const box = mark.getBoundingClientRect();
  return {
    clientX: Math.round(box.left + box.width / 2),
    clientY: Math.round(box.top + box.height / 2),
  };
}

function safeTotalLength(mark: SVGGeometryElement): number {
  try {
    const length = mark.getTotalLength();
    return Number.isFinite(length) && length > 0 ? length : 0;
  } catch {
    return 0;
  }
}

function isTopMark(
  mark: Element,
  clientX: number,
  clientY: number,
  env: MarkPointEnv,
): boolean {
  const stack = env.elementsFromPoint(clientX, clientY);
  const svg = env.ownerSvg(mark);
  // Outside the viewport or clipped by an ancestor scroll container: the SVG
  // itself is not hit-testable at this pixel, so geometry + paint decides.
  if (stack.length === 0 || (svg !== null && !stack.includes(svg))) return true;
  for (const hit of stack) {
    if (hit === mark) return true;
    if (env.isGeometry(hit) && env.computedStyle(hit).pointerEvents !== 'none')
      return false;
  }
  return false;
}

function isFiniteMatrix(matrix: DOMMatrixReadOnly): boolean {
  return (
    Number.isFinite(matrix.a) &&
    Number.isFinite(matrix.b) &&
    Number.isFinite(matrix.c) &&
    Number.isFinite(matrix.d) &&
    Number.isFinite(matrix.e) &&
    Number.isFinite(matrix.f)
  );
}

/**
 * A rounded viewport pixel that lands on `mark`'s own paint and is not
 * occluded by a neighbouring geometry mark, or `null` when an
 * `SVGGeometryElement` has no reachable painted pixel.
 *
 * Non-geometry elements (such as SVG `<text>` or the root `<svg>`) receive
 * their rounded bounding-box centre. For painted fills, strictly interior
 * pixels (with a 1px fill margin in all four directions) are preferred over
 * boundary or stroke pixels so shared seams (e.g. donut slices, adjacent map
 * areas) and fractional SVG origins (`offsetX`/`offsetY` rounding) do not
 * deflect a press onto a neighbour or empty space. Stroke-only shapes
 * (`fill="none"`) ignore `isPointInFill` and sample along `getPointAtLength`.
 */
export function findMarkPoint(
  mark: Element,
  env: MarkPointEnv = DEFAULT_ENV,
): ViewportPoint | null {
  const box = mark.getBoundingClientRect();
  const center: ViewportPoint = {
    clientX: Math.round(box.left + box.width / 2),
    clientY: Math.round(box.top + box.height / 2),
  };
  if (!env.isGeometry(mark)) return center;

  const matrix = mark.getScreenCTM();
  if (!matrix) return null;
  const det = matrix.a * matrix.d - matrix.b * matrix.c;
  if (!Number.isFinite(det) || det === 0) return null;
  const inverse = matrix.inverse();
  if (!isFiniteMatrix(inverse)) return null;

  const style = env.computedStyle(mark);
  const hasFill = isPainted(style.fill, style.fillOpacity);
  const hasStroke = hasPaintedStroke(style);
  if (!hasFill && !hasStroke) return null;

  const toLocal = (clientX: number, clientY: number) =>
    env.transformPoint(inverse, clientX, clientY);
  const hitsFill = (clientX: number, clientY: number) =>
    hasFill && mark.isPointInFill(toLocal(clientX, clientY));
  const hitsStroke = (clientX: number, clientY: number) =>
    hasStroke && mark.isPointInStroke(toLocal(clientX, clientY));
  const isInteriorFill = (clientX: number, clientY: number) =>
    hitsFill(clientX, clientY) &&
    hitsFill(clientX - 1, clientY) &&
    hitsFill(clientX + 1, clientY) &&
    hitsFill(clientX, clientY - 1) &&
    hitsFill(clientX, clientY + 1);

  const total = safeTotalLength(mark);

  if (hasFill) {
    let fallbackFill: ViewportPoint | null = null;
    const considerFill = (
      clientX: number,
      clientY: number,
    ): ViewportPoint | null => {
      if (!hitsFill(clientX, clientY)) return null;
      if (!isTopMark(mark, clientX, clientY, env)) return null;
      if (isInteriorFill(clientX, clientY)) return { clientX, clientY };
      if (!fallbackFill) fallbackFill = { clientX, clientY };
      return null;
    };

    const atCenter = considerFill(center.clientX, center.clientY);
    if (atCenter) return atCenter;

    if (box.width > 0 && box.height > 0) {
      for (const fy of GRID_FRACTIONS) {
        for (const fx of GRID_FRACTIONS) {
          if (fx === 0.5 && fy === 0.5) continue;
          const hit = considerFill(
            Math.round(box.left + box.width * fx),
            Math.round(box.top + box.height * fy),
          );
          if (hit) return hit;
        }
      }
    }

    if (total > 0) {
      for (const fraction of PATH_FRACTIONS) {
        const at = mark.getPointAtLength(total * fraction);
        const screen = env.transformPoint(matrix, at.x, at.y);
        const baseX = Math.round(screen.x);
        const baseY = Math.round(screen.y);
        for (const [dx, dy] of INWARD_OFFSETS) {
          const hit = considerFill(baseX + dx, baseY + dy);
          if (hit) return hit;
        }
      }
    }

    if (fallbackFill) return fallbackFill;
  }

  if (hasStroke) {
    if (
      hitsStroke(center.clientX, center.clientY) &&
      isTopMark(mark, center.clientX, center.clientY, env)
    )
      return center;

    if (total > 0) {
      for (const fraction of PATH_FRACTIONS) {
        const at = mark.getPointAtLength(total * fraction);
        const screen = env.transformPoint(matrix, at.x, at.y);
        const candidates: [number, number][] = [
          [Math.round(screen.x), Math.round(screen.y)],
          [Math.floor(screen.x), Math.floor(screen.y)],
          [Math.ceil(screen.x), Math.ceil(screen.y)],
          [Math.floor(screen.x), Math.ceil(screen.y)],
          [Math.ceil(screen.x), Math.floor(screen.y)],
        ];
        const seen = new Set<string>();
        for (const [clientX, clientY] of candidates) {
          const key = `${clientX},${clientY}`;
          if (seen.has(key)) continue;
          seen.add(key);
          if (
            hitsStroke(clientX, clientY) &&
            isTopMark(mark, clientX, clientY, env)
          )
            return { clientX, clientY };
        }
      }
    }
  }

  return null;
}
