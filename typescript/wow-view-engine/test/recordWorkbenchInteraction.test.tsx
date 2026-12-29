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
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { PagedList } from '@ahoo-wang/wow-client/dsl';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import { conditionsDrifted } from '../src/runtime/savedConditions.js';
import type {
  FilterNode,
  FilterTree,
  RecordViewConfig,
  ViewInstance,
  ViewSource,
  RecordData,
} from '../src/index.js';
import { emptyWayOut } from '../src/ui/record/emptyWayOut.js';
import { DashboardWorkbench, DataWorkbench } from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import type { DataWorkbenchProps } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  ROWS,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { addConditions, editorToggle } from './fixtures/workbench.js';
import { dataColumnHeaders, mine, setup } from './fixtures/ui.js';
import { FilterOperator, SortDirection } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

describe('DataWorkbench interaction', () => {
  /** The workbench on its saved view, the view list beside it. */
  const mount = (engine: ViewEngine) =>
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
        defaultSidebarOpen
      />,
    );

  async function open(source: ViewSource = testSource()) {
    const harness = setup(source);
    mount(harness.engine);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    // Every saved view opens with its conditions folded away; the tests
    // below are about what is inside the fold.
    fireEvent.click(editorToggle());
    await screen.findByRole('button', { name: 'Apply' });
    return harness;
  }

  it('adds a condition, edits it and applies it', async () => {
    const { source } = await open();

    await addConditions(['Warehouse']);

    const value = await screen.findByLabelText('Warehouse value');
    fireEvent.change(value, { target: { value: 'CN' } });
    fireEvent.click(screen.getByRole('button', { name: 'Apply' }));

    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls[calls.length - 1][0].filter).toMatchObject({
        field: 'warehouse',
        value: 'CN',
      });
    });
  });

  it('removes a condition and clears the tree', async () => {
    await open();

    await addConditions(['Warehouse']);
    await screen.findByLabelText('Warehouse value');

    fireEvent.click(screen.getByRole('button', { name: 'Remove Warehouse' }));
    expect(screen.queryByLabelText('Warehouse value')).toBeNull();

    await addConditions(['Warehouse']);
    await screen.findByLabelText('Warehouse value');
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));

    expect(screen.queryByLabelText('Warehouse value')).toBeNull();
  });

  it('switches to cards and back', async () => {
    await open();

    fireEvent.click(screen.getByRole('button', { name: 'Cards' }));

    await waitFor(() => expect(screen.queryByRole('table')).toBeNull());
    expect(screen.getAllByRole('checkbox').length).toBeGreaterThan(0);

    fireEvent.click(screen.getByRole('button', { name: 'Table' }));
    await waitFor(() => expect(screen.getByRole('table')).toBeDefined());
  });

  it('selects rows and reports the count', async () => {
    await open();

    fireEvent.click(screen.getByLabelText('Select the rows on this page'));

    await waitFor(() => expect(screen.getByText('2 selected')).toBeDefined());

    fireEvent.click(screen.getByLabelText('Select o-1'));
    await waitFor(() => expect(screen.getByText('1 selected')).toBeDefined());
  });

  it('sorts by a column and pages forward', async () => {
    // A total larger than one page: the toolbar disables Next at the end of
    // the result, so paging forward needs somewhere to go.
    const { source } = await open(
      testSource({
        paged: vi.fn(() =>
          Promise.resolve({ total: 50, exact: true, list: [...ROWS] }),
        ),
      }),
    );

    fireEvent.click(screen.getByRole('button', { name: /Amount/ }));
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      // The user's sort, then the row key the engine breaks ties on.
      expect(calls[calls.length - 1][0].sort).toEqual([
        { field: 'amount', direction: SortDirection.ASC },
        { field: 'id', direction: SortDirection.ASC },
      ]);
    });

    fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls[calls.length - 1][0].pagination).toMatchObject({ index: 2 });
    });

    fireEvent.click(screen.getByRole('button', { name: 'Previous page' }));
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls[calls.length - 1][0].pagination).toMatchObject({ index: 1 });
    });
  });

  /**
   * The row key the query ends on is the engine's, not the user's: it keeps
   * tied rows from repeating across pages and says nothing about how the
   * user asked the rows to be ordered. So no sort control shows it — the
   * header over the key column carries no `aria-sort`, and the toolbar's
   * sort button reads one field, with no "+1" for a key nobody chose.
   */
  it('keeps the tie-breaking row key out of every sort control', async () => {
    const { source } = await open();

    fireEvent.click(screen.getByRole('button', { name: /Amount/ }));
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls[calls.length - 1][0].sort).toHaveLength(2);
    });

    const sorted = [...document.querySelectorAll('thead [aria-sort]')];
    expect(
      sorted.map(cell => [cell.textContent, cell.getAttribute('aria-sort')]),
    ).toEqual([[expect.stringContaining('Amount'), 'ascending']]);
    expect(
      document.querySelectorAll('[data-slot="sort-position"]'),
    ).toHaveLength(0);
    expect(
      screen.getByRole('button', { name: 'Amount, sorted Ascending' }),
    ).toBeDefined();
  });

  /**
   * A header press is about the order of the rows and nothing else. With a
   * condition edited in the range and not applied, running would apply it
   * on the user's behalf — so the sort joins it instead: nothing is asked,
   * the header keeps saying the order the rows are in, the dot on Apply
   * shows, and Apply runs the two together.
   */
  it('holds a header press back while a condition waits for Apply', async () => {
    const { source } = await open();
    await addConditions(['Warehouse']);
    fireEvent.change(await screen.findByLabelText('Warehouse value'), {
      target: { value: 'CN' },
    });
    const asked = vi.mocked(source.paged).mock.calls.length;
    const apply = screen.getByRole('button', { name: 'Apply' });

    fireEvent.click(screen.getByRole('button', { name: /Amount/ }));

    expect(vi.mocked(source.paged).mock.calls).toHaveLength(asked);
    expect(document.querySelectorAll('thead [aria-sort]')).toHaveLength(0);
    // The sort control reads the draft: it says what Apply is about to run.
    expect(
      screen.getByRole('button', { name: 'Amount, sorted Ascending' }),
    ).toBeDefined();
    expect(apply.querySelector('[data-slot="pending-dot"]')).not.toBeNull();
    // The arrow says what ran; the name says what the next press does from
    // what waits — descending, since ascending is already waiting — and
    // says that it waits (2026-09-23 review P2).
    const amount = document.querySelector<HTMLElement>(
      'thead [data-field="amount"] button',
    )!;
    expect(amount.getAttribute('aria-label')).toBe(
      'Sort by Amount, descending · ascending waits for Apply',
    );
    fireEvent.click(amount);
    expect(amount.getAttribute('aria-label')).toBe(
      'Stop sorting by Amount · descending waits for Apply',
    );
    fireEvent.click(amount);
    fireEvent.click(amount);
    expect(vi.mocked(source.paged).mock.calls).toHaveLength(asked);

    fireEvent.click(apply);
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls).toHaveLength(asked + 1);
      expect(calls[asked][0].filter).toMatchObject({
        field: 'warehouse',
        value: 'CN',
      });
      expect(calls[asked][0].sort?.[0]).toEqual({
        field: 'amount',
        direction: SortDirection.ASC,
      });
    });
    await waitFor(() =>
      expect(
        document.querySelector('thead [aria-sort]')?.getAttribute('aria-sort'),
      ).toBe('ascending'),
    );
    // Nothing waits any more: the name is the action alone.
    expect(amount.getAttribute('aria-label')).toBe(
      'Sort by Amount, descending',
    );
  });

  /**
   * The cards have no headers; their one sort control is the toolbar's
   * sort editor, and it keeps the same rule.
   */
  it('holds the card layout’s sort editor back the same way', async () => {
    const user = userEvent.setup();
    const { source } = await open();
    fireEvent.click(screen.getByRole('button', { name: 'Cards' }));
    await waitFor(() => expect(screen.queryByRole('table')).toBeNull());
    await addConditions(['Warehouse']);
    fireEvent.change(await screen.findByLabelText('Warehouse value'), {
      target: { value: 'CN' },
    });
    const asked = vi.mocked(source.paged).mock.calls.length;

    await user.click(screen.getByRole('button', { name: /^Sort/ }));
    await user.click(screen.getByRole('button', { name: /Sort by a field/ }));
    await user.click(await screen.findByRole('menuitem', { name: 'Amount' }));

    expect(vi.mocked(source.paged).mock.calls).toHaveLength(asked);
    expect(
      screen
        .getByRole('button', { name: 'Apply' })
        .querySelector('[data-slot="pending-dot"]'),
    ).not.toBeNull();
  });

  /**
   * A view whose query matched nothing, which is what the empty state and
   * its one way out are drawn over. `open` waits for rows, so this waits
   * for the sentence that stands in their place.
   */
  async function openEmpty() {
    const source = testSource({
      paged: vi.fn(() => Promise.resolve({ total: 0, exact: true, list: [] })),
    });
    const harness = setup(source);
    mount(harness.engine);
    // The empty title, as it is drawn: the live region says the same
    // sentence out loud, which is two nodes holding this text on purpose.
    await screen.findByText(defaultMessages['label.record.empty'], {
      selector: '[data-slot="empty-title"]',
    });
    return source;
  }

  /**
   * The empty result's way out on a saved view the reader added to: back to
   * the conditions it was saved with — not to none, which would make it
   * another view under its name — and asked again, since the rows on screen
   * were fetched under the conditions the button takes away.
   */
  it('takes a saved view back to its saved conditions from the empty result', async () => {
    const source = await openEmpty();

    fireEvent.click(editorToggle());
    await screen.findByRole('button', { name: 'Apply' });
    await addConditions(['Warehouse']);
    const value = await screen.findByLabelText('Warehouse value');
    fireEvent.change(value, { target: { value: 'CN' } });
    fireEvent.click(screen.getByRole('button', { name: 'Apply' }));
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls[calls.length - 1][0].filter).toMatchObject({
        field: 'warehouse',
      });
    });

    fireEvent.click(
      await screen.findByRole('button', {
        name: defaultMessages['label.record.empty-restore'],
      }),
    );

    // Restored *and* asked again: the rows the button is standing on were
    // fetched under the condition it just took away.
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      expect(calls[calls.length - 1][0].filter).not.toMatchObject({
        field: 'warehouse',
      });
    });
  });

  /**
   * And with nothing applied there is nothing to clear, so the way out is
   * the other one: the question to change is behind a fold that may not
   * even be on screen, and the button opens it.
   */
  it('opens the conditions from an empty result that had none', async () => {
    await openEmpty();
    // A saved view opens folded, which is the whole reason this way out
    // exists: the question to change is not on screen.
    expect(screen.queryByRole('button', { name: 'Apply' })).toBeNull();

    fireEvent.click(
      screen.getByRole('button', {
        name: defaultMessages['label.record.empty-add'],
      }),
    );

    await screen.findByRole('button', { name: 'Apply' });
  });

  /**
   * Next used to be live on every paged result, so the page after the last
   * one was an ordinary click away — and what came back was an empty table
   * with no way to tell it from a filter that matched nothing. It was then
   * drawn dead; on a result that fits in one page it is not drawn at all
   * (D12), because the count and "Page 1 of 1" have already said so.
   */
  it('draws no arrows on a result that fits in one page', async () => {
    await open();

    expect(screen.queryByRole('button', { name: 'Next page' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Previous page' })).toBeNull();
  });

  /** And stops there on a result that does not. */
  it('stops Next at the last page', async () => {
    // Forty records, twenty to a page: two pages, so the arrows are drawn
    // and there is somewhere for Next to go exactly once.
    const { source } = await open(
      testSource({
        paged: vi.fn(() =>
          Promise.resolve({ total: 40, exact: true, list: [...ROWS] }),
        ),
      }),
    );

    fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Next page' })).toHaveProperty(
        'disabled',
        true,
      ),
    );

    const before = vi.mocked(source.paged).mock.calls.length;
    fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
    expect(vi.mocked(source.paged).mock.calls).toHaveLength(before);
  });

  it('hides a column from the picker', async () => {
    await open();

    fireEvent.click(screen.getByRole('button', { name: /Columns/ }));
    fireEvent.click(
      await screen.findByRole('checkbox', { name: 'Show Amount' }),
    );

    // The data columns lose Amount; the action column (every row opens its
    // detail from there) stays.
    await waitFor(() =>
      expect(screen.queryByRole('columnheader', { name: /Amount/ })).toBeNull(),
    );
    expect(dataColumnHeaders()).toHaveLength(2);
  });

  /**
   * The mode is a way of editing rather than part of the filter, so it is a
   * menu on the editor's own toggle rather than a row inside the panel.
   */
  it('switches the filter editor to advanced mode', async () => {
    const user = userEvent.setup();
    await open();

    await user.click(screen.getByRole('button', { name: 'Editor options' }));
    await user.click(
      await screen.findByRole('menuitemradio', { name: 'Advanced' }),
    );

    // The panel below is the advanced editor: a group with an operator. The
    // toggle stays "Filter" — the mode in force is the menu's checked item.
    await waitFor(() =>
      expect(
        screen.getByRole('combobox', { name: 'Group operator' }),
      ).toBeDefined(),
    );
    expect(screen.getByRole('button', { name: 'Filter' })).toBeDefined();
  });

  it('keeps the filter editable while a query is still running', async () => {
    const pending = deferred<PagedList<RecordData>>();
    const { engine } = setup(testSource({ paged: () => pending.promise }));
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    fireEvent.click(await screen.findByRole('button', { name: /^Filter/ }));
    const apply = await screen.findByRole('button', { name: 'Apply' });

    // The rows are still coming. Typing never re-queries and the next apply
    // supersedes the request in flight, so nothing here has to wait for it.
    expect(apply.hasAttribute('disabled')).toBe(false);
    await addConditions(['Warehouse']);
    const value = await screen.findByLabelText('Warehouse value');
    expect((value as HTMLInputElement).disabled).toBe(false);
    fireEvent.change(value, { target: { value: 'CN' } });
    expect((value as HTMLInputElement).value).toBe('CN');

    pending.resolve({ total: 2, exact: true, list: [...ROWS] });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
  });

  it('refreshes on demand', async () => {
    const { source } = await open();
    const before = vi.mocked(source.paged).mock.calls.length;

    fireEvent.click(screen.getByRole('button', { name: /Refresh/ }));

    await waitFor(() =>
      expect(vi.mocked(source.paged).mock.calls.length).toBe(before + 1),
    );
  });

  it('refreshes the list once a save-as lands in the store', async () => {
    await open();

    fireEvent.click(screen.getByRole('button', { name: 'More view actions' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Save as' }));
    const dialog = await screen.findByRole('dialog');
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'My copy' },
    });
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    // The copy joins the sidebar rather than waiting for a remount.
    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'My copy' })).toBeDefined(),
    );
  });
});

