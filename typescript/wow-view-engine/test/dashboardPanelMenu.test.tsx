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
 * The two things a panel's 「⋯」 does that reach past the board: 导出数据…,
 * the workbench's export window over a record panel's rows (D14, D22 运维),
 * and 复制为共享视图并替换…, a shared board's panel on someone's personal
 * view copied for its readers (D22 B). The rest of the menu is
 * `test/dashboardBuilding.test.tsx`.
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
  ViewStoreError,
  type DashboardPanel,
  type DashboardRuntime,
  type DashboardViewConfig,
  type DataViewDefinition,
  type ViewInstance,
  type ViewScope,
  type ViewSource,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { DashboardWorkbench, ViewHost } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';
import { tracked } from './fixtures/writes.js';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

/** One reader's own view: on a shared board, seen by that reader alone. */
const mine: ViewInstance = {
  ...pending,
  id: 'mine',
  title: 'My orders',
  scope: 'personal',
};

const byWarehouse: ViewInstance = {
  id: 'by-warehouse',
  definitionId: 'orders',
  title: 'By warehouse',
  scope: 'shared',
  revision: '1',
  config: analysisConfig(),
};

interface Setup {
  scope?: ViewScope;
  panels?: DashboardPanel[];
  config?: Partial<DashboardViewConfig>;
  /** Whether this reader may make shared views. */
  createShared?: boolean;
  features?: { export?: boolean };
  store?: (store: MemoryViewStore) => void;
  source?: ViewSource;
  /**
   * Which definitions this reader may make system views of (D81). A system
   * board is stored, so whoever may edit system views of `overview` builds it.
   */
  editSystem?: (definitionId: string) => boolean;
}

function open({
  scope = 'shared',
  panels = [panel({ title: 'Pending' })],
  config = {},
  createShared = true,
  features,
  store: adjust,
  source = testSource(),
  editSystem,
}: Setup = {}) {
  const store = tracked(
    new MemoryViewStore({
      instances: [
        pending,
        mine,
        byWarehouse,
        {
          id: 'overview-1',
          definitionId: 'overview',
          title: 'Operations',
          scope,
          revision: '1',
          config: dashboardConfig({ panels, ...config }),
          ...(scope === 'system' ? { stored: true as const } : {}),
        },
      ],
      permissions: definitionId => ({
        createPersonal: true,
        createShared,
        reorder: true,
        setDefault: true,
        ...(editSystem ? { editSystem: editSystem(definitionId) } : {}),
        instance: () => ({ save: true, rename: true, delete: true }),
      }),
    }),
  );
  adjust?.(store);
  const engine = new ViewEngine({
    resources: resourcesOf(
      [ordersDefinition(), overviewDefinition()],
      () => source,
    ),
    store,
  });
  render(
    <DashboardWorkbench
      engine={engine}
      definitionId="overview"
      instanceId="overview-1"
      {...(features ? { features } : {})}
    />,
  );
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  return { engine, store, user };
}

/** The dashboard the workbench has open. */
function boardOf(engine: ViewEngine): DashboardRuntime {
  const board = engine
    .openRuntimes()
    .find(runtime => runtime.kind === 'dashboard');
  if (!board) throw new Error('no dashboard is open');
  return board as DashboardRuntime;
}

const menuButton = (name: string) =>
  screen.findByRole('button', { name: `Actions for “${name}”` });

async function items(
  user: ReturnType<typeof userEvent.setup>,
  name: string,
): Promise<string[]> {
  await user.click(await menuButton(name));
  const menu = await screen.findByRole('menu');
  return within(menu)
    .getAllByRole('menuitem')
    .map(item => item.textContent ?? '');
}

async function enter(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole('button', { name: 'Edit' }));
  await screen.findByRole('region', { name: 'Editing' });
}

/** The browser's half of a download, which jsdom has none of. */
function stubObjectUrls() {
  const createObjectURL = vi.fn((blob: Blob) => {
    void blob;
    return 'blob:panel';
  });
  Object.assign(URL, { createObjectURL, revokeObjectURL: vi.fn() });
  return createObjectURL;
}

