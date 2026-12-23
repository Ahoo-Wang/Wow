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

/**
 * What is left of "a value nothing measured is not a number" (#7900), one
 * row per place (#7970 items 3, 6, 7 and 8; #7949):
 *
 * - The source's ungrouped summary over no records (item 3): Wow answers
 *   its one row there with counts 0 and value metrics null
 *   (`EmptyAggregationValues`), so a sum that read none is a known 0 —
 *   the card, the gauge, a metric funnel, and the totals row a trend card
 *   or a waterfall reads its whole off. What does not add, and a null the
 *   projection wrote, stay no number.
 * - A line the source computed over every group, over money whose currency
 *   each record holds, where the rows are not every group (item 6): a group
 *   the rows lack may add unlike amounts nothing read, unless the totals
 *   row vouches for one currency.
 * - A metric whose own dates miss a bucket (item 7): its 0 there counted
 *   nothing of what it names, as a metric out of the question's dates.
 * - The sunburst, tree and sankey read a bucket the source answered empty
 *   as the one reader does (item 8): a known 0, not a row with no number.
 *   No admitted config reaches it today — a hierarchy has two levels and a
 *   `dense` group stands alone (`analysis.group.dense-not-alone`) — so its
 *   row holds the kernel to the one reader, not a chart a user can draw.
 * - The theme river says which points it guessed (#7949), and its tooltip
 *   and reading table say 「—」 there rather than a 0 nothing measured.
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
  SortDirection,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartData,
  type ChartSpec,
  type DataViewDefinition,
  type DerivedSeries,
  type FilterNode,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { withProjectedNulls } from '../src/analysis/chartRows.js';
import { draftGap } from '../src/analysis/derived.js';
import { stageValue } from '../src/analysis/funnel.js';
import { readChart } from '../src/ui/charts/reading.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { themeRiverOption } from '../src/ui/charts/timeOption.js';
import { defaultMessages, formatMessage } from '../src/ui/kit/messages.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { overNoRecords } from './fixtures/analysis.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const D3 = '2026-09-03T00:00:00.000Z';
const NOW = new Date('2026-09-10T00:00:00.000Z');

type Data<T extends ChartData['type']> = Extract<ChartData, { type: T }>;

const sum = (alias: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
});

const average = (alias: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.AVG,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
});

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const REGION: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'region',
  alias: 'region',
};

const between = (from: string, to: string): FilterNode => ({
  field: 'createdAt',
  operator: FilterOperator.BETWEEN,
  value: { type: 'absolute', from, to },
});

/** Orders whose amount is money in the currency each order holds, by day. */
function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      windows: [WindowFunction.RUNNING, WindowFunction.TOTAL],
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
        },
      ],
    },
  });
}

/** One question's chart, shaped from its rows and its totals row. */
const shaped = <T extends ChartData['type']>(
  config: Partial<AnalysisViewConfig>,
  rows: RecordData[],
  totals?: RecordData,
  cutShort = false,
): Data<T> =>
  shapeChart(
    analysisConfig({ sort: [], layout: 'chart', ...config }),
    rows,
    totals,
    {
      timeZone: 'UTC',
      now: NOW,
      cutShort,
    },
  ) as Data<T>;

/** An ungrouped question over no records, as Wow answers it. */
const EMPTY_SUMMARY: RecordData = overNoRecords({ m: null }, 'a', 'b');

const ungrouped = <T extends ChartData['type']>(
  chart: ChartSpec,
  row: RecordData = EMPTY_SUMMARY,
  metrics: AnalysisMetric[] = [sum('a'), sum('b'), average('m')],
) =>
  shaped<T>(
    {
      groups: [],
      metrics: metrics as [AnalysisMetric, ...AnalysisMetric[]],
      chart,
    },
    [row],
  );

const card = (metric: string, compare?: string): ChartSpec => ({
  type: 'metric',
  metric: {
    metric,
    ...(compare === undefined
      ? {}
      : { compare: { metric: compare, mode: 'delta' as const } }),
  },
});

