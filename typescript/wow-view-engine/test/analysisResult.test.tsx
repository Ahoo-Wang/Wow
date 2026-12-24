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
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  AggregationExpressionType,
  AggregationDateUnit,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { act, renderHook, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  defaultRuntimeEnvironment,
  projectAnalysis,
  validateAnalysis,
  type AnalysisViewConfig,
  type ViewInstance,
  type ViewRuntime,
} from '../src/index.js';
import { drawnAnalysis } from '../src/analysis/drawnChart.js';
import { AUTO_APPLY_DELAY_MS } from '../src/runtime/autoApply.js';
import {
  useAnalysisEditor,
  useAnalysisResult,
  useOpenView,
  useViewRuntime,
} from '../src/react/index.js';
import {
  analysisConfig,
  dailyOrdersDefinition,
  namedOrdersDefinition,
  ordersDefinition,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { settle } from './fixtures/ui.js';

const analysisView: ViewInstance = {
  id: 'orders-1',
  definitionId: 'orders',
  title: 'By warehouse',
  scope: 'personal',
  revision: '1',
  config: analysisConfig(),
};

/**
 * The orders fixture with a second dimension to split by: the fixture
 * declares only `warehouse` as groupable, and the one group in force is
 * never on offer.
 */
function twoDimensions() {
  return ordersDefinition({
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
      ],
    },
  });
}

/** The controller over an opened analysis, with the workbench's drill stubbed. */
async function opened(canDrill = true) {
  const source = testSource();
  const engine = new ViewEngine({
    resources: resourcesOf([twoDimensions()], () => source),
    store: new MemoryViewStore({ instances: [analysisView] }),
  });
  const drill = vi.fn();
  const follow = vi.fn();
  const hook = renderHook(() => {
    const open = useOpenView(engine, 'orders-1');
    const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
    const state = useViewRuntime(runtime);
    const analysis = useAnalysisEditor(runtime);
    return {
      runtime,
      analysis,
      result: useAnalysisResult(runtime, {
        analysis,
        workbench: {
          state,
          canDrill,
          drill,
          follow,
        },
      }),
    };
  });
  await waitFor(() => expect(hook.result.current.result.view).not.toBeNull());
  return { ...hook, source, drill, follow };
}

