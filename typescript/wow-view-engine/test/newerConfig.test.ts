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
 * A view saved by a newer engine, opened by this one (model.md「新引擎写的配置
 * 在旧引擎里」): Wow minors run mixed, and two applications — or a stale tab —
 * share one view store. A member this engine does not know is carried
 * through open → edit → save untouched; a value of a closed set it does not
 * know is an admission error that keeps the view as stored, so nothing the
 * newer engine wrote is ever dropped by the older one.
 */

import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  isViewCommandError,
  type AnalysisGroup,
  type AnalysisMetric,
  type ChartSpec,
  type ChartType,
  type DashboardField,
  type DashboardViewConfig,
  type PanelClick,
  type RecordColumn,
  type RecordSort,
  type RecordSummary,
  type RecordViewConfig,
  type RecordViewRuntime,
  type ViewConfig,
  type ViewInstance,
} from '../src/index.js';
import {
  fitChartSlots,
  havingRows,
  switchChartType,
  withHavingRows,
} from '../src/analysis/index.js';
import {
  bindPanel,
  clickDraftOf,
  draftedClick,
  movePanelToTab,
  placePanelIn,
  retypeFilter,
  setFilterMultiple,
  type MappingSources,
} from '../src/dashboard/index.js';
import {
  recordColumns,
  recordSort,
  recordSummaries,
} from '../src/react/recordDraft.js';
import {
  repinned,
  resized,
  shown,
  withColumnsShown,
} from '../src/react/recordColumns.js';
import { cycledSort, repairing } from '../src/react/recordEdits.js';
import type { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  HavingExpressionType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';

function engineOver(store: MemoryViewStore): ViewEngine {
  return new ViewEngine({
    resources: resourcesOf([ordersDefinition()], () => testSource()),
    store,
    environment: testEnvironment().environment,
  });
}

function stored(config: unknown): ViewInstance {
  return {
    id: 'newer',
    definitionId: 'orders',
    title: 'Saved by a newer engine',
    scope: 'personal',
    revision: '1',
    config: config as ViewConfig,
  };
}

describe('a view a newer engine saved', () => {
  it('keeps the members this engine does not know through open, edit and save', async () => {
    const base = recordConfig();
    const newer = {
      ...base,
      // A member of the config, and one on a part of it, that a later
      // minor added and this engine has never heard of.
      grouping: { field: 'status', collapsed: true },
      table: {
        ...base.table,
        columns: [{ field: 'id', wrap: 'never' }, { field: 'amount' }],
      },
    };
    const store = new MemoryViewStore({ instances: [stored(newer)] });
    const engine = engineOver(store);

    const runtime = (await engine.open('newer')) as RecordViewRuntime;
    await nextTask();
    expect(runtime.getSnapshot().issues).toEqual([]);
    expect(runtime.getSnapshot().dirty).toBe(false);

    runtime.edit({
      sort: [{ field: 'amount', direction: SortDirection.DESC }],
    });
    runtime.apply();
    await engine.save(runtime);

    const written = (await store.get('newer')).config as unknown as Record<
      string,
      unknown
    >;
    expect(written.sort).toEqual([
      { field: 'amount', direction: SortDirection.DESC },
    ]);
    expect(written.grouping).toEqual({ field: 'status', collapsed: true });
    expect(written.table).toEqual({
      columns: [{ field: 'id', wrap: 'never' }, { field: 'amount' }],
    });

    // Read back by a fresh engine, the view is the one it saved, clean.
    const again = await engineOver(store).open('newer');
    await nextTask();
    expect(again.getSnapshot().dirty).toBe(false);
    expect(again.getSnapshot().draft).toMatchObject({
      grouping: { field: 'status', collapsed: true },
    });
  });

  it('is refused, not rewritten, when it names a value this engine does not know', async () => {
    const newer = {
      ...analysisConfig(),
      layout: 'chart',
      // A chart family a later minor added.
      chart: {
        type: 'pareto',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
    };
    const store = new MemoryViewStore({ instances: [stored(newer)] });
    const engine = engineOver(store);

    const runtime = await engine.open('newer');
    await nextTask();
    expect(runtime.getSnapshot().issues).toEqual([
      expect.objectContaining({
        code: 'chart.type.unknown',
        severity: 'error',
        path: ['chart', 'type'],
      }),
    ]);

    runtime.edit({ limit: 50 });
    const refused = await engine.save(runtime).catch((error: unknown) => error);
    expect(isViewCommandError(refused)).toBe(true);
    const kept = await store.get('newer');
    expect(kept.revision).toBe('1');
    expect(kept.config).toEqual(newer);
  });
});

describe('record draft and column edits keep unknown members', () => {
  const extraColumn = {
    field: 'amount',
    width: 140,
    pinned: true,
    hidden: true,
    wrap: 'never',
  } as RecordColumn & { wrap: string };

  it('keeps unknown members on columns across recordColumns, repinned, resized, shown and withColumnsShown, deleting cleared keys', () => {
    const read = recordColumns([extraColumn]);
    expect(read[0]).toEqual(extraColumn);

    const unpinned = repinned(extraColumn, false);
    expect(unpinned).toEqual({
      field: 'amount',
      width: 140,
      hidden: true,
      wrap: 'never',
    });
    expect('pinned' in unpinned).toBe(false);

    const autoWidth = resized(extraColumn, null);
    expect(autoWidth).toEqual({
      field: 'amount',
      pinned: true,
      hidden: true,
      wrap: 'never',
    });
    expect('width' in autoWidth).toBe(false);

    const visible = shown(extraColumn, true);
    expect(visible).toEqual({
      field: 'amount',
      width: 140,
      pinned: true,
      wrap: 'never',
    });
    expect('hidden' in visible).toBe(false);

    const toggled = withColumnsShown(
      [extraColumn],
      ['amount'],
      new Set(['amount']),
    );
    expect(toggled).toEqual([
      { field: 'amount', width: 140, pinned: true, wrap: 'never' },
    ]);
    expect('hidden' in toggled[0]).toBe(false);
  });

  it('keeps unknown members on sort entries, summary entries and the table object itself', () => {
    const sortEntry = {
      field: 'amount',
      direction: SortDirection.ASC,
      nulls: 'last',
    } as RecordSort & { nulls: string };
    expect(recordSort([sortEntry])).toEqual([sortEntry]);
    expect(cycledSort([sortEntry], 'amount', false)).toEqual([
      { field: 'amount', direction: SortDirection.DESC, nulls: 'last' },
    ]);
    expect(cycledSort([sortEntry], 'amount', true)).toEqual([
      { field: 'amount', direction: SortDirection.DESC, nulls: 'last' },
    ]);

    const summaryEntry = {
      field: 'amount',
      function: AggregationFunction.SUM,
      precision: 4,
    } as RecordSummary & { precision: number };
    expect(recordSummaries([summaryEntry])).toEqual([summaryEntry]);

    const base = recordConfig();
    const draft = {
      ...base,
      table: {
        columns: [extraColumn, null as unknown as RecordColumn],
        density: 'compact',
      },
    } as unknown as RecordViewConfig;
    const repaired = repairing({ pageSize: 50 }, {
      draft,
      applied: draft,
      saved: null,
      issues: [],
    } as never);
    expect(repaired.table).toEqual({
      columns: [extraColumn],
      density: 'compact',
    });
  });
});

describe('chart slot fitting keeps unknown members on every family', () => {
  const groupW: AnalysisGroup = {
    type: AggregationGroupType.TERMS,
    field: 'warehouse',
    alias: 'warehouse',
  };
  const groupS: AnalysisGroup = {
    type: AggregationGroupType.TERMS,
    field: 'status',
    alias: 'status',
  };
  const groupD: AnalysisGroup = {
    type: AggregationGroupType.DATE_HISTOGRAM,
    field: 'createdAt',
    unit: AggregationDateUnit.DAY,
    alias: 'day',
  };
  const mCount: AnalysisMetric = {
    type: AggregationMetricType.COUNT,
    alias: 'orders',
  };
  const mSum: AnalysisMetric = {
    type: AggregationMetricType.NUMERIC,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
    function: AggregationFunction.SUM,
    alias: 'revenue',
  };
  const mAvg: AnalysisMetric = {
    type: AggregationMetricType.NUMERIC,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
    function: AggregationFunction.AVG,
    alias: 'average',
  };
  const boxMetrics: AnalysisMetric[] = [
    {
      type: AggregationMetricType.NUMERIC,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      function: AggregationFunction.MIN,
      alias: 'lo',
    },
    {
      type: AggregationMetricType.PERCENTILE,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      percentile: 25,
      alias: 'p25',
    },
    {
      type: AggregationMetricType.PERCENTILE,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      percentile: 50,
      alias: 'p50',
    },
    {
      type: AggregationMetricType.PERCENTILE,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      percentile: 75,
      alias: 'p75',
    },
    {
      type: AggregationMetricType.NUMERIC,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      function: AggregationFunction.MAX,
      alias: 'hi',
    },
  ];
  const ohlcMetrics: AnalysisMetric[] = [
    {
      type: AggregationMetricType.FIRST,
      field: 'amount',
      orderBy: 'createdAt',
      alias: 'open',
    },
    {
      type: AggregationMetricType.NUMERIC,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      function: AggregationFunction.MAX,
      alias: 'high',
    },
    {
      type: AggregationMetricType.NUMERIC,
      expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      function: AggregationFunction.MIN,
      alias: 'low',
    },
    {
      type: AggregationMetricType.LAST,
      field: 'amount',
      orderBy: 'createdAt',
      alias: 'close',
    },
  ];

  const cases: {
    name: string;
    type: ChartType;
    family: keyof ChartSpec;
    spec: Record<string, unknown>;
    groups: AnalysisGroup[];
    metrics: AnalysisMetric[];
  }[] = [
    {
      name: 'cartesian (bar)',
      type: 'bar',
      family: 'cartesian',
      spec: {
        x: 'warehouse',
        series: [{ metric: 'orders', marker: 'star' }],
        futureNote: 'keep-cartesian',
      },
      groups: [groupW],
      metrics: [mCount, mSum],
    },
    {
      name: 'pie',
      type: 'pie',
      family: 'pie',
      spec: {
        category: 'warehouse',
        value: 'orders',
        futureNote: 'keep-pie',
      },
      groups: [groupW],
      metrics: [mCount],
    },
    {
      name: 'heatmap',
      type: 'heatmap',
      family: 'heatmap',
      spec: {
        x: 'warehouse',
        y: 'status',
        value: 'orders',
        futureNote: 'keep-heatmap',
      },
      groups: [groupW, groupS],
      metrics: [mCount],
    },
    {
      name: 'scatter',
      type: 'scatter',
      family: 'scatter',
      spec: {
        category: 'warehouse',
        x: 'orders',
        y: 'revenue',
        futureNote: 'keep-scatter',
      },
      groups: [groupW],
      metrics: [mCount, mSum],
    },
    {
      name: 'funnel (group stages)',
      type: 'funnel',
      family: 'funnel',
      spec: {
        stages: {
          from: 'group',
          category: 'status',
          value: 'orders',
          order: ['PENDING', 'SHIPPED'],
          stageExtra: 'keep-group-stages',
        },
        futureNote: 'keep-funnel-group',
      },
      groups: [groupS],
      metrics: [mCount],
    },
    {
      name: 'funnel (metric stages)',
      type: 'funnel',
      family: 'funnel',
      spec: {
        stages: {
          from: 'metrics',
          items: [{ metric: 'orders', badge: 'ok' }],
          stageExtra: 'keep-metric-stages',
        },
        futureNote: 'keep-funnel-metrics',
      },
      groups: [],
      metrics: [mCount, mSum],
    },
    {
      name: 'waterfall',
      type: 'waterfall',
      family: 'waterfall',
      spec: {
        x: 'warehouse',
        value: 'orders',
        futureNote: 'keep-waterfall',
      },
      groups: [groupW],
      metrics: [mCount],
    },
    {
      name: 'treemap',
      type: 'treemap',
      family: 'treemap',
      spec: {
        category: 'warehouse',
        value: 'orders',
        futureNote: 'keep-treemap',
      },
      groups: [groupW],
      metrics: [mCount],
    },
    {
      name: 'metric card with trend',
      type: 'metric',
      family: 'metric',
      spec: {
        metric: 'orders',
        trend: { x: 'day', trendExtra: 'keep-trend' },
        futureNote: 'keep-metric',
      },
      groups: [groupD],
      metrics: [mCount],
    },
    {
      name: 'boxplot',
      type: 'boxplot',
      family: 'boxplot',
      spec: {
        category: 'warehouse',
        min: 'lo',
        q1: 'p25',
        median: 'p50',
        q3: 'p75',
        max: 'hi',
        futureNote: 'keep-boxplot',
      },
      groups: [groupW],
      metrics: boxMetrics,
    },
    {
      name: 'candlestick',
      type: 'candlestick',
      family: 'candlestick',
      spec: {
        x: 'day',
        open: 'open',
        high: 'high',
        low: 'low',
        close: 'close',
        futureNote: 'keep-candlestick',
      },
      groups: [groupD],
      metrics: ohlcMetrics,
    },
    {
      name: 'gauge',
      type: 'gauge',
      family: 'gauge',
      spec: { metric: 'orders', futureNote: 'keep-gauge' },
      groups: [],
      metrics: [mCount],
    },
    {
      name: 'radar',
      type: 'radar',
      family: 'radar',
      spec: {
        category: 'warehouse',
        metrics: ['orders', 'revenue', 'average'],
        futureNote: 'keep-radar',
      },
      groups: [groupW],
      metrics: [mCount, mSum, mAvg],
    },
    {
      name: 'parallel',
      type: 'parallel',
      family: 'parallel',
      spec: {
        category: 'warehouse',
        metrics: ['orders', 'revenue', 'average'],
        futureNote: 'keep-parallel',
      },
      groups: [groupW],
      metrics: [mCount, mSum, mAvg],
    },
    {
      name: 'sunburst',
      type: 'sunburst',
      family: 'sunburst',
      spec: {
        levels: ['warehouse', 'status'],
        value: 'orders',
        futureNote: 'keep-sunburst',
      },
      groups: [groupW, groupS],
      metrics: [mCount],
    },
    {
      name: 'tree',
      type: 'tree',
      family: 'tree',
      spec: {
        levels: ['warehouse', 'status'],
        value: 'orders',
        futureNote: 'keep-tree',
      },
      groups: [groupW, groupS],
      metrics: [mCount],
    },
    {
      name: 'sankey',
      type: 'sankey',
      family: 'sankey',
      spec: {
        levels: ['warehouse', 'status'],
        value: 'orders',
        futureNote: 'keep-sankey',
      },
      groups: [groupW, groupS],
      metrics: [mCount],
    },
    {
      name: 'calendar',
      type: 'calendar',
      family: 'calendar',
      spec: { date: 'day', value: 'orders', futureNote: 'keep-calendar' },
      groups: [groupD],
      metrics: [mCount],
    },
    {
      name: 'themeRiver',
      type: 'themeRiver',
      family: 'themeRiver',
      spec: {
        x: 'day',
        splitBy: 'warehouse',
        value: 'orders',
        futureNote: 'keep-river',
      },
      groups: [groupD, groupW],
      metrics: [mCount],
    },
    {
      name: 'map',
      type: 'map',
      family: 'map',
      spec: {
        region: 'warehouse',
        value: 'orders',
        futureNote: 'keep-map',
      },
      groups: [groupW],
      metrics: [mCount],
    },
  ];

  it.each(cases)(
    'preserves unknown members on $name across fitChartSlots and switchChartType',
    ({ type, family, spec, groups, metrics }) => {
      const chart = {
        type,
        chartExtra: 'keep-chart',
        [family]: spec,
      } as unknown as ChartSpec;

      const fitted = fitChartSlots(chart, groups, metrics);
      const sub = fitted[family] as unknown as Record<string, unknown>;
      expect((fitted as unknown as Record<string, unknown>).chartExtra).toBe(
        'keep-chart',
      );
      expect(sub.futureNote).toBe(spec.futureNote);
      if (family === 'funnel') {
        expect((sub.stages as Record<string, unknown>).stageExtra).toBe(
          (spec.stages as Record<string, unknown>).stageExtra,
        );
      }
      if (family === 'metric') {
        expect((sub.trend as Record<string, unknown>).trendExtra).toBe(
          'keep-trend',
        );
      }

      // Switching away and back through switchChartType + fitChartSlots keeps them too.
      const switched = fitChartSlots(
        switchChartType(fitted, type),
        groups,
        metrics,
      );
      expect(
        (switched[family] as unknown as Record<string, unknown>).futureNote,
      ).toBe(spec.futureNote);
    },
  );

  it('deletes keys a new shape can no longer hold instead of writing undefined', () => {
    const cartesian = fitChartSlots(
      {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          splitBy: 'status',
          series: [{ metric: 'average' }],
          percentStack: true,
          referenceLines: [{ axis: 'right', value: 10 }],
          referenceBands: [{ axis: 'right', from: 1, to: 2 }],
          derived: [{ kind: 'trend', metric: 'gone' }],
          futureNote: 'keep',
        } as unknown as NonNullable<ChartSpec['cartesian']>,
      },
      [groupW],
      [mAvg],
    );
    const spec = cartesian.cartesian as unknown as Record<string, unknown>;
    expect(spec.futureNote).toBe('keep');
    expect('splitBy' in spec).toBe(false);
    expect('percentStack' in spec).toBe(false);
    expect('referenceLines' in spec).toBe(false);
    expect('referenceBands' in spec).toBe(false);
    expect('derived' in spec).toBe(false);

    const treemap = fitChartSlots(
      {
        type: 'treemap',
        treemap: {
          category: 'warehouse',
          parent: 'status',
          value: 'orders',
          futureNote: 'keep',
        } as unknown as NonNullable<ChartSpec['treemap']>,
      },
      [groupW],
      [mCount],
    );
    const treeSpec = treemap.treemap as unknown as Record<string, unknown>;
    expect(treeSpec.futureNote).toBe('keep');
    expect('parent' in treeSpec).toBe(false);
  });
});

describe('dashboard kernel edits keep unknown members', () => {
  const area: DashboardField = { name: 'area', label: 'Area', kind: 'string' };
  const sources: MappingSources = {
    groups: [{ field: 'warehouse', type: AggregationGroupType.TERMS }],
    fields: [{ name: 'warehouse', label: 'Warehouse', kind: 'string' }],
    own: [{ name: 'region', label: 'Region', kind: 'string' }],
  };
  const regional = dashboardConfig({
    fields: [area],
    tabs: [
      { id: 'summary', title: 'Summary' },
      { id: 'detail', title: 'Detail' },
    ],
  });

  it('keeps unknown members on panel.click across draftedClick for every click kind', () => {
    const filterClick = {
      kind: 'filter',
      filter: 'region',
      openMode: 'drawer',
    } as PanelClick & { openMode: string };
    expect(
      draftedClick(
        clickDraftOf(filterClick, ['region']),
        undefined,
        sources,
        filterClick,
      ),
    ).toEqual(filterClick);

    const viewClick = {
      kind: 'view',
      instanceId: 'orders',
      openMode: 'newTab',
    } as PanelClick & { openMode: string };
    expect(
      draftedClick(clickDraftOf(viewClick, []), undefined, sources, viewClick),
    ).toEqual(viewClick);

    const urlClick = {
      kind: 'url',
      url: '/orders/{{warehouse}}',
      openMode: 'same',
    } as PanelClick & { openMode: string };
    expect(
      draftedClick(clickDraftOf(urlClick, []), undefined, sources, urlClick),
    ).toEqual(urlClick);

    const boardClick = {
      kind: 'dashboard',
      instanceId: 'regional',
      values: { area: { dimension: 'warehouse' } },
      tab: 'detail',
      openMode: 'modal',
    } as PanelClick & { openMode: string };
    const kept = draftedClick(
      { ...clickDraftOf(boardClick, []), tab: '' },
      regional,
      sources,
      boardClick,
    ) as unknown as Record<string, unknown>;
    expect(kept.openMode).toBe('modal');
    expect('tab' in kept).toBe(false);
  });

  it('keeps unknown members on filters across retypeFilter, layouts across place/moveTab, bindings across bindPanel and refresh across setRefreshInterval', async () => {
    const board = dashboardConfig({
      refresh: {
        interval: 60,
        backoff: 'linear',
      } as DashboardViewConfig['refresh'],
      tabs: [
        { id: 't1', title: 'Tab 1' },
        { id: 't2', title: 'Tab 2' },
      ],
      fields: [
        {
          name: 'region',
          label: 'Region',
          kind: 'string',
          hint: 'keep-field',
        } as DashboardField,
      ],
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'v1',
          tab: 't1',
          bindings: [
            {
              dashboardField: 'region',
              panelField: 'warehouse',
              mode: 'strict',
            } as never,
          ],
          layout: { x: 0, y: 0, w: 12, h: 4, minW: 4 } as never,
        },
      ],
    });

    const retyped = retypeFilter(board, 'region', 'number');
    expect((retyped.fields[0] as unknown as Record<string, unknown>).hint).toBe(
      'keep-field',
    );

    const refMultiBoard = dashboardConfig({
      fields: [
        {
          name: 'customer',
          label: 'Customer',
          kind: 'reference',
          multiple: true,
          default: {
            items: [
              { id: 'c1', label: 'A' },
              { id: 'c2', label: 'B' },
            ],
            matchMode: 'exact',
          } as never,
        },
      ],
    });
    const singleRef = setFilterMultiple(refMultiBoard, 'customer', false);
    expect(singleRef.fields[0].default).toEqual({
      items: [{ id: 'c1', label: 'A' }],
      matchMode: 'exact',
    });

    const placed = placePanelIn(board, 'p1', { x: 4, y: 0, w: 12, h: 5 });
    expect(
      (placed.panels[0].layout as unknown as Record<string, unknown>).minW,
    ).toBe(4);

    const movedTab = movePanelToTab(board, 'p1', 't2');
    expect(
      (movedTab.panels[0].layout as unknown as Record<string, unknown>).minW,
    ).toBe(4);

    const rewired = bindPanel(board, 'region', 'p1', 'status', () => [
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'status', label: 'Status', kind: 'string' },
    ]).config;
    const panel = rewired.panels[0];
    expect(panel.kind === 'view' && panel.bindings[0]).toEqual({
      dashboardField: 'region',
      panelField: 'status',
      mode: 'strict',
    });

    const store = new MemoryViewStore({
      instances: [
        {
          id: 'board-newer',
          definitionId: 'overview',
          title: 'Board',
          scope: 'personal',
          revision: '1',
          config: board,
        },
      ],
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open('board-newer')) as DashboardViewRuntime;
    await nextTask();
    runtime.setBuilding(true);
    runtime.setRefreshInterval(30);
    expect(runtime.getSnapshot().draft.refresh).toEqual({
      interval: 30,
      backoff: 'linear',
    });
  });

  it('keeps unknown members on having CONDITION operands and AND root through havingRows and withHavingRows', () => {
    const having = {
      type: HavingExpressionType.AND,
      andExtra: 'keep-and',
      operands: [
        {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 10,
          condExtra: 'keep-first',
        },
        {
          type: HavingExpressionType.CONDITION,
          metric: 'revenue',
          operator: ComparisonOperator.GTE,
          value: 100,
          condExtra: 'keep-second',
        },
      ],
    } as never;

    const rows = havingRows(having);
    expect(rows).toEqual([
      { metric: 'orders', operator: ComparisonOperator.GT, value: 10 },
      { metric: 'revenue', operator: ComparisonOperator.GTE, value: 100 },
    ]);
    expect(withHavingRows(rows!)).toEqual(having);
  });
});