/** A trend card read as the whole, its rows two days, its totals `whole`. */
const trendWhole = (whole: RecordData) =>
  shaped<'metric'>(
    {
      groups: [DAY],
      metrics: [sum('a')],
      chart: {
        type: 'metric',
        metric: { metric: 'a', trend: { x: 'day', headline: 'whole' } },
      },
    },
    [withProjectedNulls({ day: D1, a: 3 }, ['a']), { day: D2, a: 4 }],
    whole,
  ).value;

const metricFunnel = (row: RecordData = EMPTY_SUMMARY) =>
  ungrouped<'funnel'>(
    {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'metrics',
          items: [{ metric: 'a' }, { metric: 'b' }],
        },
      },
    },
    row,
  ).stages.map(stageValue);

/** A waterfall one of whose steps has no number, over a totals row. */
const waterfall = (whole: RecordData) => {
  const data = shaped<'waterfall'>(
    {
      groups: [REGION],
      metrics: [sum('a')],
      chart: { type: 'waterfall', waterfall: { x: 'region', value: 'a' } },
    },
    [{ region: 'e', a: 3 }, withProjectedNulls({ region: 'w', a: 4 }, ['a'])],
    whole,
  );
  return { total: data.total, whole: data.totalWhole === true };
};

const DENSE_DAY: AnalysisGroup = { ...DAY, dense: true };

/** A sunburst whose inner bucket the source answered empty. */
const sunburst = () => {
  const data = shaped<'sunburst' | 'tree'>(
    {
      groups: [DENSE_DAY, REGION],
      metrics: [sum('a')],
      chart: {
        type: 'sunburst',
        sunburst: { levels: ['day', 'region'], value: 'a' },
      },
    },
    [
      { day: D1, region: 'e', a: 3 },
      overNoRecords({ day: D1, region: 'w' }, 'a'),
      { day: D2, region: 'e', a: 5 },
    ],
  );
  return {
    omitted: data.omitted,
    unmeasured: data.unmeasured,
    partial: data.nodes.some(node => node.partial === true),
  };
};

/** Last month's sales, by day over the last two months. */
const LAST_MONTH: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'august',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  filter: { op: 'and', children: [between('2026-08-01', '2026-08-31')] },
};

const byDay = (rows: RecordData[]) =>
  projectAnalysis(
    definition(),
    analysisConfig({
      filter: { op: 'and', children: [between('2026-08-01', '2026-09-03')] },
      groups: [DAY],
      metrics: [LAST_MONTH, sum('total')],
      sort: [],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric: 'august' }] },
      },
    }),
    rows,
    { context: { timeZone: 'UTC', now: NOW } },
  );

/**
 * A sum over a window that ends at noon on 30 August, by day, the days
 * filled by the source (`dense`): the 29th answered empty (inside the
 * window: a known 0, and not said to have no records, since the sum has a
 * condition of its own), the 30th half inside (measured), the 31st outside
 * it (its 0 is no number) — the source's null and the projection's apart.
 */
const threeBuckets = () => {
  const half: AnalysisMetric = {
    ...LAST_MONTH,
    alias: 'half',
    filter: {
      op: 'and',
      children: [between('2026-08-01', '2026-08-30T12:00:00Z')],
    },
  };
  const projected = projectAnalysis(
    definition(),
    analysisConfig({
      filter: { op: 'and', children: [between('2026-08-29', '2026-08-31')] },
      groups: [DENSE_DAY],
      metrics: [half],
      sort: [],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric: 'half' }] },
      },
    }),
    [
      overNoRecords({ day: '2026-08-29T00:00:00.000Z' }, 'half'),
      { day: '2026-08-30T00:00:00.000Z', half: 5 },
      { day: '2026-08-31T00:00:00.000Z', half: 0 },
    ],
    { context: { timeZone: 'UTC', now: NOW } },
  );
  return {
    rows: projected.rows.map(row => row.half),
    points: (projected.chart as CartesianData).points,
  };
};

const outOfItsMonth = () => {
  const projected = byDay([
    { day: '2026-08-31T00:00:00.000Z', august: 5, total: 5 },
    { day: D1, august: 0, total: 7 },
  ]);
  const chart = projected.chart as CartesianData;
  const points = chart.points.map(point => point.values.august);
  // August's days with no row are its known zeros; September's are none.
  return {
    rows: projected.rows.map(row => row.august),
    august: [...new Set(points.slice(0, 31))],
    september: points.slice(31),
  };
};