describe('useAnalysisResult', () => {
  it('draws nothing and offers nothing without a runtime', () => {
    const { result } = renderHook(() =>
      useAnalysisResult(null, {
        analysis: useAnalysisEditor(null),
        workbench: {
          state: null,
          canDrill: true,
          drill: () => {},
          follow: () => {},
        },
      }),
    );
    expect(result.current.view).toBeNull();
    expect(result.current.ran).toBeUndefined();
    expect(result.current.pickable).toBe(false);
    expect(result.current.followUp({ warehouse: 'CN' })).toBeNull();
  });

  it('offers the records, a split and a focus on a group, in that order', async () => {
    const { result } = await opened();
    const followUp = result.current.result.followUp({
      warehouse: 'CN',
      orders: 2,
    });
    expect(followUp?.actions.map(action => action.kind)).toEqual([
      'records',
      'split',
      'focus',
    ]);
    // Named dimension by dimension: the warehouse's one condition, as the
    // applied bar names it.
    expect(followUp?.groups).toHaveLength(1);
    expect(followUp?.groups[0].conditions).toMatchObject([
      { field: 'warehouse', value: { kind: 'text', value: 'CN' } },
    ]);
    // What the two views a follow-up opens are of: the definition's records,
    // and this view.
    expect(
      followUp?.actions.map(action => [
        action.kind,
        'subject' in action ? action.subject : undefined,
      ]),
    ).toEqual([
      ['records', 'Orders'],
      ['split', 'By warehouse'],
      ['focus', 'By warehouse'],
    ]);
    // A split is by a field the result is not grouped by already.
    const split = followUp?.actions.find(action => action.kind === 'split');
    const fields =
      split?.kind === 'split' ? split.options.map(option => option.field) : [];
    expect(fields).toEqual(['status']);
  });

  it('offers no records where the workbench cannot open them', async () => {
    const { result } = await opened(false);
    expect(
      result.current.result
        .followUp({ warehouse: 'CN' })
        ?.actions.map(action => action.kind),
    ).toEqual(['split', 'focus']);
  });

  it('opens the records, follows the group, or splits it', async () => {
    const { result, source, drill, follow } = await opened();
    const actions = result.current.result.followUp({
      warehouse: 'CN',
    })!.actions;
    const run = (kind: string, field?: string) => {
      const action = actions.find(entry => entry.kind === kind)!;
      if (action.kind === 'split')
        action.run(field ?? action.options[0].field, `named ${kind}`);
      else action.run(`named ${kind}`);
    };
    const row = [expect.objectContaining({ field: 'warehouse' })];

    run('records');
    // Named by the menu, and by what the records are once the group goes.
    expect(drill).toHaveBeenCalledWith(row, 'named records', 'Orders');

    // Only this group: the question that ran, narrowed, handed to the
    // workbench as a view of its own — this one is neither edited nor run.
    const before = vi.mocked(source.aggregate).mock.calls.length;
    run('focus');
    expect(follow).toHaveBeenCalledTimes(1);
    const [config, title, conditions, subject] = follow.mock.calls[0];
    expect(title).toBe('named focus');
    expect(subject).toBe(result.current.runtime?.getSnapshot().title);
    expect(conditions).toEqual(row);
    expect(config).toMatchObject({
      kind: 'analysis',
      groups: [expect.objectContaining({ field: 'warehouse' })],
      layout: result.current.analysis.layout,
      filter: { op: 'and', children: row },
    });
    expect(result.current.runtime?.getSnapshot().dirty).toBe(false);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);

    // Split: the group narrowed to, asked again by the dimension chosen —
    // beside this view too, which stays as it ran.
    run('split');
    expect(follow).toHaveBeenCalledTimes(2);
    const [split, splitTitle, splitConditions] = follow.mock.calls[1];
    expect(splitTitle).toBe('named split');
    expect(splitConditions).toEqual(row);
    expect(split).toMatchObject({
      kind: 'analysis',
      groups: [expect.objectContaining({ field: 'status' })],
      filter: { op: 'and', children: row },
      sort: [],
    });
    expect(result.current.runtime?.getSnapshot().dirty).toBe(false);
    expect(
      result.current.runtime
        ?.getSnapshot()
        .applied.groups.map(group => group.field),
    ).toEqual(['warehouse']);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);

    // A field that is no dimension here opens nothing.
    const offer = actions.find(entry => entry.kind === 'split')!;
    if (offer.kind === 'split') offer.run('nowhere', 'named nothing');
    expect(follow).toHaveBeenCalledTimes(2);
  });

  it('redraws for a type picked, and never runs for it', async () => {
    const { result, source } = await opened();
    const before = vi.mocked(source.aggregate).mock.calls.length;

    result.current.result.choose('pie');
    await waitFor(() => expect(result.current.result.picked).toBe('pie'));
    expect(result.current.analysis.layout).toBe('chart');
    expect(result.current.result.chartData?.type).toBe('pie');

    result.current.result.choose('table');
    await waitFor(() => expect(result.current.result.picked).toBe('table'));
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
  });

  /**
   * The picker's own path to a type, beside the editor's `setChartType`:
   * bars of the total picked as a pie are a pie of the total, not of the
   * first metric (audit P0-10).
   */
  it('keeps the metric the chart measured when a type is picked', async () => {
    const source = testSource();
    const totals: ViewInstance = {
      ...analysisView,
      id: 'orders-totals',
      config: analysisConfig({
        metrics: [
          { alias: 'orders', type: AggregationMetricType.COUNT },
          {
            alias: 'total',
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
        ],
        layout: 'chart',
        chart: {
          type: 'bar',
          cartesian: { x: 'warehouse', series: [{ metric: 'total' }] },
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([twoDimensions()], () => source),
      store: new MemoryViewStore({ instances: [totals] }),
    });
    const { result } = renderHook(() => {
      const open = useOpenView(engine, 'orders-totals');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return {
        analysis,
        result: useAnalysisResult(runtime, {
          analysis,
          workbench: {
            state,
            canDrill: true,
            drill: vi.fn(),
            follow: vi.fn(),
          },
        }),
      };
    });
    await waitFor(() => expect(result.current.result.view).not.toBeNull());

    result.current.result.choose('pie');
    await waitFor(() => expect(result.current.result.picked).toBe('pie'));
    expect(result.current.analysis.chart.pie?.value).toBe('total');
  });

  it('asks for the whole once when a trend card is switched to read it', async () => {
    // A monthly analysis drawn as bars asks one query; its whole is asked
    // only when something draws it — here, a metric card over a trend.
    const source = testSource();
    const monthly: ViewInstance = {
      ...analysisView,
      id: 'orders-monthly',
      config: analysisConfig({
        groups: [
          {
            alias: 'month',
            field: 'createdAt',
            type: AggregationGroupType.DATE_HISTOGRAM,
            unit: AggregationDateUnit.MONTH,
          },
        ],
        layout: 'chart',
        chart: {
          type: 'bar',
          cartesian: { x: 'month', series: [{ metric: 'orders' }] },
        },
      }),
    };
    const clock = testEnvironment();
    const engine = new ViewEngine({
      resources: resourcesOf([namedOrdersDefinition()], () => source),
      store: new MemoryViewStore({ instances: [monthly] }),
      environment: clock.environment,
    });
    // Nothing more is on its way: past the debounce an edit would run
    // after, and past the effects and promises a run would start from.
    const quiet = async () => {
      act(() => clock.advance(AUTO_APPLY_DELAY_MS));
      await settle();
    };
    const { result } = renderHook(() => {
      const open = useOpenView(engine, 'orders-monthly');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return {
        analysis,
        result: useAnalysisResult(runtime, {
          analysis,
          workbench: {
            state,
            canDrill: true,
            drill: vi.fn(),
            follow: vi.fn(),
          },
        }),
      };
    });
    await waitFor(() => expect(result.current.result.view).not.toBeNull());
    const grouped = vi.mocked(source.aggregate).mock.calls.length;
    expect(result.current.result.view?.overall).toBeUndefined();

    // Read as its last period — the default — the card is one of the rows
    // that came back: it redraws, and nothing is asked.
    result.current.analysis.updateChart({
      type: 'metric',
      metric: { metric: 'orders', trend: { x: 'month' } },
    });
    await waitFor(() =>
      expect(result.current.result.chartData).toMatchObject({
        type: 'metric',
      }),
    );
    expect(result.current.result.chartData).not.toHaveProperty('whole');
    await quiet();
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(grouped);

    // Switched to the whole in the options, it runs once for it.
    result.current.analysis.updateChart({
      type: 'metric',
      metric: { metric: 'orders', trend: { x: 'month', headline: 'whole' } },
    });
    // One run, and it brought the whole.
    await waitFor(() =>
      expect(result.current.result.view?.overall).toBeDefined(),
    );
    const calls = vi.mocked(source.aggregate).mock.calls.slice(grouped);
    expect(calls.some(([query]) => query.groupBy === undefined)).toBe(true);
    expect(result.current.result.chartData).toMatchObject({
      type: 'metric',
      value: result.current.result.view?.overall?.orders,
    });

    // Asked once: the config that ran asked for the whole, so nothing runs
    // again on its own.
    const settled = vi.mocked(source.aggregate).mock.calls.length;
    await quiet();
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(settled);
  });

  /**
   * A view saved with a chart that is refused runs nothing, so there are no
   * rows to redraw. The status line opens the picker, and a pick there used
   * to do nothing at all: it is fitted to the draft's shape instead, which
   * makes the view valid, and it runs.
   */
  describe('a pick with no rows', () => {
    /** A funnel over the warehouse, saved with the stages given. */
    const funnelOf = (value: string, order: string[]) =>
      analysisConfig({
        metrics: [
          { alias: 'orders', type: AggregationMetricType.COUNT },
          {
            alias: 'avg',
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.AVG,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
        ],
        layout: 'chart',
        chart: {
          type: 'funnel',
          funnel: {
            stages: { from: 'group', category: 'warehouse', value, order },
          },
        },
      });

    async function broken(config: AnalysisViewConfig) {
      const source = testSource();
      const engine = new ViewEngine({
        resources: resourcesOf(
          [
            ordersDefinition({
              analysis: {
                count: true,
                fields: [
                  {
                    field: 'warehouse',
                    groups: [AggregationGroupType.TERMS],
                    functions: [],
                  },
                  {
                    field: 'amount',
                    groups: [],
                    functions: [
                      AggregationFunction.SUM,
                      AggregationFunction.AVG,
                    ],
                  },
                ],
              },
            }),
          ],
          () => source,
        ),
        store: new MemoryViewStore({
          instances: [{ ...analysisView, id: 'orders-broken', config }],
        }),
      });
      const hook = renderHook(() => {
        const open = useOpenView(engine, 'orders-broken');
        const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
        const state = useViewRuntime(runtime);
        const analysis = useAnalysisEditor(runtime);
        return {
          runtime,
          analysis,
          result: useAnalysisResult(runtime, {
            analysis,
            workbench: {
              state,
              canDrill: true,
              drill: vi.fn(),
              follow: vi.fn(),
            },
          }),
        };
      });
      await waitFor(() => expect(hook.result.current.runtime).not.toBeNull());
      // Refused: nothing ran, nothing to draw.
      expect(
        hook.result.current.analysis.issues.map(found => found.code),
      ).not.toEqual([]);
      expect(source.aggregate).not.toHaveBeenCalled();
      expect(hook.result.current.result.view).toBeNull();
      return { ...hook, source };
    }

    it('offers what the draft’s shape draws, and the stages its chart names', async () => {
      const { result } = await broken(funnelOf('orders', ['CN']));
      const { fits } = result.current.result;
      expect(fits.bar).toMatchObject({ available: true, recommended: true });
      expect(fits.funnel).toEqual({
        available: false,
        reason: 'chart.fit.needs-two-stages',
      });
      expect(fits.metric.reason).toBe('chart.fit.needs-no-dimension');
    });

    it('fits a type picked to the draft, and runs', async () => {
      const { result, source } = await broken(funnelOf('orders', ['CN']));
      result.current.result.choose('bar');
      await waitFor(() => expect(result.current.result.view).not.toBeNull());
      expect(source.aggregate).toHaveBeenCalledTimes(1);
      expect(result.current.analysis.issues).toEqual([]);
      expect(result.current.result.picked).toBe('bar');
      expect(result.current.analysis.chart.cartesian).toMatchObject({
        x: 'warehouse',
      });
      // Applied: the bar is what ran.
      expect(result.current.runtime?.getSnapshot().applied.chart.type).toBe(
        'bar',
      );
    });

    it('takes the table as the way out, and leaves the chart as it was saved', async () => {
      const { result, source } = await broken(funnelOf('orders', ['CN']));
      result.current.result.choose('table');
      await waitFor(() => expect(result.current.result.view).not.toBeNull());
      expect(source.aggregate).toHaveBeenCalledTimes(1);
      expect(result.current.result.picked).toBe('table');
      // Under the table the chart is not judged (D20), so nothing had to be
      // replaced for the table to run: the funnel is still the author's.
      expect(result.current.analysis.chart.type).toBe('funnel');
      expect(result.current.analysis.issues).toEqual([]);
    });

    it('measures a funnel of averages with the count instead', async () => {
      const { result, source } = await broken(funnelOf('avg', ['CN', 'JP']));
      expect(result.current.analysis.issues.map(found => found.code)).toContain(
        'chart.funnel.not-additive',
      );
      // The count adds up, so the funnel is offered, and picked it counts.
      expect(result.current.result.fits.funnel.available).toBe(true);
      result.current.result.choose('funnel');
      await waitFor(() => expect(result.current.result.view).not.toBeNull());
      expect(source.aggregate).toHaveBeenCalledTimes(1);
      expect(result.current.analysis.chart.funnel?.stages).toMatchObject({
        value: 'orders',
        order: ['CN', 'JP'],
      });
    });

    it('leaves the run to Apply while the draft holds another edit', async () => {
      const { result, source } = await broken(funnelOf('orders', ['CN']));
      result.current.analysis.setLimit(10);
      await waitFor(() => expect(result.current.analysis.pending).toBe(true));
      result.current.result.choose('bar');
      await waitFor(() =>
        expect(result.current.analysis.chart.type).toBe('bar'),
      );
      expect(result.current.analysis.issues).toEqual([]);
      expect(source.aggregate).not.toHaveBeenCalled();
      result.current.analysis.submit();
      await waitFor(() => expect(result.current.result.view).not.toBeNull());
    });
  });
});

describe('a follow-up over a span of the time axis (D33 Q52)', () => {
  const DAY = 86_400_000;
  const first = Date.UTC(2026, 8, 1);
  const last = first + 2 * DAY;

  /** The orders by day and warehouse, opened, with the workbench stubbed. */
  async function daily() {
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([dailyOrdersDefinition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            ...analysisView,
            config: analysisConfig({
              groups: [
                {
                  alias: 'day',
                  field: 'createdAt',
                  type: AggregationGroupType.DATE_HISTOGRAM,
                  unit: AggregationDateUnit.DAY,
                },
                {
                  alias: 'warehouse',
                  field: 'warehouse',
                  type: AggregationGroupType.TERMS,
                },
              ],
            }),
          },
        ],
      }),
      // Days cut at UTC midnights, whatever zone runs the suite.
      environment: defaultRuntimeEnvironment({ timeZone: 'UTC' }),
    });
    const drill = vi.fn();
    const follow = vi.fn();
    const hook = renderHook(() => {
      const open = useOpenView(engine, 'orders-1');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return useAnalysisResult(runtime, {
        analysis,
        workbench: {
          state,
          canDrill: true,
          drill,
          follow,
        },
      });
    });
    await waitFor(() => expect(hook.result.current.view).not.toBeNull());
    return { ...hook, drill, follow };
  }

  const span = {
    field: 'createdAt',
    operator: FilterOperator.BETWEEN,
    value: {
      type: 'absolute',
      from: new Date(first).toISOString(),
      to: new Date(last + DAY - 1).toISOString(),
      timeZone: 'UTC',
    },
  };

  it('reads the buckets from one end to the other as one range', async () => {
    const { result } = await daily();
    // Brushed along the axis: the series are no part of it.
    const followUp = result.current.followUp({ day: first }, { day: last });
    expect(followUp?.groups).toHaveLength(1);
    // Three whole days, read as the first and the last.
    expect(followUp?.groups[0].conditions).toMatchObject([
      {
        field: 'createdAt',
        value: {
          kind: 'periods',
          unit: AggregationDateUnit.DAY,
          timeZone: 'UTC',
        },
      },
    ]);
    // The same menu a group gets; every groupable field is grouped already,
    // so nothing to split by.
    expect(followUp?.actions.map(action => action.kind)).toEqual([
      'records',
      'focus',
    ]);
    // Nothing spans time between two warehouses: no menu at all.
    expect(
      result.current.followUp({ warehouse: 'CN' }, { warehouse: 'JP' }),
    ).toBeNull();
  });

  it('opens the records of the stretch, or the question over it alone', async () => {
    const { result, drill, follow } = await daily();
    const actions = result.current.followUp(
      { day: last },
      { day: first },
    )!.actions;
    const records = actions.find(action => action.kind === 'records');
    if (records?.kind === 'records') records.run('named records');
    expect(drill).toHaveBeenCalledWith([span], 'named records', 'Orders');
    const focus = actions.find(action => action.kind === 'focus');
    if (focus?.kind === 'focus') focus.run('named focus');
    // The same question, narrowed to the stretch: every dimension kept.
    expect(follow.mock.calls[0]?.[0]).toMatchObject({
      groups: [{ alias: 'day' }, { alias: 'warehouse' }],
      filter: { op: 'and', children: [span] },
    });
  });
});

