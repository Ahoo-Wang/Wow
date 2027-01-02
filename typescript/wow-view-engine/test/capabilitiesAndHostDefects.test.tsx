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

import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  AggregationDateUnit,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  FilterOperator,
  HavingExpressionType,
  QueryErrorCodes,
  QuerySemanticTypes,
  QueryValueTypes,
  SortDirection,
  TimeUnit,
  type FilterExpression,
  type HavingExpression,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  defineView,
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type DataViewDefinition,
  type ViewRouter,
} from '../src/index.js';
import {
  ViewSurfaceHostContext,
  type DatasetsState,
  type SurfaceHostContextData,
  type ViewSurfaceHost,
} from '../src/react/index.js';
import {
  bind,
  DatasetWorkbench,
  useViewNavigation,
  ViewHost,
} from '../src/ui/index.js';
import { memorySource } from '../src/testing/index.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { reopened } from '../src/capabilities/open.js';
import { durationOf } from '../src/capabilities/semantic.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';
import {
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const ALL_FILTER: FilterExpression = { op: FilterOperator.MATCH_ALL };

describe('#9931 item 1: withDuration respects comparable: false', () => {
  it('does not grant EXPRESSION on a non-comparable time field even when aggregate lists DATE_HISTOGRAM', () => {
    const descriptor: QueryModelDescriptor = ordersDescriptor({
      record: {
        ...ordersDescriptor().record,
        rootOperators: [FilterOperator.EXPRESSION],
      },
      fields: [
        describedField('id'),
        describedField('createdAt', {
          types: [QueryValueTypes.INTEGER],
          filter: { operators: [] },
          sensitivity: { level: 'restricted', comparable: false },
          aggregate: {
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            functions: [],
            any: false,
            distinctCount: false,
            percentile: false,
            firstLast: false,
            expressionInput: false,
            missingKey: false,
            inMetricFilter: false,
          },
        }),
        describedField('updatedAt', {
          types: [QueryValueTypes.INTEGER],
          filter: { operators: [FilterOperator.GTE] },
          aggregate: {
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            functions: [],
            any: false,
            distinctCount: false,
            percentile: false,
            firstLast: false,
            expressionInput: false,
            missingKey: false,
            inMetricFilter: false,
          },
        }),
      ],
    });
    const definition: DataViewDefinition = ordersDefinition({
      fields: [
        { name: 'id', label: 'ID', kind: 'string' },
        {
          name: 'createdAt',
          label: 'Created',
          kind: 'datetime',
          operators: [FilterOperator.GTE, FilterOperator.EXPRESSION],
        },
        {
          name: 'updatedAt',
          label: 'Updated',
          kind: 'datetime',
          operators: [FilterOperator.GTE, FilterOperator.EXPRESSION],
        },
      ],
    });
    const narrowed = narrowDefinition(
      definition,
      descriptor,
      builtinFieldKindRegistry,
    ).definition;
    const created = narrowed.fields.find(field => field.name === 'createdAt');
    const updated = narrowed.fields.find(field => field.name === 'updatedAt');
    expect(created?.operators).toEqual([]);
    expect(updated?.operators).toContain(FilterOperator.EXPRESSION);
  });
});

describe('#9931 item 2: durationOf validates timeUnit', () => {
  it('returns undefined for unknown or missing time units and accepts epoch units', () => {
    expect(
      durationOf({
        type: QuerySemanticTypes.DURATION,
        timeUnit: 'NANOSECONDS' as never,
      }),
    ).toBeUndefined();
    expect(
      durationOf({
        type: QuerySemanticTypes.DURATION,
        timeUnit: '' as never,
      }),
    ).toBeUndefined();
    expect(
      durationOf({
        type: QuerySemanticTypes.DURATION,
        timeUnit: undefined as never,
      }),
    ).toBeUndefined();
    expect(
      durationOf({
        type: QuerySemanticTypes.DURATION,
        timeUnit: TimeUnit.MILLISECONDS,
      }),
    ).toEqual({ timeUnit: TimeUnit.MILLISECONDS });
    expect(
      durationOf({
        type: QuerySemanticTypes.DURATION,
        timeUnit: TimeUnit.SECONDS,
      }),
    ).toEqual({ timeUnit: TimeUnit.SECONDS });
  });
});

describe('#9931 item 3: unionAnalysis preserves rootGroups and limits', () => {
  it('keeps the source rootGroups and open plan limits when the snapshot analysis lacks them', () => {
    const base = ordersDescriptor();
    const withoutRootGroups: QueryModelDescriptor = {
      ...base,
      analysis: { ...base.analysis, rootGroups: false },
    };
    const withRootGroups: QueryModelDescriptor = {
      ...base,
      analysis: { ...base.analysis, rootGroups: true },
    };
    const declared = defineView(withoutRootGroups, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { id: 'Order', amount: 'Amount' },
      analysis: { limits: { maxGroups: 2 } },
    });
    // Simulate a snapshot analysis that lacked limits and rootGroups.
    const snapshotWithoutLimits: DataViewDefinition = {
      ...declared,
      analysis: declared.analysis
        ? {
            count: declared.analysis.count,
            fields: declared.analysis.fields,
          }
        : undefined,
    };
    const expanded = reopened(snapshotWithoutLimits, withRootGroups);
    expect(expanded.analysis?.rootGroups).toBe(true);
    expect(expanded.analysis?.limits).toEqual({ maxGroups: 2 });

    // Host explicitly declined rootGroups: must remain false.
    const declined = defineView(withoutRootGroups, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { id: 'Order', amount: 'Amount' },
      analysis: { rootGroups: false },
    });
    expect(reopened(declined, withRootGroups).analysis?.rootGroups).toBe(false);
  });
});

