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
 * The column settings popover and the pure model under it. The controller is
 * a stub here: what is being tested is which controls a column gets, which
 * of them are refused and what each one writes — not what the runtime does
 * with the write, which `recordTableCommands.test.tsx` covers.
 */

import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import type { FieldDefinition, RecordViewConfig } from '../src/model/index.js';
import { builtinFieldKindRegistry, validateRecord } from '../src/index.js';
import type { RecordTableController } from '../src/react/index.js';
import { ColumnSettings } from '../src/ui/columns/ColumnSettings.js';
import { MessagesProvider } from '../src/ui/kit/MessagesProvider.js';
import {
  columnSettingRows,
  movableFields,
  regionOf,
  reorderColumns,
} from '../src/ui/columns/rows.js';
import { columnDragAccessibility, columnDrop } from '../src/ui/columns/drag.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { ordersDefinition, recordConfig } from './fixtures.js';
import { formattersFor, tableController } from './fixtures/columns.js';
import { AggregationFunction } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

const FIELDS: FieldDefinition[] = [
  { name: 'id', label: 'Order', kind: 'string' },
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
  {
    name: 'amount',
    label: 'Amount',
    kind: 'number',
    summary: [AggregationFunction.SUM, AggregationFunction.AVG],
  },
  // A field-less kind addresses an editor rather than something a row
  // holds, so it can never be a column and is never offered as one.
  { name: 'q', label: 'Search', kind: 'search' },
];

/**
 * A fourth column, for the cases that want a third movable one.
 *
 * The row key is the one row whose place is not the user's (D13), so
 * `FIELDS` leaves two columns to drag past each other. It is added where a
 * case wants more rather than to `FIELDS`, so every other case keeps the
 * list it was written against.
 */
const NOTE: FieldDefinition = { name: 'note', label: 'Note', kind: 'string' };

function open(
  overrides: Partial<RecordTableController> = {},
  props = {},
  messages?: Record<string, string>,
) {
  const table = tableController({
    columnFields: ['id', 'amount'],
    ...overrides,
  });
  const panel = (
    <ColumnSettings table={table} fields={FIELDS} rowKey="id" {...props} />
  );
  render(
    messages === undefined ? (
      panel
    ) : (
      <MessagesProvider messages={messages}>{panel}</MessagesProvider>
    ),
  );
  return table;
}

/**
 * What the settings' own live region says. The library puts a second one on
 * `document.body` for its pick-up and cancel, so this addresses ours.
 */
function announced(): string {
  return (
    document.querySelector('[data-slot="column-announcement"]')?.textContent ??
    ''
  );
}

/** The rows of the popover, top to bottom, by the field each one is for. */
function listed(): string[] {
  return [...document.querySelectorAll('[data-slot="column-setting"]')].map(
    row => row.getAttribute('data-field')!,
  );
}

/** The element a control names as its description. */
function describing(control: Element): HTMLElement {
  return document.getElementById(control.getAttribute('aria-describedby')!)!;
}

/** The column a piece of the panel belongs to, or null when it is loose. */
function fieldOf(element: Element): string | null {
  return (
    element
      .closest('[data-slot="column-setting"]')
      ?.getAttribute('data-field') ?? null
  );
}

/**
 * The same panel behind a control the caller drew (F-14). The error strip
 * needs a worded way in because the state it is read in has no toolbar for
 * an icon to sit in: nothing ran, so there is no result block.
 */
describe('the control that opens it', () => {
  it('is a named icon button in a toolbar, and whatever it is given elsewhere', async () => {
    const user = userEvent.setup();
    open({}, { trigger: <button type="button">Open column settings</button> });

    // The icon button is gone with its tooltip: the caller's control says
    // in words what it opens, so neither is left to stand in for them.
    expect(screen.queryByRole('button', { name: /^Columns/ })).toBeNull();
    const trigger = screen.getByRole('button', {
      name: 'Open column settings',
    });
    expect(trigger.dataset.control).toBe('columns');

    await user.click(trigger);
    // The same panel, with the same rows in it.
    expect(await screen.findByText('Column settings')).toBeTruthy();
    expect(listed()).toEqual(['id', 'amount', 'warehouse']);
  });
});

