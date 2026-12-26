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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { DatasetClient, SnapshotQueryClient } from '@ahoo-wang/wow-client';
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  scopedSource,
  snapshotSource,
  type AnalysisViewConfig,
  type DashboardViewConfig,
  type DataViewConfig,
  type DataViewDefinition,
  type ReadFreshness,
  type RecordData,
  type RecordViewRuntime,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import {
  FreshnessCollector,
  freshnessFromIssues,
  freshnessIssue,
  mergeFreshness,
  replaceFreshnessIssue,
} from '../src/runtime/freshness.js';
import { drawnResultIssues } from '../src/runtime/execute.js';
import { memorySource } from '../src/testing/index.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  EmbeddedDashboard,
  EmbeddedView,
  MessagesProvider,
  zhCN,
} from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  ROWS,
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';
import {
  DEALS,
  dealsDefinition,
  kanbanConfig,
  manyStagesDefinition,
  manyStagesKanban,
} from './fixtures/kanban.js';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

function freshnessSource(level: ReadFreshness | 'silent'): ViewSource {
  const notify = (options?: { onFreshness?: (f: ReadFreshness) => void }) => {
    if (level !== 'silent') options?.onFreshness?.(level);
  };
  return {
    paged: vi.fn((_query, options) => {
      notify(options);
      return Promise.resolve({
        total: ROWS.length,
        exact: true,
        list: [...ROWS],
      });
    }),
    cursor: vi.fn((_query, options) => {
      notify(options);
      return Promise.resolve({ nextCursor: null, list: [...ROWS] });
    }),
    aggregate: vi.fn((_query, options) => {
      notify(options);
      return Promise.resolve({
        rows: [{ warehouse: 'CN', orders: 2, amount_sum: 30 }],
      });
    }),
  };
}

function engineOver(
  config: DataViewConfig,
  source: ViewSource,
  definition: DataViewDefinition = ordersDefinition(),
): ViewEngine {
  const instance: ViewInstance = {
    id: 'orders-1',
    definitionId: definition.id,
    title: 'Mine',
    scope: 'personal',
    revision: '1',
    config,
  };
  return new ViewEngine({
    resources: resourcesOf([definition], () => source),
    store: new MemoryViewStore({ instances: [instance] }),
  });
}

describe('FreshnessCollector and precedence', () => {
  it('merges freshness strictly by behind > rebuilding > unknown > current', () => {
    const levels: ReadFreshness[] = [
      'current',
      'unknown',
      'rebuilding',
      'behind',
    ];
    for (let i = 0; i < levels.length; i += 1) {
      for (let j = 0; j < levels.length; j += 1) {
        const expected = levels[Math.max(i, j)];
        expect(mergeFreshness(levels[i], levels[j])).toBe(expected);
      }
    }
    expect(mergeFreshness(null, 'current')).toBe('current');
    expect(mergeFreshness('current', 'bogus' as ReadFreshness)).toBe('unknown');
  });

  it('records unknown when a query settles without calling onFreshness', () => {
    const collector = new FreshnessCollector();
    const read = collector.prepare(undefined);
    expect(read.settle()).toBe('unknown');
    expect(collector.issues()).toEqual([
      { code: 'runtime.freshness.unknown', path: [], severity: 'warning' },
    ]);
  });

  it('ignores freshness from a query whose settle is skipped after rejection or abort', () => {
    const collector = new FreshnessCollector();
    const main = collector.prepare(undefined);
    main.options.onFreshness?.('current');
    expect(main.settle()).toBe('current');

    const secondary = collector.prepare(undefined);
    secondary.options.onFreshness?.('behind');
    // Failed/aborted secondary query never calls settle().
    expect(collector.issues()).toEqual([]);
  });

  it('reads and replaces freshness issues without disturbing unrelated issues', () => {
    const unrelated = {
      code: 'runtime.kanban.lanes-folded',
      path: ['kanban'],
      params: { count: 2 },
      severity: 'note' as const,
    };
    const rebuilding = freshnessIssue('rebuilding')!;
    const behind = freshnessIssue('behind')!;

    expect(freshnessFromIssues([unrelated])).toBe('current');
    expect(freshnessFromIssues([freshnessIssue('unknown')!])).toBe('unknown');
    expect(freshnessFromIssues([unrelated, rebuilding])).toBe('rebuilding');
    expect(freshnessFromIssues([rebuilding, behind])).toBe('behind');
    expect(freshnessIssue('current')).toBeNull();
    expect(freshnessIssue(null)).toBeNull();

    expect(replaceFreshnessIssue([unrelated, rebuilding], [behind])).toEqual([
      unrelated,
      behind,
    ]);
    expect(replaceFreshnessIssue([unrelated, behind], [])).toEqual([unrelated]);
  });
});