/**
 * A sum over the middle of August to the middle of September, by month: the
 * window crosses August's and September's edges, so both are measured, and
 * misses October, whose 0 is no number.
 */
const acrossMonths = () => {
  const midway: AnalysisMetric = {
    ...LAST_MONTH,
    alias: 'midway',
    filter: { op: 'and', children: [between('2026-08-15', '2026-09-14')] },
  };
  const projected = projectAnalysis(
    definition(),
    analysisConfig({
      filter: { op: 'and', children: [between('2026-08-01', '2026-10-31')] },
      groups: [{ ...DAY, alias: 'month', unit: AggregationDateUnit.MONTH }],
      metrics: [midway],
      sort: [],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: { x: 'month', series: [{ metric: 'midway' }] },
      },
    }),
    [
      { month: '2026-08-01T00:00:00.000Z', midway: 5 },
      { month: '2026-09-01T00:00:00.000Z', midway: 3 },
      { month: '2026-10-01T00:00:00.000Z', midway: 0 },
    ],
    { context: { timeZone: 'UTC', now: NOW } },
  );
  return projected.rows.map(row => row.midway);
};

/**
 * August's share of each day's sales, the source's ratio: on a September
 * day its operand counted nothing it names, so the ratio is no number.
 */
const shareOutOfItsMonth = () => {
  const share: AnalysisMetric = {
    type: AggregationMetricType.DERIVED,
    alias: 'share',
    expression: {
      type: DerivedExpressionType.BINARY,
      operator: AggregationExpressionOperator.DIVIDE,
      left: { type: DerivedExpressionType.METRIC_REF, metric: 'august' },
      right: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
    },
  };
  const projected = projectAnalysis(
    definition(),
    analysisConfig({
      filter: { op: 'and', children: [between('2026-08-01', '2026-09-03')] },
      groups: [DAY],
      metrics: [LAST_MONTH, sum('total'), share],
      sort: [],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric: 'share' }] },
      },
    }),
    [
      { day: '2026-08-31T00:00:00.000Z', august: 5, total: 5, share: 1 },
      { day: D1, august: 0, total: 7, share: 0 },
    ],
    { context: { timeZone: 'UTC', now: NOW } },
  );
  return projected.rows.map(row => row.share);
};

/**
 * Last month's sales by region, a bar per day (the date group is the
 * split): the west has no row on 1 September, a day the metric's own dates
 * miss — no known 0 of it there.
 */
const splitByDay = () => {
  const data = shaped<'cartesian'>(
    {
      groups: [REGION, DAY],
      metrics: [LAST_MONTH],
      chart: {
        type: 'bar',
        cartesian: {
          x: 'region',
          splitBy: 'day',
          series: [{ metric: 'august' }],
        },
      },
    },
    [
      { region: 'e', day: '2026-08-31T00:00:00.000Z', august: 5 },
      withProjectedNulls({ region: 'e', day: D1, august: 0 }, ['august']),
      { region: 'w', day: '2026-08-31T00:00:00.000Z', august: 2 },
    ],
  );
  const west = data.points.find(point => point.x === 'w');
  return { values: Object.values(west?.values ?? {}), filled: west?.filled };
};

/**
 * A river of more regions than the palette has colours, so the smallest
 * fold into 「其他」: one of the folded has no row on the second day, and
 * 「只保留」 says nothing of why, so the folded point there is a guess.
 */
const foldedRiver = () => {
  const regions = ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i'];
  const data = shaped<'themeRiver'>(
    {
      groups: [DAY, REGION],
      metrics: [sum('a')],
      top: { within: 'region', count: 2, metric: 'a' },
      chart: RIVER,
    },
    regions.flatMap((region, index) => [
      { day: D1, region, a: 20 - index },
      ...(region === 'i' ? [] : [{ day: D2, region, a: 20 - index }]),
    ]),
  );
  return data.guessed?.map(day => day[day.length - 1]);
};

