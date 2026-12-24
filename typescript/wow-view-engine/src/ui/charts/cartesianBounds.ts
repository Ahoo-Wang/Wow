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

import type { ChartSpec, ReferenceBand } from '../../model/index.js';
import { axisId } from './axis.js';
import type { CartesianPlan } from './cartesianPlan.js';
import { exact } from './scale.js';

type YAxes = NonNullable<ChartSpec['cartesian']>['yAxis'];

/** A bound the analyst set on a value axis and the drawing does not use. */
export interface IgnoredBound {
  side: 'left' | 'right';
  bound: 'min' | 'max';
}

/**
 * The value axes as the drawing uses them (#9935). A bar's length, and a
 * stacked area's band, is its value only from zero: an axis that starts
 * above zero or ends below it cuts every mark short and draws one past it
 * as nothing, with no break to say so. On a side that carries a bar or a
 * stacked area such a bound is not used, and is listed so the chart says
 * it; a log scale, which has no zero, keeps its bounds, as does a side of
 * lines alone.
 */
export function zeroBasedAxes<
  S extends { side: 'left' | 'right'; kind: string },
>(
  yAxis: YAxes,
  series: readonly S[],
  stacked: (entry: S) => boolean,
): { yAxis: YAxes; ignored: IgnoredBound[] } {
  const ignored: IgnoredBound[] = [];
  const used: NonNullable<YAxes> = { ...yAxis };
  for (const side of ['left', 'right'] as const) {
    const axis = yAxis?.[side];
    if (axis === undefined || axis.scale === 'log') continue;
    const fromZero = series.some(
      entry =>
        entry.side === side &&
        (entry.kind === 'bar' || (entry.kind === 'area' && stacked(entry))),
    );
    if (!fromZero) continue;
    const { min, max, ...rest } = axis;
    const minUsed = min === undefined || min <= 0;
    const maxUsed = max === undefined || max >= 0;
    if (!minUsed) ignored.push({ side, bound: 'min' });
    if (!maxUsed) ignored.push({ side, bound: 'max' });
    used[side] = {
      ...rest,
      ...(minUsed && min !== undefined ? { min } : {}),
      ...(maxUsed && max !== undefined ? { max } : {}),
    };
  }
  return { yAxis: yAxis === undefined ? yAxis : used, ignored };
}

/** Whether an axis carries a bound the analyst set. */
export function hasBound(axis: { min?: number; max?: number } | undefined) {
  return axis?.min !== undefined || axis?.max !== undefined;
}

/**
 * The bounds an axis draws with: on a log scale only a positive bound is
 * usable (`logBounds`), while a linear scale uses both ends as set.
 */
export function activeBounds(
  axis: { min?: number; max?: number } | undefined,
  log: boolean,
): { min?: number; max?: number } {
  if (axis === undefined) return {};
  return {
    min:
      axis.min !== undefined && (!log || axis.min > 0) ? axis.min : undefined,
    max:
      axis.max !== undefined && (!log || axis.max > 0) ? axis.max : undefined,
  };
}

/** Whether a drawn value lies outside the axis bounds in use. */
export function outsideBounds(
  value: number,
  bounds: { min?: number; max?: number },
): boolean {
  return (
    Number.isFinite(value) &&
    ((bounds.min !== undefined && value < bounds.min) ||
      (bounds.max !== undefined && value > bounds.max))
  );
}

/**
 * Value axes where a bound in use cuts something drawn on that side (#10670):
 * a point, a bar, an area, a stack, a derived line, a statistic line or a
 * target band. Never anchored at 0 (unlike `plan.reach`), so a line chart
 * from 600 to 900 with a minimum of 500 is not reported as cut.
 */
export function axesOutside(
  plan: Pick<
    CartesianPlan,
    | 'data'
    | 'series'
    | 'sides'
    | 'stackOf'
    | 'stacked'
    | 'drawnAt'
    | 'logOn'
    | 'lines'
    | 'derived'
  >,
  yAxis: YAxes,
  bands: readonly ReferenceBand[] = [],
): ('left' | 'right')[] {
  const used = zeroBasedAxes(yAxis, plan.series, plan.stacked).yAxis;
  return plan.sides.filter(side => {
    const bounds = activeBounds(used?.[side], plan.logOn(side));
    if (!hasBound(bounds)) return false;
    const onSide = plan.series.filter(entry => entry.side === side);
    for (let index = 0; index < plan.data.points.length; index += 1) {
      const sums = new Map<string, { up: number; down: number }>();
      for (const entry of onSide) {
        const value = plan.drawnAt(entry, index);
        if (typeof value !== 'number') continue;
        const stack = plan.stacked(entry) ? plan.stackOf(entry) : undefined;
        if (stack === undefined) {
          if (outsideBounds(value, bounds)) return true;
          continue;
        }
        const sum = sums.get(stack) ?? { up: 0, down: 0 };
        if (value > 0) {
          sum.up += value;
          if (outsideBounds(exact(sum.up), bounds)) return true;
        } else if (value < 0) {
          sum.down += value;
          if (outsideBounds(exact(sum.down), bounds)) return true;
        }
        sums.set(stack, sum);
      }
    }
    for (const line of plan.derived)
      if (line.side === side)
        for (const value of line.values)
          if (value !== null && outsideBounds(value, bounds)) return true;
    for (const line of plan.lines)
      if (
        axisId(line.axis) === side &&
        line.statistic !== undefined &&
        outsideBounds(line.value, bounds)
      )
        return true;
    for (const band of bands)
      if (
        axisId(band.axis) === side &&
        (outsideBounds(band.from, bounds) || outsideBounds(band.to, bounds))
      )
        return true;
    return false;
  });
}