describe('memorySource and source wrappers', () => {
  it('memorySource reports current on paged, cursor, and aggregate (cached and uncached)', async () => {
    for (const remember of [false, true]) {
      const source = memorySource(ROWS, { remember });
      const seen: ReadFreshness[] = [];
      const opts = { onFreshness: (f: ReadFreshness) => seen.push(f) };

      await source.paged(
        {
          filter: { op: FilterOperator.MATCH_ALL },
          pagination: { index: 1, size: 10 },
        },
        opts,
      );
      await source.cursor(
        { filter: { op: FilterOperator.MATCH_ALL }, size: 10 },
        opts,
      );
      await source.aggregate(
        {
          filter: { op: FilterOperator.MATCH_ALL },
          metrics: [{ alias: 'c', type: AggregationMetricType.COUNT }],
        },
        opts,
      );
      await source.aggregate(
        {
          filter: { op: FilterOperator.MATCH_ALL },
          metrics: [{ alias: 'c', type: AggregationMetricType.COUNT }],
        },
        opts,
      );

      expect(seen).toEqual(['current', 'current', 'current', 'current']);
    }
  });

  it('memorySource does not invoke onFreshness when a query is refused', async () => {
    const source = memorySource(ROWS);
    const onFreshness = vi.fn();
    await expect(
      source.cursor(
        {
          filter: { op: FilterOperator.MATCH_ALL },
          cursor: 'not-a-valid-cursor',
        },
        { onFreshness },
      ),
    ).rejects.toThrow();
    expect(onFreshness).not.toHaveBeenCalled();
  });

  it('scopedSource and snapshotSource forward onFreshness from the base source', async () => {
    const base = freshnessSource('rebuilding');
    const wrapped = snapshotSource(
      scopedSource(base, {
        field: 'warehouse',
        op: FilterOperator.EQ,
        value: 'CN',
      }),
      { fullRecords: true },
    );
    const seen: ReadFreshness[] = [];
    const opts = { onFreshness: (f: ReadFreshness) => seen.push(f) };

    await wrapped.paged(
      {
        filter: { op: FilterOperator.MATCH_ALL },
        pagination: { index: 1, size: 10 },
      },
      opts,
    );
    await wrapped.cursor(
      { filter: { op: FilterOperator.MATCH_ALL }, size: 10 },
      opts,
    );
    await wrapped.aggregate(
      { metrics: [{ alias: 'c', type: AggregationMetricType.COUNT }] },
      opts,
    );

    expect(seen).toEqual(['rebuilding', 'rebuilding', 'rebuilding']);
  });
});

