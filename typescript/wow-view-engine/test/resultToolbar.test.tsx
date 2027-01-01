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

import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { FieldDefinition } from '../src/model/index.js';
import type {
  RecordBulkActionContext,
  RecordExportController,
  RecordTableController,
} from '../src/react/index.js';
import type { RecordViewRuntime } from '../src/runtime/index.js';
import type { ExportWindowOptions } from '../src/ui/kit/ExportDialog.js';
import { exportPlan } from '../src/runtime/exportRows.js';
import { MessagesProvider } from '../src/ui/kit/MessagesProvider.js';
import { ResultToolbar } from '../src/ui/workbench/ResultToolbar.js';
import { recordTableController } from './fixtures/ui.js';
import { pagedPaging } from '../src/record/index.js';
import { AggregationFunction, FilterOperator } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

/**
 * The toolbar only hands the runtime to a bulk action, so a sentinel is
 * enough to prove it hands over the same one; the export's ceiling, which
 * the offer reads off it (`useExportOffer`), is read off it here the same
 * way.
 */
const runtime = {
  id: 'r-1',
  limits: { maxExportRows: 10000, maxPageSize: 200 },
  definition: { kind: 'data', record: { paging: 'paged' } },
} as unknown as RecordViewRuntime;

const FIELDS: FieldDefinition[] = [
  { name: 'amount', label: 'Amount', kind: 'number' },
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
];

/**
 * A settled table of three rows, built from the fixture every UI suite
 * shares: what the toolbar reads is the selection and the rows it could be
 * drawn from, so only those are said here.
 */
function tableController(
  overrides: Partial<RecordTableController> = {},
): RecordTableController {
  return recordTableController({
    rows: [
      { key: 'o-1', data: { amount: 1 } },
      { key: 'o-2', data: { amount: 2 } },
      { key: 'o-3', data: { amount: 3 } },
    ],
    paging: pagedPaging({ index: 1, size: 20, total: 3, exact: true }),
    cardSpec: { title: '', fields: [] },
    hasNext: false,
    ...overrides,
  });
}

/**
 * The export as the toolbar sees it: counts, one `run` and what came of it.
 * The controller is `useRecordExport`'s, and it is stubbed here so the window
 * is tested for what it draws rather than for what a fetch does — the hook
 * has its own suite.
 */
function exportController(
  overrides: Partial<RecordExportController> = {},
): RecordExportController {
  return {
    extents: { all: 42 },
    running: null,
    progress: null,
    outcome: null,
    error: null,
    run: () => {},
    cancel: () => {},
    reset: () => {},
    ...overrides,
  };
}

/**
 * The offer as a workbench makes it (`useExportOffer`): the run, the
 * conditions, the name, the columns the table draws and the ceiling.
 */
function exportOffer(
  overrides: Partial<RecordExportController> = {},
  on: RecordViewRuntime = runtime,
): ExportWindowOptions {
  return {
    control: exportController(overrides),
    conditions: [],
    nameFile: () => 'Mine-2026-09-21.csv',
    columns: tableController().columns,
    max: exportPlan(on.limits, on.definition.record).max,
  };
}