/** A trend card over one region's days, its headline the last one. */
const lastDayCard = (rows: RecordData[], whole = false) =>
  shaped<'metric'>(
    {
      groups: [DAY],
      metrics: [whole ? LAST_MONTH : sum('a')],
      chart: {
        type: 'metric',
        metric: {
          metric: whole ? 'august' : 'a',
          trend: { x: 'day', ...(whole ? { headline: 'whole' as const } : {}) },
        },
      },
    },
    rows,
  ).value;

/** A running line the source computed, over the first two of more days. */
const CUMULATIVE: DerivedSeries = { kind: 'cumulative', metric: 'total' };

const lineConfig = (
  narrowed = false,
  line: DerivedSeries = CUMULATIVE,
  sort: AnalysisViewConfig['sort'] = [],
) =>
  analysisConfig({
    filter: { op: 'and', children: [between('2026-09-01', '2026-09-03')] },
    groups: [DAY],
    metrics: [sum('total')],
    sort,
    limit: 2,
    layout: 'chart',
    ...(narrowed ? { top: { within: 'day', count: 2, metric: 'total' } } : {}),
    chart: {
      type: 'line',
      cartesian: {
        x: 'day',
        series: [{ metric: 'total' }],
        derived: [line],
      },
    },
  });

/** Two days in one currency each, with the source's running total. */
const ONE_EACH: RecordData[] = [
  {
    day: D1,
    total: 4,
    total__cumulative: 4,
    total__currencies: 1,
    total__currency: 'USD',
  },
  {
    day: D2,
    total: 6,
    total__cumulative: 1240,
    total__currencies: 1,
    total__currency: 'USD',
  },
];

const sourceLine = (
  whole: RecordData | undefined,
  narrowed = false,
  rows: RecordData[] = ONE_EACH,
  line: DerivedSeries = CUMULATIVE,
  sort: AnalysisViewConfig['sort'] = [],
) => {
  const config = lineConfig(narrowed, line, sort);
  const data = shapeChart(config, rows, whole, {
    timeZone: 'UTC',
    now: NOW,
    cutShort: !narrowed,
  }) as CartesianData;
  return {
    drawn: data.derived?.length ?? 0,
    gaps: data.gaps?.map(gap => gap.gap),
    draft: draftGap(
      config,
      data,
      line,
      !narrowed,
      [WindowFunction.RUNNING, WindowFunction.TOTAL, WindowFunction.PREVIOUS],
      rows,
      whole,
    ),
  };
};

const USD_WHOLE = { total: 10, total__currencies: 1, total__currency: 'USD' };
const MIXED_WHOLE = { total: 0, total__currencies: 2, total__currency: 'JPY' };

/** A river whose app stream has no row on the second week. */
const RIVER: ChartSpec = {
  type: 'themeRiver',
  themeRiver: { x: 'day', splitBy: 'region', value: 'a' },
};

const river = () =>
  shaped<'themeRiver'>(
    {
      groups: [DAY, REGION],
      metrics: [sum('a')],
      top: { within: 'region', count: 2, metric: 'a' },
      chart: RIVER,
    },
    [
      { day: D1, region: 'e', a: 3 },
      { day: D1, region: 'w', a: 2 },
      { day: D2, region: 'e', a: 4 },
      { day: D3, region: 'e', a: null },
      { day: D3, region: 'w', a: 1 },
    ],
  );

const theme: ChartTheme = {
  ...CHART_FALLBACK,
  palette: ['p1', 'p2'],
  key: 'test',
  resolve: () => 'rgb(0, 0, 0)',
};

const messages = {
  label: (key: string, params?: Record<string, string | number>) =>
    formatMessage(defaultMessages, key as never, params),
  say: (value: string) => value,
  issue: () => '',
  issues: () => '',
};

const riverWords = () => {
  const data = river();
  const table = readChart(data, RIVER, {
    messages,
    label: (_alias, value) => String(value),
    column: () => undefined,
    locale: 'en',
  }).rows.map(row => row.slice(1));
  const option = themeRiverOption(
    data,
    {
      spec: RIVER,
      label: (_alias, value) => String(value),
      column: () => undefined,
      animate: false,
      pickable: false,
      other: 'Other',
      none: '—',
    },
    theme,
  ) as { tooltip: { formatter: (params: unknown) => string } };
  const tip = option.tooltip.formatter([{ value: [1, 0, 'w'] }]);
  return { table, tip: tip.includes('—') };
};

