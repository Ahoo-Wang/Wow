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

import { afterEach, describe, expect, expectTypeOf, it, vi } from 'vitest';
import {
  DatasetClient,
  EventQueryClient,
  FrameworkErrorCodes,
  QueryModelClient,
  SnapshotQueryClient,
  textNumbersFromDescriptor,
  type DatasetEntry,
  type DatasetListResult,
  type ViewStoreCapabilities,
} from '../src/index.js';
import {
  aggregation,
  filter,
  QueryModels,
  QuerySemanticTypes,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
  type DatasetAccessDescriptor,
  type FieldDescriptor,
  type QueryModelDescriptor,
  type ReferenceSemantic,
  type SemanticMetricDescriptor,
  type SensitivityDescriptor,
} from '../src/dsl.js';
import {
  BASE_URL,
  jsonResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub.js';

const clientOpts = () => ({ fetcher: testFetcher() });

const jsonText = (text: string, headers: Record<string, string> = {}) =>
  new Response(text, {
    headers: { 'Content-Type': 'application/json', ...headers },
  });

function sampleDescriptor(
  fields: Partial<FieldDescriptor>[],
  extra: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  return {
    model: QueryModels.DATASET,
    version: 'sha256:v1',
    timeZone: 'UTC',
    record: {
      identity: 'order_id',
      paging: ['list', 'paged', 'cursor'],
      rootOperators: [],
    },
    limits: {
      maxListSize: 1000,
      defaultListSize: 100,
      maxPageSize: 200,
      maxPageWindow: 10000,
      maxFilterNodes: 64,
      maxFilterValues: 100,
      maxSortFields: 4,
      aggregation: {
        maxGroups: 32,
        maxMetrics: 64,
        maxElements: 5,
        maxLimit: 10000,
        maxExpressionDepth: 8,
        maxExpressionNodes: 256,
      },
    },
    analysis: {
      metrics: ['count', 'numeric'],
      approximate: [],
      expressions: true,
      having: { metrics: ['count', 'numeric'] },
      sort: { groups: true, metrics: true },
      dense: true,
      dateUnits: ['day'],
      dateParts: ['month'],
      dateDiffUnits: ['day'],
    },
    fields: fields.map(field => ({
      path: 'id',
      types: [QueryValueTypes.STRING],
      kind: QueryValueKind.SCALAR,
      nullable: false,
      project: true,
      filter: { operators: [] },
      sort: { paged: true, cursor: false },
      aliases: [],
      ...field,
    })),
    elements: [],
    dynamic: [],
    constraints: [],
    ...extra,
  };
}

afterEach(() => vi.unstubAllGlobals());

describe('cross-layer wire contracts (D623/D624)', () => {
  it('supports extended DatasetEntry metadata and authoritative BFF routes', () => {
    const entry: DatasetEntry = {
      name: 'eshop.sales_overview',
      context: 'eshop',
      dataset: 'sales_overview',
      title: 'Sales Overview',
      description: 'Cross-aggregate order & customer wide table',
      path: '/api/datasets/ordering/wow/dataset/eshop/sales_overview/query',
      version: 'sha256:abc',
      tags: ['retail', 'sales'],
    };
    expect(entry.tags).toEqual(['retail', 'sales']);
    expect(entry.version).toBe('sha256:abc');
    expect(entry.path).toContain('/api/datasets/ordering/');
  });

  it('supports top-level metrics and access on QueryModelDescriptor without colliding with analysis.metrics', () => {
    const gmv: SemanticMetricDescriptor = {
      name: 'gmv',
      title: 'GMV',
      description: 'Gross merchandise value',
      metric: aggregation.sum(aggregation.field('amount'), 'gmv'),
      semantic: { type: QuerySemanticTypes.MONEY, currency: 'CNY', scale: 2 },
      group: 'revenue',
    };
    const access: DatasetAccessDescriptor = {
      scoped: true,
      maskedColumns: ['customer_phone'],
      joinMasks: [
        {
          source: 'customer',
          columns: ['customer_phone', 'customer_tier'],
          mode: 'mask-columns',
        },
      ],
    };
    const descriptor = sampleDescriptor(
      [
        {
          path: 'order_id',
          types: [QueryValueTypes.INTEGER],
          exactNumber: true,
          group: 'order',
        },
        {
          path: 'customer_id',
          types: [QueryValueTypes.STRING],
          group: 'customer',
          semantic: {
            type: QuerySemanticTypes.REFERENCE,
            contextName: 'crm',
            aggregateName: 'customer',
            tenantField: 'customer_tenant_id',
          },
        },
        {
          path: 'customer_phone',
          types: [QueryValueTypes.STRING],
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregatable: false,
            mask: 'redact',
          },
        },
      ],
      { metrics: [gmv], access },
    );

    expect(descriptor.metrics?.[0]?.name).toBe('gmv');
    expect(descriptor.analysis.metrics).toEqual(['count', 'numeric']);
    expect(descriptor.access?.scoped).toBe(true);
    expect(descriptor.access?.joinMasks?.[0]?.columns).toEqual([
      'customer_phone',
      'customer_tier',
    ]);
    expect(descriptor.fields[0]?.exactNumber).toBe(true);
    expect(descriptor.fields[0]?.group).toBe('order');
    expectTypeOf(descriptor.fields[1]?.semantic).toEqualTypeOf<
      FieldDescriptor['semantic']
    >();
    const ref: ReferenceSemantic = {
      type: QuerySemanticTypes.REFERENCE,
      contextName: 'crm',
      aggregateName: 'customer',
      tenantField: 'tenant_id',
    };
    expect(ref.tenantField).toBe('tenant_id');
    const legacySensitivity: SensitivityDescriptor = {
      level: SensitivityLevel.DISPLAY,
      comparable: true,
    };
    expect(legacySensitivity.aggregatable).toBeUndefined();
    expect(legacySensitivity.mask).toBeUndefined();
  });

  it('models ViewStoreCapabilities matching GET /view-store/capabilities', () => {
    const caps: ViewStoreCapabilities = {
      available: true,
      audiences: {
        personal: { create: true, save: true, rename: true, delete: true },
        shared: { create: true, save: true, rename: true, delete: false },
        system: { edit: false },
      },
      changeAudience: true,
      preferences: { reorder: true, setDefault: true },
      datasetWording: { edit: true },
      limits: { maxPageSize: 100, maxViewConfigBytes: 65536 },
    };
    expect(caps.available).toBe(true);
    expect(caps.audiences.shared.create).toBe(true);
    expect(caps.audiences.system.edit).toBe(false);
    expect(caps.preferences.reorder).toBe(true);
    expect(caps.datasetWording.edit).toBe(true);
    expect(caps.limits?.maxPageSize).toBe(100);
  });
});

