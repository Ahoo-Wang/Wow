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

import type { CartesianData } from '../../analysis/index.js';

/**
 * The periods of a time axis that are not whole (`CartesianData.partial`),
 * by why (#10247): `cut`, over but held only in part by the question's
 * dates; `open`, not over yet — the one under way and any after it, dated
 * ahead. The axis runs forward in time, so what stands before the period
 * under way has ended.
 */
export function partialPeriods(
  data: Pick<CartesianData, 'points' | 'partial' | 'unfinished'>,
): { cut: unknown[]; open: unknown[] } {
  const partial = new Set(data.partial);
  if (data.unfinished) partial.add(data.unfinished.at);
  const named = data.points.map(point => point.x).filter(x => partial.has(x));
  const at = data.unfinished ? named.indexOf(data.unfinished.at) : -1;
  return at === -1
    ? { cut: named, open: [] }
    : { cut: named.slice(0, at), open: named.slice(at) };
}

/**
 * Whether a metric was measured, and in periods that are not whole alone:
 * a line over it is not drawn for want of a whole period, not of a number.
 */
export function measuredInPart(
  data: Pick<CartesianData, 'points' | 'partial'>,
  metric: string,
): boolean {
  const partial = new Set(data.partial);
  return data.points.some(
    point =>
      partial.has(point.x) &&
      typeof point.values[metric] === 'number' &&
      point.filled?.includes(metric) !== true,
  );
}