describe('#9931 item 4: memorySource enforces entry budgets and 10,000 dense bucket limit', () => {
  const docs = [1, 2, 3].map(n => ({
    aggregateId: `a-${n}`,
    state: { n, at: n * 1_000 },
  }));

  it('refuses page index 0, invalid page sizes, and page windows past 10,000', async () => {
    const source = memorySource(docs);
    await expect(
      source.paged({ filter: ALL_FILTER, pagination: { index: 0, size: 10 } }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [
        { path: 'pagination.index', code: QueryErrorCodes.SIZE_OUT_OF_RANGE },
      ],
    });
    await expect(
      source.paged({ filter: ALL_FILTER, pagination: { index: 1, size: 0 } }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [
        { path: 'pagination.size', code: QueryErrorCodes.SIZE_OUT_OF_RANGE },
      ],
    });
    await expect(
      source.paged({ filter: ALL_FILTER, pagination: { index: 1, size: 101 } }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [
        { path: 'pagination.size', code: QueryErrorCodes.SIZE_OUT_OF_RANGE },
      ],
    });
    await expect(
      source.paged({
        filter: ALL_FILTER,
        pagination: { index: 101, size: 100 },
      }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [
        { path: 'pagination', code: QueryErrorCodes.SIZE_OUT_OF_RANGE },
      ],
    });
  });

  it('refuses cursor size out of range and aggregation limit out of range', async () => {
    const source = memorySource(docs);
    await expect(
      source.cursor({ filter: ALL_FILTER, size: 0 }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'size', code: QueryErrorCodes.SIZE_OUT_OF_RANGE }],
    });
    await expect(
      source.cursor({ filter: ALL_FILTER, size: 101 }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'size', code: QueryErrorCodes.SIZE_OUT_OF_RANGE }],
    });
    await expect(
      source.aggregate({
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
        limit: 0,
      }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'limit', code: QueryErrorCodes.SIZE_OUT_OF_RANGE }],
    });
    await expect(
      source.aggregate({
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
        limit: 10_001,
      }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'limit', code: QueryErrorCodes.SIZE_OUT_OF_RANGE }],
    });
  });

  it('refuses filters and having expressions that exceed node or value budgets', async () => {
    const source = memorySource(docs);
    const tooManyNodes: FilterExpression = {
      op: FilterOperator.AND,
      operands: Array.from({ length: 128 }, (_, i) => ({
        op: FilterOperator.EQ,
        field: 'state.n',
        value: i,
      })),
    };
    await expect(source.paged({ filter: tooManyNodes })).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'filter', code: QueryErrorCodes.FILTER_TOO_LARGE }],
    });

    const tooManyValues: FilterExpression = {
      op: FilterOperator.IN,
      field: 'state.n',
      values: Array.from({ length: 1_001 }, (_, i) => i),
    };
    await expect(
      source.cursor({ filter: tooManyValues }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'filter', code: QueryErrorCodes.FILTER_TOO_LARGE }],
    });

    const tooLargeHaving: HavingExpression = {
      type: HavingExpressionType.IN,
      metric: 'c',
      values: [0, ...Array.from({ length: 1_000 }, (_, i) => i + 1)],
    };
    await expect(
      source.aggregate({
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
        having: tooLargeHaving,
      }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'having', code: QueryErrorCodes.FILTER_TOO_LARGE }],
    });

    const tooManyHavingNodes: HavingExpression = {
      type: HavingExpressionType.AND,
      operands: [
        {
          type: HavingExpressionType.CONDITION,
          metric: 'c',
          operator: ComparisonOperator.GTE,
          value: 0,
        },
        ...Array.from({ length: 127 }, (_, i) => ({
          type: HavingExpressionType.CONDITION,
          metric: 'c',
          operator: ComparisonOperator.GTE,
          value: i + 1,
        })),
      ],
    };
    await expect(
      source.aggregate({
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
        having: tooManyHavingNodes,
      }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.invalid',
      violations: [{ path: 'having', code: QueryErrorCodes.FILTER_TOO_LARGE }],
    });
  });

  it('stops dense date histogram fill at 10,000 buckets with too-many-groups', async () => {
    // 10,000 seconds apart => 10,001 dense 1-second buckets.
    const wide = [
      { aggregateId: 'a-1', state: { at: 0 } },
      { aggregateId: 'a-2', state: { at: 10_000 * 1_000 } },
    ];
    const source = memorySource(wide);
    await expect(
      source.aggregate({
        groupBy: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'state.at',
            alias: 'bucket',
            unit: AggregationDateUnit.SECOND,
            dense: true,
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
        sort: [{ field: 'bucket', direction: SortDirection.ASC }],
        limit: 10,
      }),
    ).rejects.toMatchObject({
      status: 400,
      code: 'wow.query.too-many-groups',
      violations: [{ path: 'limit', code: QueryErrorCodes.TOO_MANY_GROUPS }],
    });
  });
});