/**
 * The result is the point of a record view, so everything above it earns its
 * height: the editor folds away, findings are lines rather than banners, and
 * the one thing that always shows is what the rows on screen were asked for.
 */
describe('the record workbench layout', () => {
  /** A view whose saved condition the applied bar has something to say about. */
  const filtered: ViewInstance = {
    ...mine,
    config: recordConfig({
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
    }),
  };

  function workbench(
    instances: ViewInstance[],
    props: Partial<DataWorkbenchProps> = {},
    source: ViewSource = testSource(),
  ) {
    const store = new MemoryViewStore({ instances });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store,
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId={instances[0]?.id ?? null}
        {...props}
      />,
    );
    return { engine, store, source };
  }

  it('opens a saved view with its conditions folded away', async () => {
    workbench([mine]);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    expect(editorToggle().getAttribute('aria-expanded')).toBe('false');
    // Folded is unmounted, not hidden: a fold that kept the draft's inputs
    // on the page would keep them in the tab order too.
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Add' })).toBeNull();
  });

  /**
   * A view that was never saved has nothing to show yet, so the editor is
   * the point of the screen rather than something in the way of it.
   */
  it('opens a view that was never saved with its conditions out', async () => {
    const { engine } = workbench([]);
    // Nothing in the store is unsaved — the store is what saving means — so
    // the engine is asked for a fresh runtime the way a "new view" would.
    const fresh = engine.create('orders', {
      title: 'Scratch',
      audience: 'personal',
      config: recordConfig(),
    });
    cleanup();
    vi.spyOn(engine, 'open').mockResolvedValue(fresh);
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );

    const band = await screen.findByRole('button', { name: /^Filter/ });
    expect(band.getAttribute('aria-expanded')).toBe('true');
    expect(screen.getByRole('button', { name: 'Add' })).toBeDefined();
    // And it says so beside the title, where the save button would otherwise
    // have to be read to find out.
    expect(screen.getByText('Not saved yet')).toBeDefined();
  });

  /**
   * A saved view folds because its author already decided; an author who
   * left a condition without a value decided the reader fills it in (#6297).
   * The blank one sits in a group, since the rule reads the whole tree.
   */
  const blank: FilterTree = {
    op: 'and',
    children: [
      { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      {
        op: 'or',
        children: [{ field: 'status', operator: FilterOperator.EQ, value: '' }],
      },
    ],
  };

  it('opens a saved view with a condition left blank with its conditions out', async () => {
    workbench([{ ...mine, config: recordConfig({ filter: blank }) }]);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    expect(editorToggle().getAttribute('aria-expanded')).toBe('true');
    expect(screen.getByLabelText('Status value')).toBeDefined();
  });

  it('opens a system view with a condition left blank the same way', async () => {
    const store = new MemoryViewStore({ instances: [] });
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          ordersDefinition({
            views: [
              {
                id: 'all',
                title: 'All orders',
                config: recordConfig({ filter: blank }),
              },
            ],
          }),
        ],
        () => testSource(),
      ),
      store,
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="system:orders:all"
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    expect(editorToggle().getAttribute('aria-expanded')).toBe('true');
  });

  it('keeps the conditions out while the blank one is filled in, and folded once the reader folds them', async () => {
    workbench([{ ...mine, config: recordConfig({ filter: blank }) }]);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    // Filling it in is the very thing the editor was opened out for: the
    // draft saying something no longer folds it under the reader's hands.
    fireEvent.change(screen.getByLabelText('Status value'), {
      target: { value: 'PAID' },
    });
    expect(editorToggle().getAttribute('aria-expanded')).toBe('true');

    // What the reader did to the fold wins over the default.
    fireEvent.click(editorToggle());
    expect(editorToggle().getAttribute('aria-expanded')).toBe('false');
    expect(screen.queryByLabelText('Status value')).toBeNull();
  });

  it('counts what is waiting to be applied on the folded band', async () => {
    workbench([mine]);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    fireEvent.click(editorToggle());
    await addConditions(['Warehouse']);
    fireEvent.change(await screen.findByLabelText('Warehouse value'), {
      target: { value: 'CN' },
    });

    // Folded again, the count is the one thing left saying the editor holds
    // something the rows below were not fetched under.
    fireEvent.click(editorToggle());
    await waitFor(() =>
      expect(editorToggle().textContent).toContain('1 not applied'),
    );
  });

  it('says what the rows were fetched under, and takes one out of force', async () => {
    const { source } = workbench([filtered]);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    const bar = screen.getByRole('region', { name: 'Showing' });
    expect(bar.textContent).toContain('Warehouse');
    expect(bar.textContent).toContain('CN');

    fireEvent.click(within(bar).getByRole('button', { name: /^Unset/ }));

    // Unsetting applies at once: the condition leaves the query, and the bar
    // that describes the new result says there is nothing narrowing it.
    await waitFor(() => {
      const calls = vi.mocked(source.paged).mock.calls;
      // Nothing left to narrow by: the query asks for everything.
      expect(calls[calls.length - 1][0].filter).toEqual({
        op: FilterOperator.MATCH_ALL,
      });
    });
    await waitFor(() =>
      expect(
        screen.getByRole('region', { name: 'Showing' }).textContent,
      ).toContain('All records'),
    );
  });

  it('keeps the rows a failed refresh could not replace, and retries', async () => {
    let fail = false;
    const source = testSource({
      paged: vi.fn(() =>
        fail
          ? Promise.reject(new Error('gateway down'))
          : Promise.resolve({ total: 2, exact: true, list: [...ROWS] }),
      ),
    });
    workbench([mine], {}, source);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    fail = true;
    fireEvent.click(screen.getByRole('button', { name: /Refresh/ }));

    const strip = await screen.findByRole('alert');
    expect(strip.textContent).toContain(
      'Could not load the data: gateway down',
    );
    // The rows are the last ones that came back, and the failure's own
    // line says so rather than the table emptying itself over a dropped
    // connection — or a fold hiding that the rows are old.
    expect(screen.getAllByRole('row')).toHaveLength(3);
    expect(strip.textContent).toContain(
      'gateway down · Showing the last successful result',
    );
    expect(within(strip).queryByRole('button', { name: 'Show 1' })).toBeNull();

    fail = false;
    fireEvent.click(within(strip).getByRole('button', { name: 'Try again' }));

    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(screen.getAllByRole('row')).toHaveLength(3);
  });

  it('says the rows are from before the change when changed conditions fail', async () => {
    let fail = false;
    const source = testSource({
      paged: vi.fn(() =>
        fail
          ? Promise.reject(new Error('gateway down'))
          : Promise.resolve({ total: 2, exact: true, list: [...ROWS] }),
      ),
    });
    workbench([filtered], {}, source);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    // The condition taken out of force is a new question, and it fails: the
    // rows on screen are the answer to the one before it, not an older
    // answer to this one.
    fail = true;
    const bar = screen.getByRole('region', { name: 'Showing' });
    fireEvent.click(within(bar).getByRole('button', { name: /^Unset/ }));

    const strip = await screen.findByRole('alert');
    expect(screen.getAllByRole('row')).toHaveLength(3);
    expect(strip.textContent).toContain(
      'gateway down · Showing the result from before the conditions changed',
    );

    // The same conditions failing again are only older rows: said as such.
    fireEvent.click(screen.getByRole('button', { name: /Refresh/ }));
    await waitFor(() =>
      expect(screen.getByRole('alert').textContent).toContain(
        'gateway down · Showing the result from before the conditions changed',
      ),
    );
    fail = false;
    fireEvent.click(
      within(screen.getByRole('alert')).getByRole('button', {
        name: 'Try again',
      }),
    );
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    fail = true;
    fireEvent.click(screen.getByRole('button', { name: /Refresh/ }));
    await waitFor(() =>
      expect(screen.getByRole('alert').textContent).toContain(
        'gateway down · Showing the last successful result',
      ),
    );
  });

  it("offers the host's bulk action only while rows are picked", async () => {
    workbench([mine], {
      record: {
        slots: {
          bulk: ({ rows }) => (
            <button type="button">Export {rows.length} selected</button>
          ),
        },
      },
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    // The host's own button, named by what it would act on — the toolbar's
    // own export is a different control and is there all along.
    expect(screen.queryByRole('button', { name: /\d+ selected/ })).toBeNull();

    fireEvent.click(screen.getByLabelText('Select the rows on this page'));

    expect(
      await screen.findByRole('button', { name: 'Export 2 selected' }),
    ).toBeDefined();
  });

  it("puts the host's row action in the pinned column, and in the card", async () => {
    workbench([mine], {
      record: {
        slots: {
          global: () => <button type="button">New order</button>,
          row: ({ row }) => (
            <button type="button">Open {String(row.key)}</button>
          ),
        },
      },
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    // The global action sits in the title bar, beside the save commands.
    const header = document.querySelector(
      '[data-slot="view-header"]',
    ) as HTMLElement;
    expect(
      within(header).getByRole('button', { name: 'New order' }),
    ).toBeDefined();

    // The row action is a column of its own, pinned so a wide table cannot
    // scroll it out of reach.
    const head = screen.getByRole('columnheader', { name: 'Actions' });
    expect(head.dataset.pin).toBe('right');
    const cell = screen
      .getByRole('button', { name: 'Open o-1' })
      .closest('[data-slot="row-actions"]');
    expect(cell).not.toBeNull();
    // Wrapped once: the workbench binds the slot to the view and the table
    // adds the wrapper, and a second one inside the first was two boxes
    // with one job. One per row, none inside another.
    expect(document.querySelectorAll('[data-slot="row-actions"]')).toHaveLength(
      2,
    );
    expect(
      cell?.parentElement?.closest('[data-slot="row-actions"]'),
    ).toBeNull();
    // The whole column and not the header alone: a header that stays while
    // its cells slide away is worse than no pinning at all.
    expect(cell?.closest('td')?.getAttribute('data-pin')).toBe('right');

    // The same buttons follow the rows into the card layout, in a footer.
    fireEvent.click(screen.getByRole('button', { name: 'Cards' }));
    await waitFor(() => expect(screen.queryByRole('table')).toBeNull());
    expect(
      screen
        .getByRole('button', { name: 'Open o-1' })
        .closest('[data-slot="card-footer"]'),
    ).not.toBeNull();
    expect(document.querySelectorAll('[data-slot="row-actions"]')).toHaveLength(
      2,
    );
  });

  it('asks before a switch that would lose an unsaved draft', async () => {
    const other: ViewInstance = { ...mine, id: 'orders-2', title: 'Other' };
    workbench([mine, other], { defaultSidebarOpen: true });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    // An edit the toolbar can make, so there is a draft worth keeping.
    fireEvent.click(screen.getByRole('button', { name: /Columns/ }));
    fireEvent.click(
      await screen.findByRole('checkbox', { name: 'Show Warehouse' }),
    );
    await waitFor(() => expect(dataColumnHeaders()).toHaveLength(4));
    fireEvent.keyDown(document.body, { key: 'Escape' });

    fireEvent.click(screen.getByRole('button', { name: 'Other' }));
    const asked = await screen.findByRole('alertdialog');
    expect(asked.textContent).toContain('Unsaved changes will be lost.');

    fireEvent.click(within(asked).getByRole('button', { name: 'Stay' }));
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
    expect(screen.getByRole('button', { name: 'Mine' }).ariaCurrent).toBe(
      'true',
    );

    fireEvent.click(screen.getByRole('button', { name: 'Other' }));
    fireEvent.click(
      within(await screen.findByRole('alertdialog')).getByRole('button', {
        name: 'Leave',
      }),
    );

    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Other' }).ariaCurrent).toBe(
        'true',
      ),
    );
  });

  /** Nothing to lose, nothing to ask: a guard that always fires is ignored. */
  it('switches straight over when there is nothing to lose', async () => {
    const other: ViewInstance = { ...mine, id: 'orders-2', title: 'Other' };
    workbench([mine, other], { defaultSidebarOpen: true });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    fireEvent.click(screen.getByRole('button', { name: 'Other' }));

    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Other' }).ariaCurrent).toBe(
        'true',
      ),
    );
    expect(screen.queryByRole('alertdialog')).toBeNull();
  });

  /**
   * Issue #8965: `DataWorkbench` forwards `defaultEditorOpen` to
   * `WorkbenchShell` for both record and analysis views, across view switches,
   * without stealing focus and while preserving manual toggle and empty-state
   * way-out.
   */
  it('opens record and analysis editors on arrival and across switches when defaultEditorOpen is true', async () => {
    const analysis: ViewInstance = {
      id: 'orders-analysis',
      definitionId: 'orders',
      title: 'By status',
      scope: 'personal',
      revision: '1',
      config: analysisConfig(),
    };
    const user = userEvent.setup();
    workbench([mine, analysis], {
      defaultSidebarOpen: true,
      defaultEditorOpen: true,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    const band = document.querySelector('[data-slot="editor-band"]')!;
    expect(band).not.toBeNull();
    // Opened by host default, so focus is not stolen from the page.
    expect(band.contains(document.activeElement)).toBe(false);

    // Switching to an analysis view opens its editor out on first render too.
    await user.click(screen.getByRole('button', { name: 'By status' }));
    await waitFor(() =>
      expect(
        screen.getByRole('button', { name: 'By status' }).ariaCurrent,
      ).toBe('true'),
    );
    const analysisBand = document.querySelector('[data-slot="editor-band"]')!;
    expect(analysisBand).not.toBeNull();
    expect(analysisBand.contains(document.activeElement)).toBe(false);
  });

  it('keeps blank-condition views folded when defaultEditorOpen is false while allowing manual toggle and empty-state way-out', async () => {
    const blankView: ViewInstance = {
      ...mine,
      id: 'orders-blank',
      title: 'Blank prompt',
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: '' },
          ],
        },
      }),
    };
    const emptySource = testSource({
      paged: vi.fn(() => Promise.resolve({ total: 0, exact: true, list: [] })),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => emptySource),
      store: new MemoryViewStore({ instances: [blankView] }),
    });
    const user = userEvent.setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-blank"
        defaultEditorOpen={false}
      />,
    );
    await screen.findByRole('button', {
      name: defaultMessages['label.record.empty-add'],
    });

    // `defaultEditorOpen={false}` overrides `leftBlank` on arrival.
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();

    // Manual toggle still opens and closes the editor.
    await user.click(editorToggle());
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
    await user.click(editorToggle());
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();

    // Empty-state way-out still opens the editor.
    await user.click(
      screen.getByRole('button', {
        name: defaultMessages['label.record.empty-add'],
      }),
    );
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
  });

  it('supports controlled editorOpen/onEditorOpenChange and displays active filter count badge when folded (#9482)', async () => {
    const filtered: ViewInstance = {
      ...mine,
      id: 'orders-filtered',
      title: 'Filtered orders',
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'south' },
            { field: 'status', operator: FilterOperator.IN, value: ['paid'] },
          ],
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [filtered] }),
    });
    const onEditorOpenChange = vi.fn();
    const user = userEvent.setup();
    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-filtered"
        editorOpen={false}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    // Folded with 2 applied filters: toggle carries the active count badge.
    const toggle = screen.getByRole('button', { name: 'Filter · 2 active' });
    expect(
      toggle.querySelector('[data-slot="editor-active-filters"]')?.textContent,
    ).toBe('2');
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();

    // Controlled: clicking asks the host without mutating state internally.
    await user.click(toggle);
    const byToggle = {
      view: { instanceId: 'orders-filtered', kind: 'record' },
      by: 'toggle',
    };
    expect(onEditorOpenChange).toHaveBeenCalledWith(true, byToggle);
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();

    // Host updates `editorOpen` to true: editor opens and folded badge hides.
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-filtered"
        editorOpen={true}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
    expect(
      screen
        .getByRole('button', { name: 'Filter' })
        .querySelector('[data-slot="editor-active-filters"]'),
    ).toBeNull();

    // Clicking again notifies the host to close.
    await user.click(screen.getByRole('button', { name: 'Filter' }));
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(false, byToggle);
  });

  it('notifies onEditorOpenChange in uncontrolled mode alongside defaultEditorOpen (#9482)', async () => {
    const onEditorOpenChange = vi.fn();
    const user = userEvent.setup();
    workbench([mine], {
      defaultEditorOpen: false,
      onEditorOpenChange,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();
    await user.click(editorToggle());
    expect(onEditorOpenChange).toHaveBeenCalledWith(true, {
      view: { instanceId: mine.id, kind: 'record' },
      by: 'toggle',
    });
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
  });

  it('renders headerBelow on DataWorkbench and DashboardWorkbench', async () => {
    const other: ViewInstance = { ...mine, id: 'orders-2', title: 'Other' };
    const user = userEvent.setup();
    workbench([mine, other], {
      defaultSidebarOpen: true,
      headerBelow: <div data-slot="data-below">Preset tabs</div>,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    const belowBefore = document.querySelector(
      '[data-slot="view-header-below"]',
    );
    expect(belowBefore?.textContent).toBe('Preset tabs');

    await user.click(screen.getByRole('button', { name: 'Other' }));
    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Other' }).ariaCurrent).toBe(
        'true',
      ),
    );
    expect(document.querySelector('[data-slot="view-header-below"]')).toBe(
      belowBefore,
    );

    cleanup();
    const board: ViewInstance = {
      id: 'board-1',
      definitionId: 'overview',
      title: 'Overview',
      scope: 'personal',
      revision: '1',
      config: dashboardConfig(),
    };
    const boardEngine = new ViewEngine({
      resources: [{ definition: overviewDefinition() }],
      store: new MemoryViewStore({ instances: [board] }),
    });
    render(
      <DashboardWorkbench
        engine={boardEngine}
        definitionId="overview"
        instanceId="board-1"
        headerBelow={<div data-slot="board-below">Board tabs</div>}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-header-below"]')?.textContent,
      ).toBe('Board tabs'),
    );
  });

  it('resets the held header when definitionId changes on a mounted DataWorkbench', async () => {
    const productsDef = ordersDefinition({
      id: 'products',
      title: 'Products',
    });
    const productView: ViewInstance = {
      ...mine,
      id: 'products-1',
      definitionId: 'products',
      title: 'All products',
    };
    const store = new MemoryViewStore({ instances: [mine, productView] });
    const baseGet = store.get.bind(store);
    const productGate = deferred<ViewInstance>();
    store.get = (id: string) =>
      id === 'products-1' ? productGate.promise : baseGet(id);
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), productsDef], () =>
        testSource(),
      ),
      store,
    });

    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
        defaultSidebarOpen
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    expect(
      document.querySelector('[data-slot="view-title"]')?.textContent,
    ).toBe('Mine');

    // Switch to another definition whose view is still loading: must NOT hold
    // orders's header while loading products.
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="products"
        instanceId="products-1"
        defaultSidebarOpen
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="opening-skeleton"]'),
      ).not.toBeNull(),
    );
    expect(
      document.querySelector('[data-slot="view-header-block"]'),
    ).toBeNull();
    expect(
      document.querySelector('[data-slot="view-header-skeleton"]'),
    ).not.toBeNull();

    // Once products settles, its own header renders.
    productGate.resolve(productView);
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-title"]')?.textContent,
      ).toBe('All products'),
    );
  });
});