describe('swapping x and splitBy on a folded split (#8056)', () => {
  it('re-asks the split whole by the new axis and never reads the old axis whole under the new one', async () => {
    const DAY = 86_400_000;
    const BASE = Date.UTC(2026, 0, 1);
    const days = Array.from({ length: 9 }, (_, i) => BASE + i * DAY);
    const shops = Array.from({ length: 9 }, (_, i) => `S${i + 1}`);
    const grid = days.flatMap((day, d) =>
      shops.map((warehouse, s) => ({
        day,
        warehouse,
        orders: (d + 1) * 10 + (s + 1),
      })),
    );
    const wholeByDay = days.map((day, d) => ({
      day,
      orders: shops.reduce((sum, _, s) => sum + (d + 1) * 10 + (s + 1), 0),
    }));
    const wholeByShop = shops.map((warehouse, s) => ({
      warehouse,
      orders: days.reduce((sum, _, d) => sum + (d + 1) * 10 + (s + 1), 0),
    }));
    const aggregate = vi.fn((query: { groupBy?: { alias?: string }[] }) => {
      const aliases = (query.groupBy ?? []).map(group => group.alias);
      if (aliases.length === 1 && aliases[0] === 'day')
        return Promise.resolve({ rows: wholeByDay });
      if (aliases.length === 1 && aliases[0] === 'warehouse')
        return Promise.resolve({ rows: wholeByShop });
      return Promise.resolve({ rows: grid });
    });
    const engine = new ViewEngine({
      resources: resourcesOf([dailyOrdersDefinition()], () =>
        testSource({ aggregate }),
      ),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'split-swap',
            definitionId: 'orders',
            title: 'Split swap',
            scope: 'personal',
            revision: '1',
            config: analysisConfig({
              layout: 'chart',
              groups: [
                {
                  alias: 'day',
                  field: 'createdAt',
                  type: AggregationGroupType.DATE_HISTOGRAM,
                  unit: AggregationDateUnit.DAY,
                },
                {
                  alias: 'warehouse',
                  field: 'warehouse',
                  type: AggregationGroupType.TERMS,
                },
              ],
              chart: {
                type: 'bar',
                cartesian: {
                  x: 'day',
                  splitBy: 'warehouse',
                  series: [{ metric: 'orders' }],
                },
              },
            }),
          },
        ],
      }),
    });
    const hook = renderHook(() => {
      const open = useOpenView(engine, 'split-swap');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      const result = useAnalysisResult(runtime, {
        analysis,
        workbench: {
          state,
          canDrill: false,
          drill: () => undefined,
          follow: () => undefined,
        },
      });
      return { runtime, analysis, result };
    });

    await waitFor(() => expect(aggregate).toHaveBeenCalledTimes(2));
    const initial = hook.result.current.result.chartData;
    expect(initial?.type).toBe('cartesian');
    if (initial?.type !== 'cartesian') throw new Error('expected cartesian');
    const initialOther = initial.series.find(entry => entry.other);
    expect(initialOther).toBeDefined();
    expect(initial.points[0]?.values[initialOther!.key]).toBeTypeOf('number');

    // Swap x and splitBy in the draft: both fold past the 8-colour palette,
    // so useAnalysisResult must re-ask the whole grouped by `warehouse`.
    act(() => {
      hook.result.current.runtime!.edit({
        chart: {
          type: 'bar',
          cartesian: {
            x: 'warehouse',
            splitBy: 'day',
            series: [{ metric: 'orders' }],
          },
        },
      });
    });

    await waitFor(() => expect(aggregate).toHaveBeenCalledTimes(4));
    const lastWhole = aggregate.mock.calls[3]?.[0] as {
      groupBy?: { alias?: string }[];
    };
    expect(lastWhole.groupBy?.map(group => group.alias)).toEqual(['warehouse']);
    await waitFor(() => {
      const swapped = hook.result.current.result.chartData;
      expect(swapped?.type).toBe('cartesian');
      if (swapped?.type !== 'cartesian') throw new Error('expected cartesian');
      const swappedOther = swapped.series.find(entry => entry.other);
      expect(swappedOther).toBeDefined();
      // Every point's "Other" value is computed from the warehouse whole, never null.
      for (const point of swapped.points)
        expect(point.values[swappedOther!.key]).toBeTypeOf('number');
    });
  });
});

