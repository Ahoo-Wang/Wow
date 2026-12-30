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

import { issue } from '../filter/index.js';
import {
  AggregationMetricTypes,
  type AnalysisViewConfig,
  type CartesianSpec,
  type ChartType,
  type CurrencyReading,
  type Issue,
  type IssuePath,
  type RecordData,
} from '../model/index.js';
import { joinCurrencies } from '../model/currency.js';
import { measuredNumber } from '../model/values.js';
import { isAdditiveMetric } from './additive.js';
import { isPercentStacked, stacks } from './chartOptions.js';
import { measuresExactText } from './chartRows.js';
import { numericColumns, type AnalysisColumnView } from './columns.js';
import { currenciesAcross, metricCurrencyUnit } from './currency.js';
import { overlappingColumns, overlapRefusals } from './overlap.js';

/**
 * What a chart that is a share of a whole cannot draw over these rows
 * (#8008 B): money whose currency each record holds, each row in one
 * currency but not the same one — a yen shop beside a dollar shop. No row
 * adds unlike amounts (`settleRow`), but the shape does.
 *
 * - A pie, a treemap, a sunburst, a tree, a sankey and a waterfall add over
 *   every row: a slice is a share of all of them, a parent the sum of its
 *   parts, a step stands on the running total. Refused when the value's
 *   rows are in different currencies (`currenciesAcross`).
 * - A stack — a stacked cartesian chart, plain or to 100%, and a theme
 *   river — adds the segments at each point. Refused when, at some point,
 *   its segments are in different currencies; a stack whose every point is
 *   in one currency adds nothing unlike, and its heights compare across the
 *   axis as the charts that only compare do.
 *
 * Each says so with its family's `not-additive` code, the one a metric
 * that does not add raises at validation, here a warning about the rows.
 *
 * A stack split by groups that overlap, and a cumulative funnel over them,
 * add one record up several times in any currency: refused beside these
 * (`overlapRefusals`; `overlapping` holds the aliases, none when left out).
 *
 * The one place the decision is made: the runtime says it beside the
 * result (`executeAnalysis`, `drawnResultIssues`), the projection shapes no
 * chart for it (`projectAnalysis`) and the hook draws the table in its
 * place (`useAnalysisResult`).
 */
export function shareRefusals(
  config: Pick<AnalysisViewConfig, 'metrics' | 'chart' | 'layout'>,
  rows: readonly RecordData[],
  numericMetrics?: Iterable<string>,
  overlapping?: ReadonlySet<string>,
): Issue[] {
  return [
    ...currencyRefusals(config, rows, numericMetrics),
    ...overlapRefusals(config, overlapping),
  ];
}

/** `shareRefusals` over a result on hand, read off its rows and columns. */
export function viewRefusals(
  config: Pick<AnalysisViewConfig, 'metrics' | 'chart' | 'layout'>,
  view: {
    rows: readonly RecordData[];
    columns: readonly AnalysisColumnView[];
    schema?: readonly AnalysisColumnView[];
  },
): Issue[] {
  const columns = view.schema ?? view.columns;
  return shareRefusals(
    config,
    view.rows,
    numericColumns(columns),
    overlappingColumns(columns),
  );
}

/** The part of `shareRefusals` the rows' currencies decide. */
function currencyRefusals(
  config: Pick<AnalysisViewConfig, 'metrics' | 'chart' | 'layout'>,
  rows: readonly RecordData[],
  numericMetrics?: Iterable<string>,
): Issue[] {
  if (config.layout !== 'chart') return [];
  const { chart } = config;
  // Only what adds is judged here, a count or a sum (`isAdditiveMetric`): a
  // value that does not add is the draft's own validation's to refuse, and
  // a stack of it keeps drawing as it always has (#8008).
  const adds = (value: string | undefined): value is string =>
    value !== undefined &&
    isAdditiveMetric(config.metrics.find(entry => entry.alias === value));
  const across = (family: WholeFamily, value: string | undefined): Issue[] =>
    adds(value) && currenciesAcross(value, config, rows, numericMetrics)
      ? [refusal(WHOLE_CODES[family], [family, 'value'], value)]
      : [];
  switch (chart.type) {
    case 'pie':
    case 'treemap':
    case 'sunburst':
    case 'tree':
    case 'sankey':
    case 'waterfall':
      return across(chart.type, chart[chart.type]?.value);
    case 'themeRiver': {
      const river = chart.themeRiver;
      return river &&
        adds(river.value) &&
        crossesAtAPoint(config, rows, river.x, [river.value], numericMetrics)
        ? [
            refusal(
              'chart.themeRiver.not-additive',
              ['themeRiver', 'value'],
              river.value,
            ),
          ]
        : [];
    }
    case 'bar':
    case 'area':
    case 'combo':
      return chart.cartesian
        ? stackRefusals(
            config,
            rows,
            chart.cartesian,
            chart.type,
            numericMetrics,
          )
        : [];
    default:
      return [];
  }
}

