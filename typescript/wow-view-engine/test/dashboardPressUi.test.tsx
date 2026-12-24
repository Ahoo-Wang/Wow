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
 * A press on a dashboard panel's group, on screen (D22 H, I, batch D): the
 * analysis view's follow-up menu, every item opening in the workbench
 * through the host's route and carrying the board's filters; none without a
 * route; cross-filtering — the badge on the panel, the value on the bar and
 * where it came from, the group marked, a second press clearing it; a
 * custom destination; 「点击时…」 setting it; and the workbench opening the
 * unsaved view a follow-up hands the host.
 */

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
  type ViewNavigation,
  type DashboardPanel,
  type DashboardViewConfig,
  type DashboardViewPanel,
  type FilterNode,
  type ViewInstance,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { DashboardWorkbench, DataWorkbench } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import {
  AggregationDateUnit,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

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
    id: 'list',
    definitionId: 'orders',
    title: 'Order list',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
  // Another board a press can open (D23 Q17).
  {
    id: 'regional',
    definitionId: 'overview',
    title: 'Regional',
    scope: 'shared',
    revision: '1',
    config: dashboardConfig({
      fields: [
        { name: 'area', label: 'Area', kind: 'string' },
        { name: 'period', label: 'Period', kind: 'datetime' },
      ],
      tabs: [
        { id: 'summary', title: 'Summary' },
        { id: 'detail', title: 'Detail' },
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
    bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
    layout: { x, y: 0, w: 12, h: 4 },
    ...extra,
  } as DashboardPanel;
}

function board(chart: Partial<DashboardPanel> = {}): DashboardViewConfig {
  return dashboardConfig({
    fields: [{ name: 'region', label: 'Region', kind: 'string' }],
    panels: [
      view('chart', 'by-warehouse', chart),
      view('list', 'list', {}, 12),
    ],
  });
}

function setup(
  config: DashboardViewConfig = board(),
  onNavigate?: (to: ViewNavigation) => void,
) {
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
    instances: [
      ...views,
      {
        id: 'board',
        definitionId: 'overview',
        title: 'Operations',
        scope: 'personal',
        revision: '1',
        config,
      },
    ],
  });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [ordersDefinition(), overviewDefinition()],
      () => source,
    ),
    store,
  });
  const runtime = () =>
    engine
      .openRuntimes()
      .find(
        (open): open is DashboardViewRuntime =>
          open instanceof DashboardViewRuntime,
      ) as DashboardViewRuntime;
  const view = render(
    <DashboardWorkbench
      engine={engine}
      definitionId="overview"
      instanceId="board"
      onNavigate={onNavigate}
    />,
  );
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  return { engine, store, runtime, user, unmount: view.unmount };
}

/** The panel's rows once its answer is on screen. */
async function rowOf(panel: string, text: string): Promise<HTMLElement> {
  const body = await screen.findByRole('group', { name: panel });
  return waitFor(() => {
    const row = within(body)
      .getAllByRole('row')
      .find(entry => entry.textContent?.startsWith(text));
    if (!row) throw new Error(`no row ${text}`);
    return row;
  });
}

