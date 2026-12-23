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
 * Leaving a board (D26 Q30, Q33), end to end through a host's route: the
 * four ways off it — 「在工作台中打开」 on a saved view, a click's view
 * destination, the follow-up menu, a board's own analysis — hand the
 * workbench the same two parts. What the page holds (here, a locked
 * filter) is the opened view's scope, on the applied bar with no ✕; what
 * the reader set on the board is the view's own condition, with one. And
 * the workbench draws the way back to the board, which the host routes.
 */

import { useState } from 'react';
import {
  act,
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MAX_VIEW_TITLE_LENGTH,
  MemoryViewStore,
  ViewEngine,
  type DashboardFilters,
  type DashboardPanel,
  type DashboardViewConfig,
  type FilterLeaf,
  type FilterNode,
  type ViewInstance,
  type ViewNavigation,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import type { DataViewRuntime } from '../src/runtime/viewRuntime.js';
import { DataWorkbench, EmbeddedDashboard } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

const views: ViewInstance[] = [
  {
    id: 'by-warehouse',
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({ layout: 'table' }),
  },
  {
    id: 'list',
    definitionId: 'orders',
    title: 'Order list',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
];

const BINDINGS = [
  { dashboardField: 'region', panelField: 'warehouse' },
  { dashboardField: 'state', panelField: 'status' },
  { dashboardField: 'created', panelField: 'createdAt' },
];

function panel(
  id: string,
  title: string,
  at: { x: number; y: number },
  extra: Partial<DashboardPanel>,
): DashboardPanel {
  return {
    id,
    kind: 'view',
    title,
    bindings: BINDINGS,
    layout: { ...at, w: 12, h: 4 },
    ...extra,
  } as DashboardPanel;
}

/**
 * A region the page locks and a state the reader sets, over the four
 * panels a way off the board starts from.
 */
function board(): DashboardViewConfig {
  return dashboardConfig({
    fields: [
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'state', label: 'State', kind: 'string' },
      { name: 'created', label: 'Created', kind: 'datetime' },
    ],
    panels: [
      panel(
        'menu',
        'By warehouse',
        { x: 0, y: 0 },
        { instanceId: 'by-warehouse' },
      ),
      panel(
        'go',
        'To the list',
        { x: 12, y: 0 },
        {
          instanceId: 'by-warehouse',
          click: { kind: 'view', instanceId: 'list' },
        },
      ),
      panel('list', 'Order list', { x: 0, y: 4 }, { instanceId: 'list' }),
      panel(
        'mine',
        'Mine',
        { x: 12, y: 4 },
        {
          owned: {
            definitionId: 'orders',
            config: analysisConfig({ layout: 'table' }),
          },
        },
      ),
      // A short question on the board; the whole one opens in its stead.
      panel(
        'short',
        'Short',
        { x: 0, y: 8 },
        {
          owned: {
            definitionId: 'orders',
            config: analysisConfig({ layout: 'table' }),
          },
          opens: 'by-warehouse',
        },
      ),
      // A number with no group to press: the card opens the list it counts.
      panel(
        'count',
        'Orders counted',
        { x: 12, y: 8 },
        {
          owned: {
            definitionId: 'orders',
            config: analysisConfig({
              groups: [],
              limit: 1,
              layout: 'chart',
              chart: { type: 'metric', metric: { metric: 'orders' } },
            }),
          },
          opens: 'list',
        },
      ),
    ],
  });
}

/**
 * A host with a route: the board on its page, locked to one region, and
 * the workbench wherever a way off it goes; the way back opens the board
 * again on the filters it carries.
 */
function Host({
  engine,
  routed,
}: {
  engine: ViewEngine;
  routed(to: ViewNavigation): void;
}) {
  const [away, setAway] = useState<ViewNavigation | null>(null);
  const [filters, setFilters] = useState<DashboardFilters | undefined>();
  const go = (to: ViewNavigation) => {
    routed(to);
    if (to.kind === 'dashboard') {
      setFilters(to.filters);
      setAway(null);
    } else setAway(to);
  };
  if (away?.kind === 'view' || away?.kind === 'unsaved')
    return (
      <DataWorkbench
        engine={engine}
        definitionId={away.definitionId}
        handOver={away}
        onNavigate={go}
      />
    );
  return (
    <EmbeddedDashboard
      engine={engine}
      instanceId="board"
      interaction="interactive"
      filterModes={{ filters: { region: 'locked' } }}
      pageValues={{ values: { region: ['CN'] } }}
      defaultFilters={filters}
      onNavigate={go}
    />
  );
}

/** @param own The conditions the order list is saved with; none left out. */
function setup(own: FilterNode[] = []) {
  const base = ordersDefinition();
  const orders = {
    ...base,
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
  };
  const engine = new ViewEngine({
    resources: resourcesOf([orders, overviewDefinition()], () =>
      testSource({
        aggregate: vi.fn(() =>
          Promise.resolve({
            rows: [
              { warehouse: 'CN', orders: 2 },
              { warehouse: 'EU', orders: 1 },
            ],
          }),
        ),
      }),
    ),
    store: new MemoryViewStore({
      instances: [
        ...views.map(view =>
          view.id === 'list'
            ? {
                ...view,
                config: recordConfig({ filter: { op: 'and', children: own } }),
              }
            : view,
        ),
        {
          id: 'board',
          definitionId: 'overview',
          title: 'Operations',
          scope: 'shared',
          revision: '1',
          config: board(),
        },
      ],
    }),
  });
  const routed = vi.fn<(to: ViewNavigation) => void>();
  render(<Host engine={engine} routed={routed} />);
  const runtime = () => {
    const found = engine
      .openRuntimes()
      .find(entry => entry instanceof DashboardViewRuntime);
    if (!(found instanceof DashboardViewRuntime))
      throw new Error('no board open');
    return found;
  };
  return {
    engine,
    routed,
    runtime,
    user: userEvent.setup({ pointerEventsCheck: 0 }),
  };
}

/** The reader sets the state on the board, and the panels run under it. */
async function readerSetsState(runtime: () => DashboardViewRuntime) {
  await screen.findByRole('group', { name: 'Order list' });
  runtime().setFilterValue('state', ['PENDING']);
  await waitFor(() =>
    expect(
      JSON.stringify(runtime().panelRuntime('list')?.scopeFilter),
    ).toContain('PENDING'),
  );
}

/**
 * A row of a table, once its answer is on screen: a panel's on the board,
 * named by the panel's frame, or the workbench's own result.
 */
async function rowOf(
  panelName: string | null,
  text: string,
): Promise<HTMLElement> {
  const frame = panelName
    ? await screen.findByRole('group', { name: panelName })
    : await screen.findByRole('table');
  return waitFor(() => {
    const row = within(frame)
      .getAllByRole('row')
      .find(entry => entry.textContent?.startsWith(text));
    if (!row) throw new Error(`no row ${text}`);
    return row;
  });
}

/** 「⋯ → 在工作台中打开」 on a panel. */
async function openInWorkbench(
  user: ReturnType<typeof userEvent.setup>,
  panelName: string,
) {
  await user.click(
    await screen.findByRole('button', { name: `Actions for “${panelName}”` }),
  );
  await user.click(
    await screen.findByRole('menuitem', { name: 'Open in the workbench' }),
  );
}

/**
 * What the opened view shows on 「正在显示」: the page's region as its
 * scope, with no ✕ — and the reader's state as its own, with one, which
 * takes it off. A way off that started from a press on the CN group
 * (`pressed`) carries the group's own condition too, which is the reader's
 * and so removable, although it names the same value the page holds.
 */
async function expectHandedOver(
  user: ReturnType<typeof userEvent.setup>,
  { pressed = false }: { pressed?: boolean } = {},
) {
  const bar = await waitFor(() => {
    const found = document.querySelector<HTMLElement>(
      '[data-slot="applied-bar"]',
    );
    expect(found?.querySelector('[data-scoped]')).not.toBeNull();
    return found!;
  });
  const scoped = [...bar.querySelectorAll<HTMLElement>('[data-scoped]')];
  expect(scoped.map(item => item.textContent)).toEqual([
    expect.stringMatching(/^Warehouse .*CN/),
  ]);
  expect(scoped[0]!.querySelector('button')).toBeNull();
  expect(
    within(bar).queryAllByRole('button', { name: /^Unset Warehouse .*CN/ }),
  ).toHaveLength(pressed ? 1 : 0);

  const unset = await within(bar).findByRole('button', {
    name: /^Unset Status .*PENDING/,
  });
  await user.click(unset);
  await waitFor(() =>
    expect(
      within(bar).queryByRole('button', { name: /^Unset Status/ }),
    ).toBeNull(),
  );
  // The page's hold stays where it was.
  expect(bar.querySelectorAll('[data-scoped]')).toHaveLength(1);
}

describe('leaving a board through the host’s route (D26 Q30)', () => {
  it('在工作台中打开 a saved view: the page’s hold its scope, the reader’s value its own, opened 「已修改」', async () => {
    const { routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Order list');

    expect(routed).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'list',
      }),
    );
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    // Saved as it was: what the board added is a change to it.
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-unsaved"]'),
      ).not.toBeNull(),
    );
    await expectHandedOver(user);
  });

  it('a click that opens another view hands it over the same way', async () => {
    const { routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await user.click(await rowOf('To the list', 'CN'));

    await waitFor(() =>
      expect(routed).toHaveBeenCalledWith(
        expect.objectContaining({ kind: 'view', instanceId: 'list' }),
      ),
    );
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    await expectHandedOver(user, { pressed: true });
  });

  it('a follow-up on a group hands it over the same way', async () => {
    const { routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await user.click(await rowOf('By warehouse', 'CN'));
    await user.click(
      await screen.findByRole('menuitem', { name: /See these records/ }),
    );

    expect(routed).toHaveBeenCalledWith(
      expect.objectContaining({ kind: 'unsaved', definitionId: 'orders' }),
    );
    await screen.findByRole('heading', { level: 2, name: /^Orders · / });
    await expectHandedOver(user, { pressed: true });
  });

  it('an analysis the board owns hands it over the same way', async () => {
    const { routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Mine');

    expect(routed).toHaveBeenCalledWith(
      expect.objectContaining({ kind: 'unsaved', title: 'Mine' }),
    );
    await screen.findByRole('heading', { level: 2, name: 'Mine' });
    await expectHandedOver(user);
  });

  it('draws an unsaved view handed over under a title longer than the store allows', async () => {
    const user = userEvent.setup();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: views }),
    });
    const longTitle = `Orders · ${'g'.repeat(MAX_VIEW_TITLE_LENGTH)}`;

    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        handOver={{
          kind: 'unsaved',
          definitionId: 'orders',
          title: longTitle,
          config: recordConfig(),
          scopeFilter: null,
        }}
      />,
    );

    await screen.findByRole('heading', { level: 2, name: longTitle });
    await screen.findByRole('table');

    await user.click(await screen.findByRole('button', { name: 'Save' }));
    const dialog = await screen.findByRole('dialog');
    expect(
      (
        within(dialog).getByRole('textbox', {
          name: 'Title',
        }) as HTMLInputElement
      ).value,
    ).toBe(longTitle);
    await user.click(within(dialog).getByRole('button', { name: 'Save' }));
    expect((await within(dialog).findByRole('alert')).textContent).toContain(
      String(MAX_VIEW_TITLE_LENGTH),
    );
  });
});