interface Row {
  issue: string;
  name: string;
  actual: () => unknown;
  expected: unknown;
}

const ROWS: Row[] = [
  {
    issue: '#7970 item 3',
    name: 'a card over the empty summary reads its sum as 0',
    actual: () => ungrouped<'metric'>(card('a')).value,
    expected: 0,
  },
  {
    issue: '#7970 item 3',
    name: 'and its comparison too',
    actual: () => ungrouped<'metric'>(card('a', 'b')).compare?.value,
    expected: 0,
  },
  {
    issue: '#7970 item 3',
    name: 'a gauge over the empty summary points at 0',
    actual: () =>
      ungrouped<'gauge'>({ type: 'gauge', gauge: { metric: 'a' } }).value,
    expected: 0,
  },
  {
    issue: '#7970 item 3',
    name: 'a funnel of metrics over the empty summary has stages of 0',
    actual: () => metricFunnel(),
    expected: [0, 0],
  },
  {
    issue: '#7970 item 3',
    name: 'a trend card’s whole off a totals row over no records is 0',
    actual: () => trendWhole(overNoRecords({}, 'a')),
    expected: 0,
  },
  {
    issue: '#7970 item 3',
    name: 'a waterfall’s whole off a totals row over no records is 0',
    actual: () => waterfall(overNoRecords({}, 'a')),
    expected: { total: 0, whole: true },
  },
  {
    issue: '#7970 item 8',
    name: 'a sunburst’s kernel reads a bucket answered empty as a known 0',
    actual: sunburst,
    expected: { omitted: 1, unmeasured: undefined, partial: false },
  },
  {
    issue: '#7970 item 7',
    name: 'a metric is no number in a bucket its own dates miss',
    actual: outOfItsMonth,
    expected: {
      rows: [5, null],
      august: [0, 5],
      september: [null, null, null],
    },
  },
  {
    issue: '#7970 item 7',
    name: 'three buckets side by side: empty inside, partly inside, outside',
    actual: threeBuckets,
    expected: {
      rows: [null, 5, null],
      points: [
        {
          x: '2026-08-29T00:00:00.000Z',
          values: { half: 0 },
        },
        { x: '2026-08-30T00:00:00.000Z', values: { half: 5 } },
        { x: '2026-08-31T00:00:00.000Z', values: { half: null } },
      ],
    },
  },
  {
    issue: '#7970 item 7',
    name: 'a month the metric’s dates cross is measured, one they miss is not',
    actual: acrossMonths,
    expected: [5, 3, null],
  },
  {
    issue: '#7970 item 7',
    name: 'a ratio over a metric its dates miss is no number there',
    actual: shareOutOfItsMonth,
    expected: [1, null],
  },
  {
    issue: '#7970 item 7',
    name: 'a split by day fills no 0 on a day the metric’s own dates miss',
    actual: splitByDay,
    expected: { values: [2, null], filled: undefined },
  },
  {
    issue: '#7970 item 7',
    name: 'a trend card fills no 0 in a bucket the metric’s own dates miss',
    actual: () =>
      shaped<'metric'>(
        {
          groups: [DAY],
          metrics: [LAST_MONTH],
          chart: {
            type: 'metric',
            metric: { metric: 'august', trend: { x: 'day' } },
          },
        },
        [
          { day: '2026-08-31T00:00:00.000Z', august: 5 },
          withProjectedNulls({ day: D2, august: 0 }, ['august']),
        ],
      ).trend?.map(point => point.value),
    expected: [5, null, null],
  },
  {
    issue: '#7970 item 7',
    name: 'a river guesses a point the metric’s own dates miss',
    actual: () =>
      shaped<'themeRiver'>(
        {
          groups: [DAY, REGION],
          metrics: [LAST_MONTH],
          chart: {
            type: 'themeRiver',
            themeRiver: { x: 'day', splitBy: 'region', value: 'august' },
          },
        },
        [
          { day: '2026-08-31T00:00:00.000Z', region: 'e', august: 5 },
          { day: '2026-08-31T00:00:00.000Z', region: 'w', august: 1 },
          withProjectedNulls({ day: D1, region: 'e', august: 0 }, ['august']),
        ],
      ).guessed,
    expected: [
      [false, false],
      [true, true],
    ],
  },
  {
    issue: '#7970 item 6',
    name: 'a source line over money, cut short, with no whole to vouch',
    actual: () => sourceLine(undefined),
    expected: { drawn: 0, gaps: ['cut-short'], draft: 'cut-short' },
  },
  {
    issue: '#7970 item 6',
    name: 'and with a whole in several currencies',
    actual: () => sourceLine(MIXED_WHOLE),
    expected: { drawn: 0, gaps: ['cut-short'], draft: 'cut-short' },
  },
  {
    issue: '#7970 item 6',
    name: 'a source line over money, narrowed to the top groups',
    actual: () => sourceLine(undefined, true),
    expected: { drawn: 0, gaps: ['narrowed'], draft: 'narrowed' },
  },
  {
    issue: '#7949',
    name: 'a river says which points it guessed',
    actual: () => river().guessed,
    expected: [
      [false, false],
      [false, true],
      [true, false],
    ],
  },
  {
    issue: '#7949',
    name: 'a folded 「其他」 is a guess where one of its streams is',
    actual: foldedRiver,
    expected: [false, true],
  },
  {
    issue: '#7949',
    name: 'and its table and tooltip say 「—」 there',
    actual: riverWords,
    expected: {
      table: [
        ['3', '2'],
        ['4', '—'],
        ['—', '1'],
      ],
      tip: true,
    },
  },
];