describe('the follow-up menu on a panel (D22 H)', () => {
  it('opens the analysis view’s menu, each item going to the workbench with the board’s filters', async () => {
    const onNavigate = vi.fn();
    const { runtime, user } = setup(board(), onNavigate);
    await rowOf('By warehouse', 'CN');
    runtime().setFilterValue('region', ['CN']);
    // It runs a moment later (「改了就跑」): the panel is then under it.
    await waitFor(() =>
      expect(
        JSON.stringify(runtime().panelRuntime('chart')?.scopeFilter),
      ).toContain('"CN"'),
    );

    const row = await rowOf('By warehouse', 'CN');
    expect(row.getAttribute('aria-haspopup')).toBe('menu');
    await user.click(row);
    const menu = await screen.findByRole('menu');
    expect(menu.querySelector('[data-slot="drill-context"]')?.textContent).toBe(
      'Dashboard filters: Warehouse is CN',
    );
    // Each item says it opens elsewhere.
    expect(menu.querySelectorAll('[data-slot="drill-away"]').length).toBe(2);
    await user.click(
      within(menu).getByRole('menuitem', { name: /See these records/ }),
    );
    expect(onNavigate).toHaveBeenCalledTimes(1);
    const [to] = onNavigate.mock.calls[0] as [ViewNavigation];
    expect(to.kind).toBe('unsaved');
    if (to.kind !== 'unsaved') return;
    expect(to.definitionId).toBe('orders');
    expect(to.config.kind).toBe('record');
    expect(to.title).toMatch(/^Orders · /);
    // The group, and nothing the board’s value did not ask for.
    expect(JSON.stringify(to.config.filter)).toContain('"CN"');
    // What the title claims: the group's conditions, not the board's, and
    // the name the records go by once the reader takes the group off.
    expect(to.named?.subject).toBe('Orders');
    expect(to.named?.conditions).toEqual([
      { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
    ]);
  });

  it('asks the same question of the group alone as an unsaved analysis', async () => {
    const onNavigate = vi.fn();
    const { user } = setup(board(), onNavigate);
    await user.click(await rowOf('By warehouse', 'EU'));
    await user.click(
      await screen.findByRole('menuitem', { name: /Only this group/ }),
    );
    const [to] = onNavigate.mock.calls[0] as [ViewNavigation];
    expect(to.kind === 'unsaved' && to.config.kind).toBe('analysis');
    expect(JSON.stringify(to.kind === 'unsaved' && to.config.filter)).toContain(
      '"EU"',
    );
    expect(to.kind === 'unsaved' && to.named?.subject).toBe('By warehouse');
  });

  it('offers nothing to press without a route', async () => {
    setup(board());
    const row = await rowOf('By warehouse', 'CN');
    expect(row.dataset.pickable).toBeUndefined();
    expect(row.getAttribute('aria-haspopup')).toBeNull();
  });
});

describe('cross-filtering on screen (D22 I)', () => {
  const crossing = board({ click: { kind: 'filter', filter: 'region' } });

  it('says so on the panel, sets the bar from it and marks the group; a second press clears', async () => {
    const { user, runtime } = setup(crossing);
    const badge = await screen.findByText('Click filters “Region”');
    const mark = badge.closest<HTMLElement>(
      '[data-slot="panel-click-filter"]',
    )!;
    // What a press does, said on focus and a tap as well as a hover (U-11):
    // a button with a tooltip and the note as its description, not a
    // `title` only a mouse ever sees.
    const note =
      'Pressing a group of this panel sets “Region” for the rest of the dashboard; pressing it again clears it.';
    expect(mark.tagName).toBe('BUTTON');
    expect(mark.getAttribute('title')).toBeNull();
    expect(
      document.getElementById(mark.getAttribute('aria-describedby')!)
        ?.textContent,
    ).toBe(note);
    // The primitive's own mark of a tooltip's trigger (as in
    // `test/iconTooltips.test.tsx`); focus opening it is Base UI's.
    expect(mark.hasAttribute('data-base-ui-tooltip-trigger')).toBe(true);

    const row = await rowOf('By warehouse', 'CN');
    // A press filters rather than opening a menu.
    expect(row.getAttribute('aria-haspopup')).toBeNull();
    await user.click(row);
    expect(runtime().getSnapshot().filters.values.region).toEqual(['CN']);
    const bar = await screen.findByRole('region', { name: 'Filters' });
    expect(within(bar).getByText('from “By warehouse”').dataset.slot).toBe(
      'dashboard-filter-from',
    );
    // Said with the group it was set to (U-05), in the board's one region.
    const said = () =>
      document.querySelector('[data-slot="dashboard-announcement"]')
        ?.textContent;
    await waitFor(() =>
      expect(said()).toBe(
        '“Region” now filters by the group pressed: Warehouse is CN',
      ),
    );
    const marked = await rowOf('By warehouse', 'CN');
    await waitFor(() => expect(marked.dataset.pressed).toBe(''));
    expect(marked.getAttribute('aria-current')).toBe('true');
    expect((await rowOf('By warehouse', 'EU')).dataset.pressed).toBeUndefined();

    // Another group is another sentence, so a reader hears the second press.
    await user.click(await rowOf('By warehouse', 'EU'));
    expect(runtime().getSnapshot().filters.values.region).toEqual(['EU']);
    await waitFor(() =>
      expect(said()).toBe(
        '“Region” now filters by the group pressed: Warehouse is EU',
      ),
    );

    await user.click(await rowOf('By warehouse', 'EU'));
    expect(runtime().getSnapshot().filters.values.region).toBeUndefined();
    expect(within(bar).queryByText('from “By warehouse”')).toBeNull();
    await waitFor(() =>
      expect(said()).toBe('“Region” no longer filters by the group pressed'),
    );
  });

  it('marks the bar pressed on a chart, the others drawn faint', async () => {
    const charted: DashboardViewConfig = {
      ...crossing,
      panels: crossing.panels.map(entry =>
        entry.id === 'chart'
          ? { ...entry, presentation: { layout: 'chart' } }
          : entry,
      ),
    };
    const { runtime } = setup(charted);
    const frame = await waitFor(() => {
      const found = document.querySelector<HTMLElement>('[data-chart="bar"]');
      if (!found) throw new Error('no chart yet');
      return found;
    });
    expect(frame.dataset.highlighted).toBe('0');
    runtime().crossFilter('chart', { warehouse: 'CN' });
    await waitFor(() => expect(frame.dataset.highlighted).toBe('1'));
  });

  it('works on a page with no route, since it goes nowhere', async () => {
    setup(crossing);
    const row = await rowOf('By warehouse', 'CN');
    expect(row.dataset.pickable).toBe('');
  });
});

describe('a custom destination on screen (D22 I)', () => {
  it('hands the host the page, filled with the group pressed', async () => {
    const onNavigate = vi.fn();
    const { user } = setup(
      board({ click: { kind: 'url', url: '/warehouses/{{warehouse}}' } }),
      onNavigate,
    );
    await user.click(await rowOf('By warehouse', 'CN'));
    await waitFor(() =>
      expect(onNavigate).toHaveBeenCalledWith({
        kind: 'url',
        url: '/warehouses/CN',
      }),
    );
    expect(screen.queryByRole('menu')).toBeNull();
  });

  it('says why a view it goes to cannot be opened', async () => {
    const onNavigate = vi.fn();
    const { user } = setup(
      board({ click: { kind: 'view', instanceId: 'gone' } }),
      onNavigate,
    );
    const frame = await screen.findByRole('group', { name: 'By warehouse' });
    await user.click(await rowOf('By warehouse', 'CN'));
    const sentence =
      'The view a press goes to was deleted, or you may not open it.';
    await waitFor(() =>
      expect(
        frame.querySelector('[data-slot="panel-press-refusal"]')?.textContent,
      ).toContain(sentence),
    );
    expect(
      document.querySelector('[data-slot="dashboard-announcement"]')
        ?.textContent,
    ).toBe(sentence);
    expect(onNavigate).not.toHaveBeenCalled();
  });

  it('ignores a destination read that answers after the board unmounts (#10575)', async () => {
    const onNavigate = vi.fn();
    // Single-panel board so `'list'` is not pre-loaded into panel references
    // until the press actually asks for it.
    const { user, store, unmount } = setup(
      dashboardConfig({
        fields: [{ name: 'region', label: 'Region', kind: 'string' }],
        panels: [
          view('chart', 'by-warehouse', {
            click: { kind: 'view', instanceId: 'list' },
          }),
        ],
      }),
      onNavigate,
    );
    const row = await rowOf('By warehouse', 'CN');
    let finish: ((value: ViewInstance) => void) | undefined;
    const realGet = store.get.bind(store);
    const listView = views.find(entry => entry.id === 'list')!;
    vi.spyOn(store, 'get').mockImplementation(id =>
      id === 'list'
        ? new Promise<ViewInstance>(resolve => {
            finish = resolve;
          })
        : realGet(id),
    );
    await user.click(row);
    expect(finish).toBeDefined();
    expect(onNavigate).not.toHaveBeenCalled();
    unmount();
    finish!(listView);
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(onNavigate).not.toHaveBeenCalled();
  });

  it('acts only on the latest press when a slow destination read answers after a second press (#10575)', async () => {
    const onNavigate = vi.fn();
    const { user, runtime } = setup(
      board({ click: { kind: 'view', instanceId: 'list' } }),
      onNavigate,
    );
    const cn = await rowOf('By warehouse', 'CN');
    const eu = await rowOf('By warehouse', 'EU');
    const realDestination = runtime().destination.bind(runtime());
    const pending: Array<() => void> = [];
    vi.spyOn(runtime(), 'destination').mockImplementation((panelId, row) => {
      const answer = realDestination(panelId, row);
      return new Promise(resolve => {
        pending.push(() => void answer.then(resolve));
      });
    });

    await user.click(cn);
    await user.click(eu);
    expect(pending).toHaveLength(2);
    // Second press answers first, then the earlier press answers late.
    pending[1]!();
    await waitFor(() => expect(onNavigate).toHaveBeenCalledTimes(1));
    pending[0]!();
    await new Promise(resolve => setTimeout(resolve, 0));

    expect(onNavigate).toHaveBeenCalledTimes(1);
    const [to] = onNavigate.mock.calls[0] as [ViewNavigation];
    expect(to.kind).toBe('view');
    expect(JSON.stringify(to.kind === 'view' && to.filter)).toContain('"EU"');
    expect(JSON.stringify(to.kind === 'view' && to.filter)).not.toContain(
      '"CN"',
    );
  });
});

describe('「点击时…」 (D22 I)', () => {
  it('sets a press to update a filter wired through a field the panel groups by', async () => {
    const { user, runtime } = setup(board(), vi.fn());
    await rowOf('By warehouse', 'CN');
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await user.click(
      await screen.findByRole('button', { name: 'Actions for “By warehouse”' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'When clicked…' }),
    );
    const dialog = await screen.findByRole('dialog', {
      name: 'When “By warehouse” is clicked',
    });
    expect(
      within(dialog)
        .getByRole('radio', { name: 'Open the follow-up menu' })
        .getAttribute('aria-checked'),
    ).toBe('true');
    await user.click(
      within(dialog).getByRole('radio', { name: 'Update a dashboard filter' }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    const chart = runtime()
      .getSnapshot()
      .draft.panels.find(entry => entry.id === 'chart') as DashboardViewPanel;
    expect(chart.click).toEqual({ kind: 'filter', filter: 'region' });
  });

  it('asks for a view or a usable address before it takes a destination', async () => {
    const { user, runtime } = setup(board(), vi.fn());
    await rowOf('By warehouse', 'CN');
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await user.click(
      await screen.findByRole('button', { name: 'Actions for “By warehouse”' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'When clicked…' }),
    );
    const dialog = await screen.findByRole('dialog');
    await user.click(
      within(dialog).getByRole('radio', {
        name: 'Go to another view, dashboard or page',
      }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    await within(dialog).findByText('Choose the view a press opens.');
    await user.click(
      within(dialog).getByRole('button', { name: 'Web address' }),
    );
    const address = within(dialog).getByRole('textbox', { name: 'Address' });
    await user.type(address, 'javascript:x');
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    expect(address.getAttribute('aria-invalid')).toBe('true');
    await user.clear(address);
    await user.type(address, '/w/{{{{warehouse}}');
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    const chart = runtime()
      .getSnapshot()
      .draft.panels.find(entry => entry.id === 'chart') as DashboardViewPanel;
    expect(chart.click).toEqual({ kind: 'url', url: '/w/{{warehouse}}' });
  });
});

describe('在工作台中打开 an analysis the board owns', () => {
  it('opens it unsaved, the board’s filters its own conditions', async () => {
    const onNavigate = vi.fn();
    const owned = dashboardConfig({
      fields: [{ name: 'region', label: 'Region', kind: 'string' }],
      panels: [
        {
          id: 'mine',
          kind: 'view',
          title: 'Mine',
          owned: { definitionId: 'orders', config: analysisConfig() },
          bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
          layout: { x: 0, y: 0, w: 12, h: 4 },
        },
      ],
    });
    const { user, runtime } = setup(owned, onNavigate);
    await rowOf('Mine', 'CN');
    runtime().setFilterValue('region', ['EU']);
    await waitFor(() =>
      expect(
        JSON.stringify(runtime().panelRuntime('mine')?.scopeFilter),
      ).toContain('"EU"'),
    );
    await user.click(
      await screen.findByRole('button', { name: 'Actions for “Mine”' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'Open in the workbench' }),
    );
    const [to] = onNavigate.mock.calls[0] as [ViewNavigation];
    expect(to).toMatchObject({
      kind: 'unsaved',
      definitionId: 'orders',
      title: 'Mine',
    });
    expect(JSON.stringify(to.kind === 'unsaved' && to.config.filter)).toContain(
      '"EU"',
    );
  });
});

describe('a view nobody saved, opened in the workbench', () => {
  const engineOf = () =>
    new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: views }),
    });

  it('opens once per object handed to it', async () => {
    const engine = engineOf();
    const unsaved: ViewNavigation = {
      kind: 'unsaved',
      definitionId: 'orders',
      title: 'Orders · Warehouse is CN',
      config: recordConfig(),
      scopeFilter: null,
    };
    const draw = () => (
      <DataWorkbench engine={engine} definitionId="orders" handOver={unsaved} />
    );
    const { rerender } = render(draw());
    await screen.findByRole('heading', {
      level: 2,
      name: /Orders · Warehouse is CN/,
    });
    // Opened from elsewhere, with its conditions in hand: the editor stays
    // folded, as it does for a view opened from another's group.
    expect(folded()).toBe(true);
    const held = engine.openRuntimes().length;
    rerender(draw());
    expect(engine.openRuntimes().length).toBe(held);
  });

  it('calls it by its subject once the group it was named by is taken off', async () => {
    const engine = engineOf();
    const group: FilterNode[] = [
      { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
    ];
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        handOver={{
          kind: 'unsaved',
          definitionId: 'orders',
          scopeFilter: null,
          title: 'Orders · Warehouse is CN',
          config: { ...recordConfig(), filter: { op: 'and', children: group } },
          named: { subject: 'Orders', conditions: group },
        }}
      />,
    );
    await screen.findByRole('heading', {
      level: 2,
      name: 'Orders · Warehouse is CN',
    });
    await user.click(
      await screen.findByRole('button', { name: 'Unset Warehouse is CN' }),
    );
    await screen.findByRole('heading', { level: 2, name: 'Orders' });
  });

  it('opens an analysis handed to it folded too, and a new view unfolded', async () => {
    const engine = engineOf();
    const { unmount } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        handOver={{
          kind: 'unsaved',
          definitionId: 'orders',
          scopeFilter: null,
          title: 'By warehouse · CN',
          config: analysisConfig(),
        }}
      />,
    );
    await screen.findByRole('heading', { level: 2, name: /By warehouse · CN/ });
    expect(folded()).toBe(true);
    unmount();

    // What it is set apart from: a view made from nothing opens unfolded.
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        defaultSidebarOpen
      />,
    );
    await user.click(await screen.findByRole('button', { name: 'New view' }));
    await user.click(
      await screen.findByRole('menuitem', { name: /Record view/ }),
    );
    await waitFor(() => expect(folded()).toBe(false));
  });
});

