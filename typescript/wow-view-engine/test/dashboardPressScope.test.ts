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

/*
 * A press that opens another saved view carries what the page holds the
 * board to as the view's scope (D26 Q30). A view that cannot take that
 * scope whole — it has no field of the name, or not of the filter type — is
 * refused and said, rather than opened over more than the board showed
 * (#9891, the owner's decision of 2026-12-20). The reader's own values are
 * still carried where they can be, and left out where they cannot.
 *
 * A press that opens another board is held to the same (#10238, the owner's
 * decision of 2026-12-22): a filter the page holds to a value goes along where
 * the author mapped it, or the press opens nothing and names it.
 */

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardField,
  type DashboardPanel,
  type DashboardValueSource,
  type FilterTree,
  type HeldFilters,
  type PanelClick,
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

/** Payments: no warehouse, and a status that is a number, not a string. */
const payments = ordersDefinition({
  id: 'payments',
  source: 'payments',
  fields: [
    { name: 'id', label: 'Payment', kind: 'string', sortable: true },
    { name: 'status', label: 'Status', kind: 'number' },
    { name: 'amount', label: 'Amount', kind: 'number' },
  ],
  analysis: { count: true, fields: [] },
  views: [],
});

const views: ViewInstance[] = [
  {
    id: 'by-warehouse',
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'shared',
    revision: '1',
    config: analysisConfig(),
  },
  {
    id: 'payments-list',
    definitionId: 'payments',
    title: 'Payments',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
  {
    id: 'orders-list',
    definitionId: 'orders',
    title: 'Orders',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
  // Another board: an area that takes one value, and a stage with a default.
  {
    id: 'regional',
    definitionId: 'overview',
    title: 'Regional',
    scope: 'shared',
    revision: '1',
    config: dashboardConfig({
      fields: [
        { name: 'area', label: 'Area', kind: 'string' },
        { name: 'stage', label: 'Stage', kind: 'string', default: ['OPEN'] },
        { name: 'settled', label: 'Settled', kind: 'boolean' },
      ],
    }),
  },
];

const FILTERS: DashboardField[] = [
  { name: 'region', label: 'Region', kind: 'string', multiple: true },
  { name: 'stage', label: 'Stage', kind: 'string' },
  // Wired to no panel here.
  { name: 'customer', label: 'Customer', kind: 'string' },
];

async function harness(
  target: string | PanelClick,
  fixed?: FilterTree,
  fields: DashboardField[] = FILTERS,
  store = new MemoryViewStore({ instances: views }),
) {
  const panel = {
    id: 'chart',
    kind: 'view',
    instanceId: 'by-warehouse',
    bindings: [
      { dashboardField: 'region', panelField: 'warehouse' },
      { dashboardField: 'stage', panelField: 'status' },
    ],
    layout: { x: 0, y: 0, w: 8, h: 4 },
    click:
      typeof target === 'string'
        ? { kind: 'view', instanceId: target }
        : target,
  } as DashboardPanel;
  const config = dashboardConfig({
    fields,
    panels: [panel],
    ...(fixed ? { fixed } : {}),
  });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [ordersDefinition(), payments, overviewDefinition()],
      () =>
        testSource({
          aggregate: () =>
            Promise.resolve({ rows: [{ warehouse: 'CN', orders: 2 }] }),
        }),
    ),
    store,
    environment: testEnvironment().environment,
  });
  const saved = await store.create(
    { definitionId: 'overview', title: 'Board', scope: 'shared', config },
    { requestId: 'board' },
  );
  const runtime = await engine.open(saved.id);
  await nextTask();
  if (!(runtime instanceof DashboardViewRuntime))
    throw new Error('expected a dashboard');
  return runtime;
}

