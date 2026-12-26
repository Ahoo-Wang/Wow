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
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { Fetcher } from '@ahoo-wang/fetcher';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  defineDataset,
  defaultRecordConfig,
  emptyPreferences,
  MemoryViewStore,
  systemInstanceId,
  ViewEngine,
  type CapabilityAwareViewStore,
  type DataViewDefinition,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { ordersDefinition, recordConfig, testSource } from './fixtures.js';
import {
  bindEntity,
  createWowViewApp,
  DataWorkbench,
  MessagesProvider,
  ViewHost,
} from '../src/ui/index.js';
import { QuickAnalysis, QuickTable } from '../src/ui/embed.js';
import { DatasetAccessStrip } from '../src/ui/kit/DatasetAccessStrip.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

afterEach(cleanup);

function retailDescriptor(
  overrides: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    model: QueryModels.DATASET,
    version: 'sha256:sales-1',
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [
      describedField('order_id', {
        title: 'Order ID',
        role: QueryFieldRoles.IDENTITY,
        semantic: {
          type: QuerySemanticTypes.REFERENCE,
          contextName: 'order',
          aggregateName: 'order',
          tenantField: 'tenant_id',
        },
      }),
      describedField('tenant_id', { role: QueryFieldRoles.TENANT_ID }),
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
    ...overrides,
  };
}

function jsonResponse(
  body: unknown,
  status = 200,
  headers: Record<string, string> = {},
) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

function parseBody(body: unknown): { kind?: string } {
  if (!body) return {};
  if (typeof body === 'string') return JSON.parse(body) as { kind?: string };
  return body as { kind?: string };
}

function mockFetcher(
  handler: (url: string, init?: RequestInit) => Response | Promise<Response>,
) {
  const fetchFn = vi.fn(async (url: string, init?: RequestInit) =>
    handler(url, init),
  );
  return {
    fetcher: { fetch: fetchFn } as unknown as Fetcher,
    fetchFn,
  };
}

