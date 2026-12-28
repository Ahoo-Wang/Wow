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

/*
 * What a chart knows of its answer is on the screen (constitution, article
 * eight): an estimated number, a total or a share of the first N groups
 * alone, and a period the question's dates cut short. Each is one table
 * with a row per chart type, read off what is drawn — the plot's text and
 * the words over it, never the hidden reading table or the accessible name
 * — so a type added without its row does not compile, and one added with a
 * row but without the words fails. Beside each stands its opposite: the
 * exact, whole answer says none of it.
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
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, beforeAll, describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type ChartSpec,
  type ChartType,
  type DataViewDefinition,
  type RecordData,
} from '../src/index.js';
import { validateChart } from '../src/analysis/index.js';
import { CHART_TYPES, isApproximate } from '../src/model/index.js';
import { readChart } from '../src/ui/charts/reading.js';
import { columnTitle } from '../src/ui/kit/display.js';
import { defaultMessages, formatMessage } from '../src/ui/kit/messages.js';
import { registerChartMap } from '../src/ui/charts/maps.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

afterEach(cleanup);

const EN = {
  label: (key: string, params?: Record<string, string | number>) =>
    formatMessage(defaultMessages, key as never, params),
  say: (value: string) => value,
  issue: () => '',
  issues: () => '',
};

const NOW = new Date('2026-11-10T10:00:00Z');
const month = (n: number) => Date.UTC(2026, n - 1, 1);

const REGION: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'region',
  alias: 'region',
};
const STATUS: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'status',
  alias: 'status',
};
const MONTH: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'paidAt',
  alias: 'month',
  unit: AggregationDateUnit.MONTH,
  timeZone: 'UTC',
};
const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'paidAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

/** The name the analyst gave the metric: it alone titles its column. */
const NAMED = 'Slow orders';

const sum = (alias: string, label?: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  ...(label === undefined ? {} : { label }),
});

/** Orders by region, status and time; `estimates` as the source says. */
function definition(estimates: boolean): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string' },
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'status', label: 'Status', kind: 'string' },
      { name: 'amount', label: 'Amount', kind: 'number' },
      { name: 'paidAt', label: 'Paid', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      approximate: estimates
        ? [
            AggregationMetricType.NUMERIC,
            AggregationMetricType.PERCENTILE,
            AggregationMetricType.FIRST,
            AggregationMetricType.LAST,
          ]
        : [],
      fields: [
        {
          field: 'region',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
      ],
    },
  });
}

interface Scene {
  groups: AnalysisGroup[];
  metrics?: Metrics;
  chart: Omit<ChartSpec, 'type'>;
  rows: RecordData[];
}

type Metrics = AnalysisViewConfig['metrics'];

const ONE: Metrics = [sum('a', NAMED)];
const MANY: Metrics = [sum('a', NAMED), sum('b', NAMED), sum('c', NAMED)];
const AMOUNT = {
  type: AggregationExpressionType.FIELD,
  field: 'amount',
} as const;
const extreme = (
  alias: string,
  fn: typeof AggregationFunction.MIN | typeof AggregationFunction.MAX,
): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: fn,
  expression: AMOUNT,
  label: NAMED,
});
/** The five numbers of a box, lowest first: `b` to `e`, then `a`. */
const FIVE: Metrics = [
  extreme('b', AggregationFunction.MIN),
  ...([25, 50, 75] as const).map((percentile, at): AnalysisMetric => ({
    type: AggregationMetricType.PERCENTILE,
    alias: ['c', 'd', 'e'][at]!,
    percentile,
    expression: AMOUNT,
    label: NAMED,
  })),
  extreme('a', AggregationFunction.MAX),
];
const OHLC: Metrics = [
  {
    type: AggregationMetricType.FIRST,
    alias: 'c',
    field: 'amount',
    label: NAMED,
  },
  extreme('a', AggregationFunction.MAX),
  extreme('b', AggregationFunction.MIN),
  {
    type: AggregationMetricType.LAST,
    alias: 'd',
    field: 'amount',
    label: NAMED,
  },
];
const byRegion: RecordData[] = ['East', 'West', 'North'].map((region, at) => ({
  region,
  a: 50 - at * 10,
  b: 10 + at,
  c: 20 + at,
  d: 30 + at,
  e: 40 + at,
}));
const crossed: RecordData[] = ['East', 'West'].flatMap(region =>
  ['paid', 'shipped'].map((status, at) => ({ region, status, a: 30 + at })),
);
const levels = ['region', 'status'];

const split = (percentStack = false): Omit<ChartSpec, 'type'> => ({
  cartesian: {
    x: 'region',
    splitBy: 'status',
    series: [{ metric: 'a', stack: 'all' }],
    ...(percentStack ? { percentStack } : {}),
  },
});

