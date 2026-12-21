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

import type { ChartSpec } from '../../model/index.js';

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
