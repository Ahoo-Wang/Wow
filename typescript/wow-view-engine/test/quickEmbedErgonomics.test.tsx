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
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { Fetcher } from '@ahoo-wang/fetcher';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  defaultRuntimeEnvironment,
  type FilterLeaf,
  type FilterTree,
} from '../src/index.js';
import { EmbeddedView, QuickAnalysis, QuickTable } from '../src/ui/embed.js';
import {
  normalizeScopeFilter,
  unknownScopeFields,
  type QuickScopeFilter,
} from '../src/ui/embed/scopeFilter.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';
import {
  INSTANT,
  ZONE,
  namedOrdersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { mine } from './fixtures/ui.js';

afterEach(cleanup);

function salesDescriptor(): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    model: QueryModels.DATASET,
    version: 'sha256:ergonomics-1',
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [
      describedField('order_id', {
        title: 'Order ID',
        role: QueryFieldRoles.IDENTITY,
      }),
      describedField('channel', { title: 'Channel' }),
      describedField('amount', {
        title: 'Amount',
        types: [QueryValueTypes.DECIMAL],
        exactNumber: true,
        semantic: { type: QuerySemanticTypes.MONEY, scale: 2, currency: 'CNY' },
      }),
      describedField('order_time', {
        title: 'Order Time',
        role: QueryFieldRoles.EVENT_TIME,
        types: [QueryValueTypes.INTEGER],
        semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
        aggregate: {
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          missingKey: false,
          functions: [AggregationFunction.MIN, AggregationFunction.MAX],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
      }),
    ],
    elements: [],
    metrics: [
      {
        name: 'gmv',
        title: 'GMV',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          alias: 'gmv',
        },
      },
    ],
  };
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function parseBody(body: unknown): { kind?: string } {
  if (!body) return {};
  if (typeof body === 'string') return JSON.parse(body) as { kind?: string };
  return body as { kind?: string };
}

function createDatasetFetcher(
  onQuery?: (url: string, body: unknown) => void,
): Fetcher {
  const descriptor = salesDescriptor();
  const fetchFn = vi.fn(async (url: string, init?: RequestInit) => {
    const method = (init?.method ?? 'GET').toUpperCase();
    if (url.endsWith('/wow/dataset') && method === 'GET') {
      return jsonResponse({
        datasets: [
          {
            name: 'retail.sales',
            context: 'retail',
            dataset: 'sales',
            title: 'Retail Sales',
            path: '/wow/dataset/retail/sales/query',
          },
        ],
      });
    }
    if (url.endsWith('/wow/dataset/retail/sales/query')) {
      if (method === 'GET') {
        return jsonResponse(descriptor);
      }
      const body = parseBody(init?.body);
      onQuery?.(url, body);
      if (body.kind === 'aggregate') {
        return jsonResponse({
          rows: [{ order_time: 1704067200000, gmv: '100.00' }],
        });
      }
      return jsonResponse({
        total: 1,
        nextCursor: null,
        list: [
          {
            order_id: 'ORD-1',
            channel: 'online',
            amount: '100.00',
            order_time: 1704067200000,
          },
        ],
      });
    }
    return jsonResponse({ title: 'Not Found', status: 404 }, 404);
  });
  return { fetch: fetchFn } as unknown as Fetcher;
}