const GUARDS: Row[] = [
  {
    issue: '#7970 item 3',
    name: 'a card over an average of no records has no number',
    actual: () => ungrouped<'metric'>(card('m')).value,
    expected: null,
  },
  {
    issue: '#7970 item 3',
    name: 'a card over a sum the projection nulled has no number',
    actual: () =>
      ungrouped<'metric'>(
        card('a'),
        withProjectedNulls({ a: 9, b: 1, m: 1 }, ['a']),
      ).value,
    expected: null,
  },
  {
    issue: '#7970 item 3',
    name: 'a gauge over an average of no records has no number',
    actual: () =>
      ungrouped<'gauge'>({ type: 'gauge', gauge: { metric: 'm' } }).value,
    expected: null,
  },
  {
    issue: '#7970 item 3',
    name: 'and no number where the projection nulled the totals row',
    actual: () => trendWhole(withProjectedNulls({ a: 7 }, ['a'])),
    expected: null,
  },
  {
    issue: '#7970 item 3',
    name: 'a trend card’s last day with a sum of no number has none',
    actual: () =>
      lastDayCard([
        { day: D1, a: 4 },
        { day: D2, a: null },
      ]),
    expected: null,
  },
  {
    issue: '#7970 item 7',
    name: 'a trend card’s whole, added up, skips a day its dates miss',
    actual: () =>
      lastDayCard(
        [
          { day: '2026-08-31T00:00:00.000Z', august: 5 },
          withProjectedNulls({ day: D1, august: 0 }, ['august']),
        ],
        true,
      ),
    expected: 5,
  },
];

describe('a value nothing measured is not a number, what was left (#7970)', () => {
  it.each(ROWS.map(row => [row.issue, row.name, row] as const))(
    '%s: %s',
    (_issue, _name, row) => {
      expect(row.actual()).toEqual(row.expected);
    },
  );
});