describe('导出数据… on a record panel (D22 运维)', () => {
  it('opens the export window over the panel’s rows, under the board’s filters, from the keyboard', async () => {
    const createObjectURL = stubObjectUrls();
    const { user } = open({
      config: {
        fields: [{ name: 'region', label: 'Region', kind: 'string' }],
        fixed: {
          op: 'and',
          children: [
            { field: 'region', operator: FilterOperator.NE, value: 'north' },
          ],
        },
      },
      panels: [
        panel({
          title: 'Pending',
          bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
        }),
      ],
    });
    await waitFor(() => expect(screen.getByRole('table')).toBeTruthy());

    // By keyboard alone: the 「⋯」 is a Tab stop, the item is in its menu.
    const trigger = await menuButton('Pending');
    trigger.focus();
    await user.keyboard('{Enter}');
    const menu = await screen.findByRole('menu');
    expect(
      within(menu).getByRole('menuitem', { name: 'Export data…' }),
    ).toBeTruthy();
    within(menu).getByRole('menuitem', { name: 'Export data…' }).focus();
    await user.keyboard('{Enter}');

    const dialog = await screen.findByRole('dialog', { name: 'Export' });
    // Every row: a panel's rows carry no checkboxes, so there is no 「选中」.
    expect(within(dialog).queryByRole('radio')).toBeNull();
    expect(dialog.textContent).toContain('2 records');
    // The board's filter as it reaches the panel, on the view's own field.
    expect(dialog.textContent).toMatch(/Conditions: .*north/);
    const named = /File: (Pending-\d{4}-\d{2}-\d{2}\.csv)/.exec(
      dialog.textContent ?? '',
    );
    expect(named).not.toBeNull();

    await user.click(within(dialog).getByRole('button', { name: 'Export' }));
    await waitFor(() => expect(createObjectURL).toHaveBeenCalledTimes(1));
    const blob = createObjectURL.mock.calls[0][0];
    // The columns the panel draws, each value as its cell reads (`text()`
    // decodes the byte-order mark away).
    expect(await blob.text()).toBe('Order,Amount\r\no-1,10\r\no-2,20\r\n');

    await waitFor(() =>
      expect(dialog.querySelector('[data-slot="export-close"]')).not.toBeNull(),
    );
    await user.keyboard('{Enter}');
    // Back where it was asked for: the item went with the menu.
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });

  it('is on no panel where the host turned exports off', async () => {
    const off = open({ features: { export: false } });
    await waitFor(() => expect(screen.getByRole('table')).toBeTruthy());
    expect(await items(off.user, 'Pending')).toEqual(['Refresh this panel']);
  });

  it('uses ViewHost cellRenderers { render, text } on both panel screen cells and CSV export (#11319)', async () => {
    const createObjectURL = stubObjectUrls();
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const base = ordersDefinition();
    const definition: DataViewDefinition = {
      ...base,
      fields: [
        ...base.fields,
        { name: 'reasons', label: 'Reasons', kind: 'array' },
      ],
    };
    const panelView: ViewInstance = {
      ...pending,
      config: recordConfig({
        table: { columns: [{ field: 'id' }, { field: 'reasons' }] },
      }),
    };
    const board: ViewInstance = {
      id: 'overview-1',
      definitionId: 'overview',
      title: 'Operations',
      scope: 'shared',
      revision: '1',
      config: dashboardConfig({
        panels: [panel({ title: 'Pending', instanceId: panelView.id })],
      }),
    };
    const rows = [
      {
        id: 'o-1',
        warehouse: 'CN',
        status: 'PENDING',
        amount: 10,
        reasons: [{ summary: 'Approved by Alice' }],
      },
      {
        id: 'o-2',
        warehouse: 'US',
        status: 'PENDING',
        amount: 20,
        reasons: [],
      },
    ];
    const engine = new ViewEngine({
      resources: [
        { definition, source: memorySource(rows) },
        { definition: overviewDefinition(), source: memorySource([]) },
      ],
      store: new MemoryViewStore({ instances: [panelView, board] }),
    });
    render(
      <ViewHost
        engine={engine}
        cellRenderers={{
          reasons: {
            render: cell => {
              const list = cell.value as Array<{ summary: string }>;
              if (!Array.isArray(list) || list.length === 0) return null;
              return (
                <span data-slot="panel-custom-reasons">
                  {list.map(item => item.summary).join('; ')}
                </span>
              );
            },
            text: value => {
              const list = value as Array<{ summary: string }>;
              if (!Array.isArray(list) || list.length === 0) return '';
              return list.map(item => item.summary).join('; ');
            },
          },
        }}
      >
        <DashboardWorkbench definitionId="overview" instanceId="overview-1" />
      </ViewHost>,
    );

    await waitFor(() =>
      expect(screen.getByText('Approved by Alice')).toBeTruthy(),
    );
    expect(screen.queryByText(/items?/i)).toBeNull();

    await user.click(await menuButton('Pending'));
    const menu = await screen.findByRole('menu');
    await user.click(
      within(menu).getByRole('menuitem', { name: 'Export data…' }),
    );
    const dialog = await screen.findByRole('dialog', { name: 'Export' });
    await user.click(within(dialog).getByRole('button', { name: 'Export' }));
    await waitFor(() => expect(createObjectURL).toHaveBeenCalledTimes(1));
    const blob = createObjectURL.mock.calls[0][0];
    expect(await blob.text()).toBe(
      'Order,Reasons\r\no-1,Approved by Alice\r\no-2,\r\n',
    );
  });
});