describe('ResultToolbar selection side', () => {
  it('shows nothing about a selection there is none of, and no box where it would go', () => {
    const { container } = render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    expect(screen.queryByRole('status')).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'Clear selection' }),
    ).toBeNull();
    // Not even an empty box: the placeholder that used to hold a button's
    // height was 32px of nothing that a narrow bar could give a line of its
    // own to, and the groups on the right are buttons that hold that same
    // height whether or not anything is selected.
    expect(
      container.querySelector('[data-slot="toolbar-selection"]'),
    ).toBeNull();
  });

  /**
   * The three groups on the right are one block, not three siblings of a
   * spacer: a spacer takes a line of its own width when the bar wraps, which
   * is what used to strand the layout switch alone on the first line and
   * push the refresh button down to a third.
   */
  it('keeps the three right-hand groups in one block that ends the bar', () => {
    const { container } = render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    const right = container.querySelector<HTMLElement>(
      '[data-slot="toolbar-arrangement"]',
    )!;
    // **Surviving class assertions**: where this group sits and how it
    // wraps is layout at a call site, which is what `className` is for
    // (`ui/kit/variants.tsx` says so), and jsdom lays nothing out — there is no
    // state here for an element to carry.
    expect(right.className).toContain('fve:ml-auto');
    expect(right.className).toContain('fve:flex-wrap');
    expect(right.className).toContain('fve:justify-end');
    expect(
      [...right.children].map(node => node.getAttribute('aria-label')),
    ).toEqual(['Layout', 'Table settings']);
  });

  /**
   * A bulk action names what it is about to touch, so it is handed the rows
   * and not only their keys — in the order the result is in, which is the
   * order the user is reading, rather than the order they were clicked.
   */
  it('hands a bulk action the selected rows in result order', () => {
    const seen: Omit<RecordBulkActionContext, 'run' | 'busy'>[] = [];
    const table = tableController({
      // Clicked bottom-up; the controller hands them back top-down.
      selection: ['o-3', 'o-1'],
      selectedRows: [
        { key: 'o-1', data: { amount: 1 } },
        { key: 'o-3', data: { amount: 3 } },
      ],
    });

    render(
      <ResultToolbar
        table={table}
        fields={FIELDS}
        runtime={runtime}
        bulkActions={context => {
          seen.push(context);
          return <button type="button">{'Retry these'}</button>;
        }}
      />,
    );

    expect(screen.getByRole('status').textContent).toBe('2 selected');
    expect(screen.getByRole('button', { name: 'Retry these' })).toBeTruthy();
    expect(seen).toHaveLength(1);
    expect(seen[0].rows.map(row => row.key)).toEqual(['o-1', 'o-3']);
    expect(seen[0].keys).toEqual(['o-3', 'o-1']);
    expect(seen[0].runtime).toBe(runtime);
    expect(seen[0].clearSelection).toBe(table.clearSelection);
    expect(seen[0].refresh).toBe(table.refresh);
  });

  it('clears the selection from its own button', async () => {
    const clearSelection = vi.fn();
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({ selection: ['o-1'], clearSelection })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Clear selection' }));
    expect(clearSelection).toHaveBeenCalledTimes(1);
  });
});