/** The saved view the workbench opened by its id, as its runtime has it. */
function openedList(engine: ViewEngine) {
  const found = engine
    .openRuntimes()
    .find(
      entry =>
        entry.kind === 'record' && entry.getSnapshot().saved?.id === 'list',
    );
  if (!found) throw new Error('the list is not open');
  return found as unknown as DataViewRuntime;
}

describe('a panel that names the view it opens in its stead (opens)', () => {
  it('opens that saved view by id, handed over as its own would be', async () => {
    const { routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Short');

    expect(routed).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'by-warehouse',
      }),
    );
    await screen.findByRole('heading', { level: 2, name: 'By warehouse' });
    await expectHandedOver(user);
  });
});

describe('a number card that names the view it counts (opens)', () => {
  it('opens that view when the card is pressed, as its menu’s 在工作台中打开 does', async () => {
    const { routed, user } = setup();
    const card = await screen.findByRole('button', {
      name: 'Open “Orders counted” in the workbench',
    });
    await user.click(card);
    expect(routed).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'list',
      }),
    );
  });

  it('is no button where the card names no view', async () => {
    setup();
    await screen.findByRole('button', {
      name: 'Open “Orders counted” in the workbench',
    });
    expect(document.querySelectorAll('[data-slot="panel-opens"]')).toHaveLength(
      1,
    );
  });
});