/** One chart of every type, over the same orders. */
const SCENES: Record<ChartType, Scene> = {
  bar: { groups: [REGION, STATUS], chart: split(), rows: crossed },
  area: { groups: [REGION, STATUS], chart: split(true), rows: crossed },
  combo: { groups: [REGION, STATUS], chart: split(), rows: crossed },
  line: {
    groups: [REGION],
    chart: { cartesian: { x: 'region', series: [{ metric: 'a' }] } },
    rows: byRegion,
  },
  pie: {
    groups: [REGION],
    chart: { pie: { category: 'region', value: 'a' } },
    rows: byRegion,
  },
  heatmap: {
    groups: [REGION, STATUS],
    chart: { heatmap: { x: 'region', y: 'status', value: 'a' } },
    rows: crossed,
  },
  scatter: {
    groups: [REGION],
    metrics: MANY,
    chart: { scatter: { category: 'region', x: 'a', y: 'b' } },
    rows: byRegion,
  },
  funnel: {
    groups: [REGION],
    chart: {
      funnel: {
        stages: {
          from: 'group',
          category: 'region',
          value: 'a',
          order: ['East', 'West'],
          cumulative: true,
        },
      },
    },
    rows: byRegion,
  },
  metric: {
    groups: [],
    chart: { metric: { metric: 'a' } },
    rows: [{ a: 50 }],
  },
  waterfall: {
    groups: [REGION],
    chart: { waterfall: { x: 'region', value: 'a' } },
    rows: byRegion,
  },
  treemap: {
    groups: [REGION],
    chart: { treemap: { category: 'region', value: 'a' } },
    rows: byRegion,
  },
  boxplot: {
    groups: [REGION],
    metrics: FIVE,
    chart: {
      boxplot: {
        category: 'region',
        low: 'b',
        q1: 'c',
        median: 'd',
        q3: 'e',
        high: 'a',
      },
    },
    rows: byRegion.map(row => ({ ...row, a: 60 })),
  },
  candlestick: {
    groups: [DAY],
    metrics: OHLC,
    chart: {
      candlestick: { x: 'day', open: 'c', high: 'a', low: 'b', close: 'd' },
    },
    rows: byRegion.map((row, at) => ({
      ...row,
      a: 60,
      day: Date.UTC(2026, 9, at + 1),
    })),
  },
  gauge: {
    groups: [],
    chart: { gauge: { metric: 'a', max: 100 } },
    rows: [{ a: 50 }],
  },
  radar: {
    groups: [REGION],
    metrics: MANY,
    chart: { radar: { category: 'region', metrics: ['a', 'b', 'c'] } },
    rows: byRegion,
  },
  parallel: {
    groups: [REGION],
    metrics: MANY,
    chart: { parallel: { category: 'region', metrics: ['a', 'b', 'c'] } },
    rows: byRegion,
  },
  sunburst: {
    groups: [REGION, STATUS],
    chart: { sunburst: { levels, value: 'a' } },
    rows: crossed,
  },
  tree: {
    groups: [REGION, STATUS],
    chart: { tree: { levels, value: 'a' } },
    rows: crossed,
  },
  sankey: {
    groups: [REGION, STATUS],
    chart: { sankey: { levels, value: 'a' } },
    rows: crossed,
  },
  calendar: {
    groups: [DAY],
    chart: { calendar: { date: 'day', value: 'a' } },
    rows: byRegion.map((row, at) => ({
      ...row,
      day: Date.UTC(2026, 9, at + 1),
    })),
  },
  themeRiver: {
    groups: [MONTH, STATUS],
    chart: { themeRiver: { x: 'month', splitBy: 'status', value: 'a' } },
    rows: [8, 9].flatMap(n =>
      ['paid', 'shipped'].map((status, at) => ({
        month: month(n),
        status,
        a: 30 + at,
      })),
    ),
  },
  map: {
    groups: [REGION],
    chart: { map: { region: 'region', value: 'a', map: 'honest' } },
    rows: byRegion,
  },
};

beforeAll(() => {
  const square = (name: string, x: number) => ({
    type: 'Feature' as const,
    properties: { name },
    geometry: {
      type: 'Polygon',
      coordinates: [
        [
          [x, 0],
          [x + 1, 0],
          [x + 1, 1],
          [x, 1],
          [x, 0],
        ],
      ],
    },
  });
  registerChartMap({
    name: 'honest',
    label: 'Honest',
    load: () =>
      Promise.resolve({
        type: 'FeatureCollection',
        features: [square('East', 0), square('West', 2), square('North', 4)],
      }),
  });
});

interface Answer {
  estimated?: boolean;
  /** The rows are the first groups of more. */
  cut?: boolean;
  config?: Partial<AnalysisViewConfig>;
  spec?: Partial<ChartSpec>;
  chart?: Omit<ChartSpec, 'type'>;
  rows?: RecordData[];
}

