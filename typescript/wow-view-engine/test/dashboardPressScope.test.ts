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
 */

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardPanel,
  type FilterTree,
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
];

async function harness(target: string, fixed?: FilterTree) {
  const panel = {
    id: 'chart',
    kind: 'view',
    instanceId: 'by-warehouse',
    bindings: [
      { dashboardField: 'region', panelField: 'warehouse' },
      { dashboardField: 'stage', panelField: 'status' },
    ],
    layout: { x: 0, y: 0, w: 8, h: 4 },
    click: { kind: 'view', instanceId: target },
  } as DashboardPanel;
  const config = dashboardConfig({
    fields: [
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'stage', label: 'Stage', kind: 'string' },
    ],
    panels: [panel],
    ...(fixed ? { fixed } : {}),
  });
  const store = new MemoryViewStore({ instances: views });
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