describe('导出数据… on an analysis panel (D25 Q28)', () => {
  const chart = (drawn: 'table' | 'chart' = 'chart') =>
    panel({
      id: 'chart',
      title: 'Chart',
      instanceId: 'by-warehouse',
      layout: { x: 6, y: 0, w: 6, h: 4 },
      // Drawn as a chart: the file is the table's reading all the same.
      ...(drawn === 'chart' ? { presentation: { layout: 'chart' } } : {}),
    } as Partial<DashboardPanel>);

  it('takes the groups as the table reads them, whichever the panel draws', async () => {
    const createObjectURL = stubObjectUrls();
    const { user } = open({ panels: [panel({ title: 'Pending' }), chart()] });
    await waitFor(() =>
      expect(screen.getAllByRole('table').length).toBeGreaterThan(0),
    );

    // The chart drawn is offered as a picture beside its data (D33 Q58).
    expect(await items(user, 'Chart')).toEqual([
      'Refresh this panel',
      'Export data…',
      'Export image (PNG)',
      'Export image (SVG)',
    ]);
    const trigger = await menuButton('Chart');
    await user.click(screen.getByRole('menuitem', { name: 'Export data…' }));

    const dialog = await screen.findByRole('dialog', { name: 'Export' });
    expect(within(dialog).queryByRole('radio')).toBeNull();
    expect(dialog.textContent).toMatch(/1 group(?!s)/);
    expect(dialog.textContent).toContain('2 columns: Warehouse, Record count');
    expect(dialog.textContent).toMatch(/File: Chart-\d{4}-\d{2}-\d{2}\.csv/);

    await user.click(within(dialog).getByRole('button', { name: 'Export' }));
    await waitFor(() => expect(createObjectURL).toHaveBeenCalledTimes(1));
    expect(await createObjectURL.mock.calls[0][0].text()).toBe(
      'Warehouse,Record count\r\nCN,2\r\n',
    );
    expect(dialog.textContent).toMatch(/Exported: 1 group(?!s)/);

    await user.click(
      dialog.querySelector<HTMLElement>('[data-slot="export-close"]')!,
    );
    // Back on the panel's 「⋯」: the item went with the menu.
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });

  it('says of the file that the panel’s data was behind', async () => {
    const createObjectURL = stubObjectUrls();
    const { user } = open({
      panels: [chart('table')],
      source: testSource({
        aggregate: vi.fn((_query, options) => {
          options?.onFreshness?.('behind');
          return Promise.resolve({ rows: [{ warehouse: 'CN', orders: 2 }] });
        }),
      }),
    });
    await screen.findByRole('table');
    expect(await items(user, 'Chart')).toContain('Export data…');
    await user.click(screen.getByRole('menuitem', { name: 'Export data…' }));
    const dialog = await screen.findByRole('dialog', { name: 'Export' });
    await user.click(within(dialog).getByRole('button', { name: 'Export' }));
    await waitFor(() => expect(createObjectURL).toHaveBeenCalledTimes(1));

    expect(
      dialog.querySelector<HTMLElement>('[data-slot="export-freshness"]')
        ?.dataset.code,
    ).toBe('runtime.freshness.behind');
  });

  it('is not offered over a panel with no group on screen', async () => {
    const { user } = open({
      panels: [chart('table')],
      source: testSource({
        aggregate: vi.fn(() => Promise.resolve({ rows: [] })),
      }),
    });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="analysis-empty"]'),
      ).not.toBeNull(),
    );
    expect(await items(user, 'Chart')).toEqual(['Refresh this panel']);
  });
});

