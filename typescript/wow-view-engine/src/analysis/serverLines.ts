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
  AGGREGATION_LIMITS,
  AggregationDateUnit,
  RunningFunction,
  SortDirection,
  aggregation,
  type AggregationMetric,
  type DerivedExpression,
  type DerivedExpressionDsl,
  type FieldSort,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisViewConfig,
  DerivedSeries,
  FilterLeaf,
  FilterNode,
  RecordData,
} from '../model/index.js';
import {
  AggregationDateUnits,
  AggregationMetricTypes,
  FilterOperators,
  SortDirections,
  WindowFunctions,
} from '../model/index.js';
import {
  isFilterGroup,
  isFilterLeaf,
  isFilterNode,
  isPlainObject,
} from '../filter/index.js';
import { measuredNumber } from '../model/values.js';
import { isAdditiveMetric } from './additive.js';
import { companionAliases } from './currency.js';
import { timeGroup } from './timeAxis.js';

/*
 * The derived lines Wow computes over every group (D87): a running total, a
 * running share or a moving average, asked for as a hidden derived metric
 * beside the config's own when the source lists the window it needs. Wow
 * computes a window before `having` and `limit`, so a line it computed is
 * right at every point the rows draw, cut short or narrowed — over the
 * numbers it gave. Where the projection reads the metric as null (out of
 * the question's dates, several currencies), the line is not drawn
 * (`deriveLines`, #7967).
 */

type Line = Pick<DerivedSeries, 'kind' | 'metric'>;

/** The hidden metric's alias, written the way a currency companion's is. */
export function serverLineAlias(line: Line, window?: number): string {
  switch (line.kind) {
    case 'cumulative':
      return `${line.metric}__cumulative`;
    case 'cumulative-share':
      return `${line.metric}__share`;
    case 'previous':
      return `${line.metric}__previous`;
    case 'previous-year':
      return `${line.metric}__previousYear`;
    default:
      return `${line.metric}__moving${window ?? ''}`;
  }
}

/** The windows each kind needs from the source, and how many it spends. */
const NEEDS = {
  cumulative: [WindowFunctions.RUNNING],
  'cumulative-share': [WindowFunctions.RUNNING, WindowFunctions.TOTAL],
  'moving-average': [WindowFunctions.RUNNING],
  previous: [WindowFunctions.PREVIOUS],
  'previous-year': [WindowFunctions.PREVIOUS],
} as const;

/**
 * How many hidden metrics `compileAnalysis` may still add without exceeding
 * the query's `maxMetrics` ceiling (the capability's limit and Wow's own
 * `MAX_METRICS`), after the config's own metrics, the currency companions,
 * and a per-group top-N rank metric are counted (#8014).
 */
export function hiddenMetricRoom(
  config: Pick<AnalysisViewConfig, 'metrics' | 'top'>,
  companionCount: number,
  maxMetrics?: number,
): number {
  const ceiling = Math.min(
    maxMetrics ?? Number.POSITIVE_INFINITY,
    AGGREGATION_LIMITS.MAX_METRICS,
  );
  return Math.max(
    0,
    ceiling - config.metrics.length - companionCount * 2 - (config.top ? 1 : 0),
  );
}

interface PlannedServerLine {
  line: DerivedSeries;
  order: FieldSort;
  window: number | undefined;
  alias: string;
  companion: string | undefined;
}

interface PlannedServerLines {
  accepted: PlannedServerLine[];
  /** Indices in `spec.derived` that would exceed `AGGREGATION_LIMITS.MAX_WINDOWS`. */
  overflows: number[];
}

/**
 * Walks the chart's derived lines in order and decides which ones spend
 * Wow server windows, keeping both `serverLineMetrics` (compilation) and
 * `serverLineWindowOverflows` (admission, #8009) on one window count.
 *
 * Does not call `aggregation.derived`, so admission can inspect unvalidated
 * configs (invalid aliases or fractional moving windows) without throwing.
 */