/** What a reader sees of `type` drawn over its scene's rows. */
async function screenOf(type: ChartType, answer: Answer = {}): Promise<string> {
  const scene = SCENES[type];
  const rows = answer.rows ?? scene.rows;
  const chart: ChartSpec = {
    type,
    ...(answer.chart ?? scene.chart),
    ...answer.spec,
  };
  const config = analysisConfig({
    groups: scene.groups,
    metrics: scene.metrics ?? ONE,
    sort: [],
    layout: 'chart',
    limit: answer.cut ? rows.length : 100,
    chart,
    ...answer.config,
  });
  // One row past the limit is the probe coming back: there are more groups.
  const view = projectAnalysis(
    definition(answer.estimated === true),
    config,
    answer.cut ? [...rows, { ...rows[0], region: 'South' }] : rows,
    { context: { timeZone: 'UTC', now: NOW } },
  );
  expect(view.truncated).toBe(answer.cut === true && scene.groups.length > 0);
  const { container } = render(
    <ViewSurface locale="en">
      <AnalysisChart
        data={view.chart!}
        spec={chart}
        columns={view.schema ?? view.columns}
        cutShort={view.truncated || view.atLimit !== undefined}
      />
    </ViewSurface>,
  );
  await waitFor(() =>
    expect(
      container.querySelector(
        type === 'metric'
          ? '[data-slot="metric-value"]'
          : '[data-slot="chart-plot"] svg path',
      ),
    ).toBeTruthy(),
  );
  const seen = container.cloneNode(true) as HTMLElement;
  seen
    .querySelectorAll('[data-slot="chart-reading"], [class*="sr-only"], style')
    .forEach(hidden => hidden.remove());
  return seen.textContent ?? '';
}

describe('an estimated number says so on the chart, by whatever name', () => {
  it.each(CHART_TYPES)('%s', async type => {
    expect(await screenOf(type, { estimated: true })).toContain('≈');
  });

  it.each(CHART_TYPES)('%s: an exact one never does', async type => {
    const screen = await screenOf(type);
    expect(screen).not.toContain('≈');
    expect(screen).not.toMatch(/approximate/i);
  });
});

/** Where the analyst's own words, or none, stand for a metric's title. */
const ELSEWHERE: [string, ChartType, Answer][] = [
  [
    'an axis title typed by hand',
    'line',
    {
      chart: {
        cartesian: {
          x: 'region',
          series: [{ metric: 'a' }],
          yAxis: { left: { label: 'Typed' } },
        },
      },
    },
  ],
  [
    'a scatter axis typed by hand, both',
    'scatter',
    {
      chart: {
        scatter: {
          category: 'region',
          x: 'a',
          y: 'b',
          xAxis: { label: 'Typed' },
          yAxis: { label: 'Typed' },
        },
      },
    },
  ],
  [
    'a funnel stage named by hand',
    'funnel',
    {
      config: { groups: [], metrics: MANY },
      rows: [{ a: 50, b: 20, c: 10 }],
      chart: {
        funnel: {
          stages: {
            from: 'metrics',
            items: [
              { metric: 'a', label: 'Came' },
              { metric: 'b', label: 'Paid' },
            ],
          },
        },
      },
    },
  ],
  ['a pie without its legend', 'pie', { spec: { legend: 'none' } }],
  [
    'two metrics on one axis without the legend',
    'line',
    {
      config: { metrics: MANY },
      spec: { legend: 'none' },
      chart: {
        cartesian: {
          x: 'region',
          series: [{ metric: 'a' }, { metric: 'b' }],
        },
      },
    },
  ],
];

describe('an estimate stays marked where no title of its own stands', () => {
  it.each(ELSEWHERE)('%s', async (_where, type, answer) => {
    expect(await screenOf(type, { ...answer, estimated: true })).toContain('≈');
  });

  it.each(ELSEWHERE)(
    '%s: an exact one is not',
    async (_where, type, answer) => {
      expect(await screenOf(type, answer)).not.toContain('≈');
    },
  );
});

describe('a metric computed from an estimate is one', () => {
  const p90: AnalysisMetric = {
    type: AggregationMetricType.PERCENTILE,
    alias: 'p90',
    percentile: 90,
    expression: AMOUNT,
    label: 'Slowest',
  };
  const over = (metric: string, label?: string): AnalysisMetric => ({
    type: AggregationMetricType.DERIVED,
    alias: 'ratio',
    expression: {
      type: DerivedExpressionType.BINARY,
      operator: AggregationExpressionOperator.DIVIDE,
      left: { type: DerivedExpressionType.METRIC_REF, metric },
      right: { type: DerivedExpressionType.CONSTANT, value: 2 },
    },
    ...(label === undefined ? {} : { label }),
  });
  const titleOf = (metric: AnalysisMetric) => {
    // Nothing said of what the source estimates: percentiles, by default.
    const declared = definition(false);
    delete declared.analysis!.approximate;
    const view = projectAnalysis(
      declared,
      analysisConfig({ metrics: [p90, sum('a', 'Amount'), metric] }),
      [],
    );
    const column = view.columns.find(one => one.alias === 'ratio')!;
    return [columnTitle(column, EN), isApproximate(column)];
  };

  it.each([
    ['named', over('p90', 'Half'), ['≈ Half', true]],
    ['by its own text', over('p90'), ['≈ Slowest ÷ 2', true]],
    ['named, over an exact one', over('a', 'Half'), ['Half', false]],
    ['by its own text, over an exact one', over('a'), ['Amount ÷ 2', false]],
  ])('%s', (_how, metric, said) => {
    expect(titleOf(metric)).toEqual(said);
  });

  it('is exact over a percentile the source does not estimate', () => {
    const unnamed: AnalysisMetric = { ...p90 };
    delete unnamed.label;
    const view = projectAnalysis(
      definition(false),
      analysisConfig({ metrics: [unnamed, over('p90')] }),
      [],
    );
    const column = view.columns.find(one => one.alias === 'ratio')!;
    expect(columnTitle(column, EN)).toBe('Percentile of Amount ÷ 2');
  });
});