describe('textNumbersFromDescriptor and QueryModelClient.withDescriptor', () => {
  it('derives stable exact-text marks for exactNumber: true, skips exactNumber: false, and keeps overflow marks for unmarked numbers', async () => {
    const descriptor = sampleDescriptor([
      {
        path: 'amount',
        types: [QueryValueTypes.DECIMAL],
        exactNumber: true,
        aliases: ['total_amount'],
      },
      {
        path: 'small_count',
        types: [QueryValueTypes.INTEGER],
        exactNumber: false,
      },
      {
        path: 'snowflake_id',
        types: [QueryValueTypes.INTEGER],
      },
      {
        path: 'title',
        types: [QueryValueTypes.STRING],
      },
    ]);

    const marks = textNumbersFromDescriptor(descriptor);
    expect(marks).toBeDefined();

    const { requests } = stubFetch(() =>
      jsonText(
        '{"list":[{"amount":12.50,"small_count":9007199254740993,"snowflake_id":9007199254740993,"title":"ok"},' +
          '{"amount":5,"small_count":42,"snowflake_id":42,"title":"two"}],"limited":false}',
      ),
    );

    const base = new QueryModelClient(
      '/wow/dataset/shop/orders/query',
      clientOpts(),
    );
    const ready = base.withDescriptor(descriptor);

    expect(base.readsNumberExactly('amount')).toBe(false);
    expect(ready.readsNumberExactly('amount')).toBe(true);
    expect(ready.readsNumberExactly('total_amount')).toBe(true);
    expect(ready.readsNumberExactly('small_count')).toBe(false);
    expect(ready.readsNumberExactly('snowflake_id')).toBe(true);
    expect(ready.readsNumberExactly('title')).toBe(false);

    const result = await ready.list({
      filter: filter.eq('amount', '12.50'),
    });
    expect(result.list).toEqual([
      {
        amount: '12.50',
        small_count: 9007199254740992,
        snowflake_id: '9007199254740993',
        title: 'ok',
      },
      {
        amount: '5',
        small_count: 42,
        snowflake_id: 42,
        title: 'two',
      },
    ]);
    // Zero extra GET describe calls; filter operand sent unquoted.
    expect(requests).toHaveLength(1);
    expect(requests[0]!.method).toBe('POST');
    expect(requests[0]!.text).toContain('"value":12.50');
  });

  it('returns undefined when no field needs exact-number handling and handles exactNumber on compound union fields', async () => {
    const descriptor = sampleDescriptor([
      { path: 'name', types: [QueryValueTypes.STRING] },
      { path: 'qty', types: [QueryValueTypes.INTEGER], exactNumber: false },
    ]);
    expect(textNumbersFromDescriptor(descriptor)).toBeUndefined();

    const compound = sampleDescriptor([
      {
        path: 'price',
        types: [QueryValueTypes.DECIMAL, QueryValueTypes.OBJECT],
        exactNumber: true,
        aliases: undefined as unknown as string[],
      },
      {
        path: 'price.cents',
        types: [QueryValueTypes.INTEGER],
        exactNumber: true,
      },
    ]);
    const { requests } = stubFetch(() =>
      jsonText(
        '{"list":[{"price":10.50},{"price":{"cents":25}}],"limited":false}',
      ),
    );
    const ready = new QueryModelClient(
      '/wow/dataset/shop/orders/query',
      clientOpts(),
    ).withDescriptor(compound);
    const res = await ready.list({ filter: filter.matchAll() });
    expect(res.list).toEqual([{ price: '10.50' }, { price: { cents: '25' } }]);
    expect(requests).toHaveLength(1);
  });
});