describe('multi-query view execution freshness merging', () => {
  it('merges page and summary freshness and clears stale summary warning on restyled summary refresh', async () => {
    let pageFreshness: ReadFreshness = 'current';
    let summaryFreshness: ReadFreshness = 'behind';
    const source = testSource({
      paged: vi.fn((_query, options) => {
        options?.onFreshness?.(pageFreshness);
        return Promise.resolve({
          total: ROWS.length,
          exact: true,
          list: [...ROWS],
        });
      }),
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.(summaryFreshness);
        return Promise.resolve({ rows: [{ amount_sum: 30 }] });
      }),
    });
    const config = recordConfig({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    const engine = engineOver(config, source);
    const runtime = (await engine.open('orders-1')) as RecordViewRuntime;
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );

    // Page current + summary behind => behind.
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.behind']);

    // Quiet summaries-only refresh (removing summaries): page was current, so
    // the old summary's behind warning clears without refetching the page.
    const pagedCalls = vi.mocked(source.paged).mock.calls.length;
    runtime.edit({ summaries: [] });
    runtime.apply();
    await nextTask();
    expect(vi.mocked(source.paged).mock.calls.length).toBe(pagedCalls);
    expect(runtime.getSnapshot().result?.data.issues).toEqual([]);

    // Now page is behind and a quiet summary refresh returns current: behind stays.
    pageFreshness = 'behind';
    summaryFreshness = 'current';
    runtime.refresh();
    await waitFor(() =>
      expect(
        runtime.getSnapshot().result?.data.issues.map(f => f.code),
      ).toEqual(['runtime.freshness.behind']),
    );
    const pagedAfterRefresh = vi.mocked(source.paged).mock.calls.length;
    // Drawn-only restyle carries page freshness before a quiet summary refresh.
    runtime.edit({
      table: {
        columns: [{ field: 'id', width: 200 }, { field: 'amount' }],
      },
    });
    runtime.apply();
    await nextTask();
    runtime.edit({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    runtime.apply();
    await nextTask();
    expect(vi.mocked(source.paged).mock.calls.length).toBe(pagedAfterRefresh);
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.behind']);

    // Quiet summary refresh returning rebuilding over a current page reports rebuilding.
    pageFreshness = 'current';
    summaryFreshness = 'rebuilding';
    runtime.edit({ summaries: [] });
    runtime.apply();
    runtime.refresh();
    await waitFor(() =>
      expect(runtime.getSnapshot().result?.data.issues).toEqual([]),
    );
    runtime.edit({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    runtime.apply();
    await nextTask();
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.rebuilding']);
  });

  it('does not add unknown when an optional summary query fails over a current page', async () => {
    const source = testSource({
      aggregate: vi.fn(() => Promise.reject(new Error('offline'))),
    });
    const engine = engineOver(
      recordConfig({
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
      source,
    );
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.summary.page-only']);
  });

  it('merges analysis main and totals freshness and preserves it on redraw', async () => {
    let call = 0;
    const levels: ReadFreshness[] = ['current', 'rebuilding'];
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        const level = levels[call] ?? 'current';
        call += 1;
        options?.onFreshness?.(level);
        return Promise.resolve({
          rows: [{ warehouse: 'CN', orders: 2 }],
        });
      }),
    });
    const config: AnalysisViewConfig = analysisConfig({
      table: { columns: [], totals: true },
    });
    const engine = engineOver(config, source);
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );

    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.rebuilding']);

    // Switching layout in the draft (redraw without querying) keeps the freshness warning.
    if (runtime.kind !== 'analysis') throw new Error('expected analysis');
    runtime.edit({ layout: 'chart' });
    expect(
      drawnResultIssues(runtime.getSnapshot()).map(found => found.code),
    ).toEqual(['runtime.freshness.rebuilding']);
  });

  it('merges analysis split-rest freshness when main is current and split rest is behind', async () => {
    const splitDef = ordersDefinition({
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
          {
            field: 'amount',
            groups: [],
            functions: [AggregationFunction.SUM],
          },
        ],
      },
    });
    const nineSplits = Array.from({ length: 9 }, (_, index) => ({
      warehouse: 'CN',
      status: `S${index + 1}`,
      amount: (9 - index) * 10,
    }));
    const aggregate = vi
      .fn()
      .mockImplementationOnce((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: nineSplits });
      })
      .mockImplementationOnce((_query, options) => {
        options?.onFreshness?.('behind');
        return Promise.resolve({ rows: [{ warehouse: 'CN', amount: 450 }] });
      });
    const config: AnalysisViewConfig = analysisConfig({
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
      metrics: [
        {
          alias: 'amount',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
        },
      ],
      chart: {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          splitBy: 'status',
          series: [{ metric: 'amount' }],
        },
      },
    });
    const engine = engineOver(config, testSource({ aggregate }), splitDef);
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(aggregate).toHaveBeenCalledTimes(2);
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.behind']);
  });

  it('merges kanban counts freshness when all lanes are current and counts are rebuilding', async () => {
    const def = dealsDefinition();
    const source = testSource({
      cursor: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ nextCursor: null, list: DEALS.slice(0, 1) });
      }),
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('rebuilding');
        return Promise.resolve({
          rows: [
            { stage: 'LEAD', count: 3 },
            { stage: 'WON', count: 1 },
          ],
        });
      }),
    });
    const engine = engineOver(kanbanConfig({ pageSize: 2 }), source, def);
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.rebuilding']);
  });

  it('merges kanban lanes, counts, and quiet loadLane freshness without duplicating issues', async () => {
    let nextLaneFreshness: ReadFreshness = 'current';
    let initialLoaded = false;
    const def = dealsDefinition();
    const source = testSource({
      cursor: vi.fn((_query, options) => {
        options?.onFreshness?.(initialLoaded ? nextLaneFreshness : 'current');
        return Promise.resolve({
          nextCursor: 'next-page',
          list: DEALS.slice(0, 1),
        });
      }),
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({
          rows: [
            { stage: 'LEAD', count: 25 },
            { stage: 'WON', count: 25 },
          ],
        });
      }),
    });
    const engine = engineOver(kanbanConfig({ pageSize: 1 }), source, def);
    const runtime = (await engine.open('orders-1')) as RecordViewRuntime;
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(runtime.getSnapshot().result?.data.issues).toEqual([]);
    const data = runtime.getSnapshot().result?.data;
    if (data?.kind !== 'record' || !data.view.lanes?.[0])
      throw new Error('expected kanban lanes');
    const laneId = data.view.lanes[0].id;
    initialLoaded = true;

    // loadLane returns rebuilding -> issues gains runtime.freshness.rebuilding.
    nextLaneFreshness = 'rebuilding';
    runtime.loadLane(laneId);
    await nextTask();
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.rebuilding']);

    // Another loadLane returns behind -> replaces rebuilding with behind (single issue).
    nextLaneFreshness = 'behind';
    runtime.loadLane(laneId);
    await nextTask();
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.behind']);

    // Another loadLane returns current -> keeps behind because earlier cards remain on screen.
    nextLaneFreshness = 'current';
    runtime.loadLane(laneId);
    await nextTask();
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.behind']);
  });

  it('preserves unrelated kanban notes alongside freshness warnings', async () => {
    const def = manyStagesDefinition();
    const base = memorySource(DEALS);
    const source: ViewSource = {
      ...base,
      cursor: (query, options) =>
        base.cursor(query, {
          ...options,
          onFreshness: () => options?.onFreshness?.('rebuilding'),
        }),
    };
    const engine = engineOver(
      manyStagesKanban.config as DataViewConfig,
      source,
      def,
    );
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.kanban.lanes-folded', 'runtime.freshness.rebuilding']);
  });

  it('emits runtime.freshness.unknown for a hand-written source that reports nothing', async () => {
    const engine = engineOver(recordConfig(), freshnessSource('silent'));
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.unknown']);
  });
});