const SHARES = 'Shares of the groups shown';
const TOTAL = 'The total is of the groups shown';

/**
 * What a chart says of the whole it draws when its rows are the first
 * groups of more: that its shares, or its totals, are of those. `null` is a
 * type that draws every group as its own number and adds none of them up —
 * the card and the gauge ask for no groups at all.
 */
const WHOLE: Record<ChartType, typeof SHARES | typeof TOTAL | null> = {
  bar: TOTAL,
  combo: TOTAL,
  area: SHARES,
  pie: SHARES,
  treemap: SHARES,
  sunburst: SHARES,
  tree: SHARES,
  sankey: TOTAL,
  waterfall: TOTAL,
  themeRiver: TOTAL,
  line: null,
  heatmap: null,
  scatter: null,
  metric: null,
  // It names its stages: one the rows lack has no number, nor has a total
  // that would add it (`FunnelStage.unmeasured`).
  funnel: null,
  boxplot: null,
  candlestick: null,
  gauge: null,
  radar: null,
  parallel: null,
  calendar: null,
  map: null,
};

describe('a whole of the first groups says it is of those', () => {
  it.each(CHART_TYPES)('%s', async type => {
    const screen = await screenOf(type, { cut: true });
    const said = [SHARES, TOTAL].filter(words => screen.includes(words));
    expect(said).toEqual(WHOLE[type] === null ? [] : [WHOLE[type]]);
  });

  it.each(CHART_TYPES)(
    '%s: a whole of every group says nothing',
    async type => {
      const screen = await screenOf(type);
      expect(screen).not.toContain(SHARES);
      expect(screen).not.toContain(TOTAL);
    },
  );
});

const AVERAGE: Omit<ChartSpec, 'type'> = {
  cartesian: {
    x: 'region',
    series: [{ metric: 'a' }],
    referenceLines: [{ axis: 'left', statistic: 'average', metric: 'a' }],
  },
};

describe('an average line over the first groups says it is of those', () => {
  const BASIS = 'Averages, medians, highs and lows are of the groups shown';

  it('over rows cut short', async () => {
    expect(await screenOf('line', { chart: AVERAGE, cut: true })).toContain(
      BASIS,
    );
  });

  it('and not over every group', async () => {
    expect(await screenOf('line', { chart: AVERAGE })).not.toContain(BASIS);
  });

  const EXTREMES: Omit<ChartSpec, 'type'> = {
    cartesian: { x: 'region', series: [{ metric: 'a' }], extremes: true },
  };

  it('as the points marked highest and lowest do', async () => {
    expect(await screenOf('line', { chart: EXTREMES, cut: true })).toContain(
      BASIS,
    );
    cleanup();
    expect(await screenOf('line', { chart: EXTREMES })).not.toContain(BASIS);
  });
});

/** Records from `from` on, by month. */
const since = (from: string): AnalysisViewConfig['filter'] => ({
  op: 'and',
  children: [
    {
      field: 'paidAt',
      operator: FilterOperator.GTE,
      value: { type: 'absolute', from },
    },
  ],
});
const MONTHLY: Omit<ChartSpec, 'type'> = {
  cartesian: {
    x: 'month',
    series: [{ metric: 'a' }],
    referenceLines: [{ axis: 'left', statistic: 'average', metric: 'a' }],
    derived: [{ kind: 'trend', metric: 'a' }],
  },
};
const months = (...at: number[]): RecordData[] =>
  at.map(n => ({ month: month(n), a: n * 10 }));

/**
 * Whether a chart of each type says that the question's dates cut its first
 * period short. Only types that cannot draw a date dimension are `false`.
 */