describe('taking the board’s conditions off again (D26 Q30)', () => {
  it('is back to the saved view, clean, once every handed condition is off', async () => {
    const { engine, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Order list');
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    const bar = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="applied-bar"]',
      );
      expect(found?.querySelector('[data-scoped]')).not.toBeNull();
      return found!;
    });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-unsaved"]'),
      ).not.toBeNull(),
    );

    await user.click(
      await within(bar).findByRole('button', { name: /^Unset Status/ }),
    );
    // Taken off, not left behind as a field without a value: the view is
    // what it was saved as, and says so.
    await waitFor(() =>
      expect(document.querySelector('[data-slot="view-unsaved"]')).toBeNull(),
    );
    const list = openedList(engine);
    expect(list.getSnapshot().dirty).toBe(false);
    expect(list.getSnapshot().draft).toEqual(list.getSnapshot().saved?.config);
    // The page's hold is untouched.
    expect(bar.querySelectorAll('[data-scoped]')).toHaveLength(1);
  });

  // On a field the view was saved with a condition on (#10626): beside it, in
  // a group of its own, or in the place of a wider stretch of time.
  const year2025 = (from: string, to: string): FilterLeaf => ({
    field: 'createdAt',
    operator: FilterOperator.BETWEEN,
    value: {
      type: 'absolute',
      from: `2025-${from}T00:00:00Z`,
      to: `2025-${to}T23:59:59.999Z`,
    },
  });
  it.each<
    [string, FilterLeaf, string, FilterLeaf['value'], RegExp, number, string]
  >([
    [
      'beside the view’s own',
      {
        field: 'status',
        operator: FilterOperator.IN,
        value: ['PENDING', 'SHIPPED'],
      },
      'state',
      ['PENDING'],
      /^Unset Status/,
      2,
      'PENDING',
    ],
    [
      'in the place of a wider stretch of the view’s own',
      year2025('01-01', '12-31'),
      'created',
      year2025('11-01', '11-30').value,
      /^Unset Created/,
      1,
      '2025-11-01',
    ],
  ])(
    'is back to the saved view, clean, with the one off that came %s',
    async (_how, own, filter, value, unset, badges, asked) => {
      const { engine, runtime, user } = setup([own]);
      await screen.findByRole('group', { name: 'Order list' });
      runtime().setFilterValue(filter, value);
      await waitFor(() =>
        expect(
          JSON.stringify(runtime().panelRuntime('list')?.scopeFilter),
        ).toContain(asked),
      );
      await openInWorkbench(user, 'Order list');
      await screen.findByRole('heading', { level: 2, name: 'Order list' });
      const list = openedList(engine);
      await waitFor(() => expect(list.getSnapshot().dirty).toBe(true));
      const bar = document.querySelector<HTMLElement>(
        '[data-slot="applied-bar"]',
      )!;
      const shown = () => within(bar).getAllByRole('button', { name: unset });
      await waitFor(() => expect(shown()).toHaveLength(badges));

      await user.click(shown()[badges - 1]!);

      await waitFor(() =>
        expect(document.querySelector('[data-slot="view-unsaved"]')).toBeNull(),
      );
      const { draft, saved, applied } = list.getSnapshot();
      expect(draft).toEqual(saved?.config);
      // What it was saved to show is what it asks again.
      expect(applied.filter).toEqual({ op: 'and', children: [own] });
      await waitFor(() => expect(shown()).toHaveLength(1));
    },
  );

  it('clears a condition of the view’s own as ever, leaving its field for the next question', async () => {
    const { engine, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Order list');
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    const list = openedList(engine);
    await waitFor(() =>
      expect(JSON.stringify(list.getSnapshot().draft.filter)).toContain(
        'PENDING',
      ),
    );
    // A condition the reader adds here is theirs: ✕ blanks it.
    act(() => {
      const draft = list.getSnapshot().draft;
      if (draft.kind !== 'record') throw new Error('not a record view');
      (list as unknown as DataViewRuntime).edit({
        filter: {
          op: 'and',
          children: [
            ...draft.filter.children,
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'EU' },
          ],
        },
      });
      (list as unknown as DataViewRuntime).apply();
    });
    const bar = document.querySelector<HTMLElement>(
      '[data-slot="applied-bar"]',
    )!;
    await user.click(
      await within(bar).findByRole('button', { name: /^Unset Warehouse .*EU/ }),
    );
    await waitFor(() =>
      expect(JSON.stringify(list.getSnapshot().draft.filter)).not.toContain(
        '"EU"',
      ),
    );
    expect(JSON.stringify(list.getSnapshot().draft.filter)).toContain(
      '"warehouse"',
    );
  });
});

