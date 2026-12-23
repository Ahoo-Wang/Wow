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
 * The table is always a way out (D20): how a result is looked at is not the
 * question, so a chart that cannot draw the shape never keeps the question
 * from running — not under the table, and not under a chart either, which
 * then shows the table and says why.
 */

import { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import {
  act,
  cleanup,
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  projectAnalysis,
  validateAnalysis,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type ViewRuntime,
} from '../src/index.js';
import { drawnAsTableNote } from '../src/analysis/drawnChart.js';
import {
  useAnalysisEditor,
  useAnalysisResult,
  useOpenView,
  useViewRuntime,
} from '../src/react/index.js';
import { DataWorkbench, EmbeddedView } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  testSource,
  resourcesOf,
} from './fixtures.js';

/** The orders fixture with three dimensions to group by. */
function threeDimensions(): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [
      ...base.fields,
      { name: 'channel', label: 'Channel', kind: 'string' },
    ],
    analysis: {
      count: true,
      fields: ['warehouse', 'status', 'channel'].map(field => ({
        field,
        groups: [AggregationGroupType.TERMS],
        functions: [],
      })),
    },
  });
}

const THREE_GROUPS: AnalysisViewConfig['groups'] = [
  { alias: 'warehouse', field: 'warehouse', type: AggregationGroupType.TERMS },
  { alias: 'status', field: 'status', type: AggregationGroupType.TERMS },
  { alias: 'channel', field: 'channel', type: AggregationGroupType.TERMS },
];

/**
 * Three dimensions under the chart the tray fitted them to: bars along the
 * first, split by the second — a cartesian chart takes two at most, so the
 * third is one it cannot place.
 */
function threeWay(layout: AnalysisViewConfig['layout']): AnalysisViewConfig {
  return analysisConfig({
    groups: THREE_GROUPS,
    layout,
    chart: {
      type: 'bar',
      cartesian: {
        x: 'warehouse',
        splitBy: 'status',
        series: [{ metric: 'orders' }],
      },
    },
  });
}

const ROWS = [
  { warehouse: 'CN', status: 'PAID', channel: 'web', orders: 2 },
  { warehouse: 'CN', status: 'PAID', channel: 'app', orders: 1 },
];

