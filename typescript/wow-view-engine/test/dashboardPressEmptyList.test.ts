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
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardPanel,
  type DashboardViewConfig,
  type DataViewDefinition,
  type ViewInstance,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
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

function orders(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'products',
        label: 'Products',
        kind: 'reference',
        remote: 'p',
        list: true,
      },
      {
        name: 'flags',
        label: 'Flags',
        kind: 'enum',
        options: [{ value: 'VIP', label: 'VIP' }],
        list: true,
      },
    ],
    analysis: {
      count: true,
      fields: [
        ...(base.analysis?.fields ?? []),
        {
          field: 'products',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'flags',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
      ],
    },
  };
}

const views: ViewInstance[] = [
  {
    id: 'by-products',
    definitionId: 'orders',
    title: 'By products',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        {
          alias: 'products',
          field: 'products',
          type: AggregationGroupType.TERMS,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'products', series: [{ metric: 'orders' }] },
      },
    }),
  },
  {
    id: 'by-flags',
    definitionId: 'orders',
    title: 'By flags',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        { alias: 'flags', field: 'flags', type: AggregationGroupType.TERMS },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'flags', series: [{ metric: 'orders' }] },
      },
    }),
  },
  {
    id: 'by-flags-and-warehouse',
    definitionId: 'orders',
    title: 'By flags and warehouse',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        { alias: 'flags', field: 'flags', type: AggregationGroupType.TERMS },
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: {
          x: 'flags',
          splitBy: 'warehouse',
          series: [{ metric: 'orders' }],
        },
      },
    }),
  },
  {
    id: 'list',
    definitionId: 'orders',
    title: 'Order list',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
  {
    id: 'regional',
    definitionId: 'overview',
    title: 'Regional',
    scope: 'shared',
    revision: '1',
    config: dashboardConfig({
      fields: [
        { name: 'stage', label: 'Stage', kind: 'string', default: ['OPEN'] },
        { name: 'product', label: 'Product', kind: 'reference', remote: 'p' },
      ],
      panels: [],
    }),
  },
];

function view(
  id: string,
  instanceId: string,
  extra: Partial<DashboardPanel> = {},
  x = 0,
): DashboardPanel {
  return {
    id,
    kind: 'view',
    instanceId,
    bindings: [],
    layout: { x, y: 0, w: 8, h: 4 },
    ...extra,
  } as DashboardPanel;
}

async function harness(
  config: DashboardViewConfig,
  elsewhere?: DataViewDefinition,
) {
  const clock = testEnvironment();
  const source = testSource({
    aggregate: vi.fn(() =>
      Promise.resolve({
        rows: [
          { warehouse: 'CN', orders: 2 },
          { warehouse: 'EU', orders: 1 },
        ],
      }),
    ),
  });
  const store = new MemoryViewStore({
    instances: elsewhere
      ? [
          ...views,
          {
            id: 'elsewhere',
            definitionId: elsewhere.id,
            title: 'Elsewhere',
            scope: 'shared',
            revision: '1',
            config: recordConfig(),
          },
        ]
      : views,
  });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [orders(), overviewDefinition(), ...(elsewhere ? [elsewhere] : [])],
      () => source,
    ),
    store,
    environment: clock.environment,
  });
  const saved = await store.create(
    { definitionId: 'overview', title: 'Board', scope: 'shared', config },
    { requestId: 'board' },
  );
  const runtime = await engine.open(saved.id);
  await nextTask();
  if (!(runtime instanceof DashboardViewRuntime))
    throw new Error('expected a dashboard');
  return { runtime };
}