const CUT_PERIOD = {
  bar: true,
  line: true,
  area: true,
  combo: true,
  pie: true,
  heatmap: true,
  scatter: true,
  // Stages are metrics (no group) or `TERMS` only (`chart.funnel.stages-need-category`).
  funnel: false,
  metric: true,
  waterfall: true,
  treemap: true,
  boxplot: true,
  candlestick: true,
  // Ungrouped (`chart.gauge.needs-no-group`).
  gauge: false,
  radar: true,
  parallel: true,
  sunburst: true,
  tree: true,
  sankey: true,
  calendar: true,
  themeRiver: true,
  // Regions are `TERMS` only (`chart.map.needs-region`).
  map: false,
} as const satisfies Record<ChartType, boolean>;

type DateCapableChartType = {
  [T in ChartType]: (typeof CUT_PERIOD)[T] extends true ? T : never;
}[ChartType];

const NAMING = CHART_TYPES.filter(
  (type): type is DateCapableChartType => CUT_PERIOD[type],
);
const NON_DATE_TYPES = CHART_TYPES.filter(
  (type): type is Exclude<ChartType, DateCapableChartType> => !CUT_PERIOD[type],
);

const monthRows = (
  extra: Record<string, unknown> = {},
  ...at: number[]
): RecordData[] =>
  at.map(n => ({
    month: month(n),
    a: n * 10,
    b: n * 5,
    c: n * 7,
    d: n * 8,
    e: n * 9,
    ...extra,
  }));

const CUT_SCENES: Record<DateCapableChartType, (from: string) => Answer> = {
  bar: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: MONTHLY,
    rows: months(7, 8, 9, 10, 11),
  }),
  line: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: MONTHLY,
    rows: months(7, 8, 9, 10, 11),
  }),
  area: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: MONTHLY,
    rows: months(7, 8, 9, 10, 11),
  }),
  combo: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: MONTHLY,
    rows: months(7, 8, 9, 10, 11),
  }),
  pie: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: { pie: { category: 'month', value: 'a' } },
    rows: months(7, 8, 9),
  }),
  heatmap: from => ({
    config: { groups: [MONTH, REGION], filter: since(from) },
    chart: { heatmap: { x: 'month', y: 'region', value: 'a' } },
    rows: ['East', 'West'].flatMap(region => monthRows({ region }, 7, 8, 9)),
  }),
  scatter: from => ({
    config: { groups: [MONTH], metrics: MANY, filter: since(from) },
    chart: { scatter: { category: 'month', x: 'a', y: 'b' } },
    rows: monthRows({}, 7, 8, 9),
  }),
  metric: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: { metric: { metric: 'a', trend: { x: 'month' } } },
    rows: months(7, 8, 9, 10, 11),
  }),
  waterfall: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: { waterfall: { x: 'month', value: 'a' } },
    rows: months(7, 8, 9),
  }),
  treemap: from => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: { treemap: { category: 'month', value: 'a' } },
    rows: months(7, 8, 9),
  }),
  boxplot: from => ({
    config: { groups: [MONTH], metrics: FIVE, filter: since(from) },
    chart: {
      boxplot: {
        category: 'month',
        low: 'b',
        q1: 'c',
        median: 'd',
        q3: 'e',
        high: 'a',
      },
    },
    rows: monthRows({}, 7, 8, 9),
  }),
  candlestick: from => ({
    config: { groups: [MONTH], metrics: OHLC, filter: since(from) },
    chart: {
      candlestick: { x: 'month', open: 'c', high: 'a', low: 'b', close: 'd' },
    },
    rows: monthRows({}, 7, 8, 9),
  }),
  radar: from => ({
    config: { groups: [MONTH], metrics: MANY, filter: since(from) },
    chart: { radar: { category: 'month', metrics: ['a', 'b', 'c'] } },
    rows: monthRows({}, 7, 8, 9),
  }),
  parallel: from => ({
    config: { groups: [MONTH], metrics: MANY, filter: since(from) },
    chart: { parallel: { category: 'month', metrics: ['a', 'b', 'c'] } },
    rows: monthRows({}, 7, 8, 9),
  }),
  sunburst: from => ({
    config: { groups: [MONTH, REGION], filter: since(from) },
    chart: { sunburst: { levels: ['month', 'region'], value: 'a' } },
    rows: ['East', 'West'].flatMap(region => monthRows({ region }, 7, 8, 9)),
  }),
  tree: from => ({
    config: { groups: [MONTH, REGION], filter: since(from) },
    chart: { tree: { levels: ['month', 'region'], value: 'a' } },
    rows: ['East', 'West'].flatMap(region => monthRows({ region }, 7, 8, 9)),
  }),
  sankey: from => ({
    config: { groups: [MONTH, REGION], filter: since(from) },
    chart: { sankey: { levels: ['month', 'region'], value: 'a' } },
    rows: ['East', 'West'].flatMap(region => monthRows({ region }, 7, 8, 9)),
  }),
  calendar: from => ({
    config: {
      groups: [DAY],
      filter: since(
        from === '2026-07-19' ? '2026-07-19T12:00:00.000Z' : '2026-07-19',
      ),
    },
    chart: { calendar: { date: 'day', value: 'a' } },
    rows: [19, 20, 21].map(d => ({ day: Date.UTC(2026, 6, d), a: d * 10 })),
  }),
  themeRiver: from => ({
    config: { groups: [MONTH, STATUS], filter: since(from) },
    chart: { themeRiver: { x: 'month', splitBy: 'status', value: 'a' } },
    rows: ['paid', 'shipped'].flatMap(status =>
      monthRows({ status }, 7, 8, 9, 10, 11),
    ),
  }),
};

