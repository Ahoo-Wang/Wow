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

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardPanel,
  type DashboardTab,
  type DashboardViewConfig,
} from '../src/index.js';
import {
  MAX_DASHBOARD_FILTERS,
  MAX_DASHBOARD_TABS,
} from '../src/model/dashboard.js';
import { DashboardWorkbench } from '../src/ui/index.js';
import {
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';

afterEach(cleanup);

const said = () =>
  document.querySelector('[data-slot="dashboard-announcement"]')?.textContent ??
  '';
const panels = () => document.querySelectorAll('[data-panel-id]').length;
const filters = () =>
  document.querySelectorAll('[data-slot="dashboard-filter"]').length;
const settingsOpen = () =>
  document.querySelector('[data-slot="dashboard-filter-wire"]') !== null;

function open(config: Partial<DashboardViewConfig>) {
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store: new MemoryViewStore({
      instances: [
        pending,
        {
          id: 'overview-1',
          definitionId: 'overview',
          title: 'Operations',
          scope: 'personal',
          revision: '1',
          config: dashboardConfig(config),
        },
      ],
    }),
  });
  render(
    <DashboardWorkbench
      engine={engine}
      definitionId="overview"
      instanceId="overview-1"
    />,
  );
  return userEvent.setup({ pointerEventsCheck: 0 });
}

async function startEditing(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole('button', { name: 'Edit' }));
  await screen.findByRole('region', { name: 'Editing' });
}

function boardPanels(count: number): DashboardPanel[] {
  return Array.from({ length: count }, (_, at) =>
    panel({
      id: `p${at + 1}`,
      title: `P${at + 1}`,
      instanceId: 'pending',
      layout: {
        x: (at % 2) * 12,
        y: Math.floor(at / 2) * 4,
        w: 12,
        h: 4,
      },
    }),
  );
}

function textFilters(count: number) {
  return Array.from({ length: count }, (_, at) => ({
    name: `f${at + 1}`,
    label: `F${at + 1}`,
    kind: 'string',
  }));
}

function boardTabs(count: number): DashboardTab[] {
  return Array.from({ length: count }, (_, at) => ({
    id: `t${at + 1}`,
    title: `Tab ${at + 1}`,
  }));
}

describe('a board at one of its caps announces the refusal (#8734)', () => {
  it('announces when Duplicate is refused on a full board', async () => {
    const below = open({ panels: boardPanels(23) });
    await waitFor(() => expect(panels()).toBe(23));
    await startEditing(below);
    await below.click(
      await screen.findByRole('button', { name: 'Actions for “P23”' }),
    );
    await below.click(
      await screen.findByRole('menuitem', { name: 'Duplicate' }),
    );
    await waitFor(() => expect(panels()).toBe(24));
    expect(said()).toBe('Copied “P23”');
    cleanup();

    const full = open({ panels: boardPanels(24) });
    await waitFor(() => expect(panels()).toBe(24));
    await startEditing(full);
    await full.click(
      await screen.findByRole('button', { name: 'Actions for “P24”' }),
    );
    await full.click(
      await screen.findByRole('menuitem', { name: 'Duplicate' }),
    );
    expect(panels()).toBe(24);
    expect(said()).toBe('This dashboard holds as many panels as it can.');
  });

  it('announces when adding a heading from the Add menu is refused on a full board', async () => {
    const full = open({ panels: boardPanels(24) });
    await waitFor(() => expect(panels()).toBe(24));
    await startEditing(full);
    await full.click(await screen.findByRole('button', { name: 'Add' }));
    await full.click(await screen.findByRole('menuitem', { name: 'Heading' }));
    expect(panels()).toBe(24);
    expect(said()).toBe('This dashboard holds as many panels as it can.');
  });

  it('announces when adding a filter is refused on a full filter bar', async () => {
    const below = open({
      fields: textFilters(MAX_DASHBOARD_FILTERS - 1),
      panels: [panel({ title: 'Pending' })],
    });
    await waitFor(() => expect(filters()).toBe(MAX_DASHBOARD_FILTERS - 1));
    await startEditing(below);
    await below.click(
      await screen.findByRole('button', { name: 'Add filter' }),
    );
    await below.click(
      await screen.findByRole('menuitem', { name: 'Text or category' }),
    );
    await waitFor(() => expect(filters()).toBe(MAX_DASHBOARD_FILTERS));
    await waitFor(() => expect(settingsOpen()).toBe(true));
    cleanup();

    const full = open({
      fields: textFilters(MAX_DASHBOARD_FILTERS),
      panels: [panel({ title: 'Pending' })],
    });
    await waitFor(() => expect(filters()).toBe(MAX_DASHBOARD_FILTERS));
    await startEditing(full);
    await full.click(await screen.findByRole('button', { name: 'Add filter' }));
    await full.click(
      await screen.findByRole('menuitem', { name: 'Text or category' }),
    );
    expect(filters()).toBe(MAX_DASHBOARD_FILTERS);
    expect(settingsOpen()).toBe(false);
    expect(said()).toBe(
      `A dashboard holds at most ${MAX_DASHBOARD_FILTERS} filters.`,
    );
  });

  it('announces when adding a tab is refused at the tab cap', async () => {
    const full = open({
      tabs: boardTabs(MAX_DASHBOARD_TABS),
      panels: [panel({ title: 'Pending', tab: 't1' })],
    });
    await waitFor(() => expect(panels()).toBe(1));
    await startEditing(full);
    await full.click(await screen.findByRole('button', { name: 'Add a tab' }));
    expect(said()).toBe(
      `A dashboard holds at most ${MAX_DASHBOARD_TABS} tabs.`,
    );
  });
});
