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
 * A filter the host holds whose value the board does not take — refused as
 * the host holds it, or no longer valid after an author's edit — holds
 * nothing. A panel wired to it does not run without the condition: it is
 * stopped with a finding of its own, and the panels not wired to it run
 * (#9891, the owner's decision of 2026-12-20).
 */

import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardPanel,
  type ViewInstance,
} from '../src/index.js';
import { AUTO_APPLY_DELAY_MS } from '../src/runtime/autoApply.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

const byWarehouse: ViewInstance = {
  id: 'by-warehouse',
  definitionId: 'orders',
  title: 'By warehouse',
  scope: 'shared',
  revision: '1',
  config: analysisConfig(),
};

function panel(id: string, wired: boolean, x: number): DashboardPanel {
  return {
    id,
    kind: 'view',
    instanceId: 'by-warehouse',
    bindings: wired
      ? [{ dashboardField: 'region', panelField: 'warehouse' }]
      : [],
    layout: { x, y: 0, w: 8, h: 4 },
  } as DashboardPanel;
}

async function harness() {
  const config = dashboardConfig({
    fields: [
      { name: 'region', label: 'Region', kind: 'string', multiple: true },
    ],
    panels: [panel('wired', true, 0), panel('free', false, 8)],
  });
  const clock = testEnvironment();
  const store = new MemoryViewStore({ instances: [byWarehouse] });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource({
        aggregate: () =>
          Promise.resolve({ rows: [{ warehouse: 'CN', orders: 2 }] }),
      }),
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
  const state = (id: string) =>
    runtime.getSnapshot().panels.find(entry => entry.id === id)!;
  return { runtime, state, clock };
}

const stopped = { code: 'dashboard.filter.held-unheld', severity: 'error' };

describe('a panel wired to a held filter that holds nothing (#9891)', () => {
  it('does not run when the board refuses the value the host holds', async () => {
    const { runtime, state, clock } = await harness();
    expect(state('wired').runtime).not.toBeNull();

    const refused = runtime.holdFilters({ values: { region: [42] as never } });
    await nextTask();
    expect(refused.length).toBeGreaterThan(0);
    expect(runtime.getSnapshot().filters.values.region).toBeUndefined();
    expect(state('wired').runtime).toBeNull();
    expect(state('wired').issues).toContainEqual(
      expect.objectContaining({ ...stopped, params: { filter: 'Region' } }),
    );
    // A panel the filter does not reach runs as before.
    expect(state('free').runtime).not.toBeNull();

    // A value the board takes puts the panel back.
    runtime.holdFilters({ values: { region: ['CN'] } });
    clock.advance(AUTO_APPLY_DELAY_MS);
    await nextTask();
    expect(state('wired').runtime).not.toBeNull();
    expect(state('wired').issues).not.toContainEqual(
      expect.objectContaining(stopped),
    );
  });

  it('does not run when an author’s edit leaves the held value invalid', async () => {
    const { runtime, state } = await harness();
    runtime.holdFilters({ values: { region: ['CN', 'EU'] } });
    await nextTask();
    expect(state('wired').runtime).not.toBeNull();

    runtime.setBuilding(true);
    runtime.setFilterMultiple('region', false);
    runtime.apply();
    await nextTask();
    expect(runtime.getSnapshot().filters.values.region).toBeUndefined();
    expect(state('wired').runtime).toBeNull();
    expect(state('free').runtime).not.toBeNull();
  });

  it('runs a panel wired to a held filter the host leaves at no value', async () => {
    const { runtime, state } = await harness();
    runtime.holdFilters({ values: { region: null } });
    await nextTask();
    expect(state('wired').runtime).not.toBeNull();
    expect(state('wired').issues).toEqual([]);
  });
});