describe('a period the question’s dates cut short is named (#10247, #10310)', () => {
  const drawn = (from: string, rows: RecordData[]): Answer => ({
    config: { groups: [MONTH], filter: since(from) },
    chart: MONTHLY,
    rows,
  });
  const NOTE = 'Only part of July 2026 is in the question’s dates';

  it.each(NAMING)('%s', async type => {
    const screen = await screenOf(type, CUT_SCENES[type]('2026-07-19'));
    expect(screen).toContain(
      type === 'calendar'
        ? 'Only part of Jul 19, 2026 is in the question’s dates'
        : NOTE,
    );
    // The one under way is named as that, not as cut short.
    expect(screen).not.toMatch(
      /Only parts? of [^O]*November 2026[^O]*question’s dates/,
    );
  });

  it.each(NAMING)('%s: whole periods are not', async type => {
    const screen = await screenOf(type, CUT_SCENES[type]('2026-07-01'));
    expect(screen).not.toContain('question’s dates');
  });

  it.each(NAMING)(
    '%s: marks an ongoing period under way across every date-capable chart type',
    async type => {
      const base = CUT_SCENES[type]('2026-07-01');
      if (type === 'calendar') {
        const ongoingRows = [
          { day: Date.UTC(2026, 10, 8), a: 80 },
          { day: Date.UTC(2026, 10, 9), a: 90 },
          { day: Date.UTC(2026, 10, 10), a: 10 },
        ];
        const view = projectAnalysis(
          definition(false),
          analysisConfig({
            groups: [DAY],
            metrics: ONE,
            layout: 'chart',
            filter: since('2026-11-01'),
            chart: { type: 'calendar', calendar: { date: 'day', value: 'a' } },
          }),
          ongoingRows,
          { context: { timeZone: 'UTC', now: NOW } },
        );
        const sentence = readChart(
          view.chart!,
          { type: 'calendar', calendar: { date: 'day', value: 'a' } },
          {
            messages: EN,
            label: (alias, value) =>
              alias === 'day'
                ? new Date(value as number).toISOString().slice(0, 10)
                : String(value),
            column: alias => alias,
            locale: 'en',
            columns: view.columns,
          },
        ).sentence;
        expect(sentence).toContain(
          '2026-11-10 is not over yet and is not counted.',
        );
        return;
      }
      const ongoingRows = base.rows!.some(row => row.month === month(11))
        ? base.rows!
        : base.rows!.some(row => 'region' in row)
          ? ['East', 'West'].flatMap(region =>
              monthRows({ region }, 7, 8, 9, 11),
            )
          : base.rows!.some(row => 'status' in row)
            ? ['paid', 'shipped'].flatMap(status =>
                monthRows({ status }, 7, 8, 9, 11),
              )
            : monthRows({}, 7, 8, 9, 11);
      const screen = await screenOf(type, { ...base, rows: ongoingRows });
      if (
        type === 'bar' ||
        type === 'line' ||
        type === 'area' ||
        type === 'combo'
      ) {
        expect(screen).toContain('In progress');
      } else if (type === 'themeRiver') {
        expect(screen).toContain('November 2026 (in progress)');
      } else {
        expect(screen).toContain('November 2026 is not over yet');
      }

      // Negative control: when the question covers finished months only, no ongoing mark appears.
      cleanup();
      const finishedRows = base.rows!.filter(row => row.month !== month(11));
      const finishedScreen = await screenOf(type, {
        ...base,
        config: {
          ...base.config,
          filter: {
            op: 'and',
            children: [
              {
                field: 'paidAt',
                operator: FilterOperator.BETWEEN,
                value: {
                  type: 'absolute',
                  from: '2026-07-01',
                  to: '2026-10-31',
                },
              },
            ],
          },
        },
        rows: finishedRows,
      });
      expect(finishedScreen).not.toContain('In progress');
      expect(finishedScreen).not.toContain('in progress');
      expect(finishedScreen).not.toContain('not over yet');
    },
  );

  it.each(NON_DATE_TYPES)(
    '%s: cannot draw a date histogram dimension (validation rejects it)',
    type => {
      const expectedCode: Record<(typeof NON_DATE_TYPES)[number], string> = {
        funnel: 'chart.funnel.stages-need-category',
        gauge: 'chart.gauge.needs-no-group',
        map: 'chart.map.needs-region',
      };
      const chartFor = (dim: string): ChartSpec =>
        type === 'funnel'
          ? {
              type: 'funnel',
              funnel: {
                stages: {
                  from: 'group',
                  category: dim,
                  value: 'a',
                  order: ['a', 'b'],
                },
              },
            }
          : type === 'gauge'
            ? { type: 'gauge', gauge: { metric: 'a', max: 100 } }
            : { type: 'map', map: { region: dim, value: 'a' } };
      const issues = validateChart(
        analysisConfig({
          groups: [MONTH],
          metrics: ONE,
          chart: chartFor('month'),
        }),
      ).filter(found => found.severity === 'error');
      expect(issues.map(found => found.code)).toContain(expectedCode[type]);

      // Passing control: the same chart over its supported shape validates cleanly.
      const controlIssues = validateChart(
        analysisConfig({
          groups: type === 'gauge' ? [] : [REGION],
          metrics: ONE,
          chart: chartFor('region'),
        }),
      ).filter(found => found.severity === 'error');
      expect(controlIssues).toEqual([]);
    },
  );

  it('names both cut and ongoing months on a chart split by month (#10310)', async () => {
    const screen = await screenOf('bar', {
      config: { groups: [REGION, MONTH], filter: since('2026-07-19') },
      chart: {
        cartesian: { x: 'region', splitBy: 'month', series: [{ metric: 'a' }] },
      },
      rows: ['East', 'West'].flatMap(region => monthRows({ region }, 7, 8, 11)),
    });
    expect(screen).toContain(NOTE);
    expect(screen).toContain('November 2026 is not over yet');
  });

  it('names a month both under way and cut at its start (#10310)', async () => {
    const screen = await screenOf('line', {
      config: {
        groups: [MONTH],
        filter: {
          op: 'and',
          children: [
            {
              field: 'paidAt',
              operator: FilterOperator.BETWEEN,
              value: { type: 'relative', amount: 7, unit: 'day' },
            },
          ],
        },
      },
      chart: MONTHLY,
      rows: months(11),
    });
    expect(screen).toContain(
      'Only part of November 2026 is in the question’s dates',
    );
  });

  it('calls neither the ongoing month of last 90 days nor a future month cut (#10310)', async () => {
    const screen = await screenOf('line', {
      config: {
        groups: [MONTH],
        filter: {
          op: 'and',
          children: [
            {
              field: 'paidAt',
              operator: FilterOperator.BETWEEN,
              value: { type: 'relative', amount: 90, unit: 'day' },
            },
          ],
        },
      },
      chart: MONTHLY,
      rows: months(8, 9, 10, 11, 12),
    });
    expect(screen).toContain(
      'Only part of August 2026 is in the question’s dates',
    );
    expect(screen).not.toMatch(/November 2026.*question’s dates/);
    expect(screen).not.toMatch(/December 2026.*question’s dates/);
  });

  it('names a cut month without a row on a line chart and on a heatmap (#10310)', async () => {
    const lineScreen = await screenOf(
      'line',
      drawn('2026-07-19', months(8, 9, 10)),
    );
    expect(lineScreen).toContain(NOTE);
    cleanup();
    const heatmapScreen = await screenOf('heatmap', {
      config: { groups: [MONTH, REGION], filter: since('2026-07-19') },
      chart: { heatmap: { x: 'month', y: 'region', value: 'a' } },
      rows: ['East', 'West'].flatMap(region => monthRows({ region }, 8, 9, 10)),
    });
    expect(heatmapScreen).toContain(NOTE);
  });

  it('is why a line over nothing else is not drawn', async () => {
    const screen = await screenOf('line', drawn('2026-10-19', months(10, 11)));
    expect(screen).toContain('no period with a value is a whole one.');
    expect(screen).toContain('fewer than two periods are whole.');
    expect(screen).not.toContain('no measured value');
    expect(screen).not.toContain('too few points');
  });

  it('is not why, where nothing was measured or the points are few', async () => {
    const screen = await screenOf(
      'line',
      drawn('2026-10-01', [{ month: month(10), a: null }]),
    );
    expect(screen).toContain('there is no measured value to take it of.');
    expect(screen).not.toContain('whole');
  });
});

