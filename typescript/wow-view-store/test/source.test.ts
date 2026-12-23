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

import { describe, expect, it, vi } from 'vitest';
import {
  DatasetClient,
  EventQueryClient,
  QueryModelClient,
  SnapshotQueryClient,
} from '@ahoo-wang/wow-client';
import {
  type DataViewDefinition,
  DatasetResources,
  MemoryViewStore,
  ViewEngine,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import {
  PagingMode,
  QueryValueKind,
  type QueryModelDescriptor,
  QueryModels,
  QueryValueTypes,
  FilterOperator,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { datasetCatalogOf, snapshotViewSource } from '../src/index.js';
import type { FakeDataset } from './support/fakeViewStore.js';
import { actingAs, installFake } from './support.js';

const ROWS = [
  { id: 'a', amount: 1 },
  { id: 'b', amount: 2 },
];

const DESCRIPTOR = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  fields: [],
};

/** A dataset's descriptor as the V10 service answers it: two scalar columns. */
const DATASET_DESCRIPTOR = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  timeZone: 'UTC',
  record: {
    identity: 'order_id',
    paging: [PagingMode.PAGED],
    rootOperators: [],
  },
  limits: {
    maxListSize: 1000,
    defaultListSize: 10,
    maxPageSize: 100,
    maxPageWindow: 10_000,
    maxFilterNodes: 256,
    maxFilterValues: 1000,
    maxSortFields: 8,
    aggregation: {
      maxGroups: 8,
      maxMetrics: 16,
      maxElements: 4,
      maxLimit: 1000,
      maxExpressionDepth: 8,
      maxExpressionNodes: 64,
    },
  },
  analysis: {
    metrics: [],
    expressions: false,
    having: { metrics: [] },
    sort: { groups: true, metrics: true },
    dense: false,
    approximate: [],
    dateUnits: [],
    dateParts: [],
    dateDiffUnits: [],
  },
  fields: ['order_id', 'city'].map(path => ({
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    project: true,
    filter: { operators: [] },
    sort: { paged: true, cursor: true },
    aliases: [],
  })),
  elements: [],
  dynamic: [],
  constraints: [],
} as unknown as QueryModelDescriptor;

function orders(): FakeDataset {
  return {
    context: 'sales',
    dataset: 'orders',
    title: 'Orders',
    source: {
      paged: vi.fn(async () => ({ total: 2, list: ROWS })),
      cursor: vi.fn(async () => ({ list: ROWS, nextCursor: null })),
      aggregate: vi.fn(async () => ({ rows: [{ total: 3 }] })),
      describe: vi.fn(async () => ({
        notModified: false,
        descriptor: DESCRIPTOR,
      })),
    },
  };
}

