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

/**
 * Regression suite for #9943:
 * - Item 2: view and board pickers surface `ViewListing.cut` (including on empty search).
 * - Owner's comment: `useCatalogue` tolerates a single definition's failure, keeps
 *   sound definitions' views, and names the refused definition beside them.
 * - Item 3: system board's view picker marks views against `coversScope` (shared views
 *   are marked narrow on a system board, system views are unmarked).
 * - Item 5: a view picked to add lands on the tab active when preload resolves, not
 *   the tab active when it was picked.
 * - Item 6: the auto-connect toast dismisses when leaving building mode and never
 *   reappears or unbinds saved panels in a later building session.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardPanel,
  type DataViewDefinition,
  type ViewInstance,
} from '../src/index.js';
import type { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { DashboardWorkbench } from '../src/ui/index.js';
import { ViewPicker } from '../src/ui/dashboard/ViewPicker.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { pending } from './fixtures/dashboard.js';

afterEach(cleanup);

function invoicesDefinition(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    id: 'invoices',
    title: 'Invoices',
    source: 'invoices',
  };
}

function ordersWithCreated(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        ...(base.analysis?.fields ?? []),
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
    },
  };
}

describe('#9943 view and board pickers', () => {
  it('shows the cut notice when a view or board list is cut short, even when search finds none', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const source = testSource();
    const board: ViewInstance = {
      id: 'board-1',
      definitionId: 'overview',
      title: 'Operations',
      scope: 'shared',
      revision: '1',
      config: dashboardConfig(),
    };
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({ instances: [pending, board] }),
    });
    const realList = engine.list.bind(engine);
    vi.spyOn(engine, 'list').mockImplementation(async (defId, options) => ({
      ...(await realList(defId, options)),
      cut: 1000,
    }));

    const { rerender } = render(
      <ViewPicker
        engine={engine}
        intent={{ mode: 'add' }}
        open
        onClose={vi.fn()}
        finalFocus={() => true}
        onBoard={new Set()}
        scope="personal"
        onPick={vi.fn()}
      />,
    );

    const dialog = await screen.findByRole('dialog');
    await within(dialog).findByRole('button', { name: /Pending orders/ });
    expect(
      within(dialog).getByText(
        'Only the first 1,000 views are listed; a link to another still opens it.',
      ),
    ).toBeTruthy();

    // Searching past the cut shows the empty message AND still explains the list was cut.
    await user.type(
      within(dialog).getByRole('searchbox', { name: 'Search by name' }),
      'Missing view 1001',
    );
    expect(within(dialog).getByText('No view matches.')).toBeTruthy();
    expect(
      dialog.querySelector('[data-slot="picker-cut"]')?.textContent,
    ).toContain('1,000');

    // Board picker mode also surfaces `cut`.
    await user.clear(
      within(dialog).getByRole('searchbox', { name: 'Search by name' }),
    );
    rerender(
      <ViewPicker
        engine={engine}
        intent={{ mode: 'board', title: 'Sales' }}
        open
        onClose={vi.fn()}
        finalFocus={() => true}
        onBoard={new Set()}
        scope="personal"
        onPick={vi.fn()}
      />,
    );
    await within(dialog).findByRole('button', { name: /Operations/ });
    expect(
      dialog.querySelector('[data-slot="picker-cut"]')?.textContent,
    ).toContain('1,000');
  });

  it('keeps views of sound definitions and names the refused definition when one list fails', async () => {
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), invoicesDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({ instances: [pending] }),
    });
    const realList = engine.list.bind(engine);
    vi.spyOn(engine, 'list').mockImplementation((defId, options) => {
      if (defId === 'invoices')
        return Promise.reject(new Error('no source registered'));
      return realList(defId, options);
    });

    render(
      <ViewPicker
        engine={engine}
        intent={{ mode: 'add' }}
        open
        onClose={vi.fn()}
        finalFocus={() => true}
        onBoard={new Set()}
        scope="personal"
        onPick={vi.fn()}
      />,
    );

    const dialog = await screen.findByRole('dialog');
    // The sound definition's view is still offered.
    expect(
      await within(dialog).findByRole('button', { name: /Pending orders/ }),
    ).toBeTruthy();
    // The refused definition is named beside it.
    const alert = dialog.querySelector('[data-slot="picker-failed"]');
    expect(alert?.textContent).toContain('Invoices');
    expect(alert?.textContent).toContain(
      'The list of views could not be loaded.',
    );
  });

  it('marks both personal and shared views against coversScope on a system board', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const source = testSource();
    const personalView: ViewInstance = {
      id: 'personal-v',
      definitionId: 'orders',
      title: 'Personal orders',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const sharedView: ViewInstance = {
      id: 'shared-v',
      definitionId: 'orders',
      title: 'Shared orders',
      scope: 'shared',
      revision: '1',
      config: recordConfig(),
    };
    const systemView: ViewInstance = {
      id: 'system-v',
      definitionId: 'orders',
      title: 'System orders',
      scope: 'system',
      revision: '1',
      config: recordConfig(),
    };
    const systemBoard: ViewInstance = {
      id: 'sys-board',
      definitionId: 'overview',
      title: 'System board',
      scope: 'system',
      revision: '1',
      stored: true,
      config: dashboardConfig(),
    };
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({
        instances: [personalView, sharedView, systemView, systemBoard],
        permissions: () => ({
          createPersonal: true,
          createShared: true,
          reorder: true,
          setDefault: true,
          editSystem: true,
          instance: () => ({ save: true, rename: true, delete: true }),
        }),
      }),
    });

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="sys-board"
      />,
    );

    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await screen.findByRole('region', { name: 'Editing' });
    await user.click(screen.getByRole('button', { name: 'Add' }));
    await user.click(
      await screen.findByRole('menuitem', { name: 'Saved view…' }),
    );

    const dialog = await screen.findByRole('dialog');
    const rowOf = (id: string) =>
      dialog.querySelector<HTMLElement>(`[data-view="${id}"]`)!;

    await waitFor(() => expect(rowOf('personal-v')).not.toBeNull());
    expect(
      rowOf('personal-v').querySelector('[data-slot="picker-private"]')
        ?.textContent,
    ).toBe('Only you can see it');
    expect(
      rowOf('shared-v').querySelector('[data-slot="picker-private"]')
        ?.textContent,
    ).toBe(
      'The view this panel shows is not open to everyone who reads this dashboard',
    );
    expect(
      rowOf('system-v').querySelector('[data-slot="picker-private"]'),
    ).toBeNull();
  });
});

describe('#9943 board tab preload and auto-connect toast session', () => {
  it('places a preloaded view on the tab active when preload resolves, not the tab left behind', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const source = testSource();
    const byWarehouse: ViewInstance = {
      id: 'by-warehouse',
      definitionId: 'orders',
      title: 'By warehouse',
      scope: 'shared',
      revision: '1',
      config: analysisConfig(),
    };
    const board: ViewInstance = {
      id: 'tabbed-board',
      definitionId: 'overview',
      title: 'Operations',
      scope: 'personal',
      revision: '1',
      config: dashboardConfig({
        tabs: [
          { id: 'tab-a', title: 'Alpha' },
          { id: 'tab-b', title: 'Beta' },
        ],
        panels: [
          {
            id: 'p1',
            kind: 'view',
            instanceId: 'pending',
            tab: 'tab-a',
            bindings: [],
            layout: { x: 0, y: 0, w: 12, h: 4 },
          } as DashboardPanel,
        ],
      }),
    };
    const store = new MemoryViewStore({
      instances: [pending, byWarehouse, board],
    });
    // Hold reading `by-warehouse` while the author switches from Alpha to Beta.
    let releasePreload!: () => void;
    const preloadHeld = new Promise<void>(resolve => {
      releasePreload = resolve;
    });
    const realGet = store.get.bind(store);
    vi.spyOn(store, 'get').mockImplementation(async (id, options) => {
      if (id === 'by-warehouse') await preloadHeld;
      return realGet(id, options);
    });
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store,
    });
    const realOpen = engine.open.bind(engine);
    let openedBoard!: DashboardViewRuntime;
    vi.spyOn(engine, 'open').mockImplementation(async (id, options) => {
      const runtime = await realOpen(id, options);
      if (id === 'tabbed-board') openedBoard = runtime as DashboardViewRuntime;
      return runtime;
    });

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="tabbed-board"
      />,
    );

    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await screen.findByRole('region', { name: 'Editing' });
    await user.click(screen.getByRole('button', { name: 'Add' }));
    await user.click(
      await screen.findByRole('menuitem', { name: 'Saved view…' }),
    );
    await user.click(
      await screen.findByRole('button', { name: /By warehouse/ }),
    );
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

    // Switch to Beta before preload resolves.
    await user.click(await screen.findByRole('button', { name: 'Beta' }));
    await waitFor(() => expect(openedBoard.getSnapshot().tab).toBe('tab-b'));

    releasePreload();

    await waitFor(() => {
      const added = openedBoard
        .getSnapshot()
        .draft.panels.find(
          entry => entry.kind === 'view' && entry.instanceId === 'by-warehouse',
        );
      expect(added).toBeDefined();
      expect(added?.tab).toBe('tab-b');
    });
  });

  it('dismisses the auto-connect toast when leaving building mode so it cannot undo saved wires in a new edit session', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const source = testSource();
    const trend: ViewInstance = {
      id: 'trend',
      definitionId: 'orders',
      title: 'Orders by day',
      scope: 'shared',
      revision: '1',
      config: analysisConfig({
        groups: [
          {
            alias: 'createdAt',
            field: 'createdAt',
            type: AggregationGroupType.DATE_HISTOGRAM,
            unit: AggregationDateUnit.DAY,
          },
        ],
      }),
    };
    const board: ViewInstance = {
      id: 'filter-board',
      definitionId: 'overview',
      title: 'Operations',
      scope: 'personal',
      revision: '1',
      config: dashboardConfig({
        panels: [
          {
            id: 'a',
            kind: 'view',
            title: 'Trend A',
            instanceId: 'trend',
            bindings: [],
            layout: { x: 0, y: 0, w: 12, h: 4 },
          } as DashboardPanel,
          {
            id: 'b',
            kind: 'view',
            title: 'Trend B',
            instanceId: 'trend',
            bindings: [],
            layout: { x: 12, y: 0, w: 12, h: 4 },
          } as DashboardPanel,
        ],
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersWithCreated(), overviewDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({ instances: [trend, board] }),
    });
    const realOpen = engine.open.bind(engine);
    let openedBoard!: DashboardViewRuntime;
    vi.spyOn(engine, 'open').mockImplementation(async (id, options) => {
      const runtime = await realOpen(id, options);
      if (id === 'filter-board') openedBoard = runtime as DashboardViewRuntime;
      return runtime;
    });

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="filter-board"
      />,
    );

    await screen.findByText('Trend A');
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await screen.findByRole('region', { name: 'Editing' });

    await user.click(screen.getByRole('button', { name: 'Add filter' }));
    await user.click(await screen.findByRole('menuitem', { name: 'Date' }));
    const settings = await screen.findByRole('dialog', {
      name: 'Settings of “Date”',
    });
    await user.click(
      within(settings).getByRole('button', { name: 'Wire to panels' }),
    );
    await screen.findByRole('region', { name: 'Wiring “Date”' });

    await user.click(
      screen.getByRole('combobox', {
        name: 'Field of “Trend A” filtered by “Date”',
      }),
    );
    await user.click(await screen.findByRole('option', { name: 'Created' }));

    // Auto-connect toast appears with its undo button.
    await screen.findByRole('button', { name: 'Only the panel picked' });
    await waitFor(() =>
      expect(
        openedBoard.getSnapshot().panels.find(entry => entry.id === 'b')?.reach[
          'filter-1'
        ],
      ).toMatchObject({ wired: true }),
    );

    // Save leaves building mode.
    await user.click(
      within(screen.getByRole('region', { name: 'Editing' })).getByRole(
        'button',
        { name: 'Save' },
      ),
    );
    await waitFor(() =>
      expect(screen.queryByRole('region', { name: 'Editing' })).toBeNull(),
    );

    // Enter a new building session immediately (within the old toast's 10s timeout).
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await screen.findByRole('region', { name: 'Editing' });

    // The previous session's auto-connect toast must NOT reappear.
    expect(
      screen.queryByRole('button', { name: 'Only the panel picked' }),
    ).toBeNull();
    // Both panels remain wired as saved.
    expect(
      openedBoard.getSnapshot().panels.find(entry => entry.id === 'b')?.reach[
        'filter-1'
      ],
    ).toMatchObject({ wired: true });
  });
});