describe('real wow-client pass-through to ViewSource', () => {
  function stubFetch(headerValue: string | null): typeof fetch {
    return vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      if ((init?.method ?? 'GET').toUpperCase() === 'GET') {
        return new Response(null, { status: 404 });
      }
      const headers: Record<string, string> = {
        'Content-Type': 'application/json',
      };
      if (headerValue !== null) headers['Wow-Freshness'] = headerValue;
      return new Response(
        JSON.stringify({ total: ROWS.length, exact: true, list: ROWS }),
        { status: 200, headers },
      );
    }) as unknown as typeof fetch;
  }

  it.each<[string | null, string[]]>([
    ['current', []],
    ['rebuilding', ['runtime.freshness.rebuilding']],
    ['behind', ['runtime.freshness.behind']],
    ['unknown', ['runtime.freshness.unknown']],
    [null, ['runtime.freshness.unknown']],
  ])(
    'SnapshotQueryClient passes Wow-Freshness=%s directly as a ViewSource',
    async (header, expectedCodes) => {
      vi.stubGlobal('fetch', stubFetch(header));
      const client = new SnapshotQueryClient<RecordData>({
        context: 'sales',
        name: 'order',
      });
      const engine = engineOver(recordConfig(), client);
      const runtime = await engine.open('orders-1');
      await waitFor(() =>
        expect(runtime.getSnapshot().query.status).toBe('success'),
      );
      expect(
        runtime.getSnapshot().result?.data.issues.map(found => found.code),
      ).toEqual(expectedCodes);
    },
  );

  it('DatasetClient.dataset(...) passes Wow-Freshness directly as a ViewSource', async () => {
    vi.stubGlobal('fetch', stubFetch('behind'));
    const datasets = new DatasetClient();
    const engine = engineOver(
      recordConfig(),
      datasets.dataset('sales', 'orders'),
    );
    const runtime = await engine.open('orders-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(
      runtime.getSnapshot().result?.data.issues.map(found => found.code),
    ).toEqual(['runtime.freshness.behind']);
  });
});