describe('a press that opens a view the held scope cannot be carried onto (#9891)', () => {
  it('refuses a view with no field the page holds, naming it', async () => {
    const runtime = await harness('payments-list');
    runtime.holdFilters({ values: { region: ['CN'] } });
    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'refused' in pressed && pressed.refused).toMatchObject({
      code: 'dashboard.click.scope-not-carried',
      params: { fields: 'Warehouse' },
    });
  });

  it('refuses a view whose field of that name is of another filter type', async () => {
    const runtime = await harness('payments-list');
    runtime.holdFilters({ values: { stage: ['OPEN'] } });
    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'refused' in pressed && pressed.refused).toMatchObject({
      code: 'dashboard.click.scope-not-carried',
      params: { fields: 'Status' },
    });
  });

  it('refuses it over the board’s own fixed scope too', async () => {
    const runtime = await harness('payments-list', {
      op: 'and',
      children: [{ field: 'region', operator: FilterOperator.NE, value: 'EU' }],
    });
    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'refused' in pressed && pressed.refused).toMatchObject({
      code: 'dashboard.click.scope-not-carried',
      params: { fields: 'Warehouse' },
    });
  });

  it('opens it when nothing is held, leaving out the reader’s own values it cannot take', async () => {
    const runtime = await harness('payments-list');
    runtime.setFilterValue('region', ['CN']);
    runtime.apply();
    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'to' in pressed && pressed.to).toMatchObject({
      kind: 'view',
      instanceId: 'payments-list',
      scopeFilter: null,
      filter: null,
    });
  });

  it('opens a view that takes the held scope whole, as before', async () => {
    const runtime = await harness('orders-list');
    runtime.holdFilters({ values: { region: ['CN'] } });
    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'to' in pressed && pressed.to).toMatchObject({
      kind: 'view',
      scopeFilter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.IN, value: ['CN'] },
        ],
      },
    });
  });
});