describe('replacing a funnel stage dimension', () => {
  it('clears funnel stage order when replacing the stage dimension via useAnalysisEditor', async () => {
    const base = ordersDefinition();
    const def = ordersDefinition({
      analysis: {
        ...base.analysis!,
        fields: [
          ...base.analysis!.fields,
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
    });
    const engine = new ViewEngine({
      resources: resourcesOf([def], () => testSource()),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'funnel-swap',
            definitionId: 'orders',
            title: 'Funnel by status',
            scope: 'personal',
            revision: '1',
            config: analysisConfig({
              layout: 'chart',
              groups: [
                {
                  alias: 'status',
                  field: 'status',
                  type: AggregationGroupType.TERMS,
                },
              ],
              chart: {
                type: 'funnel',
                funnel: {
                  stages: {
                    from: 'group',
                    category: 'status',
                    value: 'orders',
                    order: ['NEW', 'PAID'],
                  },
                },
              },
            }),
          },
        ],
      }),
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open(
      'funnel-swap',
    )) as ViewRuntime<AnalysisViewConfig>;

    const { result } = renderHook(() => useAnalysisEditor(runtime));
    act(() => {
      result.current.addGroup({
        type: AggregationGroupType.TERMS,
        field: 'warehouse',
        alias: 'wh',
      });
    });
    act(() => {
      result.current.removeGroup(0);
    });

    const draft = runtime.getSnapshot().draft;
    expect(draft.chart.funnel?.stages).toEqual({
      from: 'group',
      category: 'wh',
      value: 'orders',
      order: [],
    });
    expect(validateAnalysis(def, draft, builtinFieldKindRegistry)).toEqual([
      expect.objectContaining({
        code: 'chart.funnel.too-few-stages',
        path: ['chart', 'funnel', 'stages', 'order'],
      }),
    ]);
    const projected = projectAnalysis(def, draft, [
      { wh: 'SH', orders: 7 },
      { wh: 'BJ', orders: 3 },
    ]);
    expect(projected.chart).toEqual({ type: 'funnel', stages: [] });
  });

  it('keeps a calendar drawn over daily rows when the draft changes the same alias to month before Apply (#10782)', async () => {
    const def = dailyOrdersDefinition();
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([def], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'cal-day',
            definitionId: def.id,
            title: 'Orders by day',
            scope: 'personal',
            revision: '1',
            config: analysisConfig({
              layout: 'chart',
              groups: [
                {
                  alias: 'day',
                  field: 'createdAt',
                  type: AggregationGroupType.DATE_HISTOGRAM,
                  unit: AggregationDateUnit.DAY,
                },
              ],
              metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
              chart: {
                type: 'calendar',
                calendar: { date: 'day', value: 'orders' },
              },
            }),
          },
        ],
      }),
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open(
      'cal-day',
    )) as ViewRuntime<AnalysisViewConfig>;
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );

    const { result } = renderHook(() => {
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      const view = useAnalysisResult(runtime, {
        analysis,
        workbench: { state, canDrill: false, drill: vi.fn(), follow: vi.fn() },
      });
      return { state, analysis, view };
    });

    expect(result.current.view.chart).toEqual({
      type: 'calendar',
      calendar: { date: 'day', value: 'orders' },
    });

    // Change the dimension from day to month in place, keeping alias 'day'.
    act(() => {
      result.current.analysis.updateGroup(0, {
        alias: 'day',
        field: 'createdAt',
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.MONTH,
      });
    });

    // Draft's own calendar cleared `date` because month doesn't fit a calendar,
    // but the rows on screen still ran by day so both useAnalysisResult and
    // drawnAnalysis keep `calendar.date === 'day'` until Apply.
    expect(runtime.getSnapshot().draft.chart.calendar?.date).toBe('');
    expect(result.current.view.chart).toEqual({
      type: 'calendar',
      calendar: { date: 'day', value: 'orders' },
    });
    expect(drawnAnalysis(runtime.getSnapshot())?.drawn.chart).toEqual({
      type: 'calendar',
      calendar: { date: 'day', value: 'orders' },
    });
    engine.dispose();
  });

  it('keeps a pie drawn over summed rows when the draft changes the same alias to avg before Apply (#10782)', async () => {
    const base = ordersDefinition();
    const def = ordersDefinition({
      analysis: {
        ...base.analysis!,
        fields: base.analysis!.fields.map(field =>
          field.field === 'amount'
            ? {
                ...field,
                functions: [AggregationFunction.SUM, AggregationFunction.AVG],
              }
            : field,
        ),
      },
    });
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([def], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'pie-sum',
            definitionId: def.id,
            title: 'Amount by warehouse',
            scope: 'personal',
            revision: '1',
            config: analysisConfig({
              layout: 'chart',
              groups: [
                {
                  alias: 'warehouse',
                  field: 'warehouse',
                  type: AggregationGroupType.TERMS,
                },
              ],
              metrics: [
                {
                  type: AggregationMetricType.NUMERIC,
                  function: AggregationFunction.SUM,
                  expression: {
                    type: AggregationExpressionType.FIELD,
                    field: 'amount',
                  },
                  alias: 'total',
                },
              ],
              chart: {
                type: 'pie',
                pie: { category: 'warehouse', value: 'total' },
              },
            }),
          },
        ],
      }),
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open(
      'pie-sum',
    )) as ViewRuntime<AnalysisViewConfig>;
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );

    const { result } = renderHook(() => {
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      const view = useAnalysisResult(runtime, {
        analysis,
        workbench: { state, canDrill: false, drill: vi.fn(), follow: vi.fn() },
      });
      return { state, analysis, view };
    });

    act(() => {
      result.current.analysis.updateMetric(0, {
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.AVG,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
        alias: 'total',
      });
    });

    expect(runtime.getSnapshot().draft.chart.pie?.value).toBe('');
    expect(result.current.view.chart).toEqual({
      type: 'pie',
      pie: { category: 'warehouse', value: 'total' },
    });
    expect(drawnAnalysis(runtime.getSnapshot())?.drawn.chart).toEqual({
      type: 'pie',
      pie: { category: 'warehouse', value: 'total' },
    });
    engine.dispose();
  });
});