function planServerLines(
  offeredWindows: readonly string[],
  config: AnalysisViewConfig,
  windowOf: (line: DerivedSeries) => number,
  money: ReadonlySet<string>,
  room: number,
): PlannedServerLines {
  const offered = new Set<string>(offeredWindows);
  const chart = isPlainObject(config.chart) ? config.chart : undefined;
  const spec =
    chart && isPlainObject(chart.cartesian)
      ? (chart.cartesian as AnalysisViewConfig['chart']['cartesian'])
      : undefined;
  if (
    offered.size === 0 ||
    !spec ||
    !Array.isArray(spec.derived) ||
    spec.splitBy !== undefined ||
    config.groups.length !== 1
  )
    return { accepted: [], overflows: [] };
  const time = timeGroup(config, spec.x) !== undefined;
  const unshiftableElementTime = elementConditionedTimeAxis(config, spec.x);
  const taken = new Set([
    ...config.groups.map(group => group.alias),
    ...config.metrics.map(metric => metric.alias),
  ]);
  let windows = 0;
  let count = 0;
  const accepted: PlannedServerLine[] = [];
  const overflows: number[] = [];
  for (let index = 0; index < spec.derived.length; index += 1) {
    const line = spec.derived[index];
    if (!isPlainObject(line) || line.kind === 'trend') continue;
    const needs: readonly string[] | undefined =
      typeof line.kind === 'string' &&
      Object.prototype.hasOwnProperty.call(NEEDS, line.kind)
        ? NEEDS[line.kind]
        : undefined;
    if (!needs) continue;
    const metric = config.metrics.find(one => one.alias === line.metric);
    const window = line.kind === 'moving-average' ? windowOf(line) : undefined;
    const alias = serverLineAlias(line, window);
    const companion =
      isPrevious(line.kind) && money.has(line.metric)
        ? previousCompanion(alias)
        : undefined;
    const adds = 1 + (companion ? 1 : 0);
    const spends = needs.length + (companion ? 1 : 0);
    const order = orderOf(config, line, time);
    const reads =
      line.kind === 'moving-average' || isPrevious(line.kind)
        ? time && WINDOWED.has(metric?.type ?? '')
        : isAdditiveMetric(metric);
    if (
      !reads ||
      (isPrevious(line.kind) && unshiftableElementTime) ||
      order === undefined ||
      !needs.every(fn => offered.has(fn)) ||
      taken.has(alias) ||
      (companion !== undefined && taken.has(companion))
    )
      continue;
    if (windows + spends > AGGREGATION_LIMITS.MAX_WINDOWS) {
      overflows.push(index);
      continue;
    }
    if (count + adds > room) continue;
    taken.add(alias);
    if (companion !== undefined) taken.add(companion);
    windows += spends;
    count += adds;
    accepted.push({ line, order, window, alias, companion });
  }
  return { accepted, overflows };
}

/**
 * The indices in `config.chart.cartesian.derived` whose server window lines
 * would exceed Wow's `AGGREGATION_LIMITS.MAX_WINDOWS`, counted in the order
 * the chart lists them (#8009, D532 ④).
 */
export function serverLineWindowOverflows(
  offeredWindows: readonly string[],
  config: AnalysisViewConfig,
  windowOf: (line: DerivedSeries) => number,
  money: ReadonlySet<string> = new Set(),
): number[] {
  return planServerLines(
    offeredWindows,
    config,
    windowOf,
    money,
    Number.POSITIVE_INFINITY,
  ).overflows;
}

/**
 * The hidden metrics `compileAnalysis` adds for the chart's derived lines
 * the source computes. A line gets none — and is computed over the rows, as
 * before — when the source lacks the window, when the chart's shape greys
 * it out anyway (a split, a moving average along categories, a running
 * line along categories the result is not sorted by), when its metric is
 * not one a window reads, when its alias is taken, or past Wow's
 * `MAX_WINDOWS` or the query's remaining `maxMetrics` (`room`, #8014).
 * Admission refuses a chart past `MAX_WINDOWS` with `chart.derived.windows`
 * (`serverLineWindowOverflows`, #8009); keeping the cap here guarantees a
 * table view with a saved over-limit chart or an unvalidated direct compile
 * still produces a valid query.
 * `offeredWindows` are the functions the source lists
 * (`AnalysisCapability.windows`); `windowOf` is the moving average's window
 * (`movingWindow`).
 *
 * An earlier period of money in a currency each record holds (`money`, the
 * metrics with currency companions) is asked with its companion's earlier
 * period beside it (`previousCompanion`): the bucket it reads lies outside
 * the rows the companions were asked over, and a bucket of several
 * currencies is no amount. The companion spends a window and a metric of its
 * own, in the counts below; where the two would pass `MAX_WINDOWS` or `room`,
 * the line is asked for neither, and reads as one the source does not
 * compute. The lines are counted in the order the chart lists them: a line
 * that would pass a limit is left out, and the ones after it still count.
 */