describe('scopeFilter shorthand (#9596)', () => {
  it('normalizeScopeFilter handles null, FilterTree, FilterLeaf, and equality records', () => {
    expect(normalizeScopeFilter(null)).toBeNull();
    expect(normalizeScopeFilter(undefined)).toBeNull();

    const tree: FilterTree = {
      op: 'or',
      children: [{ field: 'channel', operator: FilterOperator.EQ, value: 'a' }],
    };
    expect(normalizeScopeFilter(tree)).toBe(tree);

    const leaf: FilterLeaf = {
      field: 'amount',
      operator: FilterOperator.GTE,
      value: 100,
    };
    expect(normalizeScopeFilter(leaf)).toEqual({
      op: 'and',
      children: [leaf],
    });

    expect(
      normalizeScopeFilter({
        customer_id: 'C-1',
        channel: 'online',
        optionalField: undefined,
      }),
    ).toEqual({
      op: 'and',
      children: [
        { field: 'customer_id', operator: 'eq', value: 'C-1' },
        { field: 'channel', operator: 'eq', value: 'online' },
      ],
    });

    expect(normalizeScopeFilter({})).toBeNull();
    expect(normalizeScopeFilter({ skipped: undefined })).toBeNull();

    // A plain record with a key named "field" (without operator/value) is still a record.
    expect(normalizeScopeFilter({ field: 'custom-value' })).toEqual({
      op: 'and',
      children: [{ field: 'field', operator: 'eq', value: 'custom-value' }],
    });
  });

  it('QuickAnalysis normalizes a plain equality record scopeFilter before querying', async () => {
    const queries: Array<{ path: string; body: unknown }> = [];
    const fetcher = createDatasetFetcher((path, body) =>
      queries.push({ path, body }),
    );

    render(
      <QuickAnalysis
        fetcher={fetcher}
        dataset="retail.sales"
        scopeFilter={{ channel: 'online' }}
      />,
    );

    await waitFor(() => {
      expect(queries.length).toBeGreaterThan(0);
    });
    expect(JSON.stringify(queries[0]!.body)).toContain('"channel"');
    expect(JSON.stringify(queries[0]!.body)).toContain('"online"');
  });

  it.each([
    ['QuickAnalysis', QuickAnalysis, { channel: undefined }],
    ['QuickTable', QuickTable, { channel: undefined }],
    ['QuickTable', QuickTable, { channel: 'online', amount: undefined }],
    [
      'QuickTable',
      QuickTable,
      { field: 'channel', operator: FilterOperator.EQ, value: undefined },
    ],
    [
      'QuickTable',
      QuickTable,
      {
        op: 'and',
        children: [
          {
            op: 'or',
            children: [
              {
                field: 'channel',
                operator: FilterOperator.EQ,
                value: undefined,
              },
            ],
          },
        ],
      },
    ],
  ])(
    '%s queries nothing while a value of its scope is not known, and says which (%#)',
    async (_name, Quick, scopeFilter) => {
      const queries: unknown[] = [];
      const fetcher = createDatasetFetcher((_path, body) => queries.push(body));
      const at = (scope: unknown) => (
        <Quick
          fetcher={fetcher}
          dataset="retail.sales"
          scopeFilter={scope as QuickScopeFilter}
        />
      );
      const { rerender, container } = render(at(scopeFilter));
      const waiting = () =>
        container.querySelector('[data-slot="embed-scope-waiting"]');
      await waitFor(() => expect(waiting()).not.toBeNull());
      expect(waiting()!.querySelector('[role="status"]')).not.toBeNull();
      expect(waiting()!.textContent).toMatch(/Waiting for the page to set: \S/);
      await new Promise(resolve => setTimeout(resolve, 25));
      expect(queries).toEqual([]);

      rerender(at({ channel: 'online' }));
      await waitFor(() => expect(queries.length).toBeGreaterThan(0));
      expect(waiting()).toBeNull();
      expect(
        queries.every(body => JSON.stringify(body).includes('"online"')),
      ).toBe(true);
    },
  );

  it('asks only of a value that is given as not known', () => {
    for (const known of [
      null,
      {},
      { channel: null },
      { field: 'channel', operator: FilterOperator.IS_NULL },
      { op: 'and', children: [] },
    ])
      expect(unknownScopeFields(known as QuickScopeFilter | null)).toEqual([]);
  });

  it.each([
    [
      'a field called operator beside it',
      { operator: 'bob', channel: undefined },
      ['channel'],
    ],
    [
      'a list that holds one',
      { field: 'channel', operator: FilterOperator.IN, value: [undefined] },
      ['channel'],
    ],
    [
      'an operator that takes none',
      { field: 'channel', operator: 'is-null', value: undefined },
      [],
    ],
    [
      'a time before now, which takes an offset and no value',
      { field: 'at', operator: 'before-now', value: undefined },
      [],
    ],
  ])('reads a value not known yet: %s', (_what, scope, fields) => {
    expect(unknownScopeFields(scope as unknown as QuickScopeFilter)).toEqual(
      fields,
    );
  });

  it.each([
    [
      'a leaf with no value key',
      { field: 'channel', operator: 'is-null' },
      [{ field: 'channel', operator: 'is-null' }],
    ],
    [
      'a leaf whose value is not known, of an operator that takes none',
      { field: 'channel', operator: 'is-null', value: undefined },
      [{ field: 'channel', operator: 'is-null', value: undefined }],
    ],
    [
      'an operator there is not, as fields of a map',
      { field: 'channel', operator: 'bob' },
      [
        { field: 'field', operator: 'eq', value: 'channel' },
        { field: 'operator', operator: 'eq', value: 'bob' },
      ],
    ],
    [
      'a key beside the leaf, as fields of a map',
      { field: 'channel', operator: 'eq', value: 'x', amount: 1 },
      [
        { field: 'field', operator: 'eq', value: 'channel' },
        { field: 'operator', operator: 'eq', value: 'eq' },
        { field: 'value', operator: 'eq', value: 'x' },
        { field: 'amount', operator: 'eq', value: 1 },
      ],
    ],
  ])('reads %s', (_what, scope, children) => {
    expect(normalizeScopeFilter(scope as unknown as QuickScopeFilter)).toEqual({
      op: 'and',
      children,
    });
    if (children[0]!.field === 'channel')
      expect(unknownScopeFields(scope as unknown as QuickScopeFilter)).toEqual(
        [],
      );
  });

  it.each([
    ['QuickAnalysis', QuickAnalysis],
    ['QuickTable', QuickTable],
  ] as const)(
    '%s asks under a leaf of an operator that takes no value, given or not',
    async (_name, Embed) => {
      for (const scope of [
        { field: 'channel', operator: 'is-null' },
        { field: 'channel', operator: 'is-null', value: undefined },
      ]) {
        const queries: unknown[] = [];
        const fetcher = createDatasetFetcher((_path, body) =>
          queries.push(body),
        );
        const { unmount } = render(
          <Embed
            fetcher={fetcher}
            dataset="retail.sales"
            scopeFilter={scope as unknown as QuickScopeFilter}
          />,
        );
        await waitFor(() => expect(queries.length).toBeGreaterThan(0));
        expect(JSON.stringify(queries[0])).toContain('"channel"');
        unmount();
      }
    },
  );

  it('QuickTable normalizes a FilterLeaf scopeFilter before querying', async () => {
    const queries: Array<{ path: string; body: unknown }> = [];
    const fetcher = createDatasetFetcher((path, body) =>
      queries.push({ path, body }),
    );

    render(
      <QuickTable
        fetcher={fetcher}
        dataset="retail.sales"
        scopeFilter={{
          field: 'channel',
          operator: FilterOperator.EQ,
          value: 'online',
        }}
      />,
    );

    await waitFor(() => {
      expect(queries.length).toBeGreaterThan(0);
    });
    expect(JSON.stringify(queries[0]!.body)).toContain('"channel"');
    expect(JSON.stringify(queries[0]!.body)).toContain('"online"');
  });

  it('QuickTable re-rendering with an equivalent inline record scopeFilter does not re-query, and updating it re-queries', async () => {
    const queries: Array<{ path: string; body: unknown }> = [];
    const fetcher = createDatasetFetcher((path, body) =>
      queries.push({ path, body }),
    );

    const { rerender } = render(
      <QuickTable
        fetcher={fetcher}
        dataset="retail.sales"
        scopeFilter={{ channel: 'online' }}
      />,
    );

    await waitFor(() => {
      expect(queries.length).toBe(1);
    });

    // Fresh object identity with identical value must stay quiet.
    rerender(
      <QuickTable
        fetcher={fetcher}
        dataset="retail.sales"
        scopeFilter={{ channel: 'online' }}
      />,
    );
    await new Promise(resolve => setTimeout(resolve, 25));
    expect(queries.length).toBe(1);

    // Updating the shorthand record value triggers a new scoped query.
    rerender(
      <QuickTable
        fetcher={fetcher}
        dataset="retail.sales"
        scopeFilter={{ channel: 'offline' }}
      />,
    );
    await waitFor(() => {
      expect(queries.length).toBe(2);
    });
    expect(JSON.stringify(queries[1]!.body)).toContain('"offline"');
  });
  it('QuickTable re-rendered with an equal inline dataset and config keeps its engine and asks nothing again (#9928)', async () => {
    const queries: unknown[] = [];
    const fetcher = createDatasetFetcher((_path, body) => queries.push(body));
    const described = () =>
      vi
        .mocked(fetcher.fetch)
        .mock.calls.filter(
          ([url, init]) =>
            String(url).endsWith('/query') &&
            (init?.method ?? 'GET').toUpperCase() === 'GET',
        ).length;
    const table = () => (
      <QuickTable
        fetcher={fetcher}
        dataset={{
          context: 'retail',
          dataset: 'sales',
          path: '/wow/dataset/retail/sales/query',
        }}
        config={recordConfig({
          table: { columns: [{ field: 'order_id' }, { field: 'amount' }] },
          card: { title: 'order_id', fields: ['amount'] },
        })}
      />
    );

    const { rerender } = render(table());
    await waitFor(() => expect(queries.length).toBe(1));
    const asked = described();

    rerender(table());
    rerender(table());
    await new Promise(resolve => setTimeout(resolve, 25));

    expect(described()).toBe(asked);
    expect(queries.length).toBe(1);
  });
});

