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
 * A board panel's `dataSummary` in `view_inspect` says in what it is not the
 * whole or the exact answer: a bound, a page, a cut, an estimate, a period
 * under way (#10679), groups its source leaves out (#10806).
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  FilterOperator,
  HavingExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import {
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DashboardField,
  type DashboardViewConfig,
  type DataViewConfig,
  type DataViewDefinition,
  type RecordData,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { expect, describe, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { GROUPS_HIDDEN } from '../../src/core/groupsHidden.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { PERIODS_WITHHELD, withholdsPeriods } from '../../src/view/insights.js';
import type { DashboardSurfaceBinding } from '../../src/view/types.js';
import { answerOnPanel } from '../../src/view/withheldBoard.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import { describing } from './hidingFixture.js';

const pii = { level: 'pii', comparable: true } as const;
const JULY = '2026-07-01T00:00:00.000Z';
const AUGUST = '2026-08-01T00:00:00.000Z';
/** The month `testEnvironment` stands in. */
const SEPTEMBER = '2026-09-01T00:00:00.000Z';
const within = (name: string, from: string, to: string) => ({
  name,
  label: 'When',
  kind: 'datetime',
  default: {
    type: 'absolute',
    from: `2026-${from}T00:00:00.000Z`,
    to: `2026-${to}T23:59:59.999Z`,
  },
});
/** A board's filters: three ranges of dates, and a warehouse. */
const FILTERS = [
  within('when', '08-11', '09-30'),
  within('sinceJuly', '07-11', '09-30'),
  within('sinceApril', '04-10', '09-10'),
  { name: 'where', label: 'Where', kind: 'string', default: ['CN'] },
] as unknown as readonly DashboardField[];

/**
 * The board filter a panel runs under and the field it is on: withheld where
 * another panel has it on a withheld field, the third.
 */
const UNDER = {
  none: [],
  dates: ['when', 'createdAt'],
  'withheld dates': ['when', 'createdAt', 'born'],
  'a withheld warehouse': ['where', 'warehouse', 'phone'],
} as const;

function definition(...asked: readonly DataViewConfig[]): DataViewDefinition {
  const base = ordersDefinition();
  const title = '各仓库的订单';
  const months = (field: string) => ({
    field,
    groups: [AggregationGroupType.DATE_HISTOGRAM],
    functions: [],
    dateUnits: [AggregationDateUnit.MONTH],
  });
  return {
    ...base,
    fields: [
      ...base.fields.map(field =>
        field.name === 'status'
          ? {
              ...field,
              kind: 'enum',
              options: Array.from({ length: 8 }, (_, at) => ({
                value: `S${at}`,
                label: `Status ${at}`,
              })),
            }
          : field,
      ),
      // Withheld by its name alone, so admitted as a lane field.
      {
        name: 'secretTier',
        label: 'Tier',
        kind: 'enum',
        options: [{ value: 'GOLD', label: 'Gold' }],
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'born', label: 'Born', kind: 'datetime', sensitivity: pii },
      { name: 'phone', label: 'Phone', kind: 'string', sensitivity: pii },
      { name: 'cost', label: 'Cost', kind: 'number', sensitivity: pii },
    ],
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card', 'kanban'],
    },
    analysis: {
      ...base.analysis!,
      having: true,
      limits: { maxLimit: 100 },
      fields: [
        ...base.analysis!.fields.map(field =>
          field.field === 'amount' ? { ...field, percentile: true } : field,
        ),
        months('createdAt'),
        months('born'),
        { field: 'cost', groups: [], functions: [AggregationFunction.SUM] },
      ],
    },
    views: [
      { id: 'all', title: 'All', config: recordConfig() },
      ...asked.map((config, at) => ({ id: `asked${at}`, title, config })),
    ],
  } as DataViewDefinition;
}

async function inspected(
  engine: ViewEngine,
  runtime: Awaited<ReturnType<ViewEngine['open']>>,
  args: ToolJsonObject = {},
  maxOutputBytes?: number,
  name = 'view_inspect',
): Promise<ToolJsonObject> {
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: runtime.kind,
    targetId: 'it',
    surfaceRole: 'workbench',
    engine,
    runtime,
  } as Parameters<typeof registry.registerSurface>[0]);
  return (await createViewEngineTools({ registry, maxOutputBytes })
    .find(tool => tool.name === name)!
    .execute(args, {
      signal: new AbortController().signal,
    })) as ToolJsonObject;
}