export function serverLineMetrics(
  offeredWindows: readonly string[],
  config: AnalysisViewConfig,
  windowOf: (line: DerivedSeries) => number,
  money: ReadonlySet<string> = new Set(),
  room: number = Number.POSITIVE_INFINITY,
): AggregationMetric[] {
  const { accepted } = planServerLines(
    offeredWindows,
    config,
    windowOf,
    money,
    room,
  );
  const metrics: AggregationMetric[] = [];
  for (const { line, order, window, alias, companion } of accepted) {
    metrics.push(
      aggregation.derived(d => expressionOf(d, line, order, window), alias),
    );
    if (companion !== undefined) {
      const count = companionAliases(line.metric).count;
      metrics.push(
        aggregation.derived(
          d => expressionOf(d, { ...line, metric: count }, order, window),
          companion,
        ),
      );
    }
  }
  return metrics;
}

/**
 * The alias of the hidden metric that counts the currencies of the bucket
 * an earlier-period line `alias` reads: the companion's count
 * (`currencyCompanions`), asked for the same earlier period.
 */
export function previousCompanion(alias: string): string {
  return companionAliases(alias).count;
}

/**
 * Why a metric card over a trend cannot be measured against the same period
 * a year earlier, or `undefined` when the source computes it: the
 * source lists no `PREVIOUS` (`unsupported`), the trend is cut in weeks — 52
 * weeks back is no week of the year (`week`) — or the headline is no number
 * of the group a window reads, a ratio or a moment (`not-measured`).
 */
export type YearAgoGap = 'unsupported' | 'week' | 'not-measured';

export function yearAgoGap(
  offeredWindows: readonly string[],
  config: AnalysisViewConfig,
  metric: string,
  moments: ReadonlySet<string> = new Set(),
  money: ReadonlySet<string> = new Set(),
  room: number = Number.POSITIVE_INFINITY,
): YearAgoGap | undefined {
  if (!offeredWindows.includes(WindowFunctions.PREVIOUS)) return 'unsupported';
  const x = config.chart.metric?.trend?.x;
  if (timeGroup(config, x)?.unit === AggregationDateUnits.WEEK) return 'week';
  if (elementConditionedTimeAxis(config, x)) return 'unsupported';
  const measured = config.metrics.find(one => one.alias === metric);
  if (!measured || !WINDOWED.has(measured.type) || moments.has(metric))
    return 'not-measured';
  const needed = money.has(metric) ? 2 : 1;
  return needed > room ? 'unsupported' : undefined;
}

/** The hidden metric a card's same period a year earlier is read off. */
export function yearAgoAlias(metric: string): string {
  return serverLineAlias({ kind: 'previous-year', metric });
}

/**
 * The hidden metric a metric card asks for to say its last period against
 * the same period a year earlier: `PREVIOUS(metric, along the trend,
 * a year)`, which Wow reads over the range shifted back a year — so a month
 * to date is compared with the same days of that month a year before. None
 * where the card reads the whole, measures against the period before, or
 * cannot be measured so (`yearAgoGap`), or where the alias is taken.
 */
