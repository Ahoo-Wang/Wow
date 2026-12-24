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

import type { CartesianSeries, ChartSpec } from '../model/index.js';

/**
 * Series arrays seeded by {@link carryCartesian} for a cartesian family never
 * visited yet: `cartesianSlots` uses this to tell a carried lead apart from an
 * explicit `series` option merged after `switchChartType` (so a first-visit
 * 2-group pivot keeps `lead`, a first-visit 1-group chart still opens to every
 * metric, and an explicit `{ series }` option is honored without seeding a
 * synthetic `splitBy`).
 */
const carriedSeries = new WeakSet<readonly CartesianSeries[]>();

/** Whether `series` is an unvisited placeholder seeded by {@link carryCartesian}. */
export function isCarriedSeries(
  series: readonly CartesianSeries[] | undefined,
): boolean {
  return series !== undefined && carriedSeries.has(series);
}

/**
 * Carries `lead` into a cartesian chart (`switchChartType`): into the single
 * pivoted series on a split (including a first-visit split, while
 * `cartesianSlots` still opens an unsplit chart to every metric unless the
 * caller replaces `series`), or at the front of an already-visited unsplit
 * series list.
 */
export function carryCartesian(
  chart: ChartSpec,
  next: ChartSpec,
  lead: string,
): ChartSpec {
  const spec = chart.cartesian;
  if (!spec) {
    const series: CartesianSeries[] = [{ metric: lead }];
    carriedSeries.add(series);
    return { ...next, cartesian: { x: '', series } };
  }
  if (spec.splitBy !== undefined)
    return {
      ...next,
      cartesian: { ...spec, series: [{ ...spec.series[0], metric: lead }] },
    };
  if (spec.series.some(series => series.metric === lead)) return next;
  return {
    ...next,
    cartesian: { ...spec, series: [{ metric: lead }, ...spec.series] },
  };
}

/** Carries `lead` onto a scatter's horizontal axis unless it is already `y`. */
export function carryScatter(
  chart: ChartSpec,
  next: ChartSpec,
  lead: string,
): ChartSpec {
  if (!chart.scatter)
    return { ...next, scatter: { category: '', x: lead, y: '' } };
  return chart.scatter.y !== lead
    ? { ...next, scatter: { ...chart.scatter, x: lead } }
    : next;
}

/** Carries `lead` into a group-backed funnel's stage value, including on first visit. */
export function carryFunnel(
  chart: ChartSpec,
  next: ChartSpec,
  lead: string,
): ChartSpec {
  if (!chart.funnel)
    return {
      ...next,
      funnel: {
        stages: { from: 'group', category: '', value: lead, order: [] },
      },
    };
  if (chart.funnel.stages.from !== 'group') return next;
  return {
    ...next,
    funnel: {
      ...chart.funnel,
      stages: { ...chart.funnel.stages, value: lead },
    },
  };
}