describe('#9931 item 5: ViewHost and DatasetWorkbench clean up surface host context on unmount', () => {
  function recordingHost(): {
    host: ViewSurfaceHost;
    context: () => SurfaceHostContextData;
  } {
    let current: SurfaceHostContextData = {};
    return {
      host: {
        setHostContext: next => {
          current = { ...current, ...next };
        },
        registerSurface: () => () => {},
        updateSurface: () => {},
      },
      context: () => current,
    };
  }

  it('clears engine, router, and textWords when ViewHost unmounts', () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore(),
    });
    const router: ViewRouter = {
      location: { pathname: '/orders', search: '', state: null },
      go: () => {},
      href: path => path,
    };
    const messages = { 'orders.title': 'Orders' };
    const { host, context } = recordingHost();

    const { unmount } = render(
      <ViewHost
        engine={engine}
        router={router}
        messages={messages}
        surfaceHost={host}
      >
        <div>ready</div>
      </ViewHost>,
    );
    expect(context().engine).toBe(engine);
    expect(context().router).toBe(router);
    expect(context().textWords).toBe(messages);

    unmount();
    expect(context().engine).toBeUndefined();
    expect(context().router).toBeUndefined();
    expect(context().textWords).toBeUndefined();
  });

  it('clears listDatasets when DatasetWorkbench unmounts', () => {
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore(),
    });
    const datasets: DatasetsState = {
      status: 'success',
      datasets: [],
      duplicates: [],
      missing: [],
      error: null,
      refresh: () => Promise.resolve(),
    };
    const { host, context } = recordingHost();

    const { unmount } = render(
      <ViewSurfaceHostContext.Provider value={host}>
        <DatasetWorkbench engine={engine} datasets={datasets} />
      </ViewSurfaceHostContext.Provider>,
    );
    expect(typeof context().listDatasets).toBe('function');

    unmount();
    expect(context().listDatasets).toBeUndefined();
  });
});