export function cardLineMetrics(
  offeredWindows: readonly string[],
  config: AnalysisViewConfig,
  moments: ReadonlySet<string> = new Set(),
  money: ReadonlySet<string> = new Set(),
  room: number = Number.POSITIVE_INFINITY,
): AggregationMetric[] {
  const spec = config.chart.type === 'metric' ? config.chart.metric : undefined;
  const trend = spec?.trend;
  if (
    !spec ||
    !trend ||
    trend.against !== 'previous-year' ||
    trend.headline === 'whole' ||
    timeGroup(config, trend.x) === undefined ||
    yearAgoGap(offeredWindows, config, spec.metric, moments, money, room) !==
      undefined
  )
    return [];
  const alias = yearAgoAlias(spec.metric);
  // Money in each record's own currency: the year-ago bucket's currencies
  // beside it, as an earlier-period line asks them (`serverLineMetrics`).
  const asked = money.has(spec.metric)
    ? [
        { metric: spec.metric, alias },
        {
          metric: companionAliases(spec.metric).count,
          alias: previousCompanion(alias),
        },
      ]
    : [{ metric: spec.metric, alias }];
  if (
    asked.length > room ||
    asked.some(
      one =>
        config.groups.some(group => group.alias === one.alias) ||
        config.metrics.some(metric => metric.alias === one.alias),
    )
  )
    return [];
  return asked.map(one =>
    aggregation.derived(
      d =>
        d.previous(one.metric, trend.x, { period: AggregationDateUnit.YEAR }),
      one.alias,
    ),
  );
}

/**
 * Every hidden metric the chart asks the source for: the computed lines of
 * a cartesian chart and a metric card's same period a year
 * earlier. A chart that asks for one the rows lack runs again
 * (`useAnalysisResult`), since a chart edit alone never asks the source.
 */
export function hiddenMetrics(
  offeredWindows: readonly string[],
  config: AnalysisViewConfig,
  windowOf: (line: DerivedSeries) => number,
  moments: ReadonlySet<string> = new Set(),
  money: ReadonlySet<string> = new Set(),
  room: number = Number.POSITIVE_INFINITY,
): AggregationMetric[] {
  const lines = serverLineMetrics(
    offeredWindows,
    config,
    windowOf,
    money,
    room,
  );
  const card = cardLineMetrics(
    offeredWindows,
    config,
    moments,
    money,
    Math.max(0, room - lines.length),
  );
  return [...lines, ...card];
}

/** Operators that carry no value and are never blank. */
const VALUELESS_OPERATORS: ReadonlySet<string> = new Set([
  FilterOperators.IS_NULL,
  FilterOperators.IS_NOT_NULL,
  FilterOperators.IS_EMPTY,
  FilterOperators.IS_EMPTY_STRING,
  FilterOperators.IS_NOT_EMPTY_STRING,
  FilterOperators.EXISTS,
  FilterOperators.NOT_EXISTS,
  FilterOperators.TODAY,
  FilterOperators.BEFORE_TODAY,
  FilterOperators.TOMORROW,
  FilterOperators.YESTERDAY,
  FilterOperators.THIS_WEEK,
  FilterOperators.NEXT_WEEK,
  FilterOperators.LAST_WEEK,
  FilterOperators.THIS_MONTH,
  FilterOperators.NEXT_MONTH,
  FilterOperators.LAST_MONTH,
  FilterOperators.THIS_YEAR,
  FilterOperators.NEXT_YEAR,
  FilterOperators.LAST_YEAR,
  FilterOperators.BEFORE_NOW,
  FilterOperators.AFTER_NOW,
]);

function isBlankLeaf(leaf: FilterLeaf): boolean {
  if (VALUELESS_OPERATORS.has(leaf.operator)) return false;
  const v = leaf.value;
  return v == null || v === '' || (Array.isArray(v) && v.length === 0);
}

function treeConditionsField(
  node: FilterNode | undefined,
  target: string,
  prefix = '',
): boolean {
  if (!node) return false;
  if (isFilterGroup(node))
    return node.children.some(
      child =>
        isFilterNode(child) && treeConditionsField(child, target, prefix),
    );
  if (!isFilterLeaf(node)) return false;
  if (node.operator === FilterOperators.ELEMENT_MATCH) {
    const nextPrefix =
      prefix === '' || node.field.startsWith(`${prefix}.`)
        ? node.field
        : `${prefix}.${node.field}`;
    return (
      isFilterGroup(node.value) &&
      treeConditionsField(node.value, target, nextPrefix)
    );
  }
  const matches =
    node.field === target ||
    (prefix !== '' && `${prefix}.${node.field}` === target);
  return matches && !isBlankLeaf(node);
}