describe('ResultToolbar layout switcher', () => {
  it('offers nothing when the definition allows one layout', () => {
    render(
      <ResultToolbar
        table={tableController({ layouts: ['table'] })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    expect(screen.queryByRole('group', { name: 'Layout' })).toBeNull();
    expect(screen.queryByRole('radio', { name: 'Table' })).toBeNull();
  });

  /**
   * Unless the view is saved in a layout the definition has since dropped.
   * `validateRecord` refuses that config, and a switcher that hides itself
   * exactly then leaves the user reading an error with no way to answer it.
   */
  it('stays when the layout in force is one the definition dropped', () => {
    render(
      <ResultToolbar
        table={tableController({ layouts: ['table'], layout: 'card' })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    const group = screen.getByLabelText('Layout');
    expect(
      [...group.querySelectorAll('button')].map(item =>
        item.getAttribute('aria-label'),
      ),
    ).toEqual(['Table']);
    // Nothing is pressed, which is the truth: the layout in force is not one
    // of these.
    expect(group.querySelector('[aria-pressed="true"]')).toBeNull();
  });

  /** Only what the definition allows, in the order the definition wrote. */
  it('offers the allowed layouts in the definition order', () => {
    render(
      <ResultToolbar
        table={tableController({ layouts: ['card', 'table'], layout: 'card' })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    const group = screen.getByLabelText('Layout');
    // Icons with the word in their name (D12): the switch reports its state
    // by which segment is pressed.
    expect(
      [...group.querySelectorAll('button')].map(item =>
        item.getAttribute('aria-label'),
      ),
    ).toEqual(['Cards', 'Table']);
    expect(group.querySelector('button svg')).not.toBeNull();
  });

  it('applies the layout that was picked', async () => {
    const setLayout = vi.fn();
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({ setLayout })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Cards' }));
    expect(setLayout).toHaveBeenCalledWith('card');
  });
});

/**
 * The right of the row is three groups by responsibility: the layout switch,
 * then how the table shows what it has, then how fresh it is. The grouping
 * is the point — four equal buttons in a row say nothing about which of them
 * belong together — so it is asserted rather than left to a screenshot.
 */
describe('ResultToolbar grouping and weight', () => {
  it('groups the controls on the right by what they are for', () => {
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    expect(
      screen
        .getAllByRole('group')
        .map(group => group.getAttribute('aria-label')),
    ).toEqual(['Layout', 'Table settings']);
  });

  /**
   * Every function on the bar is a bordered icon button (D12 Ⅳ): a bare
   * word read as a label rather than as a control. Only the sort keeps its
   * words, because what it says is the sort in force.
   */
  it('draws every function as a bordered button, icons where nothing is reported', () => {
    const { container } = render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    const right = container.querySelector('[data-slot="toolbar-arrangement"]')!;
    // The layout pair is one bordered control of its own; every other
    // function is a bordered button.
    const buttons = [...right.querySelectorAll('button')].filter(
      button => !button.closest('[data-slot="toggle-group"]'),
    );
    expect(buttons.length).toBeGreaterThan(0);
    // A **surviving class assertion**: "bordered rather than filled" is the
    // registry's `outline` variant and nothing about the button's state, so
    // there is nothing to read back but the class it resolves to.
    for (const button of buttons)
      expect(button.className).toContain('fve:border-border');
    // Columns reports nothing, so it is an icon with the word in its name.
    const columns = screen.getByRole('button', { name: 'Columns' });
    expect(columns.textContent).toBe('');
    expect(columns.querySelector('svg')).not.toBeNull();
    // One border around the layout pair, no seam between them: the
    // registry's own joined group, asked for by `spacing={0}` rather than
    // hand-written at the call site.
    const group = right.querySelector<HTMLElement>(
      '[data-slot="toggle-group"]',
    )!;
    expect(group.dataset.spacing).toBe('0');
    for (const item of group.querySelectorAll(
      '[data-slot="toggle-group-item"]',
    ))
      expect(item.getAttribute('data-spacing')).toBe('0');
  });
});

/**
 * A popup opened from the bar is not part of the bar's roving order. Base
 * UI's toolbar hands its composite context to everything under it, the
 * popup included, and a checkbox that took itself for a toolbar item
 * rendered with no `tabindex` at all: no column could be shown or hidden
 * from the keyboard (the 2026-09-25 keyboard walkthrough). The popups are
 * now drawn outside the bar (`DetachedPopover`), with nothing said by hand
 * on any control in them.
 */
describe('ResultToolbar popups keep their own tab stops', () => {
  it('lets the keyboard reach the column checkboxes', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({
          columnFields: ['amount', 'warehouse'],
        })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );
    await user.click(screen.getByRole('button', { name: 'Columns' }));
    const dialog = await screen.findByRole('dialog');
    const boxes = within(dialog).getAllByRole('checkbox');
    expect(boxes.length).toBeGreaterThan(0);
    for (const box of boxes)
      expect(box.getAttribute('tabindex')).toBe(
        box.hasAttribute('aria-disabled') || box.hasAttribute('data-disabled')
          ? '-1'
          : '0',
      );
    // And the Tab key really stops on one, from the search line it opens on.
    const enabled = boxes.find(box => !box.hasAttribute('data-disabled'))!;
    for (let i = 0; i < 10 && document.activeElement !== enabled; i++)
      await user.tab();
    expect(document.activeElement).toBe(enabled);
  });

  /**
   * What Safari's default Tab needs, said on the DOM: it stops on a text
   * field and on whatever carries a `tabindex`, and nothing else — so a
   * pin toggle or a summary select left to the bar's roving order was
   * skipped there even once the checkboxes had been patched. Every enabled
   * control of both popups writes its own `tabindex="0"` now, because none
   * of them is under the bar (the WebKit story the review asked for, proven
   * on the structure Chromium and jsdom share).
   */
  it('gives every control of every popup a tab stop of its own', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({
          columnFields: ['amount', 'warehouse'],
          summaryFields: [],
        })}
        fields={[
          { ...FIELDS[0]!, summary: [AggregationFunction.SUM], sortable: true },
          { ...FIELDS[1]!, sortable: true },
        ]}
        runtime={runtime}
        exporter={exportOffer()}
      />,
    );
    const stops = (dialog: HTMLElement) =>
      [
        ...dialog.querySelectorAll<HTMLElement>(
          'button, [role="checkbox"], [role="combobox"]',
        ),
      ].filter(
        control =>
          !control.hasAttribute('disabled') &&
          !control.hasAttribute('data-disabled') &&
          control.getAttribute('aria-disabled') !== 'true',
      );

    await user.click(screen.getByRole('button', { name: 'Columns' }));
    const columns = await screen.findByRole('dialog', {
      name: 'Column settings',
    });
    const inColumns = stops(columns);
    expect(
      inColumns.some(control => control.getAttribute('aria-pressed') !== null),
    ).toBe(true);
    expect(
      inColumns.some(control => control.getAttribute('role') === 'combobox'),
    ).toBe(true);
    for (const control of inColumns)
      expect(control.getAttribute('tabindex')).toBe('0');
    await user.keyboard('{Escape}');

    await user.click(screen.getByRole('button', { name: /Sort/ }));
    const sort = await screen.findByRole('dialog', { name: 'Sort' });
    const inSort = stops(sort);
    expect(inSort.length).toBeGreaterThan(0);
    for (const control of inSort)
      expect(control.getAttribute('tabindex')).toBe('0');
    await user.keyboard('{Escape}');

    // The export window: its Close, Cancel and Export.
    await user.click(screen.getByRole('button', { name: 'Export' }));
    const exporting = await screen.findByRole('dialog', { name: 'Export' });
    expect(exporting.closest('[role="toolbar"]')).toBeNull();
    const inExport = stops(exporting);
    expect(inExport.length).toBeGreaterThanOrEqual(3);
    for (const control of inExport)
      expect(control.getAttribute('tabindex')).toBe('0');
  });

  it('renders the popups outside the bar, joined to its buttons', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({ columnFields: ['amount', 'warehouse'] })}
        fields={FIELDS}
        runtime={runtime}
      />,
    );
    const button = screen.getByRole('button', { name: 'Columns' });
    expect(button.closest('[role="toolbar"]')).not.toBeNull();
    await user.click(button);
    const dialog = await screen.findByRole('dialog', {
      name: 'Column settings',
    });
    expect(dialog.closest('[role="toolbar"]')).toBeNull();
    expect(button.getAttribute('aria-expanded')).toBe('true');
    await user.keyboard('{Escape}');
    // Closing gives the keyboard back to the button in the bar.
    expect(document.activeElement).toBe(button);
  });
});