describe('EmbedBaseProps colorMode="host" alignment (#9597)', () => {
  it('QuickAnalysis and QuickTable accept colorMode="host" and inherit host theme without data-theme', async () => {
    const fetcher = createDatasetFetcher();
    const { container: analysisContainer } = render(
      <QuickAnalysis
        fetcher={fetcher}
        dataset="retail.sales"
        colorMode="host"
      />,
    );

    const loadingSurface = analysisContainer.querySelector(
      '[data-slot="view-surface"]',
    );
    expect(loadingSurface).not.toBeNull();
    expect(loadingSurface?.getAttribute('data-theme')).toBeNull();

    await waitFor(() => {
      expect(
        analysisContainer.querySelector('[data-slot="embed-opening"]'),
      ).toBeNull();
    });
    expect(
      analysisContainer
        .querySelector('[data-slot="view-surface"]')
        ?.getAttribute('data-theme'),
    ).toBeNull();

    const { container: tableContainer } = render(
      <QuickTable fetcher={fetcher} dataset="retail.sales" colorMode="host" />,
    );
    await waitFor(() => {
      expect(
        tableContainer.querySelector('[data-slot="embed-opening"]'),
      ).toBeNull();
    });
    expect(
      tableContainer
        .querySelector('[data-slot="view-surface"]')
        ?.getAttribute('data-theme'),
    ).toBeNull();

    const { container: darkContainer } = render(
      <QuickTable fetcher={fetcher} dataset="retail.sales" colorMode="dark" />,
    );
    expect(
      darkContainer
        .querySelector('[data-slot="view-surface"]')
        ?.getAttribute('data-theme'),
    ).toBe('dark');
  });

  it('EmbeddedView accepts colorMode="host" and leaves data-theme unset', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([namedOrdersDefinition()], () =>
        testSource({
          paged: () =>
            Promise.resolve({
              total: 1,
              exact: true,
              list: [{ id: 'o-1', createdAt: INSTANT }],
            }),
        }),
      ),
      store: new MemoryViewStore({
        instances: [{ ...mine, config: recordConfig() }],
      }),
      environment: defaultRuntimeEnvironment({ timeZone: ZONE }),
    });

    const { container } = render(
      <EmbeddedView engine={engine} instanceId="orders-1" colorMode="host" />,
    );

    await waitFor(() => {
      expect(container.querySelector('[data-slot="embed-opening"]')).toBeNull();
    });
    expect(
      container
        .querySelector('[data-slot="view-surface"]')
        ?.getAttribute('data-theme'),
    ).toBeNull();
    engine.dispose();
  });

  it('describes an unreachable server as unreachable rather than a server error (#10678)', async () => {
    const fetcher = {
      fetch: vi.fn(() => Promise.reject(new TypeError('Failed to fetch'))),
    } as unknown as Fetcher;

    const { container } = render(
      <QuickTable fetcher={fetcher} dataset="retail.sales" />,
    );

    const alert = await waitFor(() => {
      const node = container.querySelector('[role="alert"]');
      expect(node).not.toBeNull();
      return node!;
    });
    expect(alert.textContent).toMatch(/could not be reached|Could not reach/i);
    expect(alert.textContent).not.toContain('Failed to fetch');
  });

  it('useQuickDataset immediately enters loading and drops prior engine when fetcher changes', async () => {
    const { renderHook } = await import('@testing-library/react');
    const { useQuickDataset } =
      await import('../src/ui/embed/useQuickDataset.js');
    const fetcherA = createDatasetFetcher();
    const fetcherB = createDatasetFetcher();

    const { result, rerender } = renderHook(
      ({ fetcher }: { fetcher: Fetcher }) =>
        useQuickDataset({
          fetcher,
          dataset: 'retail.sales',
          kind: 'record',
        }),
      { initialProps: { fetcher: fetcherA } },
    );

    await waitFor(() => expect(result.current.status).toBe('ready'));
    const engineA = result.current.engine;
    expect(engineA).not.toBeNull();

    rerender({ fetcher: fetcherB });
    // Immediately on rerender with a new fetcher, prior caller's engine must not be returned.
    expect(result.current.status).toBe('loading');
    expect(result.current.engine).toBeNull();

    await waitFor(() => expect(result.current.status).toBe('ready'));
    expect(result.current.engine).not.toBeNull();
    expect(result.current.engine).not.toBe(engineA);
  });

  it('useQuickDataset switching fetcher A -> B -> A before B loads never returns disposed engine A', async () => {
    const { renderHook } = await import('@testing-library/react');
    const { useQuickDataset } =
      await import('../src/ui/embed/useQuickDataset.js');
    const fetcherA = createDatasetFetcher();
    const pendingB = {
      fetch: vi.fn(() => new Promise<Response>(() => {})),
    } as unknown as Fetcher;

    const { result, rerender } = renderHook(
      ({ fetcher }: { fetcher: Fetcher }) =>
        useQuickDataset({
          fetcher,
          dataset: 'retail.sales',
          kind: 'record',
        }),
      { initialProps: { fetcher: fetcherA } },
    );

    await waitFor(() => expect(result.current.status).toBe('ready'));
    const engineA = result.current.engine;
    expect(engineA).not.toBeNull();

    // Switch to B (disposes engineA), then back to A before B resolves.
    rerender({ fetcher: pendingB });
    expect(result.current.status).toBe('loading');
    expect(result.current.engine).toBeNull();

    rerender({ fetcher: fetcherA });
    expect(result.current.status).toBe('loading');
    expect(result.current.engine).toBeNull();

    await waitFor(() => expect(result.current.status).toBe('ready'));
    expect(result.current.engine).not.toBeNull();
    expect(result.current.engine).not.toBe(engineA);
  });
});