describe('the way back to the board (D26 Q33)', () => {
  it('draws 「返回〈仪表盘〉」 and routes the board as it was left', async () => {
    const { routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Order list');
    await screen.findByRole('heading', { level: 2, name: 'Order list' });

    const back = await screen.findByRole('region', {
      name: 'Opened from a dashboard',
    });
    await user.click(
      within(back).getByRole('button', { name: 'Back to Operations' }),
    );
    // Untouched since it was handed over, so nothing is asked.
    expect(screen.queryByRole('alertdialog')).toBeNull();
    const to = routed.mock.lastCall?.[0];
    expect(to).toMatchObject({
      kind: 'dashboard',
      definitionId: 'overview',
      instanceId: 'board',
      filters: { values: { region: ['CN'], state: ['PENDING'] } },
    });
    // The host opened the board again, the reader's value still set.
    await screen.findByRole('group', { name: 'Order list' });
    await waitFor(() =>
      expect(runtime().getSnapshot().filters.values.state).toEqual(['PENDING']),
    );
  });

  it('asks nothing while the draft still says what was handed over, whatever object holds it', async () => {
    const { engine, routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Order list');
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    const list = openedList(engine) as unknown as DataViewRuntime;
    await waitFor(() =>
      expect(JSON.stringify(list.getSnapshot().draft.filter)).toContain(
        'PENDING',
      ),
    );
    // The same draft, rebuilt: nothing the reader did.
    act(() => {
      list.edit({ filter: structuredClone(list.getSnapshot().draft.filter) });
    });
    await user.click(
      await screen.findByRole('button', { name: 'Back to Operations' }),
    );
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(routed.mock.lastCall?.[0]).toMatchObject({ kind: 'dashboard' });
  });

  it('asks before the way back once the reader changed the view beyond what was handed', async () => {
    const { engine, routed, runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Order list');
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    const list = openedList(engine) as unknown as DataViewRuntime;
    await waitFor(() =>
      expect(JSON.stringify(list.getSnapshot().draft.filter)).toContain(
        'PENDING',
      ),
    );
    act(() => {
      list.edit({ pageSize: 50 });
    });
    const calls = routed.mock.calls.length;
    await user.click(
      await screen.findByRole('button', { name: 'Back to Operations' }),
    );
    const confirm = await screen.findByRole('alertdialog');
    expect(routed.mock.calls).toHaveLength(calls);
    await user.click(within(confirm).getByRole('button', { name: 'Leave' }));
    await waitFor(() =>
      expect(routed.mock.lastCall?.[0]).toMatchObject({ kind: 'dashboard' }),
    );
  });

  it('shows the way back under a view drilled out of the handed one only once back on it', async () => {
    const { runtime, user } = setup();
    await readerSetsState(runtime);
    await openInWorkbench(user, 'Mine');
    await screen.findByRole('heading', { level: 2, name: 'Mine' });
    await screen.findByRole('region', { name: 'Opened from a dashboard' });

    // A drill out of it here: its own way back is the one on screen.
    await user.click(await rowOf(null, 'CN'));
    await user.click(
      await screen.findByRole('menuitem', { name: /See these records/ }),
    );
    await screen.findByRole('region', { name: 'Opened from another view' });
    expect(
      screen.queryByRole('region', { name: 'Opened from a dashboard' }),
    ).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Back to Mine' }));
    await screen.findByRole('region', { name: 'Opened from a dashboard' });
  });

  it('draws no way back without a route', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: views }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        handOver={{
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'list',
          scopeFilter: null,
          filter: null,
          from: {
            title: 'Operations',
            back: {
              kind: 'dashboard',
              definitionId: 'overview',
              instanceId: 'board',
              filters: { values: {} },
            },
          },
        }}
      />,
    );
    await screen.findByRole('heading', { level: 2, name: 'Order list' });
    expect(
      screen.queryByRole('region', { name: 'Opened from a dashboard' }),
    ).toBeNull();
  });
});