describe('the sentence counts whole periods alone (#10247)', () => {
  const sentenceOf = (
    from: string,
    rows: RecordData[],
    chart: ChartSpec = { type: 'line', ...MONTHLY },
  ) => {
    const view = projectAnalysis(
      definition(false),
      analysisConfig({
        groups: [MONTH],
        metrics: MANY,
        layout: 'chart',
        filter: since(from),
        chart,
      }),
      rows,
      { context: { timeZone: 'UTC', now: NOW } },
    );
    return readChart(view.chart!, chart, {
      messages: EN,
      label: (alias, value) =>
        alias === 'month'
          ? new Date(value as number).toISOString().slice(0, 7)
          : String(value),
      column: alias => alias,
      locale: 'en',
    }).sentence;
  };

  it('names the one whole period once', () => {
    expect(sentenceOf('2026-09-19', months(9, 10, 11))).toBe(
      'The one whole period, 2026-10: 100. Only part of 2026-09 is in the question’s dates, and it is not counted. 2026-11 is not over yet and is not counted.',
    );
  });

  it('gives each axis its number, neither as its own highest', () => {
    expect(
      sentenceOf(
        '2026-09-19',
        months(9, 10).map(row => ({ ...row, b: 5 })),
        {
          type: 'combo',
          cartesian: {
            x: 'month',
            series: [{ metric: 'a' }, { metric: 'b', axis: 'right' }],
          },
        },
      ),
    ).toContain('The one whole period, 2026-10: a 100, b 5.');
  });

  it('names no period by the records with no date', () => {
    expect(
      sentenceOf('2026-09-19', [
        { month: month(9), a: 90 },
        { month: month(10), a: null },
        { month: null, a: 5 },
      ]),
    ).toBe(
      'Only part of 2026-09 is in the question’s dates, and it is not counted. 2026-11 is not over yet and is not counted.',
    );
  });

  it('gives a span, not a list, of many periods ahead', () => {
    expect(
      sentenceOf('2026-08-01', months(8, 9, 10, 11, 12, 13, 14)),
    ).toContain('2026-11 – 2027-02 are not over yet and are not counted.');
  });

  it('says what it left out where no period is whole', () => {
    expect(sentenceOf('2026-10-19', months(10, 11))).toBe(
      'Only part of 2026-10 is in the question’s dates, and it is not counted. 2026-11 is not over yet and is not counted.',
    );
  });

  it('calls no period ahead of now cut short', () => {
    expect(sentenceOf('2026-08-01', months(8, 9, 10, 11, 12))).toBe(
      '3 periods from 2026-08 to 2026-10, rising overall; highest 2026-10, 100; lowest 2026-08, 80. 2026-11, 2026-12 are not over yet and are not counted.',
    );
  });

  it('reads river trend, calendar lowest day and metric card trend without cut periods (#10310)', () => {
    const readWith = (
      groups: AnalysisGroup[],
      from: string,
      chart: ChartSpec,
      rows: RecordData[],
    ) => {
      const view = projectAnalysis(
        definition(false),
        analysisConfig({
          groups,
          metrics: ONE,
          layout: 'chart',
          filter: since(from),
          chart,
        }),
        rows,
        { context: { timeZone: 'UTC', now: NOW } },
      );
      return readChart(view.chart!, chart, {
        messages: EN,
        label: (alias, value) =>
          alias === 'month'
            ? new Date(value as number).toISOString().slice(0, 7)
            : alias === 'day'
              ? new Date(value as number).toISOString().slice(0, 10)
              : String(value),
        column: alias => alias,
        locale: 'en',
        columns: view.columns,
      }).sentence;
    };

    // Theme river: July is cut and tiny (10); Aug 300 -> Sep 200 -> Oct 100 is falling overall.
    const river = readWith(
      [MONTH, STATUS],
      '2026-07-19',
      {
        type: 'themeRiver',
        themeRiver: { x: 'month', splitBy: 'status', value: 'a' },
      },
      [
        { month: month(7), status: 'paid', a: 10 },
        { month: month(8), status: 'paid', a: 300 },
        { month: month(9), status: 'paid', a: 200 },
        { month: month(10), status: 'paid', a: 100 },
      ],
    );
    expect(river).toContain(
      '3 periods from 2026-08 to 2026-10, falling overall',
    );
    expect(river).toContain(
      'Only part of 2026-07 is in the question’s dates, and it is not counted.',
    );

    // Calendar: July 19 is cut at noon and tiny (10); lowest whole day is July 20 (200).
    const calendar = readWith(
      [DAY],
      '2026-07-19T12:00:00.000Z',
      { type: 'calendar', calendar: { date: 'day', value: 'a' } },
      [
        { day: Date.UTC(2026, 6, 19), a: 10 },
        { day: Date.UTC(2026, 6, 20), a: 200 },
        { day: Date.UTC(2026, 6, 21), a: 300 },
      ],
    );
    expect(calendar).toContain('lowest 2026-07-20, 200');
    expect(calendar).toContain(
      'Only part of 2026-07-19 is in the question’s dates, and it is not counted.',
    );

    // Metric card trend: July is cut and tiny (10); Aug 300 -> Sep 200 -> Oct 100 is falling overall.
    const metric = readWith(
      [MONTH],
      '2026-07-19',
      { type: 'metric', metric: { metric: 'a', trend: { x: 'month' } } },
      [
        { month: month(7), a: 10 },
        { month: month(8), a: 300 },
        { month: month(9), a: 200 },
        { month: month(10), a: 100 },
      ],
    );
    expect(metric).toContain(
      '3 periods from 2026-08 to 2026-10, falling overall; highest 2026-08, 300; lowest 2026-10, 100.',
    );
    expect(metric).toContain(
      'Only part of 2026-07 is in the question’s dates, and it is not counted.',
    );
  });
});