describe('a press that opens another board leaves nothing the page holds behind (#10238)', () => {
  const toRegional = (
    values: Record<string, DashboardValueSource> = {},
  ): PanelClick => ({ kind: 'dashboard', instanceId: 'regional', values });
  const press = async (
    held: HeldFilters | null,
    values?: Record<string, DashboardValueSource>,
    fields?: DashboardField[],
  ) => {
    const runtime = await harness(toRegional(values), undefined, fields);
    runtime.holdFilters(held);
    return runtime.destination('chart', { warehouse: 'CN' });
  };
  const started = FILTERS.map(field =>
    field.name === 'region' ? { ...field, default: ['CN'] } : field,
  );

  it.each<
    [
      string,
      HeldFilters,
      Record<string, DashboardValueSource>,
      string,
      DashboardField[]?,
    ]
  >([
    ['is mapped to none', { values: { region: ['CN'] } }, {}, 'Region'],
    [
      'is mapped to none, though the group pressed is',
      { values: { region: ['CN'] } },
      { area: { dimension: 'warehouse' } },
      'Region',
    ],
    [
      'is mapped to one that takes fewer values',
      { values: { region: ['CN', 'EU'] } },
      { area: { filter: 'region' } },
      'Region',
    ],
    [
      'is held to its default',
      { values: { region: null } },
      {},
      'Region',
      started,
    ],
    [
      'is held to a value this board does not take',
      { values: { customer: 7 } },
      { area: { filter: 'customer' } },
      'Customer',
    ],
    [
      'does not reach the panel pressed',
      { values: { customer: ['C1'] } },
      {},
      'Customer',
    ],
    [
      'is one of two, the other mapped',
      { values: { region: ['CN'], stage: ['PAID'] } },
      { area: { filter: 'region' } },
      'Stage',
    ],
    [
      'has the value of another filter, which is mapped',
      { values: { paid: false, vip: false } },
      { settled: { filter: 'vip' } },
      'Paid',
      [
        ...FILTERS,
        { name: 'paid', label: 'Paid', kind: 'boolean' },
        { name: 'vip', label: 'VIP', kind: 'boolean' },
      ],
    ],
    [
      'is not the only one',
      { values: { region: ['CN'], stage: ['PAID'] } },
      {},
      'Region, Stage',
    ],
  ])(
    'refuses it, naming the filter, where a held one %s',
    async (_where, held, values, named, fields) => {
      const pressed = await press(held, values, fields);
      expect(pressed && 'refused' in pressed && pressed.refused).toMatchObject({
        code: 'dashboard.click.scope-not-carried',
        params: { fields: named },
      });
    },
  );

  it.each<
    [
      string,
      HeldFilters | null,
      Record<string, DashboardValueSource>,
      Record<string, unknown>,
    ]
  >([
    [
      'takes what the page holds',
      { values: { region: ['CN'], stage: ['PAID'] } },
      { area: { filter: 'region' }, stage: { filter: 'stage' } },
      { area: ['CN'], stage: ['PAID'] },
    ],
    [
      'is asked for no more than a filter held blank',
      { values: { region: null } },
      {},
      { stage: ['OPEN'] },
    ],
    ['finds nothing held', null, {}, { stage: ['OPEN'] }],
  ])('opens the board where it %s', async (_where, held, values, opened) => {
    const pressed = await press(held, values);
    expect(pressed && 'to' in pressed && pressed.to).toMatchObject({
      kind: 'dashboard',
      instanceId: 'regional',
      filters: { values: opened },
    });
  });

  it('leaves the reader’s own value behind where nothing maps it, as before', async () => {
    const runtime = await harness(toRegional());
    runtime.setFilterValue('region', ['CN']);
    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'to' in pressed && pressed.to).toMatchObject({
      kind: 'dashboard',
      filters: { values: { stage: ['OPEN'] } },
    });
  });

  it('re-reads the destination board on a later press so a removed filter is not left behind (#10582)', async () => {
    const store = new MemoryViewStore({ instances: views });
    const runtime = await harness(
      toRegional({ area: { filter: 'region' } }),
      undefined,
      FILTERS,
      store,
    );
    runtime.holdFilters({ values: { region: ['CN'] } });

    const first = await runtime.destination('chart', { warehouse: 'CN' });
    expect(first && 'to' in first && first.to).toMatchObject({
      kind: 'dashboard',
      instanceId: 'regional',
      filters: { values: { area: ['CN'], stage: ['OPEN'] } },
    });

    // The target board's author removes the mapped `area` filter meanwhile.
    const current = await store.get('regional');
    await store.save(
      'regional',
      dashboardConfig({
        fields: [{ name: 'stage', label: 'Stage', kind: 'string' }],
      }),
      current.revision,
      { requestId: 'drop-area' },
    );

    const second = await runtime.destination('chart', { warehouse: 'CN' });
    expect(second && 'to' in second).toBe(false);
    expect(second && 'fallback' in second && second.fallback).toMatchObject({
      code: 'dashboard.click.board-filter-unknown',
      params: { filter: 'area' },
    });
  });

  it('re-reads the destination board when a mapped filter narrows to single-value (#10582)', async () => {
    const store = new MemoryViewStore({
      instances: views.map(entry =>
        entry.id === 'regional'
          ? {
              ...entry,
              config: dashboardConfig({
                fields: [
                  {
                    name: 'area',
                    label: 'Area',
                    kind: 'string',
                    multiple: true,
                  },
                ],
              }),
            }
          : entry,
      ),
    });
    const runtime = await harness(
      toRegional({ area: { filter: 'region' } }),
      undefined,
      FILTERS,
      store,
    );
    runtime.holdFilters({ values: { region: ['CN', 'EU'] } });

    const first = await runtime.destination('chart', { warehouse: 'CN' });
    expect(first && 'to' in first && first.to).toMatchObject({
      kind: 'dashboard',
      instanceId: 'regional',
      filters: { values: { area: ['CN', 'EU'] } },
    });

    const current = await store.get('regional');
    await store.save(
      'regional',
      dashboardConfig({
        fields: [{ name: 'area', label: 'Area', kind: 'string' }],
      }),
      current.revision,
      { requestId: 'narrow-area' },
    );

    const second = await runtime.destination('chart', { warehouse: 'CN' });
    expect(second && 'refused' in second && second.refused).toMatchObject({
      code: 'dashboard.click.scope-not-carried',
      params: { fields: 'Region' },
    });
  });

  it('notes a board’s own fixed scope while still opening the target board (#10574)', async () => {
    const runtime = await harness(toRegional(), {
      op: 'and',
      children: [{ field: 'region', operator: FilterOperator.NE, value: 'EU' }],
    });
    const chart = runtime.getSnapshot().panels[0];
    expect(chart?.issues).toContainEqual({
      code: 'dashboard.click.board-fixed-not-carried',
      severity: 'note',
      path: ['panels', 0, 'click'],
    });
    expect(chart?.click).toEqual(toRegional());
    expect(chart?.clickFinding).toBeNull();

    const pressed = await runtime.destination('chart', { warehouse: 'CN' });
    expect(pressed && 'to' in pressed && pressed.to).toMatchObject({
      kind: 'dashboard',
      instanceId: 'regional',
      filters: { values: { stage: ['OPEN'] } },
    });
  });
});