describe('the V10 data sources', () => {
  it('list the datasets as the engine’s directory reads them, each its query client as the source', async () => {
    const told = {
      description: 'Every order placed',
      tags: ['sales'],
      version: 'sha256:1',
    };
    const dataset = { ...orders(), ...told };
    const fake = installFake({ datasets: [dataset] });
    const datasets = new DatasetClient({ fetcher: actingAs({}) });
    const catalog = datasetCatalogOf(datasets);

    const listed = await catalog.list();
    expect(listed).toEqual({
      datasets: [
        {
          name: 'sales.orders',
          context: 'sales',
          dataset: 'orders',
          path: '/wow/dataset/sales/orders/query',
          title: 'Orders',
          ...told,
        },
      ],
    });
    const source = catalog.source(listed.datasets[0]);
    // The dataset's own client, no adapter in between.
    expect(source).toBeInstanceOf(QueryModelClient);
    const { signal } = new AbortController();

    expect(
      await source.paged(
        { filter: { op: FilterOperator.MATCH_ALL } } as never,
        { signal },
      ),
    ).toEqual({ total: 2, exact: true, list: ROWS });
    expect(dataset.source.paged).toHaveBeenCalledWith({
      filter: { op: FilterOperator.MATCH_ALL },
    });
    expect(await source.cursor({} as never)).toEqual({
      list: ROWS,
      nextCursor: null,
    });
    expect(await source.aggregate({ metrics: [] } as never)).toEqual({
      rows: [{ total: 3 }],
    });
    expect(await source.describe!()).toMatchObject({
      notModified: false,
      descriptor: DESCRIPTOR,
    });
    // Its descriptor first, which says which of its rows' numbers are exact
    // (#8975), then the three reads and the describe asked for.
    expect(
      fake.requests
        .filter(({ path }) => path.endsWith('/orders/query'))
        .map(({ method }) => method),
    ).toEqual(['GET', 'POST', 'POST', 'POST', 'GET']);
  });

  it('query a dataset of a federated BFF on the path it lists, and name the upstreams it misses', async () => {
    const path = '/api/datasets/ordering/wow/dataset/sales/orders/query';
    const fake = installFake();
    fake.failNext(/\/wow\/dataset$/, () =>
      Response.json({
        datasets: [
          { name: 'sales.orders', context: 'sales', dataset: 'orders', path },
        ],
        missing: ['catalog'],
      }),
    );
    fake.failNext(/query$/, () => Response.json(DATASET_DESCRIPTOR));
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore(),
    });
    const { datasets, missing } = await new DatasetResources(engine, {
      catalogs: datasetCatalogOf(new DatasetClient({ fetcher: actingAs({}) })),
    }).refresh();
    expect(datasets.map(({ id }) => id)).toEqual(['sales.orders']);
    expect(missing).toEqual([
      { kind: 'upstream', catalog: 0, upstream: 'catalog' },
    ]);
    expect(fake.requests.map(request => request.path)).toEqual([
      '/wow/dataset',
      path,
    ]);
  });

  it('hand the directory read its signal', async () => {
    installFake({ datasets: [orders()] });
    const catalog = datasetCatalogOf(
      new DatasetClient({ fetcher: actingAs({}) }),
    );
    const abort = new AbortController();
    abort.abort();
    await expect(catalog.list({ signal: abort.signal })).rejects.toThrow();
  });

  it('serve an aggregate type’s events as a source, its client as it is (decision D235)', async () => {
    const fake = installFake();
    const source: ViewSource = new EventQueryClient(
      { context: 'sales', name: 'order' },
      { fetcher: actingAs({}) },
    );
    const streams = [{ aggregateId: 'o1', version: 1, events: [] }];
    fake.failNext(
      /\/sales\/order\/events\/query$/,
      () =>
        new Response(JSON.stringify({ total: 1, exact: true, list: streams }), {
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    expect(
      await source.paged({ filter: { op: FilterOperator.MATCH_ALL } } as never),
    ).toEqual({ total: 1, exact: true, list: streams });
    fake.failNext(
      /\/sales\/order\/events\/query$/,
      () =>
        new Response(
          JSON.stringify({
            rows: [{ event: 'sales.order.OrderPaid', n: 2 }],
          }),
          {
            headers: { 'Content-Type': 'application/json' },
          },
        ),
    );
    expect(
      await source.aggregate({
        elements: [{ path: 'events' }],
        groupBy: [
          { type: AggregationGroupType.TERMS, field: 'name', alias: 'event' },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'n' }],
      } as never),
    ).toEqual({ rows: [{ event: 'sales.order.OrderPaid', n: 2 }] });
  });

  it('read a page whose total the service did not count as no total', async () => {
    const fake = installFake();
    fake.failNext(
      /query$/,
      () =>
        new Response(JSON.stringify(DATASET_DESCRIPTOR), {
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    fake.failNext(
      /query$/,
      () =>
        new Response(
          JSON.stringify({ total: null, exact: false, list: ROWS }),
          { headers: { 'Content-Type': 'application/json' } },
        ),
    );
    const source: ViewSource = new DatasetClient({
      fetcher: actingAs({}),
    }).dataset('sales', 'orders');
    expect(await source.paged({} as never)).toEqual({
      total: null,
      exact: false,
      list: ROWS,
    });
  });

  it("read a dataset's integer field as its digits, as its descriptor declares it (#8975)", async () => {
    const fake = installFake();
    const declared = {
      ...DATASET_DESCRIPTOR,
      fields: [
        ...DATASET_DESCRIPTOR.fields,
        {
          ...DATASET_DESCRIPTOR.fields[0],
          path: 'member',
          types: [QueryValueTypes.INTEGER],
        },
      ],
    };
    fake.failNext(
      /query$/,
      () =>
        new Response(JSON.stringify(declared), {
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    fake.failNext(
      /query$/,
      () =>
        new Response(
          '{"total":2,"exact":true,"list":[' +
            '{"order_id":"a","member":9007199254740993},' +
            '{"order_id":"b","member":9007199254740992}]}',
          { headers: { 'Content-Type': 'application/json' } },
        ),
    );
    const source = datasetCatalogOf(
      new DatasetClient({ fetcher: actingAs({}) }),
    ).source({ context: 'sales', dataset: 'orders' });
    await source.describe!();
    expect((await source.paged({} as never)).list).toEqual([
      { order_id: 'a', member: '9007199254740993' },
      { order_id: 'b', member: '9007199254740992' },
    ]);
  });

  it('read a dataset whose service serves no descriptor as earlier versions did (#8975)', async () => {
    // The Storybook's V10 walkthrough serves its rows from a source with no
    // descriptor: the service answers its descriptor with a 404 and no code.
    const dataset = orders();
    delete (dataset.source as { describe?: unknown }).describe;
    const fake = installFake({ datasets: [dataset] });
    const source = datasetCatalogOf(
      new DatasetClient({ fetcher: actingAs({}) }),
    ).source({ context: 'sales', dataset: 'orders' });
    expect((await source.paged({} as never)).list).toEqual(ROWS);
    expect((await source.paged({} as never)).list).toEqual(ROWS);
    expect(
      fake.requests
        .filter(({ path }) => path.endsWith('/orders/query'))
        .map(({ method }) => method),
    ).toEqual(['GET', 'POST', 'POST']);
  });

  it('answer a descriptor still current as not modified, and a changed one with its version', async () => {
    const fake = installFake();
    const source: ViewSource = new DatasetClient({
      fetcher: actingAs({}),
    }).dataset('sales', 'orders');
    fake.failNext(
      /query$/,
      () =>
        new Response(null, { status: 304, headers: { ETag: '"sha256:1"' } }),
    );
    expect(await source.describe!('sha256:1')).toEqual({
      notModified: true,
      version: 'sha256:1',
    });
    fake.failNext(
      /query$/,
      () =>
        new Response(JSON.stringify(DESCRIPTOR), {
          headers: { 'Content-Type': 'application/json', ETag: '"sha256:2"' },
        }),
    );
    expect(await source.describe!('sha256:1')).toMatchObject({
      notModified: false,
      descriptor: DESCRIPTOR,
      version: 'sha256:2',
    });
  });

  it('serve every dataset a V10 directory lists in an engine, and its new columns after a new version', async () => {
    // Nothing here is stubbed between the store's catalog and the engine's
    // registry.
    let descriptor: QueryModelDescriptor = DATASET_DESCRIPTOR;
    const dataset: FakeDataset = {
      ...orders(),
      version: descriptor.version,
      source: {
        ...orders().source,
        describe: async () => ({ notModified: false, descriptor }),
      },
    };
    installFake({ datasets: [dataset] });
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore(),
    });
    const errors: unknown[] = [];
    const resources = new DatasetResources(engine, {
      catalogs: datasetCatalogOf(new DatasetClient({ fetcher: actingAs({}) })),
      onError: (_, error) => errors.push(error),
    });
    const { datasets: served } = await resources.refresh();
    expect(served.map(({ id }) => id)).toEqual(['sales.orders']);
    const definition = () =>
      engine.definitions.get('sales.orders') as DataViewDefinition;
    expect(definition().title).toBe('Orders');

    descriptor = {
      ...descriptor,
      version: 'sha256:2',
      fields: [
        ...descriptor.fields,
        { ...descriptor.fields[1]!, path: 'region' },
      ],
    };
    dataset.version = descriptor.version;
    await resources.refresh();
    expect(definition().fields.map(({ name }) => name)).toEqual([
      'order_id',
      'city',
      'region',
    ]);
    expect(errors).toEqual([]);
  });

  it('read a dataset without a title as untitled', async () => {
    installFake({ datasets: [{ ...orders(), title: undefined }] });
    const { datasets } = await datasetCatalogOf(
      new DatasetClient({ fetcher: actingAs({}) }),
    ).list();
    expect(datasets).toEqual([
      {
        name: 'sales.orders',
        context: 'sales',
        dataset: 'orders',
        path: '/wow/dataset/sales/orders/query',
      },
    ]);
  });
});

describe('snapshotViewSource', () => {
  it('omits projection when fullRecords is true and preserves readsNumberExactly and describe', async () => {
    const paged = vi.fn(async () => ({ total: 1, exact: true, list: ROWS }));
    const cursor = vi.fn(async () => ({ list: ROWS, nextCursor: null }));
    const aggregate = vi.fn(async () => ({ rows: [{ count: 2 }] }));
    const describe = vi.fn(async () => ({
      notModified: false as const,
      descriptor: DATASET_DESCRIPTOR,
    }));
    const readsNumberExactly = vi.fn((path: string) => path === 'state.amount');
    const base: ViewSource = {
      paged,
      cursor,
      aggregate,
      describe,
      readsNumberExactly,
    };

    const full = snapshotViewSource(base, { fullRecords: true });
    await full.paged({
      filter: { op: FilterOperator.MATCH_ALL },
      projection: { include: ['aggregateId'] },
      pagination: { index: 1, size: 10 },
    });
    expect(paged).toHaveBeenCalledWith(
      {
        filter: { op: FilterOperator.MATCH_ALL },
        pagination: { index: 1, size: 10 },
      },
      undefined,
    );
    await full.cursor({
      filter: { op: FilterOperator.MATCH_ALL },
      projection: { include: ['aggregateId'] },
      size: 10,
    });
    expect(cursor).toHaveBeenCalledWith(
      {
        filter: { op: FilterOperator.MATCH_ALL },
        size: 10,
      },
      undefined,
    );
    expect(full.readsNumberExactly?.('state.amount')).toBe(true);
    expect(full.readsNumberExactly?.('state.name')).toBe(false);
    expect(await full.describe?.()).toEqual({
      notModified: false,
      descriptor: DATASET_DESCRIPTOR,
    });
  });

  it('supports extraFields, normalizeRecord, and SnapshotQueryClient directly', async () => {
    const paged = vi.fn(async () => ({
      total: 1,
      exact: true,
      list: [{ id: 'a', amount: 1 }],
    }));
    const base: ViewSource = {
      paged,
      cursor: vi.fn(async () => ({ list: [], nextCursor: null })),
      aggregate: vi.fn(async () => ({ rows: [] })),
    };

    const adapted = snapshotViewSource<{ id: string; amount: number }>(base, {
      extraFields: ['state.status'],
      normalizeRecord: row => ({ ...row, amount: row.amount * 10 }),
    });
    const page = await adapted.paged({
      filter: { op: FilterOperator.MATCH_ALL },
      projection: { include: ['aggregateId'] },
      pagination: { index: 1, size: 10 },
    });
    expect(paged).toHaveBeenCalledWith(
      {
        filter: { op: FilterOperator.MATCH_ALL },
        projection: { include: ['aggregateId', 'state.status'] },
        pagination: { index: 1, size: 10 },
      },
      undefined,
    );
    expect(page.list).toEqual([{ id: 'a', amount: 10 }]);

    // SnapshotQueryClient with exact-number marks adapts directly and preserves readsNumberExactly.
    const snapshotClient = new SnapshotQueryClient(
      {
        context: 'sales',
        name: 'order',
        textNumbers: { state: { amount: true } },
      },
      { fetcher: actingAs({}) },
    );
    const wrapped = snapshotViewSource(snapshotClient, { fullRecords: true });
    expect(wrapped.readsNumberExactly?.('state.amount')).toBe(true);
    expect(wrapped.readsNumberExactly?.('state.title')).toBe(false);
  });
});