describe('UI rendering of freshness warnings across surfaces', () => {
  it.each<[ReadFreshness | 'silent', keyof typeof defaultMessages | null]>([
    ['behind', 'runtime.freshness.behind'],
    ['rebuilding', 'runtime.freshness.rebuilding'],
    ['unknown', 'runtime.freshness.unknown'],
    ['silent', 'runtime.freshness.unknown'],
    ['current', null],
  ])(
    'DataWorkbench renders freshness strip for %s in English',
    async (level, expectedKey) => {
      const engine = engineOver(recordConfig(), freshnessSource(level));
      render(
        <DataWorkbench
          engine={engine}
          definitionId="orders"
          instanceId="orders-1"
        />,
      );
      await waitFor(() => expect(screen.getByText('o-1')).toBeDefined());
      if (expectedKey === null) {
        expect(
          screen.queryByText(defaultMessages['runtime.freshness.behind']),
        ).toBeNull();
        expect(
          screen.queryByText(defaultMessages['runtime.freshness.rebuilding']),
        ).toBeNull();
        expect(
          screen.queryByText(defaultMessages['runtime.freshness.unknown']),
        ).toBeNull();
      } else {
        expect(
          await screen.findByText(defaultMessages[expectedKey]),
        ).toBeDefined();
      }
    },
  );

  it('DataWorkbench renders Simplified Chinese freshness wording', async () => {
    const engine = engineOver(recordConfig(), freshnessSource('rebuilding'));
    render(
      <MessagesProvider messages={zhCN}>
        <DataWorkbench
          engine={engine}
          definitionId="orders"
          instanceId="orders-1"
        />
      </MessagesProvider>,
    );
    expect(
      await screen.findByText(zhCN['runtime.freshness.rebuilding']),
    ).toBeDefined();
  });

  it('EmbeddedView renders freshness warning above an analysis view', async () => {
    const engine = engineOver(analysisConfig(), freshnessSource('behind'));
    render(<EmbeddedView engine={engine} instanceId="orders-1" />);
    expect(
      await screen.findByText(defaultMessages['runtime.freshness.behind']),
    ).toBeDefined();
  });

  it('Dashboard panel surfaces child freshness warning on its panel issues and renders cleanly', async () => {
    const panelView: ViewInstance = {
      id: 'orders-1',
      definitionId: 'orders',
      title: 'Orders table',
      scope: 'shared',
      revision: '1',
      config: recordConfig(),
    };
    const board: ViewInstance = {
      id: 'board-1',
      definitionId: 'overview',
      title: 'Overview',
      scope: 'shared',
      revision: '1',
      config: dashboardConfig({
        panels: [
          {
            id: 'p1',
            kind: 'view',
            instanceId: 'orders-1',
            bindings: [],
            layout: { x: 0, y: 0, w: 12, h: 4 },
          },
        ],
      }) as DashboardViewConfig,
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        freshnessSource('behind'),
      ),
      store: new MemoryViewStore({ instances: [panelView, board] }),
    });
    const runtime = await engine.open('board-1');
    await waitFor(() => {
      if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
      expect(runtime.getSnapshot().panels[0]?.issues).toEqual([
        {
          code: 'runtime.freshness.behind',
          path: ['panels', 0],
          severity: 'warning',
        },
      ]);
    });

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-1"
      />,
    );
    await act(async () => {
      await nextTask();
    });
    // Panel warning glyph trigger carries the freshness warning in its tooltip/label.
    const warning = await waitFor(() => {
      const found = document.querySelector('[data-slot="panel-warning"]');
      expect(found).not.toBeNull();
      return found!;
    });
    expect(warning.getAttribute('aria-label')).toBe(
      defaultMessages['runtime.freshness.behind'],
    );
  });

  it.each<[ReadFreshness | 'silent', keyof typeof defaultMessages | null]>([
    ['behind', 'runtime.freshness.behind'],
    ['silent', 'runtime.freshness.unknown'],
    ['current', null],
  ])(
    'EmbeddedDashboard renders panel freshness mark for %s even with panel titles hidden',
    async (level, expectedKey) => {
      const panelView: ViewInstance = {
        id: 'orders-1',
        definitionId: 'orders',
        title: 'Orders table',
        scope: 'shared',
        revision: '1',
        config: recordConfig(),
      };
      const board: ViewInstance = {
        id: 'board-1',
        definitionId: 'overview',
        title: 'Overview',
        scope: 'shared',
        revision: '1',
        config: dashboardConfig({
          panels: [
            {
              id: 'p1',
              kind: 'view',
              instanceId: 'orders-1',
              bindings: [],
              layout: { x: 0, y: 0, w: 12, h: 4 },
            },
          ],
        }) as DashboardViewConfig,
      };
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
          freshnessSource(level),
        ),
        store: new MemoryViewStore({ instances: [panelView, board] }),
      });

      render(
        <EmbeddedDashboard
          engine={engine}
          instanceId="board-1"
          withPanelTitles={false}
        />,
      );
      await waitFor(() => expect(screen.getByText('o-1')).toBeDefined());

      if (expectedKey === null) {
        expect(
          document.querySelector('[data-slot="panel-warning"]'),
        ).toBeNull();
      } else {
        const warning = await waitFor(() => {
          const found = document.querySelector('[data-slot="panel-warning"]');
          expect(found).not.toBeNull();
          return found!;
        });
        expect(warning.getAttribute('aria-label')).toBe(
          defaultMessages[expectedKey],
        );
      }
    },
  );
});