describe('ResultToolbar before a row is picked', () => {
  /**
   * The left of the bar is where the bulk actions appear once a row is
   * picked; before that it is empty, since the checkboxes on every row
   * already say how to pick one.
   */
  it('says nothing until a row is picked, then shows the bulk actions', () => {
    const { container, rerender } = render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        bulkActions={() => <button>Export</button>}
      />,
    );
    expect(
      container.querySelector('[data-slot="toolbar-selection"]'),
    ).toBeNull();
    expect(screen.queryByRole('button', { name: 'Export' })).toBeNull();

    rerender(
      <ResultToolbar
        table={tableController({ selection: ['o-1'] })}
        fields={FIELDS}
        runtime={runtime}
        bulkActions={() => <button>Export</button>}
      />,
    );
    expect(screen.getByRole('button', { name: 'Export' })).toBeTruthy();
  });
});

/**
 * The export window (D12 Ⅳ, D14): one bordered icon button at the end of the
 * block, and one dialog behind it that carries the whole journey.
 */
describe('ResultToolbar export', () => {
  it('is not there at all when the surface offers no export', () => {
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
      />,
    );

    expect(screen.queryByRole('button', { name: 'Export' })).toBeNull();
  });

  it('is not there while there is no result to export', () => {
    // A query that failed before anything came back keeps the block — the
    // failure strip is what it holds — and the bar above that used to carry
    // an Export that made an empty file. A control that cannot apply does
    // not exist rather than sitting disabled (P-17, U4).
    render(
      <ResultToolbar
        table={tableController({
          hasResult: false,
          rows: [],
          status: 'error',
          error: { code: 'view.query.failed', severity: 'error', path: [] },
        })}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer()}
      />,
    );

    expect(screen.queryByRole('button', { name: 'Export' })).toBeNull();
    // The rest of the bar is untouched: how the result is drawn is still
    // this view's to set, and the settings are what fix a view that fails.
    expect(screen.getByRole('button', { name: 'Columns' })).toBeDefined();
  });

  it('stays once a result has landed, even if a refresh then failed', () => {
    // The rows a failed refresh could not replace are still on screen and
    // still exportable, so `hasResult` is the question rather than `status`.
    render(
      <ResultToolbar
        table={tableController({
          status: 'error',
          error: { code: 'view.query.failed', severity: 'error', path: [] },
        })}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer()}
      />,
    );

    expect(screen.getByRole('button', { name: 'Export' })).toBeDefined();
  });

  it('opens a window that says what the file will hold', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer()}
      />,
    );

    // No dropdown: the button is the whole of the toolbar's part in it.
    expect(screen.queryByRole('menu')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Export' }));

    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByRole('heading').textContent).toBe('Export');
    // How many, under what, which columns, and what it will be called.
    expect(dialog.textContent).toContain('42 records');
    expect(dialog.textContent).toContain('Conditions: All records');
    expect(dialog.textContent).toContain('1 column: Amount');
    expect(dialog.textContent).toContain('File: Mine-2026-09-21.csv');
    // One choice is not a choice: nothing is picked, so there is no radio.
    expect(within(dialog).queryByRole('radio')).toBeNull();
  });

  it('names the conditions the rows came back under', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={{
          ...exportOffer(),
          conditions: [
            {
              path: ['0'],
              text: 'Warehouse is North',
              unresolved: false,
              field: 'warehouse',
              label: 'Warehouse',
              kind: 'string',
              operator: FilterOperator.EQ,
              value: { kind: 'text', value: 'North' },
            },
          ],
        }}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));

    expect((await screen.findByRole('dialog')).textContent).toContain(
      'Conditions: Warehouse',
    );
  });

  it('offers the picked rows once there are any, and runs that scope', async () => {
    const run = vi.fn();
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({ selection: ['o-1', 'o-2'] })}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({ extents: { selected: 2, all: 42 }, run })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');

    expect(
      within(dialog)
        .getAllByRole('radio')
        .map(radio => radio.getAttribute('aria-checked')),
    ).toEqual(['true', 'false']);
    expect(dialog.textContent).toContain('Selected (2)');
    expect(dialog.textContent).toContain(
      'All (42, under the current conditions)',
    );
    // The picked rows are the default: they are the narrower answer, and the
    // one somebody just took the trouble to make.
    expect(dialog.textContent).toContain('2 records');

    await user.click(within(dialog).getByRole('button', { name: 'Export' }));
    // The run is started under the name the window has already promised,
    // rather than one worked out when the rows are in hand (D14).
    expect(run).toHaveBeenCalledWith('selected', 'Mine-2026-09-21.csv');
  });

  it('runs whichever scope was picked instead', async () => {
    const run = vi.fn();
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController({ selection: ['o-1', 'o-2'] })}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({ extents: { selected: 2, all: 42 }, run })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(
      within(dialog).getByRole('radio', {
        name: 'All (42, under the current conditions)',
      }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Export' }));

    expect(run).toHaveBeenCalledWith('all', 'Mine-2026-09-21.csv');
  });

  it('says only that the conditions are in force when nobody reports a total', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({ extents: { all: null } })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));

    expect((await screen.findByRole('dialog')).textContent).toContain(
      'Whatever the current conditions match',
    );
  });

  it('puts the ceiling before the button rather than after the download', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({ extents: { all: 42000 } })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));

    // Pressing Export is the consent, so what is consented to is on screen —
    // this replaces the separate question the menu used to ask first.
    expect((await screen.findByRole('dialog')).textContent).toContain(
      'That is more than the 10,000 one export carries; the file will hold the first 10,000.',
    );
  });

  /**
   * The source's paging window is a ceiling of its own: a page past it is
   * refused, so the export stops there, and the window says so before the
   * button rather than naming a limit the file will never reach.
   */
  it('puts the paging window as the ceiling where it is the lower one', async () => {
    const user = userEvent.setup();
    const windowed = {
      ...runtime,
      limits: { maxExportRows: 50000, maxPageSize: 300 },
      definition: {
        kind: 'data',
        record: { paging: 'paged', maxWindow: 10000 },
      },
    } as unknown as RecordViewRuntime;
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={windowed}
        exporter={exportOffer({ extents: { all: 42000 } }, windowed)}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));

    // 33 whole pages of 300 fit inside 10 000; the 34th would reach 10 200.
    expect((await screen.findByRole('dialog')).textContent).toContain(
      'That is more than the 9,900 one export carries; the file will hold the first 9,900.',
    );
  });

  it('shows how far a long export has got, and the way to stop it', async () => {
    const cancel = vi.fn();
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({
          running: 'all',
          progress: { extent: 'all', fetched: 200, total: 900 },
          cancel,
        })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');

    const bar = within(dialog).getByRole('progressbar', { name: 'Exporting' });
    expect(bar.getAttribute('aria-valuenow')).toBe('200');
    expect(bar.getAttribute('aria-valuemax')).toBe('900');
    expect(within(dialog).getByRole('status').textContent).toBe(
      '200 of 900 fetched',
    );

    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    expect(cancel).toHaveBeenCalledTimes(1);
  });

  it('runs the bar indeterminate while no total is known', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({
          running: 'all',
          progress: { extent: 'all', fetched: 200 },
        })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');

    // A bar that filled against a number nobody has would invent the number.
    expect(
      within(dialog)
        .getByRole('progressbar', { name: 'Exporting' })
        .getAttribute('aria-valuenow'),
    ).toBeNull();
    expect(within(dialog).getByRole('status').textContent).toBe('200 fetched');
  });

  it('reports what the file holds, and what the ceiling left out', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({
          outcome: { extent: 'all', rows: 10000, capped: true, total: 42000 },
        })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');

    expect(dialog.textContent).toContain('10,000 records exported');
    expect(dialog.textContent).toContain('File: Mine-2026-09-21.csv');
    expect(dialog.textContent).toContain(
      'The file holds the first 10,000 of the 42,000 records that match.',
    );
    // By slot rather than by name: the vendored dialog draws its own ✕ with
    // the same word in it, and both do close the window.
    expect(
      dialog.querySelector('[data-slot="export-close"]')?.textContent,
    ).toBe('Close');
  });

  it('offers the failure and a way to try it again', async () => {
    const run = vi.fn();
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer({
          error: {
            code: 'export.failed',
            path: [],
            params: { reason: 'gateway down' },
            severity: 'error',
          },
          run,
        })}
      />,
    );

    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');

    expect(dialog.textContent).toContain('The export failed. gateway down');
    await user.click(within(dialog).getByRole('button', { name: 'Try again' }));
    // A retry is this journey continuing, so it carries the same name.
    expect(run).toHaveBeenCalledWith('all', 'Mine-2026-09-21.csv');
  });
});