describe('withDescriptor of a client given its own marks (#10453)', () => {
  const WIDE = '9007199254740993';
  const field = (path: string, types: readonly string[]) => ({
    path,
    types,
    kind: QueryValueKind.SCALAR,
    nullable: false,
    project: true,
    aliases: [],
  });
  /** What a service answers for the type below: nothing in it says `string`. */
  const described = {
    model: QueryModels.SNAPSHOT,
    version: 'sha256:1',
    fields: [
      field('state.quantity', [QueryValueTypes.INTEGER]),
      field('state.price', [QueryValueTypes.DECIMAL]),
      field('events.body.amount', [QueryValueTypes.INTEGER]),
    ],
    elements: [{ path: 'events' }],
    dynamic: [],
  } as unknown as QueryModelDescriptor;
  const ORDER = {
    context: 'shop',
    name: 'order',
    textNumbers: {
      state: { quantity: true, price: true },
      events: { 'shop.order.OrderPaid': { amount: true } },
    },
  } as const;

  it("reads a generated client's fields and metrics as its types say, small ones too", async () => {
    const orders = new SnapshotQueryClient<
      { quantity: string; price: string },
      string
    >(ORDER, clientOpts());
    const ready = orders.withDescriptor(described);
    stubFetch(() =>
      jsonText(
        '{"list":[{"state":{"quantity":5,"price":2.50}}],"limited":false}',
      ),
    );
    const { list } = await ready.list({ filter: filter.matchAll() });
    expect(list[0]!.state).toEqual({ quantity: '5', price: '2.50' });
    stubFetch(() => jsonText(`{"rows":[{"small":2.50,"wide":${WIDE}.25}]}`));
    const { rows } = await ready.aggregate({
      metrics: [
        aggregation.sum(aggregation.field('state.price'), 'small'),
        aggregation.sum(aggregation.field('state.price'), 'wide'),
      ],
    });
    expect(rows).toEqual([{ small: 2.5, wide: `${WIDE}.25` }]);
  });

  it("reads each event's body by the event's name", async () => {
    const ready = new EventQueryClient(ORDER, clientOpts()).withDescriptor(
      described,
    );
    stubFetch(() =>
      jsonText(
        '{"list":[{"events":[' +
          '{"name":"shop.order.OrderPaid","body":{"amount":5}},' +
          '{"name":"shop.order.OrderNoted","body":{"amount":5}}]}],"limited":false}',
      ),
    );
    const { list } = await ready.list({ filter: filter.matchAll() });
    expect(list[0]!.events.map(event => event.body)).toEqual([
      { amount: '5' },
      { amount: 5 },
    ]);
  });

  it('reads by the last of several descriptors, and by the marks it was given whatever they say', async () => {
    const dataset = (path: string) =>
      sampleDescriptor([{ path, types: [QueryValueTypes.INTEGER] }]);
    const answer = `{"list":[{"id":${WIDE},"ticket":${WIDE}}],"limited":false}`;
    const read = async (marks?: { id: true }) => {
      stubFetch(() => jsonText(answer));
      const twice = new DatasetClient(clientOpts())
        .dataset('shop', 'orders', marks)
        .withDescriptor(dataset('id'))
        .withDescriptor(dataset('ticket'));
      return (await twice.list({ filter: filter.matchAll() })).list;
    };
    expect(await read()).toEqual([{ id: Number(WIDE), ticket: WIDE }]);
    expect(await read({ id: true })).toEqual([
      { id: WIDE, ticket: Number(WIDE) },
    ]);
  });

  it('keeps `{}`, which reads every number as JSON does', async () => {
    const ready = new DatasetClient(clientOpts())
      .dataset('shop', 'orders', {})
      .withDescriptor(described);
    stubFetch(() =>
      jsonText(`{"list":[{"state":{"quantity":${WIDE}}}],"limited":false}`),
    );
    const { list } = await ready.list({ filter: filter.matchAll() });
    expect(list).toEqual([{ state: { quantity: Number(WIDE) } }]);
  });
});