describe('a shape no chart can draw', () => {
  it('runs as a table: the chart is not judged under it', () => {
    const issues = validateAnalysis(
      threeDimensions(),
      threeWay('table'),
      builtinFieldKindRegistry,
    );
    expect(issues).toEqual([]);
  });

  it('runs under a chart too, drawn as the table, and says so', () => {
    const issues = validateAnalysis(
      threeDimensions(),
      threeWay('chart'),
      builtinFieldKindRegistry,
    );
    expect(issues).toEqual([
      {
        code: 'chart.as-table',
        severity: 'note',
        path: ['chart', 'type'],
        params: { type: 'bar', reason: 'chart.fit.too-many-dimensions' },
      },
    ]);
    // Nothing is shaped for a chart that cannot draw the rows: a panel reads
    // an absent chart as its table.
    const view = projectAnalysis(threeDimensions(), threeWay('chart'), ROWS);
    expect(view.chart).toBeUndefined();
    expect(view.rows).toHaveLength(2);
  });

  it('still judges a chart that can draw the shape', () => {
    // Two dimensions fit a bar; a bar that forgot the second is refused.
    const config = analysisConfig({
      groups: THREE_GROUPS.slice(0, 2),
      layout: 'chart',
    });
    const codes = validateAnalysis(
      threeDimensions(),
      config,
      builtinFieldKindRegistry,
    ).map(found => [found.code, found.severity]);
    expect(codes).toEqual([['chart.group.unconsumed', 'error']]);
    // Under the table the same config runs.
    expect(
      validateAnalysis(
        threeDimensions(),
        { ...config, layout: 'table' },
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);
  });

  it('names a chart type it does not know, under a chart and only there', () => {
    const unknown = {
      ...threeWay('chart'),
      chart: { type: 'chord' },
    } as unknown as AnalysisViewConfig;
    const codes = (config: AnalysisViewConfig) =>
      validateAnalysis(threeDimensions(), config, builtinFieldKindRegistry).map(
        found => found.code,
      );
    expect(codes(unknown)).toEqual(['chart.type.unknown']);
    expect(codes({ ...unknown, layout: 'table' })).toEqual([]);
  });
});

async function open(config: AnalysisViewConfig) {
  const source = testSource({
    aggregate: vi.fn(() => Promise.resolve({ rows: [...ROWS] })),
  });
  const engine = new ViewEngine({
    resources: resourcesOf([threeDimensions()], () => source),
    store: new MemoryViewStore({
      instances: [
        {
          id: 'three-way',
          definitionId: 'orders',
          title: 'Three ways',
          scope: 'personal',
          revision: '1',
          config,
        },
      ],
    }),
  });
  const hook = renderHook(() => {
    const opened = useOpenView(engine, 'three-way');
    const runtime = opened.runtime as ViewRuntime<AnalysisViewConfig> | null;
    const state = useViewRuntime(runtime);
    const analysis = useAnalysisEditor(runtime);
    return {
      runtime,
      state,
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
  await waitFor(() => expect(hook.result.current.result.view).not.toBeNull());
  return { ...hook, source };
}

describe('three dimensions in the workbench', () => {
  it('open as a table, run, and save', async () => {
    const { result, source } = await open(threeWay('table'));
    expect(source.aggregate).toHaveBeenCalledTimes(1);
    expect(result.current.analysis.issues).toEqual([]);
    expect(result.current.result.picked).toBe('table');
    expect(result.current.result.view?.rows).toHaveLength(2);
  });

  it('grey every chart in the picker but the levelled ones, each with its reason', async () => {
    const { result } = await open(threeWay('table'));
    const { fits } = result.current.result;
    // A sunburst, a tree and a sankey read each dimension as a level (D41).
    expect(
      Object.entries(fits)
        .filter(([, fit]) => fit.available)
        .map(([type]) => type),
    ).toEqual(['sunburst', 'tree', 'sankey']);
    expect(fits.bar.reason).toBe('chart.fit.too-many-dimensions');
    expect(fits.pie.reason).toBe('chart.fit.needs-one-dimension');
    expect(fits.heatmap.reason).toBe('chart.fit.needs-two-dimensions');
    expect(fits.metric.reason).toBe('chart.fit.needs-no-dimension');
  });

  it('switched to the chart, still show the table and say why', async () => {
    const { result, source } = await open(threeWay('table'));
    result.current.analysis.setLayout('chart');
    await waitFor(() => expect(result.current.analysis.layout).toBe('chart'));
    // A redraw, never a run; and nothing refused, so nothing blocks a save.
    expect(source.aggregate).toHaveBeenCalledTimes(1);
    expect(result.current.result.picked).toBe('table');
    expect(result.current.result.chartData).toBeUndefined();
    expect(
      result.current.state?.issues.filter(found => found.severity === 'error'),
    ).toEqual([]);
    expect(result.current.analysis.issues.map(found => found.code)).toEqual([
      'chart.as-table',
    ]);
  });

  it('turned to the chart, fit a chart saved under the table to the shape', async () => {
    // Saved under the table, where the chart is not judged: its bars name
    // a dimension this analysis no longer has.
    const { result, source } = await open(
      analysisConfig({
        groups: THREE_GROUPS.slice(0, 2),
        chart: {
          type: 'bar',
          cartesian: { x: 'gone', series: [{ metric: 'orders' }] },
        },
      }),
    );
    expect(result.current.analysis.issues).toEqual([]);
    result.current.analysis.setLayout('chart');
    await waitFor(() => expect(result.current.result.picked).toBe('bar'));
    expect(result.current.analysis.chart.cartesian).toMatchObject({
      x: 'warehouse',
      splitBy: 'status',
    });
    expect(result.current.analysis.issues).toEqual([]);
    expect(source.aggregate).toHaveBeenCalledTimes(1);
  });

  it('a third dimension added under a chart runs, and the chart comes back when it goes', async () => {
    const { result, source } = await open(
      analysisConfig({
        groups: THREE_GROUPS.slice(0, 2),
        layout: 'chart',
        chart: {
          type: 'bar',
          cartesian: {
            x: 'warehouse',
            splitBy: 'status',
            series: [{ metric: 'orders' }],
          },
        },
      }),
    );
    expect(result.current.result.picked).toBe('bar');
    result.current.analysis.addGroup(THREE_GROUPS[2]);
    result.current.analysis.submit();
    await waitFor(() => expect(source.aggregate).toHaveBeenCalledTimes(2));
    await waitFor(() =>
      expect(result.current.result.ran?.groups).toHaveLength(3),
    );
    expect(result.current.result.picked).toBe('table');
    expect(
      result.current.state?.issues.filter(found => found.severity === 'error'),
    ).toEqual([]);

    result.current.analysis.removeGroup(2);
    result.current.analysis.submit();
    await waitFor(() =>
      expect(result.current.result.ran?.groups).toHaveLength(2),
    );
    expect(result.current.result.picked).toBe('bar');
    expect(result.current.analysis.issues).toEqual([]);
  });

  afterEach(cleanup);

  /** Bars over two dimensions and over three, saved, and each runtime opened. */
  async function twoAndThreeWay() {
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'two-way',
          definitionId: 'orders',
          title: 'Two way',
          scope: 'personal',
          revision: '1',
          config: analysisConfig({
            groups: THREE_GROUPS.slice(0, 2),
            layout: 'chart',
            chart: {
              type: 'bar',
              cartesian: {
                x: 'warehouse',
                splitBy: 'status',
                series: [{ metric: 'orders' }],
              },
            },
          }),
        },
        {
          id: 'three-way',
          definitionId: 'orders',
          title: 'Three way',
          scope: 'personal',
          revision: '1',
          config: threeWay('chart'),
        },
      ],
    });
    await store.setPreferences(
      'orders',
      { order: [], defaultInstanceId: null, autoRun: false, revision: '0' },
      { requestId: 'p0' },
    );
    const source = testSource({
      aggregate: vi.fn(() => Promise.resolve({ rows: ROWS })),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([threeDimensions()], () => source),
      store,
    });
    const opened: Awaited<ReturnType<ViewEngine['open']>>[] = [];
    const realOpen = engine.open.bind(engine);
    vi.spyOn(engine, 'open').mockImplementation(async (request, options) => {
      const runtime = await realOpen(request, options);
      opened.push(runtime);
      return runtime;
    });
    const landed = (id: string) =>
      waitFor(() => {
        const found = opened.find(
          v => v.kind === 'analysis' && v.getSnapshot().saved?.id === id,
        );
        expect(found?.getSnapshot().query.status).toBe('success');
        return found!;
      });
    return { engine, landed };
  }

  it('judges the screen chart.as-table note over the shape that ran, not an unapplied draft (#8066)', async () => {
    const { engine, landed } = await twoAndThreeWay();

    // Case 1: 2-dim bars ran; adding a 3rd dim without Apply gives the draft
    // `chart.as-table`, yet the screen still draws 2-dim bars so no note shows.
    const view = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="two-way"
        viewKinds={['analysis']}
      />,
    );
    const runtimeTwo = await landed('two-way');
    act(() => {
      runtimeTwo.edit({ groups: THREE_GROUPS });
    });
    expect(runtimeTwo.getSnapshot().issues.map(found => found.code)).toContain(
      'chart.as-table',
    );
    expect(drawnAsTableNote(runtimeTwo.getSnapshot())).toBeNull();
    expect(screen.queryByText(/shows as a table/i)).toBeNull();

    // Case 2: 3-dim bars ran (shown as table); removing the 3rd dim without
    // Apply clears the draft's note, yet the screen still shows the table note.
    view.unmount();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="three-way"
        viewKinds={['analysis']}
      />,
    );
    const runtimeThree = await landed('three-way');
    await waitFor(() =>
      expect(screen.getByText(/shows as a table/i)).toBeTruthy(),
    );
    act(() => {
      runtimeThree.edit({ groups: THREE_GROUPS.slice(0, 2) });
    });
    expect(runtimeThree.getSnapshot().issues).toEqual([]);
    expect(drawnAsTableNote(runtimeThree.getSnapshot())).toMatchObject({
      code: 'chart.as-table',
      params: { type: 'bar', reason: 'chart.fit.too-many-dimensions' },
    });
    expect(screen.getByText(/shows as a table/i)).toBeTruthy();

    // Switching layout to table removes the drawn note immediately.
    act(() => {
      runtimeThree.edit({ layout: 'table' });
    });
    expect(drawnAsTableNote(runtimeThree.getSnapshot())).toBeNull();
    expect(screen.queryByText(/shows as a table/i)).toBeNull();
  });

  it('judges it over the shape that ran in an embedded view too (#10664)', async () => {
    const { engine, landed } = await twoAndThreeWay();

    // The bars that ran stay while a third dimension has no answer yet.
    const view = render(<EmbeddedView engine={engine} instanceId="two-way" />);
    const two = await landed('two-way');
    act(() => two.edit({ groups: THREE_GROUPS }));
    expect(two.getSnapshot().issues.map(found => found.code)).toContain(
      'chart.as-table',
    );
    expect(screen.queryByText(/shows as a table/i)).toBeNull();

    // The table that ran keeps its reason while two dimensions have none.
    view.unmount();
    render(<EmbeddedView engine={engine} instanceId="three-way" />);
    const three = await landed('three-way');
    expect(await screen.findByText(/shows as a table/i)).toBeTruthy();
    act(() => three.edit({ groups: THREE_GROUPS.slice(0, 2) }));
    expect(three.getSnapshot().issues).toEqual([]);
    expect(screen.getByText(/shows as a table/i)).toBeTruthy();
  });
});