describe('createWowViewApp and ViewHost upgrades (D623/D624)', () => {
  it('asks nothing of a store with no remote, and wires ViewHost app/rolePreset/height/tokenSource/entities/cellRenderers', async () => {
    const descriptor = retailDescriptor({
      access: { scoped: true, maskedColumns: ['channel'] },
    });
    const { fetcher, fetchFn } = mockFetcher((url, init) => {
      if (url.endsWith('/view-store/capabilities')) {
        return jsonResponse({ title: 'Not Found' }, 404);
      }
      if (url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            {
              name: 'retail.sales',
              context: 'retail',
              dataset: 'sales',
              title: 'Sales Wide',
              path: '/api/datasets/retail/wow/dataset/retail/sales/query',
              version: 'sha256:sales-1',
            },
          ],
        });
      }
      if (url.endsWith('/api/datasets/retail/wow/dataset/retail/sales/query')) {
        if (!init?.method || init.method === 'GET') {
          return jsonResponse(descriptor, 200, { ETag: '"sha256:sales-1"' });
        }
        const body = parseBody(init.body);
        if (body.kind === 'aggregate') {
          return jsonResponse({
            rows: [{ order_time: 1704067200000, gmv: 1200 }],
          });
        }
        return jsonResponse({
          total: 1,
          nextCursor: null,
          list: [
            {
              order_id: 'ord-1',
              tenant_id: 't-1',
              channel: 'APP',
              amount: '1200.00',
              order_time: 1704067200000,
            },
          ],
        });
      }
      return jsonResponse({ total: 0, list: [] });
    });

    const app = createWowViewApp({
      fetcher,
      datasets: true,
      store: 'local',
      entities: [
        bindEntity('order.order', {
          renderChip: id => <span data-slot="order-chip">Order {id}</span>,
        }),
      ],
    });

    const ready = await app.ready();
    expect(ready.datasets).toHaveLength(1);
    expect(ready.storeTier).toBe('local');
    expect(
      fetchFn.mock.calls.some(([url]) =>
        String(url).includes('/view-store/capabilities'),
      ),
    ).toBe(false);

    // ViewHost accepts app, rolePreset, height, tokenSource="auto", entities, cellRenderers
    render(
      <ViewHost
        app={app}
        tokenSource="auto"
        height="auto"
        rolePreset="viewer"
        cellRenderers={{
          channel: ({ value }) => (
            <strong data-slot="custom-channel">{String(value)}</strong>
          ),
        }}
      >
        <DataWorkbench
          definitionId="retail.sales"
          instanceId={systemInstanceId('retail.sales', 'detail')}
        />
      </ViewHost>,
    );

    // Scoped access renders info StatusStrip
    await waitFor(() => {
      const strip = document.querySelector(
        '[data-slot="dataset-access-strip"]',
      );
      expect(strip).not.toBeNull();
      expect(strip?.getAttribute('data-tone')).toBe('info');
    });

    // Composed cellRenderers + entity renderChip + surface default cell rendering all work in the record table
    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="custom-channel"]')?.textContent,
      ).toBe('APP');
      expect(
        document.querySelector('[data-slot="order-chip"]')?.textContent,
      ).toBe('Order ord-1');
    });

    // viewer rolePreset hides write and manage affordances over a local store (#10471)
    expect(screen.queryByRole('button', { name: /^save$/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /save as/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /new view/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /manage views/i })).toBeNull();

    app.dispose();
  });

  it('preserves card null-title fallback and passes surface to ViewHost cellRenderers (#11294)', async () => {
    const surfaces: Array<string | undefined> = [];
    const base = ordersDefinition();
    const definition: DataViewDefinition = {
      ...base,
      id: 'test.cards',
      source: 'test.cards',
      title: 'Cards',
      fields: [
        ...base.fields,
        { name: 'title', label: 'Title', kind: 'string' },
        { name: 'note', label: 'Note', kind: 'string', cell: 'text' },
        { name: 'summary', label: 'Summary', kind: 'string' },
      ],
      views: [
        {
          id: 'cards',
          title: 'Cards view',
          config: recordConfig({
            layout: 'card',
            table: {
              columns: [
                { field: 'id' },
                { field: 'title' },
                { field: 'note' },
                { field: 'summary' },
              ],
            },
            card: { title: 'title', fields: ['note', 'summary'] },
          }),
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition,
          source: memorySource([
            {
              id: 'row-null-title',
              warehouse: 'CN',
              status: 'open',
              amount: 10,
              title: null,
              note: 'Long note',
              summary: 'S1',
            },
            {
              id: 'row-titled',
              warehouse: 'US',
              status: 'open',
              amount: 20,
              title: 'Named card',
              note: 'Other',
              summary: 'S2',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    render(
      <ViewHost
        engine={engine}
        cellRenderers={{
          summary: cell => {
            surfaces.push(cell.surface);
            return <span data-slot="custom-summary">{String(cell.value)}</span>;
          },
        }}
      >
        <DataWorkbench definitionId="test.cards" />
      </ViewHost>,
    );
    await waitFor(() => {
      const titles = Array.from(
        document.querySelectorAll('[data-slot="card-title-text"]'),
      ).map(node => node.textContent);
      expect(titles).toEqual(['row-null-title', 'Named card']);
    });
    expect(surfaces).toContain('card');
    // Unhandled `text` field on card keeps card-surface clamping instead of table truncation.
    const noteCell = document.querySelector(
      '[data-field="note"] [data-slot="cell-text"]',
    );
    expect(noteCell?.className).toContain('fve:line-clamp-3');
    expect(noteCell?.className).not.toContain('fve:truncate');
  });

  it('merges record.renderCell with ViewHost cellRenderers on table surface, keeping explicit null and undefined fallthrough (#11294)', async () => {
    const hostSurfaces: Array<string | undefined> = [];
    let hostWarehouseCalls = 0;
    const base = ordersDefinition();
    const definition: DataViewDefinition = {
      ...base,
      id: 'test.table.merged',
      source: 'test.table.merged',
      title: 'Merged Table',
      fields: [
        ...base.fields,
        { name: 'note', label: 'Note', kind: 'string' },
        { name: 'summary', label: 'Summary', kind: 'string' },
      ],
      views: [
        {
          id: 'table',
          title: 'Table view',
          config: recordConfig({
            layout: 'table',
            table: {
              columns: [
                { field: 'id' },
                { field: 'warehouse' },
                { field: 'note' },
                { field: 'status' },
                { field: 'summary' },
              ],
            },
          }),
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition,
          source: memorySource([
            {
              id: 'ord-1',
              warehouse: 'CN',
              status: 'open',
              amount: 10,
              note: 'hello',
              summary: 'S1',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    render(
      <ViewHost
        engine={engine}
        cellRenderers={{
          warehouse: () => {
            hostWarehouseCalls += 1;
            return <span data-slot="host-warehouse">HOST-WH</span>;
          },
          status: cell => {
            hostSurfaces.push(cell.surface);
            return (
              <span data-slot="host-status">
                {String(cell.value).toUpperCase()}
              </span>
            );
          },
          summary: () => undefined,
        }}
      >
        <DataWorkbench
          definitionId="test.table.merged"
          record={{
            renderCell: cell => {
              if (cell.column.field === 'warehouse') return null;
              if (cell.column.field === 'note') {
                return <span data-slot="given-note">{String(cell.value)}</span>;
              }
              return undefined;
            },
          }}
        />
      </ViewHost>,
    );
    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="given-note"]')?.textContent,
      ).toBe('hello');
      expect(
        document.querySelector('[data-slot="host-status"]')?.textContent,
      ).toBe('OPEN');
    });
    // Explicit null from record.renderCell stays blank and does not fall through to cellRenderers or default.
    expect(hostWarehouseCalls).toBe(0);
    expect(document.querySelector('[data-slot="host-warehouse"]')).toBeNull();
    expect(screen.queryByText('CN')).toBeNull();
    // Host cellRenderer receives table surface; returning undefined falls through to default table cell.
    expect(hostSurfaces).toContain('table');
    expect(screen.getByText('S1')).toBeTruthy();
  });

  it('propagates createWowViewApp datasets.valueLabels into RecordTable cells and merges per-dataset overrides (#9628)', async () => {
    const descriptor = retailDescriptor();
    const { fetcher } = mockFetcher((url, init) => {
      if (url.includes('/view-store/capabilities')) {
        return jsonResponse({ title: 'Not Found', status: 404 }, 404);
      }
      if (url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            {
              name: 'retail.sales',
              context: 'retail',
              dataset: 'sales',
              title: 'Sales Wide',
              path: '/wow/dataset/retail/sales/query',
              version: 'sha256:sales-1',
            },
          ],
        });
      }
      if (url.includes('/wow/dataset/retail/sales/query')) {
        if ((init?.method ?? 'GET') === 'GET') return jsonResponse(descriptor);
        return jsonResponse({
          total: 1,
          nextCursor: null,
          list: [
            {
              order_id: 'ord-1',
              tenant_id: 't-1',
              channel: 'APP',
              amount: '1200.00',
              order_time: 1704067200000,
            },
          ],
        });
      }
      return jsonResponse({ total: 0, list: [] });
    });

    const app = createWowViewApp({
      fetcher,
      datasets: {
        valueLabels: {
          channel: { APP: { label: '移动端应用', tone: 'info' } },
        },
        overrides: () => ({
          valueLabels: {
            channel: { APP: { label: 'App 旗舰店', tone: 'success' } },
          },
        }),
      },
      store: 'ephemeral',
    });

    await app.ready();
    render(
      <ViewHost app={app} locale="zh-CN">
        <DataWorkbench
          definitionId="retail.sales"
          instanceId={systemInstanceId('retail.sales', 'detail')}
        />
      </ViewHost>,
    );

    await waitFor(() => {
      expect(document.body.textContent).toContain('App 旗舰店');
    });
    app.dispose();
  });

  it('passes resolved display label to entity.renderChip via context.label from remote labels, optionsFor, and static options', async () => {
    const descriptor = retailDescriptor({
      fields: [
        ...retailDescriptor().fields,
        describedField('customer_id', {
          title: 'Customer',
          semantic: {
            type: QuerySemanticTypes.REFERENCE,
            contextName: 'crm',
            aggregateName: 'customer',
          },
        }),
        describedField('sales_owner_id', {
          title: 'Sales Owner',
          semantic: {
            type: QuerySemanticTypes.REFERENCE,
            contextName: 'iam',
            aggregateName: 'member',
          },
        }),
        describedField('warehouse_id', {
          title: 'Warehouse',
          semantic: {
            type: QuerySemanticTypes.REFERENCE,
            contextName: 'wms',
            aggregateName: 'warehouse',
          },
        }),
      ],
    });
    let resolveCustomers!: (
      options: { value: string; label: string }[],
    ) => void;
    const customersPromise = new Promise<{ value: string; label: string }[]>(
      resolve => {
        resolveCustomers = resolve;
      },
    );

    const definition = defineDataset(descriptor, {
      id: 'retail.sales',
      source: 'retail.sales',
      title: 'Sales Wide',
      fields: {
        order_id: 'Order ID',
        customer_id: {
          label: 'Customer',
          kind: 'reference',
          more: { remote: 'customers' },
        },
        sales_owner_id: {
          label: 'Sales Owner',
          kind: 'reference',
          more: { remote: 'members' },
        },
        warehouse_id: {
          label: 'Warehouse',
          options: { 'wh-1': 'East Hub' },
        },
      },
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition,
          source: testSource({
            describe: () =>
              Promise.resolve({
                notModified: false,
                descriptor,
                version: descriptor.version,
              }),
            paged: () =>
              Promise.resolve({
                total: 2,
                exact: true,
                list: [
                  {
                    order_id: 'ord-1',
                    tenant_id: 't-1',
                    channel: 'APP',
                    amount: '1200.00',
                    order_time: 1704067200000,
                    customer_id: 'cust-1',
                    sales_owner_id: 'usr-1',
                    warehouse_id: 'wh-1',
                  },
                  {
                    order_id: 'ord-2',
                    tenant_id: 't-1',
                    channel: 'WEB',
                    amount: '800.00',
                    order_time: 1704067200000,
                    customer_id: 'cust-missing',
                    sales_owner_id: 'usr-missing',
                    warehouse_id: 'wh-missing',
                  },
                ],
              }),
          }),
        },
      ],
      store: new MemoryViewStore(),
      optionSource: remote => ({
        search: async () => ({ items: [], nextCursor: null }),
        resolve: async () =>
          remote === 'customers' ? await customersPromise : [],
      }),
    });

    const entities = [
      bindEntity('crm.customer', {
        renderChip: (id, ctx) => (
          <span
            data-slot="customer-chip"
            data-id={id}
            data-has-label={String(ctx.label !== undefined)}
          >
            {ctx.label ?? id}
          </span>
        ),
      }),
      bindEntity('iam.member', {
        renderChip: (id, ctx) => (
          <span
            data-slot="owner-chip"
            data-id={id}
            data-has-label={String(ctx.label !== undefined)}
          >
            {ctx.label ?? id}
          </span>
        ),
      }),
      bindEntity('wms.warehouse', {
        renderChip: (id, ctx) => (
          <span
            data-slot="warehouse-chip"
            data-id={id}
            data-has-label={String(ctx.label !== undefined)}
          >
            {ctx.label ?? id}
          </span>
        ),
      }),
    ];

    render(
      <ViewHost engine={engine} entities={entities}>
        <DataWorkbench
          definitionId="retail.sales"
          instanceId={systemInstanceId('retail.sales', 'detail')}
          optionsFor={remote =>
            remote === 'members'
              ? [{ value: 'usr-1', label: 'Alice' }]
              : undefined
          }
        />
      </ViewHost>,
    );

    // Before remote labels resolve: optionsFor and static options already pass ctx.label;
    // pending remote labels omit ctx.label (falling back to raw id).
    await waitFor(() => {
      const cust1 = document.querySelector(
        '[data-slot="customer-chip"][data-id="cust-1"]',
      );
      expect(cust1?.textContent).toBe('cust-1');
      expect(cust1?.getAttribute('data-has-label')).toBe('false');

      const owner1 = document.querySelector(
        '[data-slot="owner-chip"][data-id="usr-1"]',
      );
      expect(owner1?.textContent).toBe('Alice');
      expect(owner1?.getAttribute('data-has-label')).toBe('true');

      const ownerMissing = document.querySelector(
        '[data-slot="owner-chip"][data-id="usr-missing"]',
      );
      expect(ownerMissing?.textContent).toBe('usr-missing');
      expect(ownerMissing?.getAttribute('data-has-label')).toBe('false');

      const wh1 = document.querySelector(
        '[data-slot="warehouse-chip"][data-id="wh-1"]',
      );
      expect(wh1?.textContent).toBe('East Hub');
      expect(wh1?.getAttribute('data-has-label')).toBe('true');

      const whMissing = document.querySelector(
        '[data-slot="warehouse-chip"][data-id="wh-missing"]',
      );
      expect(whMissing?.textContent).toBe('wh-missing');
      expect(whMissing?.getAttribute('data-has-label')).toBe('false');
    });

    // Once remote optionSource resolves, EntityChipCell re-renders with ctx.label populated
    // for resolved ids and still omitted for unresolved ids.
    resolveCustomers([{ value: 'cust-1', label: 'Acme Corp' }]);

    await waitFor(() => {
      const cust1 = document.querySelector(
        '[data-slot="customer-chip"][data-id="cust-1"]',
      );
      expect(cust1?.textContent).toBe('Acme Corp');
      expect(cust1?.getAttribute('data-has-label')).toBe('true');

      const custMissing = document.querySelector(
        '[data-slot="customer-chip"][data-id="cust-missing"]',
      );
      expect(custMissing?.textContent).toBe('cust-missing');
      expect(custMissing?.getAttribute('data-has-label')).toBe('false');
    });

    engine.dispose();
  });
});

describe('L1 full-featured QuickAnalysis & QuickTable and boundary states (D623/D624)', () => {
  it('resolves federated BFF entry.path via fetcher-scoped catalog cache with zero ViewStore and zero instanceId', async () => {
    const descriptor = retailDescriptor({
      access: { scoped: true, maskedColumns: [] },
    });
    const { fetcher, fetchFn } = mockFetcher((url, init) => {
      if (url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            {
              name: 'retail.sales',
              context: 'retail',
              dataset: 'sales',
              title: 'Sales Wide',
              path: '/api/bff/up1/wow/dataset/retail/sales/query',
              version: 'sha256:sales-1',
            },
          ],
        });
      }
      if (url.endsWith('/api/bff/up1/wow/dataset/retail/sales/query')) {
        if (!init?.method || init.method === 'GET') {
          return jsonResponse(descriptor, 200, { ETag: '"sha256:sales-1"' });
        }
        const body = parseBody(init.body);
        if (body.kind === 'aggregate') {
          return jsonResponse({
            rows: [{ order_time: 1704067200000, gmv: 2500 }],
          });
        }
        return jsonResponse({
          total: 1,
          nextCursor: null,
          list: [
            {
              order_id: 'ord-99',
              tenant_id: 't-1',
              channel: 'WEB',
              amount: '2500.00',
              order_time: 1704067200000,
            },
          ],
        });
      }
      return jsonResponse({ total: 0, list: [] });
    });

    render(
      <>
        <QuickAnalysis fetcher={fetcher} dataset="retail.sales" />
        <QuickTable
          fetcher={fetcher}
          dataset="retail.sales"
          withExport
          detail
        />
      </>,
    );

    // Wait for QuickTable row to render from the federated BFF path
    expect(await screen.findByText('WEB')).toBeTruthy();

    // Directory GET /wow/dataset was shared by fetcher-scoped cache (called once, not twice!)
    const directoryCalls = fetchFn.mock.calls.filter(([url]) =>
      String(url).endsWith('/wow/dataset'),
    );
    expect(directoryCalls).toHaveLength(1);

    // Authoritative BFF path was used for queries
    expect(
      fetchFn.mock.calls.some(([url]) =>
        String(url).includes('/api/bff/up1/wow/dataset/retail/sales/query'),
      ),
    ).toBe(true);
  });

  it('renders neutral lock Unopenable with no Retry on 403 and clock icon with Retry on 409 DATASET_UNAVAILABLE', async () => {
    const forbidden = mockFetcher(url => {
      if (url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            {
              name: 'retail.secret',
              context: 'retail',
              dataset: 'secret',
              title: 'Secret Dataset',
              path: '/wow/dataset/retail/secret/query',
            },
          ],
        });
      }
      return jsonResponse(
        { code: 'wow.auth.forbidden', title: 'Forbidden', status: 403 },
        403,
      );
    });

    render(<QuickTable fetcher={forbidden.fetcher} dataset="retail.secret" />);

    await waitFor(() => {
      const el = document.querySelector('[data-slot="view-unopenable"]');
      expect(el).not.toBeNull();
      expect(el?.getAttribute('data-boundary')).toBe('forbidden');
    });
    expect(document.querySelector('[data-slot="view-open-retry"]')).toBeNull();

    cleanup();

    let attempts = 0;
    const unavailable = mockFetcher(url => {
      if (url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            {
              name: 'retail.warming',
              context: 'retail',
              dataset: 'warming',
              title: 'Warming Dataset',
              path: '/wow/dataset/retail/warming/query',
            },
          ],
        });
      }
      attempts += 1;
      return jsonResponse(
        {
          code: 'wow.query.dataset-unavailable',
          title: 'Dataset is initializing',
          detail: 'Provisional table not ready yet',
          status: 409,
        },
        409,
      );
    });

    render(
      <QuickTable fetcher={unavailable.fetcher} dataset="retail.warming" />,
    );

    await waitFor(() => {
      const el = document.querySelector('[data-slot="view-unopenable"]');
      expect(el).not.toBeNull();
      expect(el?.getAttribute('data-boundary')).toBe('unavailable');
    });

    const retryButton = document.querySelector(
      '[data-slot="view-open-retry"]',
    ) as HTMLButtonElement | null;
    expect(retryButton).not.toBeNull();
    const before = attempts;
    await userEvent.click(retryButton!);
    await waitFor(() => expect(attempts).toBeGreaterThan(before));
  });

  it('covers createWowViewApp store tiers (ephemeral, local, remote available/unavailable), DatasetAccessStrip variants, and QuickAnalysis missing dataset', async () => {
    const { fetcher } = mockFetcher(url => {
      if (url.includes('/wow/dataset')) {
        return jsonResponse({ datasets: [] });
      }
      return jsonResponse({ title: 'Not Found' }, 404);
    });

    const eph = createWowViewApp({
      fetcher,
      store: { kind: 'ephemeral' },
      callerKey: 'tenant-a',
    });
    expect((await eph.ready()).storeTier).toBe('ephemeral');
    expect(await eph.refreshDatasets()).toEqual({
      datasets: [],
      duplicates: [],
      missing: [],
    });
    eph.dispose();

    const ephStr = createWowViewApp({ fetcher, store: 'ephemeral' });
    expect((await ephStr.ready()).storeTier).toBe('ephemeral');
    ephStr.dispose();

    const localStr = createWowViewApp({ fetcher, store: 'local' });
    expect((await localStr.ready()).storeTier).toBe('local');
    localStr.dispose();

    const localObj = createWowViewApp({
      fetcher,
      store: {
        kind: 'local',
        namespace: 'custom-local',
        events: null,
      },
      datasets: {
        tag: 'retail',
        route: (d, id) => `/datasets/${d.id}${id ? `?view=${id}` : ''}`,
      },
    });
    expect((await localObj.ready()).storeTier).toBe('local');
    localObj.dispose();

    const directStore = new MemoryViewStore();
    const directApp = createWowViewApp({ fetcher, store: directStore });
    expect((await directApp.ready()).storeTier).toBe('remote');
    expect(directApp.engine.permissions('d1').createPersonal).toBe(true);
    directApp.dispose();

    const backing = new MemoryViewStore();
    const remoteAvailable: CapabilityAwareViewStore = {
      list: (id, opt) => backing.list(id, opt),
      get: (id, opt) => backing.get(id, opt),
      create: (input, opt) => backing.create(input, opt),
      save: (id, cfg, rev, opt) => backing.save(id, cfg, rev, opt),
      rename: (id, title, rev, opt) => backing.rename(id, title, rev, opt),
      changeAudience: (id, aud, rev, opt) =>
        backing.changeAudience(id, aud, rev, opt),
      delete: (id, rev, opt) => backing.delete(id, rev, opt),
      getPreferences: (id, opt) => backing.getPreferences(id, opt),
      setPreferences: (id, prefs, opt) =>
        backing.setPreferences(id, prefs, opt),
      capabilities: async () => ({
        available: true,
        audiences: {
          personal: { create: true, save: true, rename: true, delete: true },
          shared: { create: false, save: false, rename: false, delete: false },
          system: { edit: false },
        },
        changeAudience: false,
        preferences: { reorder: true, setDefault: true },
        datasetWording: { edit: false },
        limits: { maxPageSize: 50, maxViewConfigBytes: 65536 },
      }),
    };
    const remoteApp = createWowViewApp({
      fetcher,
      store: { kind: 'auto', remote: remoteAvailable, fallback: 'ephemeral' },
    });
    const remoteReady = await remoteApp.ready();
    expect(remoteReady.storeTier).toBe('remote');
    expect(remoteApp.engine.store.permissions?.('any').createShared).toBe(
      false,
    );
    const created = await remoteApp.engine.store.create(
      {
        definitionId: 'd1',
        title: 'T',
        scope: 'personal',
        config: defaultRecordConfig({
          id: 'd1',
          kind: 'data',
          source: 'd1',
          title: 'D1',
          fields: [{ name: 'id', label: 'ID', kind: 'string' }],
          record: {
            rowKey: 'id',
            layouts: ['table'],
            paging: 'paged',
          },
        }),
      },
      { requestId: 'r1' },
    );
    expect((await remoteApp.engine.store.get(created.id)).id).toBe(created.id);
    const saved = await remoteApp.engine.store.save(
      created.id,
      created.config,
      created.revision,
      { requestId: 'r2' },
    );
    const renamed = await remoteApp.engine.store.rename(
      saved.id,
      'T2',
      saved.revision,
      { requestId: 'r3' },
    );
    const shared = await remoteApp.engine.store.changeAudience!(
      renamed.id,
      'shared',
      renamed.revision,
      { requestId: 'r4' },
    );
    const prefs = await remoteApp.engine.store.getPreferences('d1');
    await remoteApp.engine.store.setPreferences(
      'd1',
      { ...emptyPreferences(), order: [shared.id], revision: prefs.revision },
      { requestId: 'r5' },
    );
    await remoteApp.engine.store.delete(shared.id, shared.revision, {
      requestId: 'r6',
    });
    remoteApp.dispose();

    const remoteUnavailable: CapabilityAwareViewStore = {
      ...remoteAvailable,
      capabilities: async () => ({
        available: false,
        audiences: {
          personal: {
            create: false,
            save: false,
            rename: false,
            delete: false,
          },
          shared: { create: false, save: false, rename: false, delete: false },
          system: { edit: false },
        },
        changeAudience: false,
        preferences: { reorder: false, setDefault: false },
        datasetWording: { edit: false },
        limits: { maxPageSize: null, maxViewConfigBytes: 0 },
      }),
    };
    const fallbackApp = createWowViewApp({
      fetcher,
      store: { kind: 'auto', remote: remoteUnavailable, fallback: 'ephemeral' },
    });
    expect((await fallbackApp.ready()).storeTier).toBe('ephemeral');
    fallbackApp.dispose();

    const { container, rerender } = render(
      <MessagesProvider>
        <DatasetAccessStrip access={{ scoped: false, maskedColumns: [] }} />
      </MessagesProvider>,
    );
    expect(
      container.querySelector('[data-slot="dataset-access-strip"]'),
    ).toBeNull();
    rerender(
      <MessagesProvider>
        <DatasetAccessStrip
          access={{ scoped: false, maskedColumns: ['email', 'phone'] }}
        />
      </MessagesProvider>,
    );
    expect(
      container.querySelector('[data-slot="dataset-access-strip"]')
        ?.textContent,
    ).toContain('masked');
    const toggle = container.querySelector(
      '[data-slot="dataset-access-strip"] button',
    );
    expect(toggle).not.toBeNull();
    await userEvent.click(toggle!);
    expect(
      container.querySelector('[data-slot="dataset-access-strip"]')
        ?.textContent,
    ).toContain('email');
    cleanup();

    render(<QuickAnalysis fetcher={fetcher} dataset="retail.does_not_exist" />);
    await waitFor(() => {
      const el = document.querySelector('[data-slot="view-unopenable"]');
      expect(el?.getAttribute('data-issue')).toBe('view.definition.not-found');
    });
    cleanup();

    // QuickTable with explicit custom config override
    const customConfigFetcher = mockFetcher((url, init) => {
      if (url.endsWith('/api/custom/query')) {
        if (!init?.method || init.method === 'GET') {
          return jsonResponse(retailDescriptor());
        }
        return jsonResponse({
          total: 1,
          nextCursor: null,
          list: [
            {
              order_id: 'ord-55',
              tenant_id: 't-1',
              channel: 'POS',
              amount: '550.00',
              order_time: 1704067200000,
            },
          ],
        });
      }
      return jsonResponse({ total: 0, list: [] });
    });
    render(
      <QuickTable
        fetcher={customConfigFetcher.fetcher}
        dataset={{
          context: 'retail',
          dataset: 'sales',
          path: '/api/custom/query',
          title: 'POS Sales',
        }}
        config={{
          kind: 'record',
          filter: { op: 'and', children: [] },
          filterMode: 'simple',
          refresh: { interval: null },
          layout: 'table',
          pageSize: 10,
          sort: [],
          table: { columns: [{ field: 'channel' }] },
          card: { title: 'order_id', fields: ['channel'], perRow: 2 },
        }}
      />,
    );
    expect(await screen.findByText('POS')).toBeTruthy();
    cleanup();

    // ViewHost tokenSource="auto" (with host --primary) and tokenSource="preset"
    document.documentElement.style.setProperty(
      '--primary',
      'oklch(0.5 0.2 250)',
    );
    render(
      <ViewHost engine={directApp.engine} tokenSource="auto">
        <span data-slot="probe-auto">auto</span>
      </ViewHost>,
    );
    expect(screen.getByText('auto')).toBeTruthy();
    cleanup();
    document.documentElement.style.removeProperty('--primary');
    render(
      <ViewHost
        engine={directApp.engine}
        tokenSource="preset"
        preset="contrast"
      >
        <span data-slot="probe-preset">preset</span>
      </ViewHost>,
    );
    expect(screen.getByText('preset')).toBeTruthy();
  });
});