/** A board of `panels` over `orders`, answered by `source`. */
async function boardOf(
  orders: DataViewDefinition,
  source: Partial<ViewSource>,
  panels: readonly {
    readonly instanceId: string;
    readonly bindings: readonly object[];
  }[],
) {
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [
      { definition: orders, source: testSource(source) },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
          views: [
            {
              id: 'main',
              title: 'Main',
              config: dashboardConfig({
                fields: FILTERS.filter(({ name }) =>
                  JSON.stringify(panels).includes(`"${name}"`),
                ),
                panels: panels.map((panel, at) => ({
                  ...panel,
                  id: `p${at}`,
                  kind: 'view',
                  layout: { x: 0, y: at * 4, w: 6, h: 4 },
                })) as DashboardViewConfig['panels'],
              }),
            },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  await runtime.ready();
  runtime.apply();
  for (const at of panels.keys())
    await expect
      .poll(() => runtime.panelRuntime(`p${at}`)?.getSnapshot().query.status)
      .toBe('success');
  return { engine, runtime };
}

/** A board of the view of `config`, under a filter, and the panel beside it. */
function boardUnder(
  config: DataViewConfig,
  source: Partial<ViewSource>,
  [dashboardField, shown, hidden]: readonly string[] = [],
) {
  const wiredTo = (panelField: string | undefined) =>
    panelField ? [{ dashboardField, panelField }] : [];
  return boardOf(definition(config), source, [
    { instanceId: 'system:orders:asked0', bindings: wiredTo(shown) },
    { instanceId: 'system:orders:all', bindings: wiredTo(hidden) },
  ]);
}

/** What the tool says of one panel over `source`, and of the panel alone. */
async function panelOf(
  config: DataViewConfig,
  source: Partial<ViewSource>,
  under: readonly string[] = [],
) {
  const { engine, runtime } = await boardUnder(config, source, under);
  const out = await inspected(engine, runtime, { panelId: 'p0' });
  const [panel] = out.panels as readonly ToolJsonObject[];
  return {
    summary: panel!.dataSummary as ToolJsonObject,
    detail: out.panelDetail as ToolJsonObject,
    warnings: (out.warnings ?? []) as readonly string[],
  };
}

const answers = (rows: readonly RecordData[]): Partial<ViewSource> => ({
  aggregate: () => Promise.resolve({ rows: [...rows] }) as never,
});

const byMonth = (field: string, config: Partial<AnalysisViewConfig> = {}) =>
  analysisConfig({
    groups: [
      {
        alias: 'month',
        field,
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.MONTH,
      },
    ],
    chart: {
      type: 'bar',
      cartesian: { x: 'month', series: [{ metric: 'orders' }] },
    },
    ...config,
  });

const MONTHS = [
  { month: AUGUST, orders: 300 },
  { month: SEPTEMBER, orders: 90 },
];

const byWarehouse = (count: number) =>
  Array.from({ length: count }, (_, at) => ({
    warehouse: `W${at}`,
    orders: count - at,
  }));

const pie = {
  layout: 'chart',
  chart: { type: 'pie', pie: { category: 'warehouse', value: 'orders' } },
} as const satisfies Partial<AnalysisViewConfig>;

const trend = {
  layout: 'chart',
  chart: {
    type: 'metric',
    metric: { metric: 'orders', trend: { x: 'month' } },
  },
} as const satisfies Partial<AnalysisViewConfig>;

describe('a record panel', () => {
  it.each<[string, object, number | null, boolean]>([
    ['a lower bound', { total: 10_000, exact: false }, 10_000, false],
    ['an exact total', { total: 2, exact: true }, 2, true],
    ['a total the source says nothing of', { total: 2 }, 2, false],
    ['no total', { exact: false }, null, false],
  ])('says whether its total is exact: %s', async (_n, facts, total, exact) => {
    const { summary } = await panelOf(recordConfig(), {
      paged: () => Promise.resolve({ list: [{ id: 'o1' }], ...facts }) as never,
    });
    expect(summary).toMatchObject({ kind: 'record', total, exact });
  });

  it('treats unknown exactness (exact omitted with no counted pages) as exact: false in panel summary', async () => {
    const { engine, runtime } = await boardOf(definition(recordConfig()), {}, [
      { instanceId: 'system:orders:asked0', bindings: [] },
    ]);
    const child = runtime.panelRuntime('p0') as RecordViewRuntime;
    const baseSnap = child.getSnapshot();
    const recordData = baseSnap.result!.data;
    if (recordData.kind !== 'record') throw new Error('expected record data');
    vi.spyOn(child, 'getSnapshot').mockReturnValue({
      ...baseSnap,
      result: {
        ...baseSnap.result!,
        data: {
          ...recordData,
          view: {
            ...recordData.view,
            paging: {
              mode: 'paged',
              index: 1,
              size: 30,
              total: 42,
              hasNext: true,
            },
          },
        },
      },
    });

    const out = await inspected(engine, runtime);
    const panel = (out.panels as readonly ToolJsonObject[])[0]!;
    expect(panel.dataSummary).toMatchObject({
      kind: 'record',
      total: 42,
      exact: false,
    });
  });

  it.each<[string, Partial<ViewSource>, number]>([
    ['page', { aggregate: () => Promise.reject(new Error('down')) }, 30],
    ['total', answers([{ sum_amount: 5_000, amount_sum: 5_000 }]), 5_000],
  ])('says what a sum is over: the %s', async (scope, source, value) => {
    const { summary } = await panelOf(
      recordConfig({
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
      source,
    );
    expect(summary.summaries).toEqual({
      amount: { function: AggregationFunction.SUM, value, scope },
    });
  });

  it('counts the lanes it does not list', async () => {
    const { summary } = await panelOf(
      recordConfig({ layout: 'kanban', kanban: { lane: 'status' } }),
      {},
    );
    expect(summary.lanes).toHaveLength(6);
    // The eight declared, and the one of every other value.
    expect(summary.laneCount).toBe(9);
    expect(summary).not.toHaveProperty('foldedLaneCount');
  });

  it('counts the lanes folded away beside those it shows', async () => {
    const { summary } = await panelOf(
      recordConfig({
        layout: 'kanban',
        kanban: { lane: 'status', hidden: ['S0', 'S1'] },
      }),
      {},
    );
    expect(summary).toMatchObject({ laneCount: 7, foldedLaneCount: 2 });
  });
});

describe('a kanban panel over a withheld field', () => {
  it('counts neither its records nor its lanes', async () => {
    const { summary } = await panelOf(
      recordConfig({ layout: 'kanban', kanban: { lane: 'secretTier' } }),
      {},
    );
    expect(summary).toMatchObject({ total: null, exact: false, lanes: [] });
    expect(summary).toHaveProperty('lanesWithheld');
    expect(summary).not.toHaveProperty('laneCount');
  });
});

describe('an analysis panel', () => {
  it('says that a trend was cut before its latest period', async () => {
    const { summary } = await panelOf(
      byMonth('createdAt', { ...trend, limit: 1 }),
      answers(MONTHS),
    );
    expect(summary).toMatchObject({
      chartType: 'metric',
      headline: null,
      cut: { limit: 1 },
      truncated: true,
    });
  });

  it('says that a pie is cut, and lists it whole with its folded rest', async () => {
    const { summary } = await panelOf(
      analysisConfig({ ...pie, limit: 10 }),
      answers(byWarehouse(11)),
    );
    expect(summary).toMatchObject({
      chartType: 'pie',
      truncated: true,
      sliceCount: 8,
    });
    const slices = summary.topSlices as readonly ToolJsonObject[];
    expect(slices[7]).toMatchObject({ category: null, other: true });
    // The groups before the rest and the rest are the whole.
    expect(slices.reduce((sum, { value }) => sum + Number(value), 0)).toBe(
      summary.total,
    );
  });

  it('says that it may be cut where no more could be asked for', async () => {
    const { summary } = await panelOf(
      analysisConfig(),
      answers(byWarehouse(100)),
    );
    expect(summary).toMatchObject({
      rowCount: 100,
      truncated: false,
      atLimit: 100,
    });
  });

  it('says that its groups were narrowed, and which metric is estimated', async () => {
    const { summary } = await panelOf(
      analysisConfig({
        metrics: [
          { alias: 'orders', type: AggregationMetricType.COUNT },
          {
            alias: 'p95',
            type: AggregationMetricType.PERCENTILE,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            percentile: 95,
          },
        ],
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 1,
        },
      } as Partial<AnalysisViewConfig>),
      answers([{ warehouse: 'CN', orders: 2, p95: 20 }]),
    );
    expect(summary).toMatchObject({ narrowed: true, approximate: ['p95'] });
  });

  it.each([true, false])(
    'says whether a group it lacks may have been left out: %s',
    async hides => {
      const { summary, detail, warnings } = await panelOf(analysisConfig(), {
        ...answers(byWarehouse(2)),
        ...describing(hides),
      });
      expect(summary).toMatchObject({ rowCount: 2, truncated: false });
      expect(summary.hidesGroups).toBe(hides ? true : undefined);
      expect(detail).toMatchObject({ result: { hidesGroups: hides } });
      // Of the board, and of the panel alone.
      for (const said of [warnings, detail.warnings ?? []])
        expect(JSON.stringify(said).includes(GROUPS_HIDDEN)).toBe(hides);
    },
  );

  it('says nothing of what does not hold', async () => {
    const { summary } = await panelOf(
      byMonth('createdAt'),
      answers(MONTHS.slice(0, 1)),
    );
    expect(summary).toMatchObject({ truncated: false, atLimit: null });
    for (const mark of [
      'narrowed',
      'hidesGroups',
      'approximate',
      'unfinished',
      'cutPeriods',
    ])
      expect(summary).not.toHaveProperty(mark);
  });

  it('names the month under way, as its column does', async () => {
    const { summary, detail } = await panelOf(
      byMonth('createdAt'),
      answers(MONTHS),
    );
    expect(summary.unfinished).toEqual({ month: SEPTEMBER });
    expect((detail.result as ToolJsonObject).columns).toMatchObject([
      { alias: 'month', unfinished: SEPTEMBER },
      { alias: 'orders' },
    ]);
  });

  it('names no month of a withheld date', async () => {
    const seen = await panelOf(byMonth('born'), answers(MONTHS));
    expect(seen.summary).toMatchObject({ rowCount: 2, truncated: false });
    expect(JSON.stringify(seen)).not.toContain('2026-0');
  });

  it('names a cut month in result.columns and panel summary, and never for a withheld date (#10310)', async () => {
    const july = Date.UTC(2026, 6, 1);
    const fromMidJuly = {
      filter: {
        op: 'and' as const,
        children: [
          {
            field: 'createdAt',
            operator: FilterOperator.GTE,
            value: { type: 'absolute' as const, from: '2026-07-19' },
          },
        ],
      },
    };
    const rows = [{ month: july, orders: 40 }, ...MONTHS];
    const { summary, detail } = await panelOf(
      byMonth('createdAt', fromMidJuly),
      answers(rows),
    );
    expect(summary.cutPeriods).toEqual({ month: [july] });
    expect((detail.result as ToolJsonObject).columns).toMatchObject([
      { alias: 'month', unfinished: SEPTEMBER, cutPeriods: [july] },
      { alias: 'orders' },
    ]);

    const withheld = await panelOf(
      byMonth('born', {
        filter: {
          op: 'and',
          children: [
            {
              field: 'born',
              operator: FilterOperator.GTE,
              value: { type: 'absolute', from: '2026-07-19' },
            },
          ],
        },
      }),
      answers(rows),
    );
    expect(withheld.summary).not.toHaveProperty('cutPeriods');
    expect(
      (
        (withheld.detail.result as ToolJsonObject).columns as ToolJsonObject[]
      )[0],
    ).not.toHaveProperty('cutPeriods');
  });

  it.each(['none', 'dates', 'a withheld warehouse'] as const)(
    'says which period a card is, and which is under way: under %s',
    async under => {
      const { summary, detail } = await panelOf(
        byMonth('createdAt', trend),
        answers(MONTHS),
        UNDER[under],
      );
      const period = { at: AUGUST, skipped: SEPTEMBER };
      expect(summary).toMatchObject({
        headline: 300,
        period,
        trendPoints: 2,
        unfinished: { month: SEPTEMBER },
      });
      expect(summary).not.toHaveProperty('periodsWithheld');
      expect(detail).toMatchObject({
        insights: { period },
        result: { columns: [{ unfinished: SEPTEMBER }, {}] },
      });
      expect(detail.warnings ?? []).not.toContain(PERIODS_WITHHELD);
    },
  );

  it.each<[string, AnalysisViewConfig]>([
    ['a card', byMonth('createdAt', trend)],
    ['a bar chart', byMonth('createdAt', { layout: 'chart' })],
    ['a table', byMonth('createdAt')],
    [
      'a pie of a withheld field',
      byMonth('createdAt', {
        layout: 'chart',
        chart: { type: 'pie', pie: { category: 'month', value: 'cost' } },
        metrics: [
          {
            alias: 'cost',
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'cost',
            },
          },
        ],
        limit: 1,
      } as unknown as Partial<AnalysisViewConfig>),
    ],
  ])(
    'says that the periods are withheld with the board’s dates: %s',
    async (_name, config) => {
      const { summary, detail } = await panelOf(
        config,
        answers(MONTHS.map(row => ({ ...row, cost: 7 }))),
        UNDER['withheld dates'],
      );
      expect(summary).toMatchObject({
        periodsWithheld: PERIODS_WITHHELD,
        truncated: config.limit === 1,
      });
      expect(detail.warnings).toContain(PERIODS_WITHHELD);
      expect(JSON.stringify([summary, detail])).not.toMatch(
        /"(period|trendPoints|unfinished|partial)":(?!null)/,
      );
    },
  );
});

describe('a chart over dates the board withholds', () => {
  const both = (chart: AnalysisViewConfig['chart']) =>
    byMonth('createdAt', {
      groups: [...byMonth('createdAt').groups, ...analysisConfig().groups],
      layout: 'chart',
      chart,
    });
  const heatmap = (x: string, y: string) =>
    both({ type: 'heatmap', heatmap: { x, y, value: 'orders' } });
  const along = (type: 'line' | 'bar') =>
    byMonth('createdAt', {
      layout: 'chart',
      chart: {
        type,
        cartesian: {
          x: 'month',
          series: [{ metric: 'orders' }],
          extremes: true,
          referenceLines: [
            { axis: 'left', metric: 'orders', statistic: 'average' },
          ],
          derived: [
            { kind: 'moving-average', metric: 'orders' },
            { kind: 'trend', metric: 'orders' },
          ],
        },
      },
    });
  const source = answers([
    { month: JULY, warehouse: 'CN', orders: 200 },
    { month: AUGUST, warehouse: 'EU', orders: 300 },
    { month: SEPTEMBER, warehouse: 'CN', orders: 90 },
  ]);

  const ofALine = ['chart', 'crowded', 'series', 'seriesCount', 'type'];

  // The rule rather than its members: the same rows, the same answer. Two
  // members may still differ and are told, as they are the card itself: the
  // headline of a last period, and what a headline is compared with.
  it.each<[string, AnalysisViewConfig, readonly string[]]>([
    ['a line', along('line'), ofALine],
    ['bars', along('bar'), ofALine],
    [
      'a heatmap across',
      heatmap('month', 'warehouse'),
      ['topCells', 'type', 'yCount'],
    ],
    [
      'a heatmap down',
      heatmap('warehouse', 'month'),
      ['topCells', 'type', 'xCount'],
    ],
    [
      'a river',
      both({
        type: 'themeRiver',
        themeRiver: { x: 'month', splitBy: 'warehouse', value: 'orders' },
      }),
      ['streamCount', 'type', 'uncertain'],
    ],
    [
      'a card of the whole range',
      byMonth('createdAt', {
        layout: 'chart',
        chart: {
          type: 'metric',
          metric: {
            metric: 'orders',
            trend: { x: 'month', headline: 'whole' },
          },
        },
      }),
      ['headline', 'type', 'whole'],
    ],
    [
      'a card beside another metric',
      byMonth('createdAt', {
        metrics: ['orders', 'paid'].map(alias => ({
          alias,
          type: AggregationMetricType.COUNT,
        })),
        layout: 'chart',
        chart: {
          type: 'metric',
          metric: {
            metric: 'orders',
            compare: { metric: 'paid', mode: 'delta' },
            trend: { x: 'month', headline: 'whole' },
          },
        },
      } as Partial<AnalysisViewConfig>),
      ['compare', 'headline', 'type', 'whole'],
    ],
  ])('answers alike whatever the range is: %s', async (_n, config, told) => {
    const under = async (range: string, ...hidden: string[]) =>
      panelOf(config, source, [range, 'createdAt', ...hidden]);
    const withheld = await under('sinceJuly', 'born');
    expect(Object.keys(withheld.detail.insights as object).sort()).toEqual(
      told,
    );
    expect(await under('sinceApril', 'born')).toEqual(withheld);
    // Shown, the two ranges do not answer alike.
    expect((await under('sinceApril')).detail.insights).not.toEqual(
      (await under('sinceJuly')).detail.insights,
    );
  });

  it.each<[string, AnalysisViewConfig]>([
    [
      'a pie of the months',
      byMonth('createdAt', {
        layout: 'chart',
        chart: { type: 'pie', pie: { category: 'month', value: 'orders' } },
      }),
    ],
    [
      'bars of the warehouses, split by month',
      both({
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          splitBy: 'month',
          series: [{ metric: 'orders' }],
        },
      }),
    ],
  ])('is told whole where no axis runs over them: %s', async (_n, config) => {
    const { detail } = await panelOf(config, source, UNDER['withheld dates']);
    expect(detail.insights).toEqual(
      (await panelOf(config, source)).detail.insights,
    );
  });
});

describe('an answer whose board moved on', () => {
  const never = () => new Promise<never>(() => {});
  const down = () => Promise.reject(new Error('down'));

  /** A panel answered under dates its board withholds, and then lets go of. */
  async function answered(config = byMonth('createdAt', trend)) {
    let aggregate = answers(MONTHS).aggregate!;
    const board = await boardUnder(
      config,
      { aggregate: ((...asked) => aggregate(...asked)) as typeof aggregate },
      ['sinceApril', 'createdAt', 'born'],
    );
    const child = board.runtime.panelRuntime('p0') as AnalysisViewRuntime;
    return {
      ...board,
      child,
      detail: async () =>
        (await inspected(board.engine, board.runtime, { panelId: 'p0' }))
          .panelDetail as ToolJsonObject,
      cleared: async (next: () => Promise<unknown>, status: string) => {
        aggregate = next as typeof aggregate;
        board.runtime.setFilterValue('sinceApril', null);
        board.runtime.apply();
        board.runtime.refresh();
        await expect.poll(() => child.getSnapshot().query.status).toBe(status);
      },
    };
  }

  it.each<[string, AnalysisViewConfig]>([
    ['a card', byMonth('createdAt', trend)],
    ['bars', byMonth('createdAt', { layout: 'chart' })],
  ])(
    'leaves out what the scope it ran under does, until another comes: %s',
    async (_name, config) => {
      const { detail, cleared, child } = await answered(config);
      const before = await detail();
      for (const [next, status] of [
        [never, 'loading'],
        [down, 'error'],
      ] as const) {
        await cleared(next, status);
        expect(child.scopeFilter?.children ?? []).toEqual([]);
        const now = await detail();
        expect(now.queryStatus).toBe(status);
        expect(now.insights).toEqual(before.insights);
        expect(now.result).toEqual(before.result);
        expect(now.warnings).toContain(PERIODS_WITHHELD);
      }

      await cleared(answers(MONTHS).aggregate as never, 'success');
      const after = await detail();
      expect(after.warnings ?? []).not.toContain(PERIODS_WITHHELD);
      expect(after.result).toMatchObject({
        columns: [{ unfinished: SEPTEMBER }, {}],
      });
    },
  );

  // Of an older range nothing says any more which filter set it: one wired
  // since would pass a withheld one's off as its own.
  it('holds back the range of a filter that moved on, and says that it only may be withheld', async () => {
    let aggregate = answers(MONTHS).aggregate!;
    const { engine, runtime } = await boardUnder(
      byMonth('createdAt', trend),
      { aggregate: ((...asked) => aggregate(...asked)) as typeof aggregate },
      ['sinceApril', 'createdAt'],
    );
    aggregate = down;
    runtime.setFilterValue('sinceApril', FILTERS[1]!.default as never);
    runtime.apply();
    await expect
      .poll(() => runtime.panelRuntime('p0')!.getSnapshot().query.status)
      .toBe('error');
    const { panelDetail } = await inspected(engine, runtime, { panelId: 'p0' });
    const { insights, warnings } = panelDetail as ToolJsonObject;
    expect(insights).not.toHaveProperty('period');
    expect(warnings).toContainEqual(
      expect.stringContaining('withheld, or may be now that the board'),
    );
  });

  it('is judged as the question it answers, not as the next one', async () => {
    const { detail, cleared, child } = await answered();
    const { insights } = await detail();
    await cleared(never, 'loading');
    child.edit(analysisConfig());
    child.apply();
    expect(child.getSnapshot().applied.groups).toMatchObject([
      { alias: 'warehouse' },
    ]);
    expect((await detail()).insights).toEqual(insights);
  });

  it('is judged by its scope whatever became of the query', async () => {
    const { engine, runtime, child } = await answered();
    const binding = { engine, runtime } as unknown as DashboardSurfaceBinding;
    const snapshot = child.getSnapshot();
    expect(snapshot.query.status).toBe('success');
    const unscoped = { scopeFilter: null, getSnapshot: () => snapshot };
    expect(
      withholdsPeriods(
        answerOnPanel(binding, 'p0', unscoped as AnalysisViewRuntime),
      ),
    ).toBe(true);
  });

  it.each<[string, keyof typeof UNDER, boolean]>([
    ['no board withholds', 'a withheld warehouse', false],
    ['the board withholds too', 'withheld dates', true],
  ])('is judged under dates of the view’s own: %s', async (_n, under, held) => {
    const own = {
      field: 'createdAt',
      operator: 'between',
      value: FILTERS[0]!.default,
    };
    const { detail } = await panelOf(
      byMonth('createdAt', {
        ...trend,
        filter: { op: 'and', children: [own] },
      } as Partial<AnalysisViewConfig>),
      answers(MONTHS),
      UNDER[under],
    );
    expect('period' in (detail.insights as object)).toBe(!held);
    expect(JSON.stringify(detail).includes(PERIODS_WITHHELD)).toBe(held);
  });
});

describe('the export of a panel', () => {
  const exported = async (...under: readonly string[]) => {
    const { engine, runtime } = await boardUnder(
      byMonth('createdAt'),
      answers(MONTHS),
      under,
    );
    return inspected(
      engine,
      runtime,
      { action: 'export_csv', panelId: 'p0' },
      undefined,
      'view_explore',
    );
  };

  it('marks the month under way, unless the board withholds the dates', async () => {
    const shown = await exported('sinceJuly', 'createdAt');
    expect(shown.preview).toMatchObject([
      expect.anything(),
      expect.not.stringContaining('in progress'),
      expect.stringContaining('in progress'),
    ]);
    expect(shown.warnings).not.toContain(PERIODS_WITHHELD);

    const withheld = await exported('sinceJuly', 'createdAt', 'born');
    expect(withheld.rowCount).toBe(2);
    expect(withheld.warnings).toContain(PERIODS_WITHHELD);
    // One of the two ranges ends before now, the other after it.
    expect(await exported('sinceApril', 'createdAt', 'born')).toEqual(withheld);
  });

  it('marks it in the user’s file all the same, and tells the assistant nothing of it', async () => {
    const { engine, runtime } = await boardUnder(
      byMonth('createdAt'),
      answers(MONTHS),
      ['sinceJuly', 'createdAt', 'born'],
    );
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'it',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const files: string[] = [];
    const tool = createViewEngineTools({
      registry,
      onExportCsv: ({ csv }) => void files.push(csv),
    }).find(({ name }) => name === 'view_export')!;
    const ctx = { signal: new AbortController().signal, callId: 'c1' };
    await tool.confirmation!({ panelId: 'p0' }, ctx);
    const out = await tool.execute({ panelId: 'p0' }, ctx);
    expect(files).toEqual([
      expect.stringMatching(
        /August 2026,300\r\n"?September 2026 \(in progress\)"?,90/,
      ),
    ]);
    expect(out).toMatchObject({ ok: true, rowCount: 2 });
    expect(JSON.stringify(out)).not.toMatch(/2026|in progress/);
  });
});

describe('an answer cut to the byte limit', () => {
  // The first cuts as the tool does, the second as every answer is at last.
  it.each([2_000, 1_000])(
    'still says how many groups there are, in %i bytes',
    async bytes => {
      const engine = new ViewEngine({
        resources: [
          {
            definition: definition(analysisConfig()),
            source: testSource(answers(byWarehouse(40))),
          },
        ],
        store: new MemoryViewStore(),
      });
      const runtime = await engine.open('system:orders:asked0');
      await expect
        .poll(() => runtime.getSnapshot())
        .toMatchObject({ query: { status: 'success' } });
      const out = await inspected(
        engine,
        runtime,
        { include: ['data'], rowLimit: 40 },
        bytes,
      );
      const result = out.result as ToolJsonObject;
      expect(result.rows).not.toHaveLength(40);
      expect(result).toMatchObject({ rowCount: 40, truncated: true });
    },
  );
});

describe('a full board of charts', () => {
  const stages = Array.from({ length: 12 }, (_, at) => `第${at}号中心仓库`);
  const views = {
    funnel: analysisConfig({
      layout: 'chart',
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'group',
            category: 'warehouse',
            value: 'orders',
            order: stages,
          },
        },
      },
    }),
    pie: analysisConfig(pie),
    card: byMonth('createdAt', trend),
    'pie of months': byMonth('createdAt', {
      layout: 'chart',
      chart: { type: 'pie', pie: { category: 'month', value: 'orders' } },
    }),
  };

  /** What a board of these views, in turn, says of its panels. */
  async function fullBoard(
    names: readonly (keyof typeof views)[],
    bindings: readonly object[] = [],
    freshness: 'current' | 'behind' | 'silent' = 'current',
  ) {
    const { engine, runtime } = await boardOf(
      definition(...names.map(name => views[name])),
      {
        aggregate: (
          question: object,
          options?: { onFreshness?: (level: 'current' | 'behind') => void },
        ) => {
          if (freshness !== 'silent') options?.onFreshness?.(freshness);
          return Promise.resolve({
            rows: JSON.stringify(question).includes('month')
              ? stages.map((_, at) => ({
                  month: new Date(Date.UTC(2025, 9 + at)).toISOString(),
                  orders: 123_457 - 10_007 * at,
                }))
              : stages.map((warehouse, at) => ({
                  warehouse,
                  orders: 123_457 - 10_007 * at,
                })),
          }) as never;
        },
      },
      Array.from(
        { length: DEFAULT_RUNTIME_LIMITS.maxDashboardPanels },
        (_, at) => ({
          instanceId: `system:orders:asked${at % names.length}`,
          bindings,
        }),
      ),
    );
    const out = await inspected(engine, runtime);
    return {
      isCut: out.outputTruncated,
      issues: out.issues as readonly ToolJsonObject[] | undefined,
      panels: out.panels as readonly ToolJsonObject[],
      summaries: (out.panels as readonly ToolJsonObject[])
        .map(panel => panel.dataSummary as ToolJsonObject | undefined)
        .filter(summary => summary !== undefined),
    };
  }

  it.each<[string, readonly (keyof typeof views)[]]>([
    ['funnels, pies and cards', ['funnel', 'pie', 'card']],
    ['funnels', ['funnel']],
    ['pies', ['pie']],
  ])('is told whole within the default byte limit: %s', async (_n, names) => {
    const { isCut, summaries } = await fullBoard(names);
    expect(isCut).toBe(false);
    expect(summaries).toHaveLength(24);
  });

  it.each<['behind' | 'silent', string]>([
    ['behind', 'runtime.freshness.behind'],
    ['silent', 'runtime.freshness.unknown'],
  ])(
    'keeps a 24-panel pie board whole under uniform %s freshness by lifting the warning once',
    async (mode, expectedCode) => {
      const { isCut, summaries, issues, panels } = await fullBoard(
        ['pie'],
        [],
        mode,
      );
      expect(isCut).toBe(false);
      expect(summaries).toHaveLength(24);
      expect(issues).toContainEqual({
        severity: 'warning',
        code: expectedCode,
        path: '',
      });
      // No panel repeats the lifted freshness issue.
      expect(panels.every(panel => panel.issues === undefined)).toBe(true);
    },
  );

  it('keeps freshness on the panel when only some panels are behind', async () => {
    let call = 0;
    const { engine, runtime } = await boardOf(
      definition(views.pie),
      {
        aggregate: (
          _question: object,
          options?: { onFreshness?: (level: 'current' | 'behind') => void },
        ) => {
          call += 1;
          options?.onFreshness?.(call === 1 ? 'behind' : 'current');
          return Promise.resolve({
            rows: stages.slice(0, 3).map((warehouse, at) => ({
              warehouse,
              orders: 100 - at * 10,
            })),
          }) as never;
        },
      },
      [
        { instanceId: 'system:orders:asked0', bindings: [] },
        { instanceId: 'system:orders:asked0', bindings: [] },
      ],
    );
    const out = await inspected(engine, runtime);
    expect(out.issues).toBeUndefined();
    const panels = out.panels as readonly ToolJsonObject[];
    expect(panels[0]?.issues).toEqual([
      {
        severity: 'warning',
        code: 'runtime.freshness.behind',
        path: 'panels.0',
      },
    ]);
    expect(panels[1]?.issues).toBeUndefined();
  });

  it.each<[string, readonly (keyof typeof views)[], readonly object[]]>([
    ['pies of months', ['pie of months'], []],
    [
      'funnels and pies under two filters',
      ['funnel', 'pie'],
      [
        { dashboardField: 'sinceJuly', panelField: 'createdAt' },
        { dashboardField: 'where', panelField: 'warehouse' },
      ],
    ],
  ])(
    'keeps the counts of every panel where its lists do not fit: %s',
    async (_n, names, bindings) => {
      const { isCut, summaries } = await fullBoard(names, bindings);
      expect(isCut).toBe(true);
      expect(summaries).toHaveLength(24);
      for (const summary of summaries) {
        expect(summary).toMatchObject(
          summary.chartType === 'pie'
            ? { sliceCount: 8, total: expect.any(Number) }
            : { stageCount: 12 },
        );
        expect(summary).not.toHaveProperty('topSlices');
        expect(summary).not.toHaveProperty('stages');
      }
    },
  );
});
