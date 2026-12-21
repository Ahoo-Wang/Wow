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
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import type {
  DatasetActionsClient,
  ReferenceActions,
} from '@ahoo-wang/wow-client';
import { describe, expect, it, vi } from 'vitest';
import {
  actions,
  builtinFieldKindRegistry,
  crossDatasetDrillConditions,
  datasetReferenceActions,
  invalidateDatasetDirectoryCache,
  listDatasetsCached,
  resolveDatasetEntry,
  type AnalysisViewConfig,
  type DashboardViewConfig,
  type FieldDefinition,
  type RecordAction,
  type RecordActions,
} from '../src/index.js';
import { autoBindings, bindPanel } from '../src/dashboard/wiring.js';
import { bindEntity } from '../src/ui/index.js';

describe('bindEntity and datasetReferenceActions (D623/D624)', () => {
  it('parses context.aggregate entity key and exposes route, detail, actions and renderChip', () => {
    const customCancel = actions([
      {
        id: 'cancel',
        label: 'Cancel Order (Typed)',
        run: vi.fn(async () => ({ ok: true })),
      },
    ]);
    const entity = bindEntity('order.order', {
      route: id => `/orders/${id}`,
      detail: 'auto-state',
      actions: customCancel,
      renderChip: id => `Order #${id}`,
    });
    expect(entity.entityKey).toBe('order.order');
    expect(entity.contextName).toBe('order');
    expect(entity.aggregateName).toBe('order');
    expect(entity.detail).toBe('auto-state');
    expect(entity.route?.('ord-1')).toBe('/orders/ord-1');
    expect(entity.actions).toBe(customCancel);
  });

  it('groups multi-aggregate row actions by entity, merges typed overrides by command name, and sends with tenantId', async () => {
    const sendSpy = vi.fn(async () => ({
      id: 'cmd-1',
      waitCommandId: 'cmd-1',
      stage: 'PROCESSED',
      contextName: 'order',
      aggregateName: 'order',
      aggregateId: 'ord-42',
      tenantId: 't-1',
      requestId: 'req-1',
      commandId: 'cmd-1',
      function: { contextName: 'order', name: 'ship', functionKind: 'COMMAND' },
      errorCode: 'Ok',
      errorMsg: '',
      bindingErrors: [],
      result: {},
      signalTime: 0,
    }));
    const actionsClient = {
      send: sendSpy,
      readState: vi.fn(),
      list: vi.fn(),
    } as unknown as DatasetActionsClient;

    const discovered: ReferenceActions = {
      dataset: 'retail.order_wide',
      fields: [
        {
          field: 'order_id',
          label: 'Order',
          context: 'order',
          aggregate: 'order',
          tenantField: 'tenant_id',
          statePreview: true,
          commands: [
            {
              name: 'ship',
              description: 'Ship order',
              inputs: [
                {
                  name: 'carrier',
                  type: 'string',
                  required: true,
                  options: ['SF', 'JD'],
                },
                {
                  name: 'weight',
                  type: 'number',
                  required: false,
                },
              ],
            },
            {
              name: 'cancel',
              description: 'Cancel order',
              inputs: [{ name: 'reason', type: 'string', required: true }],
            },
          ],
        },
        {
          field: 'customer_id',
          label: 'Customer',
          context: 'crm',
          aggregate: 'customer',
          statePreview: true,
          commands: [
            {
              name: 'tagVip',
              description: 'Mark VIP',
              inputs: [{ name: 'vip', type: 'boolean', required: true }],
            },
          ],
        },
      ],
    };

    const typedCancelRun = vi.fn(async () => ({ typed: true }));
    const orderEntity = bindEntity('order.order', {
      actions: actions([
        {
          id: 'cancel',
          label: 'Typed Cancel Order',
          tone: 'danger',
          run: typedCancelRun,
        },
        {
          id: 'inspectAudit',
          label: 'Inspect Audit Log',
          run: vi.fn(async () => {}),
        },
      ]),
    });

    const built = datasetReferenceActions({
      client: actionsClient,
      entryOrPath: '/api/datasets/retail/wow/dataset/retail/order_wide/actions',
      referenceActions: discovered,
      entities: [orderEntity],
    });

    // Grouped by entity (order.order then crm.customer)
    expect(built.groups.map(g => g.entityKey)).toEqual([
      'order.order',
      'crm.customer',
    ]);
    expect(built.actions.map(a => a.id)).toEqual([
      'order_id:ship',
      'order_id:cancel',
      'order_id:inspectAudit',
      'customer_id:tagVip',
    ]);

    // 'cancel' was merged with the typed override instead of calling generic send
    const cancelAction = built.actions.find(a => a.id === 'order_id:cancel')!;
    expect(cancelAction.label).toBe('Typed Cancel Order');
    expect(cancelAction.tone).toBe('danger');
    const row = {
      key: 'ord-42',
      data: {
        order_id: 'ord-42',
        tenant_id: 't-1',
        customer_id: 'cust-7',
      },
    };
    const abort = new AbortController();
    await cancelAction.run(
      row,
      { reason: 'duplicate' },
      { signal: abort.signal },
    );
    expect(typedCancelRun).toHaveBeenCalledTimes(1);
    expect(sendSpy).not.toHaveBeenCalled();

    // Generic 'ship' forwards to DatasetActionsClient.send with tenantId from tenantField
    const shipAction = built.actions.find(a => a.id === 'order_id:ship')!;
    expect(shipAction.form?.carrier?.options?.map(o => o.value)).toEqual([
      'SF',
      'JD',
    ]);
    await shipAction.run(row, { carrier: 'SF' }, { signal: abort.signal });
    expect(sendSpy).toHaveBeenCalledWith(
      '/api/datasets/retail/wow/dataset/retail/order_wide/actions',
      'order_id',
      'ship',
      { target: { id: 'ord-42', tenantId: 't-1' }, body: { carrier: 'SF' } },
      { signal: abort.signal },
    );

    // Hidden when target reference field is absent on the row
    expect(
      shipAction.hidden?.(
        { key: 'empty', data: { customer_id: 'cust-7' } },
        { now: new Date() },
      ),
    ).toBe(true);
    expect(shipAction.form?.weight?.input).toBe('number');
    expect(
      built.actions
        .find(a => a.id === 'order_id:inspectAudit')
        ?.hidden?.({ key: 'empty', data: {} }, { now: new Date() }),
    ).toBe(true);
    expect(
      cancelAction.hidden?.({ key: 'empty', data: {} }, { now: new Date() }),
    ).toBe(true);
    await expect(
      shipAction.run({ key: 'empty', data: {} }, {}, { signal: abort.signal }),
    ).rejects.toThrow(/Missing target id/);
  });
});