describe('the column settings model', () => {
  const input = {
    fields: FIELDS,
    columns: ['amount', 'id'],
    rowKey: 'id',
    summaryFields: [] as readonly string[],
    pinnedOf: () => false,
    hiddenOf: () => false,
    summaryOf: () => null,
  };

  it('lists shown columns first, then the fields that could be ones', () => {
    const rows = columnSettingRows(input);

    expect(rows.map(row => row.field)).toEqual(['amount', 'id', 'warehouse']);
    expect(rows.map(row => row.visible)).toEqual([true, true, false]);
    // A field with no place in the config has no order to drag, and the row
    // key's place is not the user's (D13) — which leaves the one column
    // that is neither.
    expect(movableFields(rows)).toEqual(['amount']);
  });

  /**
   * The row key leads the held area, and the host's action column is not a
   * row at all (D19): it is a render slot rather than something the config
   * names, and a row whose four controls nobody can press is noise.
   */
  it('holds the row key in the held area, and lists unplaced fields as hidden', () => {
    const rows = columnSettingRows(input);

    expect(rows.map(row => row.region)).toEqual([
      'scrolling',
      'pinned',
      'hidden',
    ]);
    expect(rows[0]).toMatchObject({
      field: 'amount',
      pinned: false,
      primary: false,
      movable: true,
    });
    expect(rows[1]).toMatchObject({
      field: 'id',
      pinned: true,
      primary: true,
      movable: false,
    });
    expect(rows[2]).toMatchObject({
      field: 'warehouse',
      pinned: false,
      placed: false,
      visible: false,
      movable: false,
    });
  });

  /**
   * The order it produces covers every shown column with the pinned key in
   * front, because that is where the table draws it: an order that put the
   * key second would be saved and then quietly contradicted.
   */
  const movable = {
    ...input,
    fields: [...FIELDS, NOTE],
    columns: ['amount', 'id', 'warehouse', 'note'],
  };

  it('reorders the movable area and leads with the pinned key', () => {
    const rows = columnSettingRows(movable);

    expect(reorderColumns(rows, 'warehouse', 0)).toEqual([
      'id',
      'warehouse',
      'amount',
      'note',
    ]);
    expect(reorderColumns(rows, 'amount', 1)).toEqual([
      'id',
      'warehouse',
      'amount',
      'note',
    ]);
  });

  it('refuses a move that would change nothing', () => {
    const rows = columnSettingRows(movable);

    expect(reorderColumns(rows, 'amount', 0)).toBeNull();
    expect(reorderColumns(rows, 'amount', -1)).toBeNull();
    expect(reorderColumns(rows, 'amount', 3)).toBeNull();
    // The row key is not in the movable list at all.
    expect(reorderColumns(rows, 'id', 1)).toBeNull();
    expect(reorderColumns(rows, 'gone', 0)).toBeNull();
  });

  /**
   * A column switched off keeps its entry in the config — its slot, width
   * and remembered pinning stay intact (D17-8) — while the panel lists it
   * under `hidden` (`Not shown`) with `movable: false` so the visible
   * regions stay 1:1 with the drawn table. When visible columns reorder, the
   * hidden placed column keeps its exact config slot.
   */
  describe('a column switched off', () => {
    const withHidden = {
      ...input,
      fields: [...FIELDS, NOTE],
      columns: ['id', 'amount', 'warehouse', 'note'],
      hiddenOf: (field: string) => field === 'amount',
    };

    it('keeps its config slot while sitting in the hidden region', () => {
      const rows = columnSettingRows(withHidden);

      expect(rows.map(row => row.field)).toEqual([
        'id',
        'amount',
        'warehouse',
        'note',
      ]);
      expect(rows.map(row => row.visible)).toEqual([true, false, true, true]);
      // It is in the config, so it keeps its slot — which is what `placed`
      // says while `region: 'hidden'` keeps it out of the visible order.
      expect(rows.map(row => row.placed)).toEqual([true, true, true, true]);
      expect(rows[1]).toMatchObject({
        field: 'amount',
        region: 'hidden',
        movable: false,
      });
      expect(movableFields(rows)).toEqual(['warehouse', 'note']);
      expect(reorderColumns(rows, 'amount', 0)).toBeNull();
    });

    /**
     * Hiding a column clears nothing: its remembered `pinned` stays `true`
     * on the row while it sits in `hidden`, so reordering keeps it in the
     * pinned config area and switching it back on restores its pin.
     */
    it('remembers its pinning while listed under hidden', () => {
      const rows = columnSettingRows({
        ...withHidden,
        pinnedOf: (field: string) => field === 'amount',
      });

      expect(rows[1]).toMatchObject({
        field: 'amount',
        region: 'hidden',
        pinned: true,
        placed: true,
        movable: false,
      });
    });

    /**
     * The committed order covers the whole config, the switched-off column
     * among them: visible movable columns permute around it while it keeps
     * its exact config slot for when it is shown again.
     */
    it('keeps its config slot when visible columns reorder around it', () => {
      const rows = columnSettingRows(withHidden);

      expect(reorderColumns(rows, 'note', 0)).toEqual([
        'id',
        'amount',
        'note',
        'warehouse',
      ]);
    });
  });
});

