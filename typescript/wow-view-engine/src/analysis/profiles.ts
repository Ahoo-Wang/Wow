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

import {
  CHART_COLOR_SLOTS,
  type AnalysisViewConfig,
  type ParallelSpec,
  type RadarSpec,
  type RecordData,
} from '../model/index.js';
import {
  hasAnyCurrency,
  hasDistinctCurrencies,
  registerChartCurrencies,
} from './chartCurrencies.js';
import { measuredRows, rowReader } from './chartRows.js';
import { amountCurrency, heldCurrency } from './currency.js';
import { forwardInTime, timeGroup } from './timeAxis.js';

/**
 * A group's profile: its value on each of several metrics, in the order
 * the spec lists them — one shape of a radar, one line of parallel axes.
 */
export interface ChartProfile {
  /** The group value it stands for. */
  group: unknown;
  /** One number per metric, in the spec's order. */
  values: number[];
}

/**
 * What a radar chart draws: one profile per item across its metrics.
 * @experimental
 */
export interface RadarData {
  type: 'radar';
  /** The metric aliases, one axis each, in the order they go round. */
  metrics: string[];
  /** One shape per group, at most `CHART_COLOR_SLOTS`, in the rows' order. */
  profiles: ChartProfile[];
  /**
   * How many groups are not drawn: past the palette's size a shape would
   * wear another's colour, and past a handful the shapes cover each other
   * anyway — the first ones in the view's sort are drawn, the table has all.
   * A group missing one of the numbers is counted here too: a shape with a
   * hole in it is no outline.
   */
  omitted: number;
}

/**
 * What a parallel coordinates chart draws: one line per item across its
 * metrics.
 * @experimental
 */
export interface ParallelData {
  type: 'parallel';
  /** The metric aliases, one axis each, left to right. */
  metrics: string[];
  /** One line per group, in the rows' order. */
  profiles: ChartProfile[];
  /** How many groups miss one of the numbers, which no line can cross. */
  omitted: number;
}

const MIN_PROFILE_AXES = 3;

/**
 * A radar's or parallel axes' metrics (`fitChartSlots`): the ones the spec
 * lists that the shape still measures, in its order — the analyst's, set
 * on the options page — once each, topped up to three from the remaining
 * quantities when dropping a metric left fewer (#10775), and every quantity
 * while it lists none.
 */
export function profileAxes(
  listed: readonly string[] | undefined,
  quantities: readonly string[],
): string[] {
  const named = [
    ...new Set((listed ?? []).filter(alias => quantities.includes(alias))),
  ];
  if (named.length === 0) return [...quantities];
  if (named.length >= MIN_PROFILE_AXES) return named;
  for (const alias of quantities) {
    if (named.length >= MIN_PROFILE_AXES) break;
    if (!named.includes(alias)) named.push(alias);
  }
  return named;
}

/** Per profile and metric: the code it is written in, and what it is in. */
interface ProfileCurrencies {
  written: (string | undefined)[][];
  held: (string | undefined)[][];
}

/**
 * The profiles of the rows: each group's numbers on the spec's metrics,
 * a group over time earliest first as every time axis runs, any other in
 * the rows' order — the view's sort, which decides which groups are the
 * first. A row that lacks a number is left out and counted; a bucket the
 * source answered empty (`dense`) has its known 0 there (`rowReader`).
 */
function profilesOf(
  spec: RadarSpec | ParallelSpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  numericMetrics?: readonly string[],
  limit?: number,
): {
  profiles: ChartProfile[];
  currencies: ProfileCurrencies;
  omitted: number;
} {
  const { drawn, omitted } = measuredRows(
    rows,
    spec.metrics,
    rowReader(config, numericMetrics),
  );
  const kept = limit === undefined ? drawn : drawn.slice(0, limit);
  const ordered = timeGroup(config, spec.category)
    ? forwardInTime(kept, entry => entry.row[spec.category])
    : kept;
  const codes = (codeOf: typeof heldCurrency) =>
    ordered.map(({ row }) =>
      spec.metrics.map(metric => codeOf(metric, config, row)),
    );
  return {
    profiles: ordered.map(({ row, values }) => ({
      group: row[spec.category],
      values,
    })),
    currencies: { written: codes(amountCurrency), held: codes(heldCurrency) },
    omitted: omitted + (drawn.length - kept.length),
  };
}

function registerProfileCurrencies(
  data: RadarData | ParallelData,
  { written, held }: ProfileCurrencies,
): void {
  if (!hasAnyCurrency(held.flat())) return;
  const mixed = data.metrics.some((_, at) =>
    hasDistinctCurrencies(held.map(row => row[at])),
  );
  registerChartCurrencies(data, {
    type: 'profiles',
    profiles: written,
    mixed,
  });
}

/**
 * A radar's shapes: every group's profile up to the palette's size, the
 * rest counted rather than drawn in a colour another shape already wears.
 */
export function shapeRadar(
  spec: RadarSpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  numericMetrics?: readonly string[],
): RadarData {
  const { profiles, currencies, omitted } = profilesOf(
    spec,
    config,
    rows,
    numericMetrics,
    CHART_COLOR_SLOTS,
  );
  const data: RadarData = {
    type: 'radar',
    metrics: [...spec.metrics],
    profiles,
    omitted,
  };
  registerProfileCurrencies(data, currencies);
  return data;
}

/**
 * Parallel axes' lines: every group's profile. Lines past the palette's
 * size are drawn in one hue (`parallelOption`), since a line is read by
 * where it runs, and the tooltip names it.
 */
export function shapeParallel(
  spec: ParallelSpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  numericMetrics?: readonly string[],
): ParallelData {
  const { profiles, currencies, omitted } = profilesOf(
    spec,
    config,
    rows,
    numericMetrics,
  );
  const data: ParallelData = {
    type: 'parallel',
    metrics: [...spec.metrics],
    profiles,
    omitted,
  };
  registerProfileCurrencies(data, currencies);
  return data;
}