describe('复制为共享视图并替换… (D22 B)', () => {
  const onMine = () =>
    panel({
      title: undefined,
      instanceId: 'mine',
      presentation: { layout: 'card' },
    } as Partial<DashboardPanel>);

  it('copies the personal view a shared board stands on, after asking, and points the panel at the copy', async () => {
    const { engine, store, user } = open({ panels: [onMine()] });
    await screen.findByText('My orders', { selector: 'h3' });
    expect(
      document.querySelector('[data-slot="panel-warning"]'),
    ).not.toBeNull();
    await enter(user);
    const trigger = await menuButton('My orders');
    expect(await items(user, 'My orders')).toContain(
      'Copy as a shared view and replace…',
    );
    await user.click(
      screen.getByRole('menuitem', {
        name: 'Copy as a shared view and replace…',
      }),
    );

    // The question before anything is written: what happens, to what.
    const dialog = await screen.findByRole('dialog', {
      name: 'Copy as a shared view and replace',
    });
    expect(dialog.textContent).toContain('“My orders” is a personal view');
    expect(dialog.textContent).toContain('The personal view stays as it is.');
    // No audience to pick: shared is the point.
    expect(within(dialog).queryByRole('radio')).toBeNull();
    const title = within(dialog).getByRole('textbox', { name: 'Title' });
    expect((title as HTMLInputElement).value).toBe('My orders');
    await user.click(
      within(dialog).getByRole('button', { name: 'Copy and replace' }),
    );

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const copies = (await store.list('orders')).items.filter(
      view => view.title === 'My orders' && view.scope === 'shared',
    );
    expect(copies).toHaveLength(1);
    const copy = await store.get(copies[0].id);
    expect(copy.config).toEqual(mine.config);
    // The personal view is left as it was.
    expect((await store.get('mine')).scope).toBe('personal');
    // The panel shows the copy, keeping its look; the board is not written
    // until 保存.
    const draft = boardOf(engine).getSnapshot().draft.panels[0];
    expect(draft).toMatchObject({
      instanceId: copies[0].id,
      presentation: { layout: 'card' },
    });
    expect(
      screen.getByText(
        '“My orders” was copied as a shared view; this panel shows it now',
      ),
    ).toBeTruthy();
    await waitFor(() =>
      expect(document.querySelector('[data-slot="panel-warning"]')).toBeNull(),
    );
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });

  it('says why a copy was refused and keeps the question open', async () => {
    const { user } = open({
      panels: [onMine()],
      store: store => {
        store.create = () =>
          Promise.reject(new ViewStoreError('FORBIDDEN', 'no'));
      },
    });
    await enter(user);
    await items(user, 'My orders');
    await user.click(
      screen.getByRole('menuitem', {
        name: 'Copy as a shared view and replace…',
      }),
    );
    const dialog = await screen.findByRole('dialog');
    await user.click(
      within(dialog).getByRole('button', { name: 'Copy and replace' }),
    );
    expect(await within(dialog).findByRole('alert')).toBeTruthy();
    expect(screen.getByRole('dialog')).toBe(dialog);
  });

  it('is offered only on a shared board, over a personal view, to whoever may make a shared one', async () => {
    // Not while reading.
    let setup = open({ panels: [onMine()] });
    await screen.findByText('My orders', { selector: 'h3' });
    expect(await items(setup.user, 'My orders')).not.toContain(
      'Copy as a shared view and replace…',
    );
    cleanup();

    // Not without the right to make a shared view: a shared board is then
    // not the user's to edit at all (#9887).
    setup = open({ panels: [onMine()], createShared: false });
    await screen.findByText('My orders', { selector: 'h3' });
    expect(screen.queryByRole('button', { name: 'Edit' })).toBeNull();
    expect(await items(setup.user, 'My orders')).not.toContain(
      'Copy as a shared view and replace…',
    );
    cleanup();

    // Not on a personal board, where a personal view is read by all it has.
    setup = open({ panels: [onMine()], scope: 'personal' });
    await enter(setup.user);
    expect(await items(setup.user, 'My orders')).not.toContain(
      'Copy as a shared view and replace…',
    );
    cleanup();

    // Not over a view already shared.
    setup = open();
    await enter(setup.user);
    expect(await items(setup.user, 'Pending')).not.toContain(
      'Copy as a shared view and replace…',
    );
  });
});