describe('dashboard presses on the missing group of a list (#10510)', () => {
  it('sets no id filter and fills a URL with nothing for the missing group of a list of references', async () => {
    const { runtime } = await harness(
      dashboardConfig({
        fields: [
          { name: 'product', label: 'Product', kind: 'reference', remote: 'p' },
        ],
        panels: [
          view('by-p', 'by-products', {
            bindings: [{ dashboardField: 'product', panelField: 'products' }],
            click: { kind: 'filter', filter: 'product' },
          }),
          view(
            'url-p',
            'by-products',
            { click: { kind: 'url', url: '/items?p={{products}}' } },
            8,
          ),
          view(
            'board-p',
            'by-products',
            {
              click: {
                kind: 'dashboard',
                instanceId: 'regional',
                values: { product: { dimension: 'products' } },
              },
            },
            16,
          ),
        ],
      }),
    );
    expect(runtime.crossFilter('by-p', { products: null }).kind).toBe(
      'no-value',
    );
    expect(runtime.getSnapshot().filters.values.product).toBeUndefined();
    expect(await runtime.destination('url-p', { products: null })).toEqual({
      to: { kind: 'url', url: '/items?p=' },
    });
    expect(await runtime.destination('board-p', { products: null })).toEqual({
      to: expect.objectContaining({
        filters: { values: { stage: ['OPEN'] } },
      }),
    });
    expect(runtime.crossFilter('by-p', { products: 'p-1' }).kind).toBe('set');
    expect(runtime.getSnapshot().filters.values.product).toEqual({
      items: [{ id: 'p-1', label: 'p-1' }],
    });
  });

  it('opens no saved view for the missing group of an enum over a list, while another dimension of its row still presses', async () => {
    const { runtime } = await harness(
      dashboardConfig({
        fields: [{ name: 'region', label: 'Region', kind: 'string' }],
        panels: [
          view('by-f', 'by-flags', {
            click: { kind: 'view', instanceId: 'list' },
          }),
          view(
            'both-view',
            'by-flags-and-warehouse',
            {
              bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
              click: { kind: 'view', instanceId: 'list' },
            },
            8,
          ),
          view(
            'both-filter',
            'by-flags-and-warehouse',
            {
              bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
              click: { kind: 'filter', filter: 'region' },
            },
            16,
          ),
        ],
      }),
    );
    expect(await runtime.destination('by-f', { flags: null })).toBeNull();
    expect(await runtime.destination('by-f', { flags: 'VIP' })).toMatchObject({
      to: {
        kind: 'view',
        filter: {
          op: 'and',
          children: [
            { field: 'flags', operator: FilterOperator.IN, value: ['VIP'] },
          ],
        },
      },
    });
    // Multi-dimension row: saved view carrying `flags` still opens nowhere...
    expect(
      await runtime.destination('both-view', { flags: null, warehouse: 'CN' }),
    ).toBeNull();
    // ...while pressing another dimension of the same row still sets its filter.
    expect(
      runtime.crossFilter('both-filter', { flags: null, warehouse: 'CN' }).kind,
    ).toBe('set');
    expect(runtime.getSnapshot().filters.values.region).toEqual(['CN']);

    // When the target saved view marks emptyIsMissing, IS_NULL matches empty lists too.
    const elsewhereFields = orders().fields.map(field =>
      field.name === 'flags' ? { ...field, emptyIsMissing: true } : field,
    );
    const withEmpty = await harness(
      dashboardConfig({
        fields: [],
        panels: [
          view('by-f', 'by-flags', {
            click: { kind: 'view', instanceId: 'elsewhere' },
          }),
        ],
      }),
      { ...orders(), id: 'elsewhere', fields: elsewhereFields },
    );
    expect(
      await withEmpty.runtime.destination('by-f', { flags: null }),
    ).toMatchObject({
      to: {
        kind: 'view',
        filter: {
          op: 'and',
          children: [
            { field: 'flags', operator: FilterOperator.IS_NULL, value: null },
          ],
        },
      },
    });

    // When the target view does not carry the list field at all, the other dimension still carries.
    const withoutFlags = await harness(
      dashboardConfig({
        fields: [],
        panels: [
          view('both-view', 'by-flags-and-warehouse', {
            click: { kind: 'view', instanceId: 'elsewhere' },
          }),
        ],
      }),
      {
        ...orders(),
        id: 'elsewhere',
        fields: orders().fields.filter(field => field.name !== 'flags'),
        analysis: {
          count: true,
          fields: (orders().analysis?.fields ?? []).filter(
            entry => entry.field !== 'flags',
          ),
        },
      },
    );
    expect(
      await withoutFlags.runtime.destination('both-view', {
        flags: null,
        warehouse: 'CN',
      }),
    ).toMatchObject({
      to: {
        kind: 'view',
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
          ],
        },
      },
    });
  });
});