describe('DatasetClient L0 helpers (list, listTagged, fromEntry, open)', () => {
  it('supports tag filtering on list() and conditional ETag/304 on listTagged()', async () => {
    const entry: DatasetEntry = {
      name: 'shop.orders',
      context: 'shop',
      dataset: 'orders',
      title: 'Orders',
      path: '/wow/dataset/shop/orders/query',
      version: 'sha256:d1',
      tags: ['sales'],
    };
    const { requests } = stubFetch(request => {
      if (request.headers.get('If-None-Match') === '"dir-v1"') {
        return new Response(null, {
          status: 304,
          headers: { ETag: '"dir-v1"' },
        });
      }
      return new Response(JSON.stringify({ datasets: [entry] }), {
        status: 200,
        headers: {
          'Content-Type': 'application/json',
          ETag: '"dir-v1"',
        },
      });
    });

    const datasets = new DatasetClient(clientOpts());
    expect(await datasets.list({ tag: 'sales' })).toEqual({
      datasets: [entry],
    });
    const first: DatasetListResult = await datasets.listTagged(undefined, {
      tag: 'sales',
    });
    expect(first).toEqual({
      notModified: false,
      version: 'dir-v1',
      list: { datasets: [entry] },
    });
    const cached: DatasetListResult = await datasets.listTagged('dir-v1', {
      tag: 'sales',
    });
    expect(cached).toEqual({ notModified: true, version: 'dir-v1' });

    expect(requests.map(r => r.url)).toEqual([
      `${BASE_URL}/wow/dataset?tag=sales`,
      `${BASE_URL}/wow/dataset?tag=sales`,
      `${BASE_URL}/wow/dataset?tag=sales`,
    ]);
    expect(requests[2]!.headers.get('If-None-Match')).toBe('"dir-v1"');
  });

  it('fromEntry() uses entry.path verbatim including federated BFF prefixes', async () => {
    const federated: DatasetEntry = {
      name: 'shop.orders',
      context: 'shop',
      dataset: 'orders',
      path: '/api/datasets/ordering/wow/dataset/shop/orders/query',
    };
    const { requests } = stubFetch(request =>
      request.method === 'GET'
        ? jsonResponse(
            sampleDescriptor([
              {
                path: 'amount',
                types: [QueryValueTypes.DECIMAL],
                exactNumber: true,
              },
            ]),
          )
        : jsonText('{"list":[{"amount":99.90}],"limited":false}'),
    );

    const datasets = new DatasetClient(clientOpts());
    const rows = datasets.fromEntry(federated);
    expect(rows.path).toBe(federated.path);
    expect((await rows.list({ filter: filter.matchAll() })).list).toEqual([
      { amount: '99.90' },
    ]);
    expect(requests.map(r => [r.method, r.url])).toEqual([
      ['GET', `${BASE_URL}${federated.path}`],
      ['POST', `${BASE_URL}${federated.path}`],
    ]);

    const explicit = datasets.fromEntry(federated, {});
    expect(explicit.path).toBe(federated.path);
    expect(() => datasets.fromEntry({ path: '   ' })).toThrow(TypeError);
  });

  it('open() performs one-step describe + withDescriptor for both DatasetEntry and { context, dataset }', async () => {
    const bffPath = '/api/datasets/crm/wow/dataset/crm/customers/query';
    const desc = sampleDescriptor([
      { path: 'ltv', types: [QueryValueTypes.DECIMAL], exactNumber: true },
    ]);
    const { requests } = stubFetch(request =>
      request.method === 'GET'
        ? new Response(JSON.stringify(desc), {
            status: 200,
            headers: {
              'Content-Type': 'application/json',
              ETag: '"sha256:v1"',
            },
          })
        : jsonText('{"list":[{"ltv":100.50}],"limited":false}'),
    );

    const datasets = new DatasetClient(clientOpts());
    const opened = await datasets.open<{ ltv: string }>({ path: bffPath });
    expect(opened.descriptor.version).toBe('sha256:v1');
    expect(opened.version).toBe('sha256:v1');
    expect(opened.client.path).toBe(bffPath);
    expect(opened.client.readsNumberExactly('ltv')).toBe(true);

    // Querying through opened.client sends NO second GET describe.
    const page = await opened.client.list({ filter: filter.matchAll() });
    expect(page.list).toEqual([{ ltv: '100.50' }]);
    expect(requests.map(r => [r.method, r.url])).toEqual([
      ['GET', `${BASE_URL}${bffPath}`],
      ['POST', `${BASE_URL}${bffPath}`],
    ]);

    // Also supports { context, dataset }.
    const byName = await datasets.open({ context: 'shop', dataset: 'orders' });
    expect(byName.client.path).toBe('/wow/dataset/shop/orders/query');
    expect(requests[2]!.url).toBe(`${BASE_URL}/wow/dataset/shop/orders/query`);
  });

  it('names the upstreams a listing misses, which has no version to ask with', async () => {
    const listing = { datasets: [], missing: ['ordering'] };
    stubFetch(() => jsonResponse(listing));
    const datasets = new DatasetClient(clientOpts());
    expect((await datasets.list()).missing).toEqual(['ordering']);
    expect(await datasets.listTagged('dir-v1')).toEqual({
      notModified: false,
      list: listing,
    });
    // Even if a proxy attaches an ETag to a partial listing, version stays absent.
    stubFetch(() => jsonText(JSON.stringify(listing), { ETag: '"proxy-tag"' }));
    expect(await datasets.listTagged('dir-v1')).toEqual({
      notModified: false,
      list: listing,
    });
  });

  it.each(['ordering', [1], null])(
    'refuses a listing whose "missing" is %j, rather than read it as whole',
    async missing => {
      stubFetch(() => jsonResponse({ datasets: [], missing }));
      const datasets = new DatasetClient(clientOpts());
      for (const listing of [datasets.list(), datasets.listTagged()])
        await expect(listing).rejects.toMatchObject({
          status: 502,
          code: FrameworkErrorCodes.QUERY_FAILED,
        });
    },
  );

  it('rejects malformed dataset list payload on listTagged() and handles missing ETag and unexpected 304 on open()', async () => {
    stubFetch(() => jsonResponse({ bad: true }));
    await expect(
      new DatasetClient(clientOpts()).listTagged(),
    ).rejects.toMatchObject({
      status: 502,
      code: FrameworkErrorCodes.QUERY_FAILED,
    });

    stubFetch(() => jsonResponse({ datasets: [] }));
    expect(await new DatasetClient(clientOpts()).listTagged()).toEqual({
      notModified: false,
      list: { datasets: [] },
    });

    stubFetch(() => new Response(null, { status: 304 }));
    expect(await new DatasetClient(clientOpts()).listTagged('v0')).toEqual({
      notModified: true,
      version: 'v0',
    });
    expect(await new DatasetClient(clientOpts()).listTagged()).toEqual({
      notModified: true,
      version: '',
    });

    // open() without ETag omits version; an unexpected 304 without If-None-Match rejects with wow.query.failed.
    stubFetch(() => jsonResponse(sampleDescriptor([])));
    const noTag = await new DatasetClient(clientOpts()).open({
      context: 'shop',
      dataset: 'orders',
    });
    expect(noTag.version).toBeUndefined();

    stubFetch(() => new Response(null, { status: 304 }));
    await expect(
      new DatasetClient(clientOpts()).open({
        context: 'shop',
        dataset: 'orders',
      }),
    ).rejects.toMatchObject({
      status: 502,
      code: FrameworkErrorCodes.QUERY_FAILED,
    });
  });
});
