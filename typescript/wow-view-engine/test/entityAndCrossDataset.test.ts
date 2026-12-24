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
import { describe, expect, it, vi } from 'vitest';
import {
  actions,
  builtinFieldKindRegistry,
  crossDatasetDrillConditions,
  invalidateDatasetDirectoryCache,
  listDatasetsCached,
  resolveDatasetEntry,
  type AnalysisViewConfig,
  type DashboardViewConfig,
  type FieldDefinition,
  type FilterLeaf,
} from '../src/index.js';
import { autoBindings, bindPanel } from '../src/dashboard/wiring.js';
import { mapFilterAcross, targetFieldOf } from '../src/spi.js';
import { bindEntity } from '../src/ui/index.js';

describe('bindEntity (D623/D624, #10349)', () => {
  it('validates the context.aggregate key and keeps only entityKey and renderChip', () => {
    const renderChip = (id: string) => `Order #${id}`;
    const entity = bindEntity(' order.order ', {
      renderChip,
      ...({
        route: (id: string) => `/orders/${id}`,
        detail: { sections: () => [] },
        actions: actions([
          {
            id: 'cancel',
            label: 'Cancel Order (Typed)',
            run: vi.fn(async () => ({ ok: true })),
          },
        ]),
      } as object),
    });
    expect(entity).toEqual({
      entityKey: 'order.order',
      renderChip,
    });
    expect('contextName' in entity).toBe(false);
    expect('aggregateName' in entity).toBe(false);
    expect('route' in entity).toBe(false);
    expect('detail' in entity).toBe(false);
    expect('actions' in entity).toBe(false);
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

  const byRegion: AnalysisViewConfig = {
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

  it('maps analysis group conditions onto a target dataset via ReferenceSemantic first, then field name', () => {
    const drilled = crossDatasetDrillConditions(
      byRegion,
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
        ...byRegion,
        groups: [
          ...byRegion.groups,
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
        byRegion,
        orderWideFields,
        [],
        builtinFieldKindRegistry,
        { customer_id: 'cust-9' },
        { timeZone: 'UTC' },
      ),
    ).toBeNull();
  });

  it.each<[string, Omit<FieldDefinition, 'name' | 'label'>, FilterLeaf | null]>(
    [
      [
        'a text cut to IN takes it by IN',
        { kind: 'string', operators: [FilterOperator.IN] },
        { field: 'region', operator: FilterOperator.IN, value: ['East'] },
      ],
      [
        'an enum without that option does not take it',
        { kind: 'enum', options: [{ value: 'West', label: 'West' }] },
        null,
      ],
      [
        'a text that offers neither does not take it',
        { kind: 'string', operators: [FilterOperator.CONTAINS] },
        null,
      ],
    ],
  )(
    'carries a group as the target field takes it: %s (#10512)',
    (_what, region, taken) => {
      const drilled = crossDatasetDrillConditions(
        byRegion,
        orderWideFields,
        [ticketWideFields[1]!, { name: 'region', label: 'Region', ...region }],
        builtinFieldKindRegistry,
        { customer_id: 'cust-9', region: 'East' },
        { timeZone: 'UTC' },
      );
      expect(drilled?.conditions).toEqual([
        { field: 'buyer_id', operator: FilterOperator.EQ, value: 'cust-9' },
        ...(taken ? [taken] : []),
      ]);
      expect(drilled?.matched.map(match => match.sourceField)).toEqual(
        taken ? ['customer_id', 'region'] : ['customer_id'],
      );
      expect(drilled?.unmatched).toEqual(taken ? [] : ['region']);
    },
  );

  describe('multiple target fields sharing the same entity reference (#10773)', () => {
    const customerRef = { contextName: 'crm', aggregateName: 'customer' };
    const sourceSeller: FieldDefinition[] = [
      {
        name: 'seller_id',
        label: 'Seller',
        kind: 'string',
        reference: customerRef,
      },
      { name: 'region', label: 'Region', kind: 'string' },
    ];
    const targetTwoRoles: FieldDefinition[] = [
      {
        name: 'buyer_id',
        label: 'Buyer',
        kind: 'string',
        reference: customerRef,
      },
      {
        name: 'seller_id',
        label: 'Seller',
        kind: 'string',
        reference: customerRef,
      },
      { name: 'region', label: 'Region', kind: 'string' },
    ];
    const bySeller: AnalysisViewConfig = {
      ...byRegion,
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'seller_id',
          alias: 'seller_id',
        },
      ],
    };

    it('picks the target field with the matching name among fields sharing a reference', () => {
      const drilled = crossDatasetDrillConditions(
        bySeller,
        sourceSeller,
        targetTwoRoles,
        builtinFieldKindRegistry,
        { seller_id: 'c-9', count: 1 },
        { timeZone: 'UTC' },
      );
      expect(drilled).toEqual({
        conditions: [
          { field: 'seller_id', operator: FilterOperator.EQ, value: 'c-9' },
        ],
        matched: [
          {
            sourceField: 'seller_id',
            targetField: 'seller_id',
            by: 'reference',
          },
        ],
        unmatched: [],
      });

      const leaf: FilterLeaf = {
        field: 'seller_id',
        operator: FilterOperator.EQ,
        value: 'c-9',
      };
      expect(targetFieldOf(sourceSeller[0]!, targetTwoRoles)?.name).toBe(
        'seller_id',
      );
      expect(
        mapFilterAcross(
          { op: 'and', children: [leaf] },
          sourceSeller,
          targetTwoRoles,
        ),
      ).toEqual({
        filter: { op: 'and', children: [leaf] },
        unmapped: [],
      });

      const board: DashboardViewConfig = {
        kind: 'dashboard',
        columns: 24,
        fixed: { op: 'and', children: [] },
        tabs: [],
        refresh: { interval: null },
        fields: [{ name: 'party', label: 'Party', kind: 'string' }],
        panels: [
          {
            id: 'p-source',
            kind: 'view',
            instanceId: 'v-source',
            bindings: [],
            layout: { x: 0, y: 0, w: 12, h: 4 },
          },
          {
            id: 'p-target',
            kind: 'view',
            instanceId: 'v-target',
            bindings: [],
            layout: { x: 12, y: 0, w: 12, h: 4 },
          },
        ],
      };
      const fieldsOf = (panel: { instanceId?: string }) =>
        panel.instanceId === 'v-source' ? sourceSeller : targetTwoRoles;
      const { config, connected } = bindPanel(
        board,
        'party',
        'p-source',
        'seller_id',
        fieldsOf,
      );
      expect(connected).toEqual(['p-target']);
      const targetPanel = config.panels.find(p => p.id === 'p-target');
      expect(
        targetPanel && 'bindings' in targetPanel ? targetPanel.bindings : [],
      ).toEqual([
        { dashboardField: 'party', panelField: 'seller_id', auto: true },
      ]);
      expect(autoBindings(config, targetTwoRoles, [], fieldsOf)).toEqual([
        { dashboardField: 'party', panelField: 'seller_id', auto: true },
      ]);
    });

    it('leaves ambiguous multi-reference fields unmatched instead of guessing the first', () => {
      const drilled = crossDatasetDrillConditions(
        byRegion,
        orderWideFields,
        targetTwoRoles,
        builtinFieldKindRegistry,
        { customer_id: 'c-9', region: 'East' },
        { timeZone: 'UTC' },
      );
      expect(drilled).toEqual({
        conditions: [
          { field: 'region', operator: FilterOperator.EQ, value: 'East' },
        ],
        matched: [{ sourceField: 'region', targetField: 'region', by: 'name' }],
        unmatched: ['customer_id'],
      });

      expect(
        crossDatasetDrillConditions(
          { ...byRegion, groups: [byRegion.groups[0]!] },
          orderWideFields,
          targetTwoRoles,
          builtinFieldKindRegistry,
          { customer_id: 'c-9' },
          { timeZone: 'UTC' },
        ),
      ).toBeNull();

      expect(
        targetFieldOf(orderWideFields[1]!, targetTwoRoles),
      ).toBeUndefined();
      // Even if a same-named field carries a different reference, ambiguity wins.
      expect(
        targetFieldOf(orderWideFields[1]!, [
          ...targetTwoRoles,
          {
            name: 'customer_id',
            label: 'Other customer',
            kind: 'string',
            reference: { contextName: 'billing', aggregateName: 'account' },
          },
        ]),
      ).toBeUndefined();

      expect(
        mapFilterAcross(
          {
            op: 'and',
            children: [
              {
                field: 'customer_id',
                operator: FilterOperator.EQ,
                value: 'c-9',
              },
              { field: 'region', operator: FilterOperator.EQ, value: 'East' },
            ],
          },
          orderWideFields,
          targetTwoRoles,
        ),
      ).toEqual({
        filter: {
          op: 'and',
          children: [
            { field: 'region', operator: FilterOperator.EQ, value: 'East' },
          ],
        },
        unmapped: ['customer_id'],
      });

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
            id: 'p-two-roles',
            kind: 'view',
            instanceId: 'v-two-roles',
            bindings: [],
            layout: { x: 12, y: 0, w: 12, h: 4 },
          },
        ],
      };
      const fieldsOf = (panel: { instanceId?: string }) =>
        panel.instanceId === 'v-orders' ? orderWideFields : targetTwoRoles;
      const { config, connected } = bindPanel(
        board,
        'customer',
        'p-orders',
        'customer_id',
        fieldsOf,
      );
      expect(connected).toEqual([]);
      expect(autoBindings(config, targetTwoRoles, [], fieldsOf)).toEqual([]);
    });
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
    const { datasets } = await listDatasetsCached(fetcher);
    expect(datasets).toHaveLength(1);
    // Second call uses cache (still 2 calls total)
    expect((await listDatasetsCached(fetcher)).datasets).toHaveLength(1);
    expect(calls).toBe(2);

    // Explicit DatasetEntry with authoritative path bypasses directory fetch
    const explicit = await resolveDatasetEntry(fetcher, {
      context: 'custom',
      dataset: 'direct',
      path: '/gw/direct/query',
      title: 'Direct',
      version: 'v1',
    });
    expect(explicit?.path).toBe('/gw/direct/query');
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