describe('cross-entity dashboard wiring and cross-dataset analysis drill (D623/D624)', () => {
  const orderWideFields: FieldDefinition[] = [
    {
      name: 'order_id',
      label: 'Order',
      kind: 'string',
      reference: { contextName: 'order', aggregateName: 'order' },
    },
    {
      name: 'customer_id',
      label: 'Customer',
      kind: 'string',
      reference: { contextName: 'crm', aggregateName: 'customer' },
    },
    { name: 'region', label: 'Region', kind: 'string' },
  ];

  const ticketWideFields: FieldDefinition[] = [
    {
      name: 'ticket_id',
      label: 'Ticket',
      kind: 'string',
      reference: { contextName: 'support', aggregateName: 'ticket' },
    },
    {
      // Different column name, same ReferenceSemantic!
      name: 'buyer_id',
      label: 'Buyer',
      kind: 'string',
      reference: { contextName: 'crm', aggregateName: 'customer' },
    },
    { name: 'region', label: 'Region', kind: 'string' },
  ];

  it('prioritizes matching ReferenceSemantic when auto-wiring filters across datasets', () => {
    const board: DashboardViewConfig = {
      kind: 'dashboard',
      columns: 24,
      fixed: { op: 'and', children: [] },
      tabs: [],
      refresh: { interval: null },
      fields: [{ name: 'customer', label: 'Customer', kind: 'string' }],
      panels: [
        {
          id: 'p-orders',
          kind: 'view',
          instanceId: 'v-orders',
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 4 },
        },
        {
          id: 'p-tickets',
          kind: 'view',
          instanceId: 'v-tickets',
          bindings: [],
          layout: { x: 12, y: 0, w: 12, h: 4 },
        },
      ],
    };
    const fieldsOf = (panel: { instanceId?: string }) =>
      panel.instanceId === 'v-orders' ? orderWideFields : ticketWideFields;

    const { config, connected } = bindPanel(
      board,
      'customer',
      'p-orders',
      'customer_id',
      fieldsOf,
    );
    expect(connected).toEqual(['p-tickets']);
    const ticketPanel = config.panels.find(p => p.id === 'p-tickets');
    expect(
      ticketPanel && 'bindings' in ticketPanel ? ticketPanel.bindings : [],
    ).toEqual([
      { dashboardField: 'customer', panelField: 'buyer_id', auto: true },
    ]);

    // Adding a new panel over ticketWideFields also auto-wires by shared ReferenceSemantic
    const addedBindings = autoBindings(config, ticketWideFields, [], fieldsOf);
    expect(addedBindings).toEqual([
      { dashboardField: 'customer', panelField: 'buyer_id', auto: true },
    ]);
  });

  it('maps analysis group conditions onto a target dataset via ReferenceSemantic first, then field name', () => {
    const analysisConfig: AnalysisViewConfig = {
      kind: 'analysis',
      filter: { op: 'and', children: [] },
      filterMode: 'simple',
      refresh: { interval: null },
      limit: 20,
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'customer_id',
          alias: 'customer_id',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'region',
          alias: 'region',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'count' }],
      sort: [],
      layout: 'chart',
      chart: { type: 'bar' },
      table: { columns: [] },
    };

    const drilled = crossDatasetDrillConditions(
      analysisConfig,
      orderWideFields,
      ticketWideFields,
      builtinFieldKindRegistry,
      { customer_id: 'cust-9', region: 'East' },
      { timeZone: 'UTC' },
    );

    expect(drilled).not.toBeNull();
    expect(drilled?.conditions).toEqual([
      { field: 'buyer_id', operator: FilterOperator.EQ, value: 'cust-9' },
      { field: 'region', operator: FilterOperator.EQ, value: 'East' },
    ]);
    expect(drilled?.matched).toEqual([
      { sourceField: 'customer_id', targetField: 'buyer_id', by: 'reference' },
      { sourceField: 'region', targetField: 'region', by: 'name' },
    ]);
    expect(drilled?.unmatched).toEqual([]);

    const partialDrill = crossDatasetDrillConditions(
      {
        ...analysisConfig,
        groups: [
          ...analysisConfig.groups,
          {
            type: AggregationGroupType.TERMS,
            field: 'only_on_orders',
            alias: 'only_on_orders',
          },
        ],
      },
      [
        ...orderWideFields,
        { name: 'only_on_orders', label: 'Orders Only', kind: 'string' },
      ],
      ticketWideFields,
      builtinFieldKindRegistry,
      { customer_id: 'cust-9', only_on_orders: 'x' },
      { timeZone: 'UTC' },
    );
    expect(partialDrill?.unmatched).toContain('only_on_orders');
    expect(
      crossDatasetDrillConditions(
        analysisConfig,
        orderWideFields,
        [],
        builtinFieldKindRegistry,
        { customer_id: 'cust-9' },
        { timeZone: 'UTC' },
      ),
    ).toBeNull();
  });

  it('validates bindEntity keys and caches / invalidates / recovers dataset directory entries per fetcher', async () => {
    expect(() => bindEntity('invalid')).toThrow(/context\.aggregate/);
    expect(() => bindEntity('a.b.c')).toThrow(/context\.aggregate/);

    let calls = 0;
    const fetcher = {
      fetch: vi.fn(async () => {
        calls += 1;
        if (calls === 1) {
          throw new Error('temporary outage');
        }
        return new Response(
          JSON.stringify({
            datasets: [
              {
                name: 'retail.sales',
                context: 'retail',
                dataset: 'sales',
                title: 'Sales',
                path: '/gw/up1/wow/dataset/retail/sales/query',
              },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }),
    };

    // Failed fetch evicts pending cache entry so retry recovers
    await expect(listDatasetsCached(fetcher)).rejects.toThrow();
    const entries = await listDatasetsCached(fetcher);
    expect(entries).toHaveLength(1);
    // Second call uses cache (still 2 calls total)
    expect(await listDatasetsCached(fetcher)).toHaveLength(1);
    expect(calls).toBe(2);

    // Explicit DatasetEntry with authoritative path bypasses directory fetch
    const explicit = await resolveDatasetEntry(fetcher, {
      context: 'custom',
      dataset: 'direct',
      path: '/gw/direct/query',
      title: 'Direct',
      version: 'v1',
      actionsPath: '/gw/direct/actions',
    });
    expect(explicit?.path).toBe('/gw/direct/query');
    expect(explicit?.actionsPath).toBe('/gw/direct/actions');
    expect(calls).toBe(2);

    // Invalidate specific key vs entire bucket
    invalidateDatasetDirectoryCache(fetcher, { basePath: undefined });
    await listDatasetsCached(fetcher);
    expect(calls).toBe(3);
    invalidateDatasetDirectoryCache(fetcher);
    await listDatasetsCached(fetcher);
    expect(calls).toBe(4);
  });
});

describe('which action answers a command two entities share', () => {
  const own = (id: string): RecordAction => ({
    id,
    label: id,
    run: () => Promise.resolve(undefined),
  });
  const named = (action: RecordAction, label: string) => ({ ...action, label });
  const field = (name: string, aggregate: string) => ({
    field: `${name}_id`,
    context: name,
    aggregate,
    commands: [{ name: 'cancel', inputs: [] }],
  });
  const chosen = (
    fields: readonly ReturnType<typeof field>[],
    overrides: RecordActions,
    entity?: RecordActions,
  ) =>
    Object.fromEntries(
      datasetReferenceActions({
        client: { send: () => Promise.resolve(undefined) },
        entryOrPath: '/actions',
        referenceActions: { fields } as never,
        overrides,
        ...(entity
          ? { entities: [{ entityKey: 'pay.payment', actions: entity }] }
          : {}),
      }).actions.map(action => [action.id, action.label]),
    );
  const order = field('order', 'order');
  const payment = field('pay', 'payment');
  const bare = [named(own('cancel'), 'of the dataset')];
  const ofEntity = [named(own('cancel'), 'of the payment')];

  it.each([
    [
      'the entity’s own before a bare name of the dataset',
      [order, payment],
      bare,
      ofEntity,
      {
        'order_id:cancel': 'of the dataset',
        'pay_id:cancel': 'of the payment',
      },
    ],
    [
      'a bare name of the dataset where one entity has the command',
      [payment],
      bare,
      ofEntity,
      { 'pay_id:cancel': 'of the dataset' },
    ],
    [
      'the dataset’s by the field, for that field alone',
      [order, payment],
      [named(own('order_id:cancel'), 'of the dataset')],
      ofEntity,
      {
        'order_id:cancel': 'of the dataset',
        'pay_id:cancel': 'of the payment',
      },
    ],
    [
      'the entity’s by the field before the dataset’s by the entity',
      [payment],
      [named(own('pay.payment:cancel'), 'of the dataset')],
      [named(own('pay_id:cancel'), 'of the payment')],
      { 'pay_id:cancel': 'of the payment' },
    ],
  ])('is %s', (_which, fields, overrides, entity, expected) => {
    expect(chosen(fields, overrides, entity)).toEqual(expected);
  });
});