describe('carrying the lead metric into an unvisited family (#10774)', () => {
  const threeMetrics = [
    {
      alias: 'orders',
      type: AggregationMetricType.COUNT,
    },
    {
      alias: 'average',
      type: AggregationMetricType.NUMERIC,
      function: AggregationFunction.AVG,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
    },
    {
      alias: 'total',
      type: AggregationMetricType.NUMERIC,
      function: AggregationFunction.SUM,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
    },
  ] as const;

  function multiMetricDef() {
    const base = ordersDefinition();
    return ordersDefinition({
      analysis: {
        ...base.analysis!,
        fields: [
          ...base.analysis!.fields,
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
    });
  }

  it('keeps total when switching bars to funnel or scatter, and heatmap over two groups to split bars', async () => {
    const def = multiMetricDef();
    const engine = new ViewEngine({
      resources: resourcesOf([def], () => testSource()),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'bars-total',
            definitionId: 'orders',
            title: 'Bars of total',
            scope: 'personal',
            revision: '1',
            config: analysisConfig({
              layout: 'chart',
              metrics: [...threeMetrics],
              chart: {
                type: 'bar',
                cartesian: {
                  x: 'warehouse',
                  series: [{ metric: 'total' }],
                },
              },
            }),
          },
          {
            id: 'heatmap-total',
            definitionId: 'orders',
            title: 'Heatmap of total',
            scope: 'personal',
            revision: '1',
            config: analysisConfig({
              layout: 'chart',
              groups: [
                {
                  alias: 'warehouse',
                  field: 'warehouse',
                  type: AggregationGroupType.TERMS,
                },
                {
                  alias: 'status',
                  field: 'status',
                  type: AggregationGroupType.TERMS,
                },
              ],
              metrics: [...threeMetrics],
              chart: {
                type: 'heatmap',
                heatmap: { x: 'warehouse', y: 'status', value: 'total' },
              },
            }),
          },
        ],
      }),
      environment: testEnvironment().environment,
    });

    const barsRuntime = (await engine.open(
      'bars-total',
    )) as ViewRuntime<AnalysisViewConfig>;
    const barsEditor = renderHook(() => useAnalysisEditor(barsRuntime));

    act(() => {
      barsEditor.result.current.setChartType('funnel');
    });
    expect(barsRuntime.getSnapshot().draft.chart.funnel?.stages).toMatchObject({
      from: 'group',
      value: 'total',
    });

    // Switch back to bars, then to unvisited scatter.
    act(() => {
      barsEditor.result.current.setChartType('bar');
    });
    act(() => {
      barsEditor.result.current.setChartType('scatter');
    });
    const scatter = barsRuntime.getSnapshot().draft.chart.scatter;
    expect([scatter?.x, scatter?.y]).toContain('total');

    // Two dimensions: heatmap of total switched to unvisited split bars.
    const heatRuntime = (await engine.open(
      'heatmap-total',
    )) as ViewRuntime<AnalysisViewConfig>;
    const heatEditor = renderHook(() => useAnalysisEditor(heatRuntime));
    act(() => {
      heatEditor.result.current.setChartType('bar');
    });
    expect(
      heatRuntime
        .getSnapshot()
        .draft.chart.cartesian?.series.map(series => series.metric),
    ).toEqual(['total']);
  });
});