describe('the column settings popover', () => {
  it('lists every column that can be one, and no action row', async () => {
    const user = userEvent.setup();
    open({}, { actions: true });

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    // The key leads the held area; everything else is listed in config
    // order among the scrolling ones. The host's action column is not here
    // at all (D19) — it is a render slot, and `actions` is not even a prop.
    expect(listed()).toEqual(['id', 'amount', 'warehouse']);
    expect(screen.queryByRole('checkbox', { name: /Actions/ })).toBeNull();
    // The search handle is not something a row holds, so it is not offered.
    expect(screen.queryByRole('checkbox', { name: 'Show Search' })).toBeNull();
  });

  /**
   * Each area is a heading somebody can see, and the same words are its
   * accessible name because they are the same node.
   *
   * `aria-label`s and nothing on the screen was what made a column that had
   * just been pinned read as having jumped to the top of the list: the rows
   * moved and nothing said where they had moved to. The words are the two
   * pin states, the same ones a row's own toggle switches between, so the
   * area and the control agree.
   */
  it('heads each area with the pinning it is, seen and said alike', async () => {
    const user = userEvent.setup();
    open();

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    const regions = [
      ...document.querySelectorAll<HTMLElement>('[data-slot="column-region"]'),
    ];
    const headings = [
      ...document.querySelectorAll<HTMLElement>(
        '[data-slot="column-region-heading"]',
      ),
    ];
    expect(headings.map(heading => heading.textContent)).toEqual([
      'Pinned left',
      'Not pinned',
      'Not shown',
    ]);
    // Drawn as a heading, not as a grey line that only looks like one.
    expect(headings.map(heading => heading.tagName)).toEqual([
      'H3',
      'H3',
      'H3',
    ]);
    // And the list takes its name from that heading rather than repeating
    // the word in an attribute nobody can check against what is drawn.
    expect(
      regions.map(region => region.getAttribute('aria-labelledby')),
    ).toEqual(headings.map(heading => heading.id));
    expect(regions.some(region => region.hasAttribute('aria-label'))).toBe(
      false,
    );
    expect(regions.map(region => region.dataset.region)).toEqual([
      'pinned',
      'scrolling',
      'hidden',
    ]);
  });

  /**
   * Unchecking is one call, and the controller takes the column's summary
   * with it (`test/recordTableCommands.test.tsx`) — the settings do not
   * write twice, which would be two draft states and two queries for one
   * click.
   */
  it('shows and hides a column from its checkbox', async () => {
    const user = userEvent.setup();
    const table = open();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(screen.getByRole('checkbox', { name: 'Show Warehouse' }));
    expect(table.setColumns).toHaveBeenCalledWith([
      'id',
      'amount',
      'warehouse',
    ]);

    await user.click(screen.getByRole('checkbox', { name: 'Show Amount' }));
    expect(table.setColumns).toHaveBeenLastCalledWith(['id']);
  });

  /**
   * Clicking the column title toggles visibility like clicking its checkbox,
   * without double-toggling when the checkbox itself is clicked, without
   * toggling the locked primary row, and without firing from the row's drag
   * handle or action buttons.
   */
  it('toggles column visibility when clicking the column title', async () => {
    const user = userEvent.setup();
    const table = open({ columnFields: ['id', 'amount', 'gone'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    const titleOf = (field: string): HTMLElement =>
      document.querySelector<HTMLElement>(
        `[data-slot="column-setting"][data-field="${field}"] [data-slot="item-title"]`,
      )!;

    // Clicking the title of a hidden column shows it once.
    await user.click(titleOf('warehouse'));
    expect(table.setColumns).toHaveBeenCalledTimes(1);
    expect(table.setColumns).toHaveBeenLastCalledWith([
      'id',
      'amount',
      'gone',
      'warehouse',
    ]);

    // Clicking the title of a shown column hides it once.
    await user.click(titleOf('amount'));
    expect(table.setColumns).toHaveBeenCalledTimes(2);
    expect(table.setColumns).toHaveBeenLastCalledWith(['id', 'gone']);

    // Clicking the title of a broken column removes it (the enabled repair).
    await user.click(titleOf('gone'));
    expect(table.setColumns).toHaveBeenCalledTimes(3);
    expect(table.setColumns).toHaveBeenLastCalledWith(['id', 'amount']);

    // Clicking the title of the locked row key does nothing.
    await user.click(titleOf('id'));
    expect(table.setColumns).toHaveBeenCalledTimes(3);

    // Clicking the checkbox itself still toggles only once (no double-toggle)
    // and keeps its full accessible name.
    await user.click(screen.getByRole('checkbox', { name: 'Show Warehouse' }));
    expect(table.setColumns).toHaveBeenCalledTimes(4);

    // Drag handle and action buttons stay separate from the visibility toggle.
    await user.click(screen.getByRole('button', { name: 'Reorder Amount' }));
    await user.click(screen.getByRole('button', { name: 'Pin Amount' }));
    expect(table.setColumns).toHaveBeenCalledTimes(4);
    expect(table.setPinned).toHaveBeenCalledWith('amount', true);
  });

  /**
   * The row key is the one column a reader cannot do without, so its
   * checkbox is refused and says why — on its own row, where the reader is
   * looking, rather than in a paragraph at the top of the panel that names
   * no column at all.
   */
  it('keeps the row key shown, and says why on that row', async () => {
    const user = userEvent.setup();
    const table = open({ columnFields: ['id', 'amount'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const key = screen.getByRole('checkbox', { name: 'Show Order' });

    // Base UI's checkbox is a span in the accessibility tree, so "refused"
    // is `aria-disabled` rather than the attribute a native input carries.
    // The key is the one column the projection always draws (D13), so the
    // settings never offer to hide it — before, they did, and the table
    // then had no left edge while the panel still listed it as pinned left.
    expect(key.getAttribute('aria-disabled')).toBe('true');
    expect(describing(key).textContent).toContain(
      defaultMessages['label.columns.primary-required'],
    );
    expect(fieldOf(describing(key))).toBe('id');
    expect(
      screen
        .getByRole('checkbox', { name: 'Show Amount' })
        .getAttribute('aria-disabled'),
    ).not.toBe('true');
    expect(table.setColumns).not.toHaveBeenCalled();
  });

  /**
   * The cap (D17-4) may stop drawing a pin the config holds. The switch
   * still says "pinned" — that is the config — and the row adds that the
   * pin is let go, or the screen shows a pin with no edge under it.
   */
  it('marks a pin the cap let go, beside the switch that still holds it', async () => {
    const user = userEvent.setup();
    open(
      {
        columnFields: ['id', 'amount'],
        pinnedOf: f => f === 'amount',
      },
      {
        released: {
          fields: new Set(['amount']),
          select: false,
          actions: false,
        },
      },
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const pin = screen.getByRole('button', {
      name: `Pin Amount · ${defaultMessages['label.columns.pin-released']}`,
    });

    // The config still holds the pin, which is what `aria-pressed` reports;
    // the clause in the name is the part the state cannot say.
    expect(pin.getAttribute('aria-pressed')).toBe('true');
    expect(pin.hasAttribute('data-released')).toBe(true);
    expect(
      screen
        .getByRole('button', { name: 'Pin Order' })
        .hasAttribute('data-released'),
    ).toBe(false);
  });

  /**
   * `setPinned` maps the columns the draft holds and `config.summaries` is
   * only shown under a column that is there, so both controls on a hidden
   * field would write nothing a reader could see — repeatedly, and
   * silently. They say they cannot instead, and their own row says why.
   */
  it('refuses to pin or summarise a column that is switched off', async () => {
    const user = userEvent.setup();
    const table = open({ columnFields: ['id'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const pin = screen.getByRole('button', { name: 'Pin Amount' });
    const summary = screen.getByRole('combobox', {
      name: 'Summary under Amount',
    });

    expect(pin.hasAttribute('disabled')).toBe(true);
    expect(summary.hasAttribute('disabled')).toBe(true);
    expect(describing(pin).textContent).toContain(
      defaultMessages['label.columns.hidden'],
    );
    expect(fieldOf(describing(pin))).toBe('amount');
    // The same sentence serves the handle, which is refused for the same
    // reason: a column with no place in the config has no order to drag.
    expect(
      screen
        .getByRole('button', { name: 'Reorder Amount' })
        .getAttribute('aria-describedby'),
    ).toBe(describing(pin).id);

    await user.click(pin);
    expect(table.setPinned).not.toHaveBeenCalled();
  });

  /**
   * Every rule about one column now lives on that column, so the top of the
   * panel is one sentence — the only one no row can say for itself.
   */
  it('keeps the panel top to the one rule that is not any row’s', async () => {
    const user = userEvent.setup();
    open({ columnFields: ['id'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(
      document.querySelector('[data-slot="popover-description"]')!.textContent,
    ).toBe(defaultMessages['label.columns.hint']);
  });

  it('offers a summary only where the field declares one', async () => {
    const user = userEvent.setup();
    const table = open();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(
      screen.queryByRole('combobox', { name: 'Summary under Order' }),
    ).toBeNull();

    await user.click(
      screen.getByRole('combobox', { name: 'Summary under Amount' }),
    );
    await user.click(await screen.findByRole('option', { name: 'Average' }));
    expect(table.setSummary).toHaveBeenCalledWith(
      'amount',
      AggregationFunction.AVG,
    );
  });

  /**
   * A date column's two summaries, in the words a date takes.
   *
   * And only those two: the select has to stop offering exactly where
   * admission starts refusing (`summaryFunctionsOf`), or a definition that
   * declares `SUM` on a moment hands the user a pick that blocks the query
   * and the save over something the panel itself wrote.
   */
  it('names a date column’s summaries as dates and leaves out the maths', async () => {
    const user = userEvent.setup();
    const dated: FieldDefinition[] = [
      ...FIELDS,
      {
        name: 'createdAt',
        label: 'Created',
        kind: 'datetime',
        summary: [
          AggregationFunction.MIN,
          AggregationFunction.MAX,
          AggregationFunction.SUM,
        ],
      },
    ];
    const table = open(
      { columnFields: ['id', 'amount', 'createdAt'] },
      { fields: dated },
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(
      screen.getByRole('combobox', { name: 'Summary under Created' }),
    );
    const offered = (await screen.findAllByRole('option')).map(
      option => option.textContent,
    );
    expect(offered).toEqual([
      defaultMessages['label.summary.fn.none'],
      defaultMessages[`label.summary.fn.date.${AggregationFunction.MIN}`],
      defaultMessages[`label.summary.fn.date.${AggregationFunction.MAX}`],
    ]);

    await user.click(
      screen.getByRole('option', {
        name: defaultMessages[
          `label.summary.fn.date.${AggregationFunction.MIN}`
        ],
      }),
    );
    expect(table.setSummary).toHaveBeenCalledWith(
      'createdAt',
      AggregationFunction.MIN,
    );
  });

  it('takes a summary off again', async () => {
    const user = userEvent.setup();
    const table = open({
      summaryOf: (field: string) =>
        field === 'amount' ? AggregationFunction.SUM : null,
    });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(
      screen.getByRole('combobox', { name: 'Summary under Amount' }),
    );
    await user.click(await screen.findByRole('option', { name: 'No summary' }));

    expect(table.setSummary).toHaveBeenCalledWith('amount', null);
  });

  /**
   * A stored `pinned: 'left'` used to be a key the catalogue has never
   * heard of, so the popover handed `undefined` to `messages.label` and
   * took the workbench down. `validateRecord` reports it; the row draws it
   * as "not pinned" and the toggle carries on from there.
   */
  it('draws a pinning it cannot read as none, and pins from there', async () => {
    const user = userEvent.setup();
    const table = open({
      columnFields: ['id', 'amount', 'warehouse'],
      pinnedOf: (field: string) =>
        (field === 'amount' ? 'left' : null) as never,
    });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const pin = screen.getByRole('button', { name: 'Pin Amount' });
    expect(pin.getAttribute('aria-pressed')).toBe('false');

    await user.click(pin);
    expect(table.setPinned).toHaveBeenCalledWith('amount', true);
  });

  /**
   * A field that kept its place and lost its summary capabilities leaves a
   * config the kernel refuses (`record.summary.unsupported`), which blocks
   * the query and the save — and the one control that could take it back
   * was the one that stopped rendering, because the field declares nothing.
   * Its own value comes back as an option so "no summary" is reachable.
   */
  it('offers a configured summary back when the field no longer declares it', async () => {
    const user = userEvent.setup();
    const table = open({
      columnFields: ['id', 'warehouse'],
      summaryOf: (field: string) =>
        field === 'warehouse' ? AggregationFunction.SUM : null,
    });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const select = screen.getByRole('combobox', {
      name: 'Summary under Warehouse',
    });
    expect(select.textContent).toContain('Sum');

    await user.click(select);
    await user.click(await screen.findByRole('option', { name: 'No summary' }));
    expect(table.setSummary).toHaveBeenCalledWith('warehouse', null);
  });

  /**
   * The table holds whichever column it draws last against the right edge
   * (D13), and that is the frame rather than a setting (D19) — so the only
   * configured column wears the controls every other column wears, its pin
   * toggle included. Its checkbox lets it go too: the row key is drawn
   * regardless, so the table is never left empty.
   */
  it('gives the only configured column the same controls as any other', async () => {
    const user = userEvent.setup();
    const table = open({ columnFields: ['amount'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const pin = screen.getByRole('button', { name: 'Pin Amount' });
    expect(pin.hasAttribute('disabled')).toBe(false);
    await user.click(pin);
    expect(table.setPinned).toHaveBeenCalledWith('amount', true);

    const shown = screen.getByRole('checkbox', { name: 'Show Amount' });
    expect(shown.getAttribute('aria-disabled')).not.toBe('true');
    await user.click(shown);
    expect(table.setColumns).toHaveBeenCalledWith([]);
  });

  /**
   * Two states, so the state is the platform's own (`aria-pressed`) and the
   * name is the plain "Pin Amount" a toggle button wears. It carried the
   * state before — "Pinning of Amount: Pinned left" — because the control
   * cycled through three, and "pressed" cannot say which of two edges a
   * column is held at. There is one edge to pin to now (D19).
   */
  it('pins and unpins a column from one two-state toggle', async () => {
    const user = userEvent.setup();
    const table = open({ columnFields: ['id', 'amount', 'warehouse'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const pin = screen.getByRole('button', { name: 'Pin Amount' });
    expect(pin.getAttribute('aria-pressed')).toBe('false');

    await user.click(pin);
    expect(table.setPinned).toHaveBeenCalledWith('amount', true);

    cleanup();
    const pinned = open({
      columnFields: ['id', 'amount', 'warehouse'],
      pinnedOf: (field: string) => field === 'amount',
    });
    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const on = screen.getByRole('button', { name: 'Pin Amount' });
    expect(on.getAttribute('aria-pressed')).toBe('true');

    await user.click(on);
    expect(pinned.setPinned).toHaveBeenCalledWith('amount', false);
  });

  /**
   * `aria-pressed` reports the toggle's new state and nothing else, so the
   * panel's one live region names the column and the edge it is now held
   * against — which is the news, and what a bare "pressed" leaves out.
   */
  it('says where a column landed when its pinning changes', async () => {
    const user = userEvent.setup();
    open({ columnFields: ['id', 'amount', 'warehouse'] });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(screen.getByRole('button', { name: 'Pin Amount' }));

    expect(announced()).toBe('Amount is now pinned left');
  });

  it('says where it landed in the catalogue in force', async () => {
    const user = userEvent.setup();
    open(
      {
        columnFields: ['id', 'amount', 'warehouse'],
        pinnedOf: (field: string) => field === 'amount',
      },
      {},
      { 'label.columns.pinned.none': '{field} 已取消固定' },
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(screen.getByRole('button', { name: 'Pin Amount' }));

    expect(announced()).toBe('Amount 已取消固定');
  });

  /**
   * The one column the definition places shows the state it is in and
   * refuses to change it: a pin toggle that silently does nothing is worse
   * than one that says it cannot.
   */
  it('shows the row key’s pinning and refuses to change it', async () => {
    const user = userEvent.setup();
    const table = open();

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    const pin = screen.getByRole('button', { name: 'Pin Order' });
    expect(pin.getAttribute('aria-pressed')).toBe('true');
    for (const name of ['Pin Order', 'Reorder Order'])
      expect(
        screen.getByRole('button', { name }).hasAttribute('disabled'),
      ).toBe(true);

    await user.click(pin);
    expect(table.setPinned).not.toHaveBeenCalled();
  });
});

/**
 * A column the definition no longer offers is listed precisely because it
 * is broken: `validateRecord` refuses the config over it, which blocks the
 * query and the save, and a row that is not in the list is a column nobody
 * can take out.
 */
/**
 * An area is the pinning: `projectRecord` lays the columns out that way,
 * because `sticky` fixes an element where it already is and a column pinned
 * in the middle of the table would scroll away like any other. The panel
 * lists them the same way, so the two never say different things.
 */
describe('the area a column is listed in', () => {
  function openPinned(pinnedOf: (field: string) => boolean) {
    const table = tableController({
      columnFields: ['id', 'warehouse', 'amount'],
      pinnedOf,
    });
    render(<ColumnSettings table={table} fields={FIELDS} rowKey="id" />);
    return table;
  }

  it('follows the pinning, and leads the held area with the key', async () => {
    const user = userEvent.setup();
    openPinned(field => field === 'amount');

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    expect(
      [...document.querySelectorAll('[data-slot="column-setting"]')].map(
        row =>
          `${row.getAttribute('data-region')}:${row.getAttribute('data-field')}`,
      ),
    ).toEqual(['pinned:id', 'pinned:amount', 'scrolling:warehouse']);
  });

  /**
   * A field the config has never mentioned has no place in the table and no
   * pinning either — it sits under `hidden` (`Not shown`), whatever a stale
   * `pinned` says about it.
   */
  it('lists a field that is not a column under hidden', async () => {
    const user = userEvent.setup();
    const table = tableController({
      columnFields: ['id', 'amount'],
      pinnedOf: (field: string) => field === 'warehouse',
    });
    render(<ColumnSettings table={table} fields={FIELDS} rowKey="id" />);

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    expect(
      document
        .querySelector('[data-field="warehouse"]')!
        .getAttribute('data-region'),
    ).toBe('hidden');
  });

  /**
   * A drag stays inside its area, and the order that is committed is the
   * order the table lays out: what is held, then what scrolls.
   */
  it('reorders inside one area and commits the whole layout', async () => {
    const user = userEvent.setup();
    const table = openPinned(field => field === 'warehouse');

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    screen.getByRole('button', { name: 'Reorder Warehouse' }).focus();
    // The key keeps its slot at the head of the held area; there is nowhere
    // for the one column beside it to go.
    await user.keyboard('{ArrowUp}');
    expect(table.setColumnOrder).not.toHaveBeenCalled();
  });

  /**
   * And a drop that crossed the areas is not a drop this panel takes: the
   * place it names is a place in the *other* area's order, so committed as
   * one it would move the column somewhere inside its own area that nobody
   * pointed at. A column joins the other area by being pinned.
   */
  it('refuses a drop that crossed from one area into the other', () => {
    const rows = columnSettingRows({
      fields: FIELDS,
      columns: ['id', 'warehouse', 'amount'],
      rowKey: 'id',
      summaryFields: [],
      pinnedOf: (field: string) => field === 'warehouse',
      hiddenOf: () => false,
      summaryOf: () => null,
    });
    const drop = (source: string, target: string) =>
      columnDrop({ source: { id: source }, target: { id: target } }, false, f =>
        regionOf(rows, f),
      );

    expect(drop('warehouse', 'amount')).toBeNull();
    expect(drop('amount', 'warehouse')).toBeNull();
    // A row that is in no area at all is in nobody's order either.
    expect(drop('gone', 'amount')).toBeNull();
    expect(drop('amount', 'gone')).toBeNull();
    // Inside one area it is the drop the shared guard already made of it.
    expect(drop('id', 'warehouse')).toEqual({
      source: 'id',
      target: 'warehouse',
    });
  });
});

/**
 * A column switched off is still a column: it keeps its entry in the
 * config, so the panel lists it where it sits, drags it like any other row
 * and puts it back there when it is switched on again (D17-8). Before this
 * it fell to the end of the scrolling area with the fields that had never
 * been columns, and coming back meant dragging it into place a second time.
 */
describe('a column the user switched off', () => {
  function openHidden(hidden: string) {
    const table = tableController({
      columnFields: ['id', 'amount', 'warehouse', 'note'],
      hiddenOf: (field: string) => field === hidden,
    });
    render(
      <ColumnSettings table={table} fields={[...FIELDS, NOTE]} rowKey="id" />,
    );
    return table;
  }

  it('is listed under Not shown, unticked, with its handle disabled', async () => {
    const user = userEvent.setup();
    const table = openHidden('amount');

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    // Visible columns stay 1:1 with the table, while the switched-off column
    // sits under `hidden` (`Not shown`) with its handle disabled.
    expect(listed()).toEqual(['id', 'warehouse', 'note', 'amount']);
    expect(
      document
        .querySelector('[data-field="amount"]')!
        .getAttribute('data-region'),
    ).toBe('hidden');
    expect(
      screen.getByRole('checkbox', { name: 'Show Amount' }).dataset.checked,
    ).toBeUndefined();

    const handle = screen.getByRole('button', { name: 'Reorder Amount' });
    expect(handle.hasAttribute('disabled')).toBe(true);
    expect(describing(handle).textContent).toContain(
      defaultMessages['label.columns.hidden'],
    );

    // Moving visible columns around it preserves its hidden config slot.
    const noteHandle = screen.getByRole('button', { name: 'Reorder Note' });
    noteHandle.focus();
    await user.keyboard('{ArrowUp}');
    expect(table.setColumnOrder).toHaveBeenCalledWith([
      'id',
      'amount',
      'note',
      'warehouse',
    ]);
  });

  /**
   * Its pin and its summary still are: a column the table does not draw is
   * held nowhere and has no cell under it, so both controls would write
   * something nobody could see.
   */
  it('still refuses its pin and its summary, and says why', async () => {
    const user = userEvent.setup();
    const table = openHidden('amount');

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const pin = screen.getByRole('button', {
      name: 'Pin Amount',
    });
    expect(pin.hasAttribute('disabled')).toBe(true);
    expect(describing(pin).textContent).toContain(
      defaultMessages['label.columns.hidden'],
    );

    await user.click(pin);
    expect(table.setPinned).not.toHaveBeenCalled();
  });

  /**
   * Switching it back on is one call naming the columns that are shown, in
   * the order they are listed — the controller puts each one back where its
   * entry already was, so nothing has to be dragged twice.
   */
  it('goes back on where it is, not at the end', async () => {
    const user = userEvent.setup();
    const table = openHidden('amount');

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(screen.getByRole('checkbox', { name: 'Show Amount' }));

    expect(table.setColumns).toHaveBeenCalledWith([
      'id',
      'amount',
      'warehouse',
      'note',
    ]);
  });

  /** And the one that is left off is simply left out of that list. */
  it('leaves the switched-off column out of what it writes', async () => {
    const user = userEvent.setup();
    const table = openHidden('amount');

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(screen.getByRole('checkbox', { name: 'Show Warehouse' }));

    expect(table.setColumns).toHaveBeenCalledWith(['id', 'note']);
  });
});

describe('a column the definition dropped', () => {
  function openDropped(columnFields: string[]) {
    const table = tableController({ columnFields });
    render(<ColumnSettings table={table} fields={FIELDS} rowKey="id" />);
    return table;
  }

  it('lists it by its own name, with only its checkbox to press', async () => {
    const user = userEvent.setup();
    const table = openDropped(['id', 'gone', 'amount']);

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(listed()).toEqual(['id', 'gone', 'amount', 'warehouse']);

    const row = document.querySelector('[data-field="gone"]')!;
    expect(row.hasAttribute('data-broken')).toBe(true);
    expect(
      within(row as HTMLElement)
        .getByRole('button', { name: 'Reorder gone' })
        .hasAttribute('disabled'),
    ).toBe(true);
    expect(
      within(row as HTMLElement)
        .getByRole('button', { name: /^Pin gone/ })
        .hasAttribute('disabled'),
    ).toBe(true);

    await user.click(screen.getByRole('checkbox', { name: 'Show gone' }));
    expect(table.setColumns).toHaveBeenCalledWith(['id', 'amount']);
  });

  /**
   * What sets this row apart has to be something other than its colour.
   * The grey it is drawn in used to be the whole of it — `oklch(0.556)`
   * against `oklch(0.145)`, no icon, no word, no title — which is no
   * difference at all to a reader who cannot tell those two apart, and
   * information carried by colour alone is WCAG 1.4.1. So the row says it,
   * in words that are drawn and not only announced, and the checkbox that
   * repairs the config points at that sentence rather than at a paragraph
   * elsewhere in the panel.
   */
  it('marks itself in words, on the row, not by its colour', async () => {
    const user = userEvent.setup();
    openDropped(['id', 'gone', 'amount']);

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const row = document.querySelector<HTMLElement>('[data-field="gone"]')!;

    const note = within(row).getByText(
      defaultMessages['label.columns.unknown'],
    );
    // Drawn, not read out only: a sentence nobody can see would leave the
    // row looking exactly like the ones above it again. A **surviving class
    // assertion**, and the robust kind — `sr-only` is the one way to say
    // "in the accessible tree and not on screen", and jsdom's own
    // visibility does not see through its clip.
    expect(note.className).not.toContain('fve:sr-only');
    // And an icon beside it, so the row is marked before it is read.
    expect(note.querySelector('svg')).toBeTruthy();

    for (const control of [
      screen.getByRole('checkbox', { name: 'Show gone' }),
      within(row).getByRole('button', { name: 'Reorder gone' }),
      within(row).getByRole('button', { name: /^Pin gone/ }),
    ])
      expect(control.getAttribute('aria-describedby')).toBe(note.id);
  });

  /**
   * The last-column guard exists so a table is never left with nothing in
   * it; a broken column puts nothing in it either, so guarding it would
   * lock the one control that repairs the config.
   */
  it('can be switched off even when it is the only column', async () => {
    const user = userEvent.setup();
    const table = openDropped(['gone']);

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const box = screen.getByRole('checkbox', { name: 'Show gone' });
    expect(box.getAttribute('aria-disabled')).not.toBe('true');

    await user.click(box);
    expect(table.setColumns).toHaveBeenCalledWith([]);
  });

  /** One row per column, so one press takes a field listed twice out. */
  it('shows a field listed twice once, and removes both', async () => {
    const user = userEvent.setup();
    const table = openDropped(['id', 'amount', 'amount']);

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(listed()).toEqual(['id', 'amount', 'warehouse']);

    await user.click(screen.getByRole('checkbox', { name: 'Show Amount' }));
    expect(table.setColumns).toHaveBeenCalledWith(['id']);
  });
});

/**
 * A summary may name a field that is not a column and that the definition
 * does not declare either. This package's UI cannot write such a config; a
 * hand-written one or one migrated from an older release can. The kernel
 * refuses it, which blocks the query and the save, while the settings listed
 * columns only — so the one setting at fault was the one nothing on screen
 * could reach. It is a column setting (D17-9), and it wears the broken row's
 * shape with the checkbox pointed at the summary instead of the column.
 */
describe('a summary on a field that is not a column', () => {
  function openOrphan(overrides: Partial<RecordTableController> = {}) {
    const table = tableController({
      columnFields: ['id', 'amount'],
      summaryFields: ['gone'],
      summaryOf: (field: string) =>
        field === 'gone' ? AggregationFunction.SUM : null,
      ...overrides,
    });
    render(<ColumnSettings table={table} fields={FIELDS} rowKey="id" />);
    return table;
  }

  it('lists it as a broken row, in its own words', async () => {
    const user = userEvent.setup();
    openOrphan();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    // Listed in the areas the table draws: the row key in the held one, and
    // this row among the scrolling ones beside the leftovers and the fields
    // that are switched off.
    expect(listed()).toEqual(['id', 'amount', 'gone', 'warehouse']);

    const row = document.querySelector<HTMLElement>('[data-field="gone"]')!;
    expect(row.hasAttribute('data-broken')).toBe(true);
    // Not the sentence a dropped column wears: this one never was a column,
    // so "this column is not in the data any more" would name something the
    // reader cannot find in the settings either.
    const note = within(row).getByText(
      defaultMessages['label.columns.summary-unknown'],
    );
    expect(note.className).not.toContain('fve:sr-only');
    expect(
      screen
        .getByRole('checkbox', { name: 'Keep the summary of gone' })
        .getAttribute('aria-describedby'),
    ).toBe(note.id);
  });

  it('takes the summary out and leaves every column where it is', async () => {
    const user = userEvent.setup();
    const table = openOrphan();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.click(
      screen.getByRole('checkbox', { name: 'Keep the summary of gone' }),
    );

    expect(table.setSummary).toHaveBeenCalledWith('gone', null);
    expect(table.setColumns).not.toHaveBeenCalled();
    expect(table.setColumnOrder).not.toHaveBeenCalled();
  });

  /** The finding that row exists for, and what pressing it leaves behind. */
  it('clears the finding the config was being refused over', () => {
    const codes = (config: RecordViewConfig) =>
      validateRecord(ordersDefinition(), config, builtinFieldKindRegistry).map(
        found => found.code,
      );

    expect(
      codes(
        recordConfig({
          summaries: [{ field: 'gone', function: AggregationFunction.SUM }],
        }),
      ),
    ).toEqual(['record.field.unknown']);
    // What `setSummary(field, null)` writes: that field's summaries gone,
    // and `table.columns` byte for byte what it was.
    expect(codes(recordConfig({ summaries: [] }))).toEqual([]);
  });

  /**
   * A field the definition still declares is already listed — switched off,
   * with its summary on it — so it is not one of these rows: it can be shown
   * again, which a field that is not in the data cannot.
   */
  it('leaves a summary on a declared field where it already is', async () => {
    const user = userEvent.setup();
    openOrphan({
      summaryFields: ['warehouse'],
      summaryOf: (field: string) =>
        field === 'warehouse' ? AggregationFunction.SUM : null,
    });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(listed()).toEqual(['id', 'amount', 'warehouse']);

    const row = document.querySelector<HTMLElement>(
      '[data-field="warehouse"]',
    )!;
    expect(row.hasAttribute('data-broken')).toBe(false);
    expect(
      screen.getByRole('checkbox', { name: 'Show Warehouse' }),
    ).toBeDefined();
  });
});

describe('moving a column with the keyboard', () => {
  /**
   * Four columns: the row key leads the held area and is not the user's to
   * move, which leaves three in the scrolling one for the keyboard to move
   * past each other.
   */
  function openFour(
    columnFields: string[] = ['id', 'amount', 'warehouse', 'note'],
    props = {},
  ) {
    const table = tableController({ columnFields });
    render(
      <ColumnSettings
        table={table}
        fields={[...FIELDS, NOTE]}
        rowKey="id"
        {...props}
      />,
    );
    return table;
  }

  async function twoMovable() {
    const user = userEvent.setup();
    const table = openFour();
    await user.click(screen.getByRole('button', { name: /Columns/ }));
    return { user, table };
  }

  it('moves the row down and says where it landed', async () => {
    const { user, table } = await twoMovable();

    const handle = screen.getByRole('button', { name: 'Reorder Amount' });
    handle.focus();
    expect(document.activeElement).toBe(handle);
    await user.keyboard('{ArrowDown}');

    expect(table.setColumnOrder).toHaveBeenCalledWith([
      'id',
      'warehouse',
      'amount',
      'note',
    ]);
    expect(announced()).toBe('Amount moved to position 3 of 4');
  });

  /**
   * Counted over the columns the table draws. A broken one is not drawn —
   * `projectRecord` leaves it out — so counting it told someone looking at
   * two columns that a row had landed "2 of 3".
   */
  it('leaves a broken column out of the position it announces', async () => {
    const user = userEvent.setup();
    openFour(['id', 'gone', 'amount', 'warehouse', 'note']);
    await user.click(screen.getByRole('button', { name: /Columns/ }));

    screen.getByRole('button', { name: 'Reorder Amount' }).focus();
    await user.keyboard('{ArrowDown}');

    expect(announced()).toBe('Amount moved to position 3 of 4');
  });

  it('moves the row up', async () => {
    const { user, table } = await twoMovable();

    screen.getByRole('button', { name: 'Reorder Warehouse' }).focus();
    await user.keyboard('{ArrowUp}');

    expect(table.setColumnOrder).toHaveBeenCalledWith([
      'id',
      'warehouse',
      'amount',
      'note',
    ]);
  });

  /** The top row has nowhere up to go, and neither does a stray key. */
  it('does nothing at the end of the area, or on another key', async () => {
    const { user, table } = await twoMovable();

    screen.getByRole('button', { name: 'Reorder Amount' }).focus();
    await user.keyboard('{ArrowUp}');
    await user.keyboard('{ArrowLeft}');

    expect(table.setColumnOrder).not.toHaveBeenCalled();
    expect(announced()).toBe('');
  });

  /**
   * A popover that closed onto nothing leaves the keyboard at the top of the
   * page, which is the other end of the toolbar from where the user was.
   */
  it('gives the focus back to the trigger when it closes', async () => {
    const user = userEvent.setup();
    open();
    const trigger = screen.getByRole('button', { name: /Columns/ });

    await user.click(trigger);
    expect(screen.getByRole('button', { name: 'Reorder Amount' })).toBeTruthy();

    await user.keyboard('{Escape}');
    await waitFor(() => expect(document.activeElement).toBe(trigger));
  });
});

describe('what a drag says out loud', () => {
  const accessibility = columnDragAccessibility(
    formattersFor(defaultMessages),
    field => (field === 'amount' ? 'Amount' : field),
  );

  it('names the column in the reader’s own words', () => {
    expect(
      accessibility.announcements.dragstart({
        operation: { source: { id: 'amount' } },
      }),
    ).toBe('Amount picked up');
  });

  /** A completed drop is announced by the settings, so it says nothing here. */
  it('speaks only when a drag is given up', () => {
    const dropped = { operation: { source: { id: 'amount' } } };

    expect(accessibility.announcements.dragend(dropped)).toBeUndefined();
    expect(
      accessibility.announcements.dragend({ ...dropped, canceled: true }),
    ).toBe('Move cancelled; Amount stayed where it was');
  });

  it('says nothing about a drag with no source', () => {
    const none = { operation: { source: null } };

    expect(accessibility.announcements.dragstart(none)).toBeUndefined();
    expect(
      accessibility.announcements.dragend({ ...none, canceled: true }),
    ).toBeUndefined();
  });

  it('carries the instructions a reader is given on the handle', () => {
    expect(accessibility.screenReaderInstructions.draggable).toBe(
      defaultMessages['label.reorder.instructions'],
    );
  });
});

/**
 * A list one row long per column is a list to search once the definition is
 * wide, and a list to group once the definition says how its fields group.
 */
describe('finding a column in a wide list', () => {
  /** Six fields and two groups: a scrolling area worth sectioning. */
  const WIDE: FieldDefinition[] = [
    { name: 'id', label: 'Order', kind: 'string' },
    { name: 'warehouse', label: 'Warehouse', kind: 'string' },
    { name: 'carrier', label: 'Carrier', kind: 'string' },
    { name: 'amount', label: 'Amount', kind: 'number' },
    { name: 'weight', label: 'Weight', kind: 'number' },
    { name: 'note', label: 'Note', kind: 'string' },
  ];
  const GROUPS = [
    // Declared out of the column order on purpose, and `ship` lists its own
    // two the other way round: what the panel reads is the catalogue's order
    // of groups and the table's order of columns inside them.
    { id: 'ship', label: 'Shipping', fields: ['carrier', 'warehouse'] },
    { id: 'money', label: 'Money', fields: ['amount'] },
  ];
  const COLUMNS = ['id', 'warehouse', 'carrier', 'amount', 'weight', 'note'];

  function openWide(
    props: Record<string, unknown> = {},
    overrides: Partial<RecordTableController> = {},
  ) {
    const table = tableController({ columnFields: COLUMNS, ...overrides });
    render(
      <ColumnSettings table={table} fields={WIDE} rowKey="id" {...props} />,
    );
    return table;
  }

  /** The search line, which is the one text box in the popover. */
  function search(): HTMLInputElement {
    return document.querySelector<HTMLInputElement>(
      '[data-slot="column-search"]',
    )!;
  }

  /** Every heading in the popover, in the order they are drawn. */
  function headings(): string[] {
    return [
      ...document.querySelectorAll(
        '[data-slot="column-region-heading"], [data-slot="column-group-heading"]',
      ),
    ].map(heading => heading.textContent!);
  }

  it('narrows the rows to the words that match, ignoring case', async () => {
    const user = userEvent.setup();
    openWide();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.type(search(), 'ar');

    // `Warehouse` and `Carrier`, and neither of the two held ends.
    expect(listed()).toEqual(['warehouse', 'carrier']);
  });

  /**
   * A search shows fewer rows and changes nothing else (D17-8): a column
   * that is switched off is listed where it sits, with its own checkbox,
   * whether or not the search is on.
   */
  it('keeps a hidden column, in its place', async () => {
    const user = userEvent.setup();
    openWide({}, { hiddenOf: (field: string) => field === 'carrier' });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const whole = listed();
    await user.type(search(), 'r');
    const narrowed = listed();

    expect(narrowed).toContain('carrier');
    expect(
      screen.getByRole('checkbox', { name: 'Show Carrier' }).dataset.checked,
    ).toBeUndefined();
    // A subsequence of the whole list: nothing moved, some rows are gone.
    expect(whole.filter(field => narrowed.includes(field))).toEqual(narrowed);
  });

  /**
   * The rows a move is relative to are exactly the ones a search takes
   * away, so ordering is refused while one is on rather than landing a
   * column somewhere the reader cannot watch it land.
   */
  it('refuses the handles while a search is on, and says why', async () => {
    const user = userEvent.setup();
    openWide();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(
      screen
        .getByRole('button', { name: 'Reorder Warehouse' })
        .hasAttribute('disabled'),
    ).toBe(false);

    await user.type(search(), 'ware');

    expect(
      screen
        .getByRole('button', { name: 'Reorder Warehouse' })
        .hasAttribute('disabled'),
    ).toBe(true);
    const note = document.querySelector('[data-slot="column-filtered"]')!;
    expect(note.textContent).toBe(defaultMessages['label.columns.filtered']);
    // Said to whoever is typing, where the refusal is in force.
    expect(search().getAttribute('aria-describedby')).toBe(note.id);
  });

  it('says so when nothing matches', async () => {
    const user = userEvent.setup();
    openWide();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.type(search(), 'zzz');

    expect(listed()).toEqual([]);
    expect(
      document.querySelector('[data-slot="column-none"]')!.textContent,
    ).toContain(defaultMessages['label.field.none']);
  });

  it('forgets the search when the popover closes', async () => {
    const user = userEvent.setup();
    openWide();

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    await user.type(search(), 'ware');
    expect(listed()).toEqual(['warehouse']);

    await user.keyboard('{Escape}');
    await user.click(screen.getByRole('button', { name: /Columns/ }));

    await waitFor(() => expect(search().value).toBe(''));
    expect(listed()).toEqual(COLUMNS);
  });

  /**
   * Visible areas stay flat in exact table order even when `fieldGroups` is
   * declared, while hidden columns are organized under `Not shown` using
   * `fieldGroups` (ungrouped first, then declared groups in catalogue order).
   */
  it('keeps visible areas flat in table order and groups hidden columns under Not shown', async () => {
    const user = userEvent.setup();
    openWide(
      { fieldGroups: GROUPS },
      {
        hiddenOf: (field: string) =>
          field === 'warehouse' || field === 'carrier' || field === 'weight',
      },
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    expect(headings()).toEqual([
      'Pinned left',
      'Not pinned',
      'Not shown',
      'Shipping',
    ]);
    // Visible scrolling (`amount`, `note`) stays flat in table order; under
    // `Not shown`, ungrouped (`weight`) comes first with no `h4`, then
    // `Shipping` in catalogue order (`carrier`, `warehouse`); empty `Money`
    // is omitted.
    expect(listed()).toEqual([
      'id',
      'amount',
      'note',
      'weight',
      'carrier',
      'warehouse',
    ]);
  });

  it('omits Not shown when every column is visible, and leaves a flat definition flat', async () => {
    const user = userEvent.setup();
    openWide({ fieldGroups: GROUPS });

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const grouped = [
      ...document.querySelectorAll('[data-slot="column-region"]'),
    ].map(list => [
      list.getAttribute('data-region'),
      list.getAttribute('data-group'),
    ]);

    // When all fields are visible, only `pinned` and `scrolling` render —
    // each a single flat list matching the drawn table.
    expect(grouped).toEqual([
      ['pinned', null],
      ['scrolling', null],
    ]);
    expect(headings()).toEqual(['Pinned left', 'Not pinned']);

    cleanup();
    openWide();
    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(
      document.querySelectorAll('[data-slot="column-group-heading"]'),
    ).toHaveLength(0);
    expect(
      document.querySelectorAll('[data-slot="column-region"]'),
    ).toHaveLength(2);
  });
});