/** Whether the workbench's editor band is folded away. */
function folded(): boolean {
  const toggle = document.querySelector('[data-slot="editor-toggle"]');
  if (!toggle) throw new Error('no editor toggle');
  return toggle.querySelector('[aria-expanded="true"]') === null;
}

describe('a press that opens another board (D23 Q17)', () => {
  /** The item a select shows, not its chevron. */
  const chosen = (select: HTMLElement) =>
    select.querySelector('[data-slot="select-value"]')?.textContent;
  /** 「点击时…」 on 「By warehouse」, while the board is built. */
  async function clickSettings(user: ReturnType<typeof userEvent.setup>) {
    await rowOf('By warehouse', 'CN');
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await user.click(
      await screen.findByRole('button', { name: 'Actions for “By warehouse”' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'When clicked…' }),
    );
    return screen.findByRole('dialog', {
      name: 'When “By warehouse” is clicked',
    });
  }

  it('lists the board’s filters for the author to map, one per row, none guessed', async () => {
    const { user, runtime } = setup(board(), vi.fn());
    const dialog = await clickSettings(user);
    await user.click(
      within(dialog).getByRole('radio', {
        name: 'Go to another view, dashboard or page',
      }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Dashboard' }));
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    await within(dialog).findByText('Choose the dashboard a press opens.');

    await user.click(
      within(dialog).getByRole('button', { name: 'Choose a dashboard…' }),
    );
    const picker = await screen.findByRole('dialog', {
      name: 'Which dashboard a press on “By warehouse” opens',
    });
    // Boards only: no kind to narrow by, and no record or analysis view.
    expect(within(picker).queryByRole('group', { name: 'Kind' })).toBeNull();
    expect(within(picker).queryByText('Order list')).toBeNull();
    await user.click(await within(picker).findByText('Regional'));

    const rows = await within(dialog).findByRole('group', {
      name: 'Its filters',
    });
    const area = within(rows).getByRole('combobox', { name: 'Area' });
    const period = within(rows).getByRole('combobox', { name: 'Period' });
    // Nothing is carried until the author says so — not even Area, which
    // a name could have matched.
    expect(chosen(area)).toBe('Not carried');
    expect(chosen(period)).toBe('Not carried');
    // A date filter takes no text dimension: nothing to pick, and it says so.
    expect(period.hasAttribute('data-disabled')).toBe(true);
    within(rows).getByText(
      'Neither a dimension of this panel nor a filter of this dashboard’s fits it.',
    );
    await user.click(area);
    await user.click(
      await screen.findByRole('option', { name: 'This group’s Warehouse' }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    const chart = runtime()
      .getSnapshot()
      .draft.panels.find(entry => entry.id === 'chart') as DashboardViewPanel;
    expect(chart.click).toEqual({
      kind: 'dashboard',
      instanceId: 'regional',
      values: { area: { dimension: 'warehouse' } },
    });
  });

  it('names the tab the board opens on, where its reader last read it by default (D39)', async () => {
    const { user, runtime } = setup(board(), vi.fn());
    const dialog = await clickSettings(user);
    await user.click(
      within(dialog).getByRole('radio', {
        name: 'Go to another view, dashboard or page',
      }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Dashboard' }));
    await user.click(
      within(dialog).getByRole('button', { name: 'Choose a dashboard…' }),
    );
    const picker = await screen.findByRole('dialog', {
      name: 'Which dashboard a press on “By warehouse” opens',
    });
    await user.click(await within(picker).findByText('Regional'));
    const tab = await within(dialog).findByRole('combobox', {
      name: 'Opens on',
    });
    expect(chosen(tab)).toBe('The tab its reader last read');
    await user.click(tab);
    await user.click(await screen.findByRole('option', { name: 'Detail' }));
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    const chart = runtime()
      .getSnapshot()
      .draft.panels.find(entry => entry.id === 'chart') as DashboardViewPanel;
    expect(chart.click).toEqual({
      kind: 'dashboard',
      instanceId: 'regional',
      values: {},
      tab: 'detail',
    });
  });

  it('offers this board’s filters as a second group, after the group pressed', async () => {
    const onNavigate = vi.fn();
    const { user, runtime } = setup(
      board({
        click: {
          kind: 'dashboard',
          instanceId: 'regional',
          values: {},
        },
      }),
      onNavigate,
    );
    const dialog = await clickSettings(user);
    const rows = await within(dialog).findByRole('group', {
      name: 'Its filters',
    });
    await user.click(within(rows).getByRole('combobox', { name: 'Area' }));
    const listbox = await screen.findByRole('listbox');
    // 「不带」 first, then the group pressed, then this board's filters.
    expect(
      within(listbox)
        .getAllByRole('option')
        .map(option => option.textContent),
    ).toEqual(['Not carried', 'This group’s Warehouse', 'This board’s Region']);
    within(listbox).getByText('The group pressed');
    within(listbox).getByText('This board’s filters');
    await user.click(
      within(listbox).getByRole('option', { name: 'This board’s Region' }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    const chart = runtime()
      .getSnapshot()
      .draft.panels.find(entry => entry.id === 'chart') as DashboardViewPanel;
    expect(chart.click).toEqual({
      kind: 'dashboard',
      instanceId: 'regional',
      values: { area: { filter: 'region' } },
    });
  });

  it('reads a stored mapping back, and says what no longer holds', async () => {
    const { user } = setup(
      board({
        click: {
          kind: 'dashboard',
          instanceId: 'regional',
          values: {
            area: { dimension: 'warehouse' },
            zone: { dimension: 'warehouse' },
          },
        },
      }),
      vi.fn(),
    );
    const dialog = await clickSettings(user);
    const rows = await within(dialog).findByRole('group', {
      name: 'Its filters',
    });
    expect(chosen(within(rows).getByRole('combobox', { name: 'Area' }))).toBe(
      'This group’s Warehouse',
    );
    within(dialog).getByText(/What went to “zone” no longer applies/);
    expect(
      within(dialog).getByText('Regional').closest('[data-slot="click-board"]'),
    ).not.toBeNull();
  });

  it('hands the host the board with its filters set from the group pressed', async () => {
    const onNavigate = vi.fn();
    const { user } = setup(
      board({
        click: {
          kind: 'dashboard',
          instanceId: 'regional',
          values: { area: { dimension: 'warehouse' } },
        },
      }),
      onNavigate,
    );
    await user.click(await rowOf('By warehouse', 'CN'));
    await waitFor(() =>
      expect(onNavigate).toHaveBeenCalledWith({
        kind: 'dashboard',
        definitionId: 'overview',
        instanceId: 'regional',
        filters: { values: { area: ['CN'] } },
      }),
    );
    expect(screen.queryByRole('menu')).toBeNull();
  });

  it('opens the follow-up menu instead when the mapping went stale, and says why', async () => {
    const onNavigate = vi.fn();
    const { user } = setup(
      board({
        click: {
          kind: 'dashboard',
          instanceId: 'regional',
          values: { zone: { dimension: 'warehouse' } },
        },
      }),
      onNavigate,
    );
    await user.click(await rowOf('By warehouse', 'CN'));
    await screen.findByRole('menu');
    await screen.findByText(
      'The dashboard a press opens no longer has the filter “zone”; pressing it opens the follow-up menu.',
    );
    expect(onNavigate).not.toHaveBeenCalled();
  });

  it('withholds a month bucket from a one-day filter and warns when stored (#10620)', async () => {
    const baseOrders = ordersDefinition();
    const ordersWithDate = {
      ...baseOrders,
      fields: [
        ...baseOrders.fields,
        { name: 'createdAt', label: 'Created', kind: 'datetime' as const },
      ],
      analysis: {
        count: true,
        fields: [
          ...(baseOrders.analysis?.fields ?? []),
          {
            field: 'createdAt',
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            functions: [],
            dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
          },
        ],
      },
    };
    const store = new MemoryViewStore({
      instances: [
        ...views,
        {
          id: 'by-month',
          definitionId: 'orders',
          title: 'By month',
          scope: 'shared',
          revision: '1',
          config: analysisConfig({
            groups: [
              {
                alias: 'createdAt',
                field: 'createdAt',
                type: AggregationGroupType.DATE_HISTOGRAM,
                unit: AggregationDateUnit.MONTH,
              },
            ],
            chart: {
              type: 'bar',
              cartesian: { x: 'createdAt', series: [{ metric: 'orders' }] },
            },
          }),
        },
        {
          id: 'daily',
          definitionId: 'overview',
          title: 'Daily',
          scope: 'shared',
          revision: '1',
          config: dashboardConfig({
            fields: [
              { name: 'day', label: 'Day', kind: 'datetime', oneDay: true },
            ],
            panels: [],
          }),
        },
        {
          id: 'board',
          definitionId: 'overview',
          title: 'Monthly',
          scope: 'personal',
          revision: '1',
          config: dashboardConfig({
            fields: [],
            panels: [
              {
                id: 'month',
                kind: 'view',
                instanceId: 'by-month',
                bindings: [],
                layout: { x: 0, y: 0, w: 12, h: 4 },
                click: {
                  kind: 'dashboard',
                  instanceId: 'daily',
                  values: { day: { dimension: 'createdAt' } },
                },
              },
            ],
          }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersWithDate, overviewDefinition()], () =>
        testSource({
          aggregate: vi.fn(() =>
            Promise.resolve({ rows: [{ createdAt: '2026-09-01', orders: 3 }] }),
          ),
        }),
      ),
      store,
    });
    const user = userEvent.setup();
    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board"
      />,
    );
    await screen.findByText('By month');
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await user.click(
      await screen.findByRole('button', { name: 'Actions for “By month”' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'When clicked…' }),
    );
    const dialog = await screen.findByRole('dialog');
    await within(dialog).findByText(/What went to “Day” no longer applies/);
    const dayCombo = within(dialog).getByRole('combobox', { name: 'Day' });
    expect(
      dayCombo.hasAttribute('disabled') ||
        dayCombo.getAttribute('aria-disabled') === 'true',
    ).toBe(true);
  });

  it('says in “When clicked…” that this board’s fixed scope stays behind when opening another board (#10574)', async () => {
    const withFixed = {
      ...board({
        click: { kind: 'dashboard', instanceId: 'regional', values: {} },
      }),
      fixed: {
        op: 'and' as const,
        children: [
          { field: 'region', operator: FilterOperator.NE, value: 'EU' },
        ],
      },
    };
    const first = setup(withFixed, vi.fn());
    const dialogWithFixed = await clickSettings(first.user);
    expect(
      dialogWithFixed.querySelector('[data-slot="click-board-fixed"]')
        ?.textContent,
    ).toContain(
      'This dashboard’s fixed scope does not carry over when opening another dashboard.',
    );
    first.unmount();

    const second = setup(
      board({
        click: { kind: 'dashboard', instanceId: 'regional', values: {} },
      }),
      vi.fn(),
    );
    const dialogWithoutFixed = await clickSettings(second.user);
    expect(
      dialogWithoutFixed.querySelector('[data-slot="click-board-fixed"]'),
    ).toBeNull();
  });

  it('draws the target view line only when its title is known, never showing a raw view id (#10671)', async () => {
    const unlisted = setup(
      board({
        click: { kind: 'view', instanceId: 'unlisted-view-id' },
      }),
      vi.fn(),
    );
    const dialog = await clickSettings(unlisted.user);
    expect(dialog.querySelector('[data-slot="click-view"]')).toBeNull();
    expect(dialog.textContent).not.toContain('unlisted-view-id');
    unlisted.unmount();

    const listed = setup(
      board({
        click: { kind: 'view', instanceId: 'list' },
      }),
      vi.fn(),
    );
    const dialogListed = await clickSettings(listed.user);
    await waitFor(() =>
      expect(
        dialogListed.querySelector('[data-slot="click-view"]')?.textContent,
      ).toBe('Order list'),
    );
    listed.unmount();
  });
});