/**
 * The bar is a toolbar in the ARIA sense — Base UI's `Toolbar`, not a row of
 * buttons that looks like one: one tab stop for the whole bar, the arrows
 * moving between the controls inside it.
 */
describe('ResultToolbar keyboard', () => {
  it('is one tab stop with the arrows inside it', async () => {
    const user = userEvent.setup();
    render(
      <ResultToolbar
        table={tableController()}
        fields={FIELDS}
        runtime={runtime}
        exporter={exportOffer()}
      />,
    );

    const bar = screen.getByRole('toolbar', { name: 'Result toolbar' });
    expect(bar.getAttribute('aria-orientation')).toBe('horizontal');

    // Exactly one of the controls is reachable by Tab; the rest are not,
    // which is what "one stop" means.
    const controls = [...bar.querySelectorAll('button')];
    expect(controls.length).toBeGreaterThan(3);
    expect(controls.filter(button => button.tabIndex === 0)).toHaveLength(1);

    await user.tab();
    expect(document.activeElement).toBe(controls[0]);
    // The layout switch is Base UI's own `ToggleGroup`, which joins the
    // bar's order rather than opening a second one, so the arrows walk
    // straight out of it and on to the next function along.
    for (let at = 1; at < controls.length; at += 1) {
      await user.keyboard('{ArrowRight}');
      expect(document.activeElement).toBe(controls[at]);
    }
  });

  /** The bar's name is the catalogue's, like every other word on it. */
  it('takes its name from the catalogue in force', () => {
    render(
      <MessagesProvider messages={{ 'label.toolbar.title': 'Row tools' }}>
        <ResultToolbar
          table={tableController()}
          fields={FIELDS}
          runtime={runtime}
        />
      </MessagesProvider>,
    );

    expect(screen.getByRole('toolbar', { name: 'Row tools' })).toBeDefined();
  });
});