describe('#9931 item 6: useViewNavigation reacts to registered and unregistered definitions', () => {
  function NavIds() {
    const items = useViewNavigation();
    return <div data-testid="nav">{items.map(item => item.id).join(',')}</div>;
  }

  it('updates when definitions are registered or unregistered on the engine', () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore(),
    });
    const bindings = [
      bind('orders', { route: id => (id ? `/orders?view=${id}` : '/orders') }),
      bind('customers', {
        route: id => (id ? `/customers?view=${id}` : '/customers'),
      }),
    ];

    render(
      <ViewHost engine={engine} bindings={bindings}>
        <NavIds />
      </ViewHost>,
    );
    expect(screen.getByTestId('nav').textContent).toBe('orders');

    act(() => {
      engine.register({
        definition: ordersDefinition({
          id: 'customers',
          source: 'customers',
          title: 'Customers',
        }),
        source: testSource(),
      });
    });
    expect(screen.getByTestId('nav').textContent).toBe('orders,customers');

    act(() => {
      engine.unregister('customers');
    });
    expect(screen.getByTestId('nav').textContent).toBe('orders');
  });
});

describe('#9931 item 7: MemoryViewStore bounds its replay outcome maps', () => {
  it('keeps recent requestIds idempotent while evicting old preference and instance outcomes', async () => {
    const store = new MemoryViewStore();
    const created = await store.create(
      {
        definitionId: 'orders',
        title: 'Mine',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'create-1' },
    );

    let instanceRev = created.revision;
    let prefRev = '0';
    for (let i = 1; i <= 600; i++) {
      const saved = await store.save(
        created.id,
        recordConfig({ pageSize: (i % 50) + 1 }),
        instanceRev,
        { requestId: `save-${i}` },
      );
      instanceRev = saved.revision;

      const pref = await store.setPreferences(
        'orders',
        {
          revision: prefRev,
          defaultInstanceId: null,
          order: [],
          lastTabs: { board: `tab-${i}` },
        },
        { requestId: `pref-${i}` },
      );
      prefRev = pref.revision;
    }

    // Most recent requestIds still replay idempotently.
    const replayedSave = await store.save(
      created.id,
      recordConfig({ pageSize: 1 }),
      'stale',
      { requestId: 'save-600' },
    );
    expect(replayedSave.revision).toBe(instanceRev);

    const replayedPref = await store.setPreferences(
      'orders',
      { revision: '0', defaultInstanceId: null, order: [], lastTabs: {} },
      { requestId: 'pref-600' },
    );
    expect(replayedPref.revision).toBe(prefRev);

    // Oldest requestIds were evicted, so retrying them with their old revision conflicts.
    await expect(
      store.save(created.id, recordConfig({ pageSize: 2 }), '1', {
        requestId: 'save-1',
      }),
    ).rejects.toBeInstanceOf(ViewStoreError);
    await expect(
      store.setPreferences(
        'orders',
        {
          revision: '0',
          defaultInstanceId: null,
          order: [],
          lastTabs: { board: 'tab-1' },
        },
        { requestId: 'pref-1' },
      ),
    ).rejects.toBeInstanceOf(ViewStoreError);
  });
});