describe('emptyWayOut', () => {
  const tree = (...children: FilterNode[]): FilterTree => ({
    op: 'and',
    children,
  });
  const pending: FilterNode = {
    field: 'status',
    operator: FilterOperator.EQ,
    value: 'PENDING',
  };
  const cn: FilterNode = {
    field: 'warehouse',
    operator: FilterOperator.EQ,
    value: 'CN',
  };
  const record = (filter: FilterTree) =>
    ({ kind: 'record', filter }) as unknown as RecordViewConfig;
  const saved = (filter: FilterTree) =>
    ({ id: 'v', config: record(filter) }) as unknown as ViewInstance;

  it('goes back to a saved view’s conditions when the reader added to them', () => {
    const drifted = conditionsDrifted(
      record(tree(pending, cn)),
      saved(tree(pending)),
    );
    expect(drifted).toBe(true);
    expect(emptyWayOut(drifted, true)).toBe('restore');
  });

  it('keeps a saved view’s own conditions when it is simply empty', () => {
    const drifted = conditionsDrifted(
      record(tree(pending)),
      saved(tree(pending)),
    );
    expect(drifted).toBe(false);
    expect(emptyWayOut(drifted, true)).toBe('edit');
  });

  it('clears the conditions of a view never saved, and asks for one where there are none', () => {
    expect(conditionsDrifted(record(tree(cn)), null)).toBeNull();
    expect(emptyWayOut(null, true)).toBe('clear');
    expect(emptyWayOut(null, false)).toBe('add');
    expect(emptyWayOut(false, false)).toBe('add');
  });
});