/**
 * Whether `x` is a date-histogram dimension on an expanded element whose date
 * field is conditioned by an element filter or `element-match` predicate:
 * Wow refuses `PREVIOUS` windows on such queries (`previous-unshiftable`,
 * #9812 / #10133), so the previous line is omitted with a gap note instead of
 * failing the whole query.
 */
function elementConditionedTimeAxis(
  config: AnalysisViewConfig,
  x: string | undefined,
): boolean {
  const group = timeGroup(config, x);
  if (!group || !config.elements || config.elements.length === 0) return false;
  let absolute = '';
  let insideElement = false;
  const prefixes: string[] = [];
  for (const entry of config.elements) {
    absolute = absolute === '' ? entry.path : `${absolute}.${entry.path}`;
    prefixes.push(absolute);
    if (group.field.startsWith(`${absolute}.`)) insideElement = true;
  }
  if (!insideElement) return false;
  if (
    config.elements.some((entry, index) =>
      treeConditionsField(entry.filter, group.field, prefixes[index]),
    )
  )
    return true;
  return treeConditionsField(config.filter, group.field);
}

/** Whether a derived kind is an earlier period's value of the metric. */
export function isPrevious(kind: DerivedSeries['kind']): boolean {
  return kind === 'previous' || kind === 'previous-year';
}

/** The metric types a window reads: a number of the group, not a derived one. */
const WINDOWED = new Set<string>([
  AggregationMetricTypes.COUNT,
  AggregationMetricTypes.NUMERIC,
  AggregationMetricTypes.DISTINCT_COUNT,
  AggregationMetricTypes.PERCENTILE,
]);

/**
 * The order a line runs in: along time, forward; along categories, the
 * result's own order, which must be the line's metric (D38's Pareto).
 */
function orderOf(
  config: AnalysisViewConfig,
  line: Line,
  time: boolean,
): FieldSort | undefined {
  const x = config.chart.cartesian?.x;
  // A week has no bucket a year earlier: 52 weeks back is no week of the year.
  if (
    line.kind === 'previous-year' &&
    timeGroup(config, x)?.unit === AggregationDateUnits.WEEK
  )
    return undefined;
  if (time && x !== undefined)
    return { field: x, direction: SortDirection.ASC };
  const first = config.sort[0];
  if (line.kind === 'moving-average' || first?.alias !== line.metric)
    return undefined;
  return {
    field: line.metric,
    direction:
      first.direction === SortDirections.ASC
        ? SortDirection.ASC
        : SortDirection.DESC,
  };
}

function expressionOf(
  d: DerivedExpressionDsl,
  line: Line,
  order: FieldSort,
  window: number | undefined,
): DerivedExpression {
  switch (line.kind) {
    case 'cumulative':
      return d.running(line.metric, order);
    case 'cumulative-share':
      return d.divide(d.running(line.metric, order), d.total(line.metric));
    case 'previous':
      return d.previous(line.metric, order.field);
    case 'previous-year':
      return d.previous(line.metric, order.field, {
        period: AggregationDateUnit.YEAR,
      });
    default:
      return d.running(line.metric, order, {
        frame: window,
        function: RunningFunction.AVG,
      });
  }
}

/**
 * A server-computed line's value at each x, read off the rows — or
 * `undefined` when the rows do not carry it (the source computed none, or
 * the query was compiled without it). A number's exact text is read by its
 * double where `text` is true (#9149, #9152).
 */
export function serverLineValues(
  rows: readonly RecordData[],
  x: string,
  alias: string,
  text = false,
): Map<unknown, number | null> | undefined {
  if (rows.length === 0 || !rows.every(row => alias in row)) return undefined;
  return new Map(
    rows.map(row => {
      const value = measuredNumber(row[alias], text);
      return [
        row[x],
        value !== undefined && Number.isFinite(value) ? value : null,
      ];
    }),
  );
}