describe('复制为系统视图并替换… (D81)', () => {
  const onShared = () =>
    panel({
      title: undefined,
      instanceId: 'pending',
    } as Partial<DashboardPanel>);

  it('copies a shared view a system board stands on as a system view, for an admin', async () => {
    const { engine, store, user } = open({
      scope: 'system',
      panels: [onShared()],
      editSystem: () => true,
    });
    await enter(user);
    const offered = await items(user, 'Pending orders');
    expect(offered).toContain('Copy as a system view and replace…');
    expect(offered).not.toContain('Copy as a shared view and replace…');
    await user.click(
      screen.getByRole('menuitem', {
        name: 'Copy as a system view and replace…',
      }),
    );
    const dialog = await screen.findByRole('dialog', {
      name: 'Copy as a system view and replace',
    });
    expect(within(dialog).queryByRole('radio')).toBeNull();
    await user.click(
      within(dialog).getByRole('button', { name: 'Copy and replace' }),
    );
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const copies = (await store.list('orders')).items.filter(
      view => view.title === 'Pending orders' && view.scope === 'system',
    );
    expect(copies).toMatchObject([{ stored: true }]);
    expect(boardOf(engine).getSnapshot().draft.panels[0]).toMatchObject({
      instanceId: copies[0].id,
    });
    // The board now stands on system views alone, so it saves in place.
    await expect(engine.save(boardOf(engine))).resolves.toMatchObject({
      scope: 'system',
    });
  });

  it('is not offered to whoever may not make a system view of that data', async () => {
    const { user } = open({
      scope: 'system',
      panels: [onShared()],
      editSystem: definitionId => definitionId === 'overview',
    });
    await enter(user);
    const offered = await items(user, 'Pending orders');
    expect(offered).not.toContain('Copy as a system view and replace…');
    expect(offered).not.toContain('Copy as a shared view and replace…');
  });

  it('refuses to save a system board in place while a panel shows a view that is not a system view', async () => {
    const { engine, store, user } = open({
      scope: 'system',
      panels: [onShared()],
      editSystem: () => true,
    });
    await enter(user);
    const save = vi.spyOn(store, 'save');
    await expect(engine.save(boardOf(engine))).rejects.toMatchObject({
      issue: {
        code: 'dashboard.system.non-system-panels',
        params: { count: 1 },
      },
    });
    expect(save).not.toHaveBeenCalled();
  });
});