describe('what stays as it was', () => {
  it.each(GUARDS.map(row => [row.issue, row.name, row] as const))(
    '%s: %s',
    (_issue, _name, row) => {
      expect(row.actual()).toEqual(row.expected);
    },
  );

  it('draws a source line over money cut short when the whole is in one currency', () => {
    expect(sourceLine(USD_WHOLE)).toEqual({
      drawn: 1,
      gaps: undefined,
      draft: undefined,
    });
  });

  it('draws a source line over a count cut short: no currency to doubt', () => {
    const counted = ONE_EACH.map(row => ({
      day: row.day,
      total: row.total,
      total__cumulative: row.total__cumulative,
    }));
    expect(sourceLine(undefined, false, counted).drawn).toBe(1);
  });

  it('draws a source line cut short where the cut keeps the days it runs over', () => {
    // Earliest first, the cut keeps the first days: a running total at a
    // kept day adds kept days alone, each settled in its one currency.
    const forward = [{ alias: 'day', direction: SortDirection.ASC }];
    expect(sourceLine(undefined, false, ONE_EACH, CUMULATIVE, forward)).toEqual(
      { drawn: 1, gaps: undefined, draft: undefined },
    );
    // Latest first, it keeps the last: their running total holds days cut.
    const back = [{ alias: 'day', direction: SortDirection.DESC }];
    expect(
      sourceLine(undefined, false, ONE_EACH, CUMULATIVE, back).gaps,
    ).toEqual(['cut-short']);
    // A share reads the whole, which the cut lacks, whatever the order.
    const shares = ONE_EACH.map(row => ({
      ...row,
      total__share: (row.total as number) / 10,
    }));
    expect(
      sourceLine(
        undefined,
        false,
        shares,
        { kind: 'cumulative-share', metric: 'total' },
        forward,
      ).gaps,
    ).toEqual(['cut-short']);
  });

  it('draws a Pareto line cut short: the cut keeps the first groups of its own order', () => {
    const pareto = analysisConfig({
      groups: [REGION],
      metrics: [sum('total')],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      limit: 2,
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          x: 'region',
          series: [{ metric: 'total' }],
          derived: [CUMULATIVE],
        },
      },
    });
    const rows = [
      { region: 'e', total: 6, total__cumulative: 6 },
      { region: 'w', total: 4, total__cumulative: 10 },
    ].map(row => ({ ...row, total__currencies: 1, total__currency: 'USD' }));
    const data = shapeChart(pareto, rows, undefined, {
      timeZone: 'UTC',
      now: NOW,
      cutShort: true,
    }) as CartesianData;
    expect([data.derived?.length, data.gaps]).toEqual([1, undefined]);
  });

  it('leaves a year-ago line cut short as uncut: its own companion reads the year-ago bucket', () => {
    // A year ago is records the projection never read; the companion's
    // year-ago count says each is in one currency (#7978).
    const yearAgo = ONE_EACH.map(row => ({
      ...row,
      total__previousYear: 3,
      total__previousYear__currencies: 1,
    }));
    const line: DerivedSeries = { kind: 'previous-year', metric: 'total' };
    expect(sourceLine(undefined, false, yearAgo, line)).toEqual({
      drawn: 1,
      gaps: undefined,
      draft: undefined,
    });
  });

  it('fills a known 0 of a metric whose own conditions name no date', () => {
    const eastern: AnalysisMetric = {
      ...LAST_MONTH,
      alias: 'east',
      filter: {
        op: 'and',
        children: [
          { field: 'region', operator: FilterOperator.EQ, value: 'e' },
        ],
      },
    };
    const data = shaped<'cartesian'>(
      {
        filter: { op: 'and', children: [between('2026-09-01', '2026-09-03')] },
        groups: [DAY],
        metrics: [eastern],
        chart: {
          type: 'line',
          cartesian: { x: 'day', series: [{ metric: 'east' }] },
        },
      },
      [
        { day: D1, east: 3 },
        { day: D3, east: 4 },
      ],
    );
    expect(data.points.map(point => point.values.east)).toEqual([3, 0, 4]);
  });

  it('keeps a bucket the metric’s own dates only cut short measured', () => {
    const projected = byDay([
      { day: '2026-08-31T00:00:00.000Z', august: 5, total: 5 },
    ]);
    expect(projected.rows.map(row => row.august)).toEqual([5]);
  });

  it('gives a river with every point measured no guesses', () => {
    const data = shaped<'themeRiver'>(
      { groups: [DAY, REGION], metrics: [sum('a')], chart: RIVER },
      [
        { day: D1, region: 'e', a: 3 },
        { day: D2, region: 'e', a: 4 },
      ],
    );
    expect([data.uncertain, data.guessed]).toEqual([0, undefined]);
  });

  it('keeps a summary with records as it answered', () => {
    expect(metricFunnel({ a: 4, b: 2, m: 1 })).toEqual([4, 2]);
  });
});