/** The families that add over every row, and the code each refuses with. */
type WholeFamily =
  'pie' | 'treemap' | 'sunburst' | 'tree' | 'sankey' | 'waterfall';

/**
 * Whether the result is drawn as a whole made of its rows, the families
 * `shareRefusals` judges: a slice a share of all of them, a parent the sum
 * of its parts, a step on the running total, a stack the sum of its
 * segments. Rows cut short leave such a whole short too, whatever the sort
 * (#9894): the runtime's cut-short warning reads this, the one table.
 */
export function drawsWholeOfRows(
  config: Pick<AnalysisViewConfig, 'chart' | 'layout'>,
): boolean {
  if (config.layout !== 'chart') return false;
  const { chart } = config;
  if (chart.type in WHOLE_CODES || chart.type === 'themeRiver') return true;
  return (
    (chart.type === 'bar' || chart.type === 'area' || chart.type === 'combo') &&
    (chart.cartesian?.series.some(
      series => series.stack !== undefined && stacks(chart.type, series),
    ) ??
      false)
  );
}

const WHOLE_CODES: Record<WholeFamily, string> = {
  pie: 'chart.pie.not-additive',
  treemap: 'chart.treemap.not-additive',
  sunburst: 'chart.sunburst.not-additive',
  tree: 'chart.tree.not-additive',
  sankey: 'chart.sankey.not-additive',
  waterfall: 'chart.waterfall.not-additive',
};

/** The codes `shareRefusals` raises, as it raises them about the rows. */
export const SHARE_REFUSAL_CODES: readonly string[] = [
  ...Object.values(WHOLE_CODES),
  'chart.themeRiver.not-additive',
  'chart.cartesian.percent-not-additive',
  'chart.group.overlapping',
];

function refusal(code: string, at: IssuePath, metric: string): Issue {
  return issue(code, ['chart', ...at], { metric }, 'warning');
}

/**
 * A stacked cartesian chart's refusal: each stack as the chart draws it —
 * the bars and areas sharing a stack name on one axis, of metrics that add
 * up — judged at every point, a split's values included, since a split
 * stacks one segment per value at each point.
 */
function stackRefusals(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  rows: readonly RecordData[],
  spec: CartesianSpec,
  type: ChartType,
  numericMetrics?: Iterable<string>,
): Issue[] {
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const stacked = new Map<string, number[]>();
  spec.series.forEach((series, index) => {
    const metric = byAlias.get(series.metric);
    // A stack of an average adds nothing true in one currency either; it keeps
    // drawing as it always has (#8008). Additive metrics and derived metrics
    // whose expression yields an amount join the currency-stack check (D532 ③).
    if (
      series.stack === undefined ||
      !stacks(type, series) ||
      (!isAdditiveMetric(metric) &&
        metric?.type !== AggregationMetricTypes.DERIVED)
    )
      return;
    // Drawn as the chart draws it (`stackPlan`): each axis stacks its own.
    const key = `${series.axis === 'right' ? 'right' : 'left'}:${series.stack}`;
    stacked.set(key, [...(stacked.get(key) ?? []), index]);
  });
  const crossing = [...stacked.values()].find(indexes =>
    crossesAtAPoint(
      config,
      rows,
      spec.x,
      indexes.map(index => spec.series[index].metric),
      numericMetrics,
    ),
  );
  if (crossing === undefined) return [];
  const first = crossing[0];
  return [
    refusal(
      'chart.cartesian.percent-not-additive',
      // A combo never draws to 100% (`stackPlan`): its stack is its series'.
      type !== 'combo' && isPercentStacked(spec, type)
        ? ['cartesian', 'percentStack']
        : ['cartesian', 'series', first, 'stack'],
      spec.series[first].metric,
    ),
  ];
}

/**
 * Whether the amounts of `metrics` stacked at one value of `x` are in
 * different currencies at some point: every row at that point, each metric's
 * currency reading (`metricCurrencyReading`, D532 ③). A row whose own records
 * mix currencies has no amount (`settleRow`), a pure derived ratio has no
 * currency, and a currency nobody could read says nothing, as in
 * `currenciesAcross`.
 */
function crossesAtAPoint(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  rows: readonly RecordData[],
  x: string,
  metrics: readonly string[],
  numericMetrics?: Iterable<string>,
): boolean {
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const points = new Map<unknown, CurrencyReading[]>();
  for (const row of rows)
    for (const metric of metrics) {
      const entry = byAlias.get(metric);
      if (
        measuredNumber(
          row[metric],
          measuresExactText(entry, numericMetrics),
        ) === undefined
      )
        continue;
      const readings = entry
        ? metricCurrencyUnit(entry, byAlias, row).readings
        : [];
      if (readings.length === 0) continue;
      points.set(row[x], [...(points.get(row[x]) ?? []), ...readings]);
    }
  return [...points.values()].some(
    readings => joinCurrencies(readings)?.type === 'mixed',
  );
}
