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
 * ColumnSettings ordering, 3-region layout, and cross-group reorder invariants
 * (#9210): visible `pinned` + `scrolling` stay flat and 1:1 with `<table>`
 * (`projectRecord`) regardless of `fieldGroups`, while hidden columns are
 * organized under `Not shown` by `fieldGroups` without losing their D17-8
 * config slots or remembered pins.
 */

import { useState } from 'react';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import type {
  DataViewDefinition,
  FieldDefinition,
  FieldGroupDefinition,
  RecordViewConfig,
} from '../src/model/index.js';
import { projectRecord } from '../src/index.js';
import { withColumnsShown } from '../src/react/recordColumns.js';
import { ColumnSettings } from '../src/ui/columns/ColumnSettings.js';
import { columnDrop } from '../src/ui/columns/drag.js';
import {
  columnSettingRows,
  regionOf,
  regionRows,
  renderedCount,
  renderedIndex,
  reorderColumns,
} from '../src/ui/columns/rows.js';
import { columnSections } from '../src/ui/columns/sections.js';
import { tableController } from './fixtures/columns.js';

afterEach(cleanup);

/**
 * #9210 repro definition: fields split across `basic`, `status`, and `time`
 * groups, plus an ungrouped field, arranged in an interleaved table order.
 */
const INTERLEAVED_FIELDS: FieldDefinition[] = [
  { name: 'id', label: 'Order ID', kind: 'string' },
  { name: 'title', label: 'Title', kind: 'string' },
  { name: 'state', label: 'State', kind: 'string' },
  { name: 'createdAt', label: 'Created', kind: 'dateTime' },
  { name: 'owner', label: 'Owner', kind: 'string' },
  { name: 'priority', label: 'Priority', kind: 'string' },
  { name: 'updatedAt', label: 'Updated', kind: 'dateTime' },
  { name: 'note', label: 'Note', kind: 'string' },
  { name: 'archivedAt', label: 'Archived', kind: 'dateTime' },
  { name: 'tag', label: 'Tag', kind: 'string' },
];

const INTERLEAVED_GROUPS: FieldGroupDefinition[] = [
  { id: 'basic', label: 'Basic', fields: ['owner', 'title'] },
  { id: 'status', label: 'Status', fields: ['priority', 'state'] },
  {
    id: 'time',
    label: 'Time',
    fields: ['archivedAt', 'updatedAt', 'createdAt'],
  },
];

const INTERLEAVED_DEFINITION: DataViewDefinition = {
  id: 'tickets',
  title: 'Tickets',
  kind: 'data',
  source: 'tickets',
  fields: INTERLEAVED_FIELDS,
  fieldGroups: INTERLEAVED_GROUPS,
  record: { rowKey: 'id', layouts: ['table'], paging: 'paged' },
};

function listed(): string[] {
  return [...document.querySelectorAll('[data-slot="column-setting"]')].map(
    row => row.getAttribute('data-field')!,
  );
}

function headings(): string[] {
  return [
    ...document.querySelectorAll(
      '[data-slot="column-region-heading"], [data-slot="column-group-heading"]',
    ),
  ].map(heading => heading.textContent!);
}

function announced(): string {
  return (
    document.querySelector('[data-slot="column-announcement"]')?.textContent ??
    ''
  );
}

describe('ColumnSettings order matches <table> 1:1 with interleaved fieldGroups (#9210)', () => {
  const columns = [
    'id',
    'title',
    'state',
    'createdAt',
    'owner',
    'priority',
    'updatedAt',
    'note',
  ];

  it('lists visible scrolling columns flat in exact projectRecord / <thead> order', async () => {
    const user = userEvent.setup();
    const config: RecordViewConfig = {
      kind: 'record',
      filter: { op: 'and', children: [] },
      filterMode: 'simple',
      refresh: { interval: null },
      sort: [],
      pageSize: 20,
      layout: 'table',
      summaries: [],
      table: {
        columns: columns.map(field =>
          field === 'id' ? { field, pinned: true } : { field },
        ),
      },
      card: { title: 'id', fields: [] },
    };
    const projected = projectRecord(INTERLEAVED_DEFINITION, config, {
      list: [],
      total: 0,
      exact: true,
    });
    const drawnOrder = projected.columns.map(column => column.field);

    const table = tableController({ columnFields: columns });
    render(
      <ColumnSettings
        table={table}
        fields={INTERLEAVED_FIELDS}
        fieldGroups={INTERLEAVED_GROUPS}
        rowKey="id"
      />,
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    const visibleRows = [
      ...document.querySelectorAll(
        '[data-region="pinned"] [data-slot="column-setting"], [data-region="scrolling"] [data-slot="column-setting"]',
      ),
    ].map(row => row.getAttribute('data-field')!);

    // Visible pinned + scrolling matches `projectRecord` (`<thead>`) 1:1.
    expect(visibleRows).toEqual(drawnOrder);
    expect(visibleRows).toEqual(columns);
    // Visible scrolling is one flat <ul> with no group headings inside it.
    expect(
      document.querySelectorAll(
        '[data-slot="column-region"][data-region="scrolling"]',
      ),
    ).toHaveLength(1);
    expect(headings()).toEqual([
      'Pinned left',
      'Not pinned',
      'Not shown',
      'Time',
    ]);
  });

  it('supports cross-group keyboard ArrowUp/ArrowDown, DragHandle menu, and columnDrop', async () => {
    const user = userEvent.setup();
    const table = tableController({ columnFields: columns });
    render(
      <ColumnSettings
        table={table}
        fields={INTERLEAVED_FIELDS}
        fieldGroups={INTERLEAVED_GROUPS}
        rowKey="id"
      />,
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    // `state` (group `status`) sits right after `title` (group `basic`):
    // ArrowUp swaps them across groups and announces position 2 of 8.
    const stateHandle = screen.getByRole('button', { name: 'Reorder State' });
    stateHandle.focus();
    await user.keyboard('{ArrowUp}');
    expect(table.setColumnOrder).toHaveBeenLastCalledWith([
      'id',
      'state',
      'title',
      'createdAt',
      'owner',
      'priority',
      'updatedAt',
      'note',
    ]);
    expect(announced()).toBe('State moved to position 2 of 8');

    // `title` is first in flat scrolling (index 0 of 7): start/earlier are
    // disabled, later/end are enabled and cross groups.
    const titleHandle = screen.getByRole('button', { name: 'Reorder Title' });
    await user.click(titleHandle);
    expect(
      screen.getByRole('menuitem', { name: 'Move to the start' }).dataset
        .disabled,
    ).toBe('');
    expect(
      screen.getByRole('menuitem', { name: 'Move one place earlier' }).dataset
        .disabled,
    ).toBe('');
    expect(
      screen.getByRole('menuitem', { name: 'Move one place later' }).dataset
        .disabled,
    ).toBeUndefined();
    const moveToEnd = screen.getByRole('menuitem', { name: 'Move to the end' });
    expect(moveToEnd.dataset.disabled).toBeUndefined();
    await user.click(moveToEnd);
    expect(table.setColumnOrder).toHaveBeenLastCalledWith([
      'id',
      'state',
      'createdAt',
      'owner',
      'priority',
      'updatedAt',
      'note',
      'title',
    ]);

    // `note` is last in flat scrolling (index 6 of 7): later/end are disabled,
    // start/earlier are enabled.
    const noteHandle = screen.getByRole('button', { name: 'Reorder Note' });
    await user.click(noteHandle);
    expect(
      screen.getByRole('menuitem', { name: 'Move to the start' }).dataset
        .disabled,
    ).toBeUndefined();
    expect(
      screen.getByRole('menuitem', { name: 'Move one place earlier' }).dataset
        .disabled,
    ).toBeUndefined();
    expect(
      screen.getByRole('menuitem', { name: 'Move one place later' }).dataset
        .disabled,
    ).toBe('');
    expect(
      screen.getByRole('menuitem', { name: 'Move to the end' }).dataset
        .disabled,
    ).toBe('');
    await user.keyboard('{Escape}');

    // `columnDrop` accepts cross-group scrolling drops and rejects hidden ones.
    const rows = columnSettingRows({
      fields: INTERLEAVED_FIELDS,
      columns,
      rowKey: 'id',
      summaryFields: [],
      pinnedOf: () => false,
      hiddenOf: () => false,
      summaryOf: () => null,
    });
    const drop = (source: string, target: string) =>
      columnDrop({ source: { id: source }, target: { id: target } }, false, f =>
        regionOf(rows, f),
      );
    expect(drop('title', 'createdAt')).toEqual({
      source: 'title',
      target: 'createdAt',
    });
    expect(drop('archivedAt', 'tag')).toBeNull();
    expect(drop('archivedAt', 'title')).toBeNull();
    expect(drop('title', 'archivedAt')).toBeNull();
  });

  it('groups hidden and unplaced columns under Not shown in fieldGroups catalogue order', async () => {
    const user = userEvent.setup();
    // Hide placed columns from `basic` (`title`) and `time` (`createdAt`, `updatedAt`),
    // while `archivedAt` (`time`) and `tag` (ungrouped) are unplaced.
    // `status` (`state`, `priority`) has no hidden fields, so its heading is omitted.
    const table = tableController({
      columnFields: columns,
      hiddenOf: field =>
        field === 'title' || field === 'createdAt' || field === 'updatedAt',
    });
    render(
      <ColumnSettings
        table={table}
        fields={INTERLEAVED_FIELDS}
        fieldGroups={INTERLEAVED_GROUPS}
        rowKey="id"
      />,
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));

    expect(headings()).toEqual([
      'Pinned left',
      'Not pinned',
      'Not shown',
      'Basic',
      'Time',
    ]);
    // Inside `hidden`: ungrouped (`tag`) first without an `h4`, then `Basic`
    // (`title`), then `Time` in `fieldGroups` catalogue order (`archivedAt`,
    // `updatedAt`, `createdAt`).
    const hiddenRows = [
      ...document.querySelectorAll(
        '[data-region="hidden"] [data-slot="column-setting"]',
      ),
    ].map(row => row.getAttribute('data-field')!);
    expect(hiddenRows).toEqual([
      'tag',
      'title',
      'archivedAt',
      'updatedAt',
      'createdAt',
    ]);

    const hiddenRegions = [
      ...document.querySelectorAll(
        '[data-slot="column-region"][data-region="hidden"]',
      ),
    ].map(list => list.getAttribute('data-group'));
    expect(hiddenRegions).toEqual([null, 'basic', 'time']);
  });
});

describe('D17-8 hidden config slots & remembered pins survive visible reorder', () => {
  it('keeps hidden pinned and scrolling config slots in place while visible columns reorder', () => {
    // Config has:
    // - pinned area: id (primary), owner (pinned+hidden), title (pinned+visible), state (pinned+visible)
    // - scrolling area: createdAt (visible), priority (hidden), updatedAt (visible)
    // - unplaced: note, archivedAt, tag
    const configColumns = [
      'id',
      'owner',
      'title',
      'state',
      'createdAt',
      'priority',
      'updatedAt',
    ];
    const rows = columnSettingRows({
      fields: INTERLEAVED_FIELDS,
      columns: configColumns,
      rowKey: 'id',
      summaryFields: [],
      pinnedOf: field =>
        field === 'owner' || field === 'title' || field === 'state',
      hiddenOf: field => field === 'owner' || field === 'priority',
      summaryOf: () => null,
    });

    // Both hidden placed columns sit in `hidden` with `movable: false`, while
    // `owner` retains `pinned: true`.
    expect(rows.find(r => r.field === 'owner')).toMatchObject({
      region: 'hidden',
      placed: true,
      pinned: true,
      movable: false,
    });
    expect(rows.find(r => r.field === 'priority')).toMatchObject({
      region: 'hidden',
      placed: true,
      pinned: false,
      movable: false,
    });

    // Reordering visible pinned columns (`state` before `title`) preserves
    // `owner`'s hidden slot in the pinned area and leaves scrolling untouched,
    // without emitting unplaced fields.
    expect(reorderColumns(rows, 'state', 0)).toEqual([
      'id',
      'owner',
      'state',
      'title',
      'createdAt',
      'priority',
      'updatedAt',
    ]);

    // Reordering visible scrolling columns (`updatedAt` before `createdAt`)
    // preserves `priority`'s hidden slot right between them.
    const afterScrollingMove = reorderColumns(rows, 'updatedAt', 0);
    expect(afterScrollingMove).toEqual([
      'id',
      'owner',
      'title',
      'state',
      'updatedAt',
      'priority',
      'createdAt',
    ]);

    // Re-showing `owner` and `priority` via `withColumnsShown` restores both
    // in place with `owner`'s remembered `pinned: true` intact.
    const stored = afterScrollingMove!.map(field => ({
      field,
      ...(field === 'id' ||
      field === 'owner' ||
      field === 'title' ||
      field === 'state'
        ? { pinned: true as const }
        : {}),
      ...(field === 'owner' || field === 'priority'
        ? { hidden: true as const }
        : {}),
    }));
    const offered = new Set(INTERLEAVED_FIELDS.map(f => f.name));
    const restored = withColumnsShown(
      stored,
      ['id', 'owner', 'title', 'state', 'updatedAt', 'priority', 'createdAt'],
      offered,
    );
    expect(restored).toEqual([
      { field: 'id', pinned: true },
      { field: 'owner', pinned: true },
      { field: 'title', pinned: true },
      { field: 'state', pinned: true },
      { field: 'updatedAt' },
      { field: 'priority' },
      { field: 'createdAt' },
    ]);
  });
});

describe('all-visible omission, search across all 3 regions, and rowKey-first invariant', () => {
  it('omits Not shown when all fields are visible and searches across all 3 regions', async () => {
    const user = userEvent.setup();
    const allFields = INTERLEAVED_FIELDS.map(f => f.name);
    const allVisibleTable = tableController({ columnFields: allFields });
    render(
      <ColumnSettings
        table={allVisibleTable}
        fields={INTERLEAVED_FIELDS}
        fieldGroups={INTERLEAVED_GROUPS}
        rowKey="id"
      />,
    );

    await user.click(screen.getByRole('button', { name: /Columns/ }));
    expect(headings()).toEqual(['Pinned left', 'Not pinned']);
    expect(listed()).toEqual(allFields);

    // Search filters across `pinned`, `scrolling`, and `hidden` simultaneously.
    cleanup();
    const partialTable = tableController({
      columnFields: ['id', 'title', 'createdAt'],
      pinnedOf: field => field === 'title',
    });
    render(
      <ColumnSettings
        table={partialTable}
        fields={INTERLEAVED_FIELDS}
        fieldGroups={INTERLEAVED_GROUPS}
        rowKey="id"
      />,
    );
    await user.click(screen.getByRole('button', { name: /Columns/ }));
    const search = document.querySelector<HTMLInputElement>(
      '[data-slot="column-search"]',
    )!;
    // Matches `Order ID` (pinned), `Created` (scrolling), `Updated` & `Archived` (hidden).
    await user.type(search, 'd');
    expect(listed()).toEqual(['id', 'createdAt', 'archivedAt', 'updatedAt']);
    expect(
      screen
        .getByRole('button', { name: 'Reorder Created' })
        .hasAttribute('disabled'),
    ).toBe(true);
  });

  it('places rowKey first in pinned even when table.columns lists another pinned column before it', async () => {
    const user = userEvent.setup();
    const fields = INTERLEAVED_FIELDS.slice(0, 4);
    const columns = ['title', 'id', 'state', 'createdAt'];
    const pinnedOf = (field: string) => field === 'title';

    const rows = columnSettingRows({
      fields,
      columns,
      rowKey: 'id',
      summaryFields: [],
      pinnedOf,
      hiddenOf: () => false,
      summaryOf: () => null,
    });

    // `regionRows('pinned')` and `columnSections(..., 'pinned', ...)` put
    // `id` (primary) ahead of `title` to match `projectRecord` 1:1.
    expect(regionRows(rows, 'pinned').map(r => r.field)).toEqual([
      'id',
      'title',
    ]);
    expect(
      columnSections(rows, 'pinned', INTERLEAVED_GROUPS)[0].rows.map(
        r => r.field,
      ),
    ).toEqual(['id', 'title']);
    expect(renderedIndex(rows, 'id')).toBe(1);
    expect(renderedIndex(rows, 'title')).toBe(2);
    expect(reorderColumns(rows, 'createdAt', 0)).toEqual([
      'id',
      'title',
      'createdAt',
      'state',
    ]);

    const table = tableController({ columnFields: columns, pinnedOf });
    render(<ColumnSettings table={table} fields={fields} rowKey="id" />);
    await user.click(screen.getByRole('button', { name: /Columns/ }));

    expect(listed()).toEqual(['id', 'title', 'state', 'createdAt']);
  });

  it('keeps a broken column with pinned: true in scrolling for repair while preserving its pinned config slot on reorder (#9219)', () => {
    const fields = INTERLEAVED_FIELDS.slice(0, 6);
    const columns = ['id', 'title', 'owner', 'gone', 'state', 'createdAt'];
    const rows = columnSettingRows({
      fields,
      columns,
      rowKey: 'id',
      summaryFields: [],
      // Saved config marks `gone` (dropped from definition) as pinned,
      // alongside two valid pinned columns (`title`, `owner`).
      pinnedOf: field =>
        field === 'gone' || field === 'title' || field === 'owner',
      hiddenOf: () => false,
      summaryOf: () => null,
    });

    expect(rows.find(r => r.field === 'gone')).toMatchObject({
      field: 'gone',
      broken: true,
      placed: true,
      pinned: true,
      region: 'scrolling',
      movable: false,
    });

    // Reordering pinned columns keeps `gone` once at its pinned slot.
    expect(reorderColumns(rows, 'owner', 0)).toEqual([
      'id',
      'owner',
      'title',
      'gone',
      'state',
      'createdAt',
    ]);
    // Reordering scrolling columns permutes visible movable rows without
    // displacing, dropping or duplicating `gone`.
    expect(reorderColumns(rows, 'createdAt', 0)).toEqual([
      'id',
      'title',
      'owner',
      'gone',
      'createdAt',
      'state',
    ]);
  });

  it('keeps a broken pinned column at its exact interior config slot when pinned columns reorder and restores it in place (#9219)', () => {
    const fieldsWithGone: FieldDefinition[] = [
      ...INTERLEAVED_FIELDS.slice(0, 5),
      { name: 'gone', label: 'Gone', kind: 'string' },
    ];
    const panelFields = fieldsWithGone.filter(field => field.name !== 'gone');
    const pinnedOf = (field: string) =>
      field === 'gone' || field === 'title' || field === 'owner';

    // `gone` sits right after `id`, before both movable pinned columns.
    const leadingColumns = [
      'id',
      'gone',
      'title',
      'owner',
      'state',
      'createdAt',
    ];
    const leadingRows = columnSettingRows({
      fields: panelFields,
      columns: leadingColumns,
      rowKey: 'id',
      summaryFields: ['orphanSummary'],
      pinnedOf: field => pinnedOf(field) || field === 'orphanSummary',
      hiddenOf: () => false,
      summaryOf: () => null,
    });

    expect(leadingRows.find(r => r.field === 'gone')).toMatchObject({
      broken: true,
      placed: true,
      pinned: true,
      region: 'scrolling',
      movable: false,
    });
    // A summary-only broken row is not placed and holds no pin.
    expect(leadingRows.find(r => r.field === 'orphanSummary')).toMatchObject({
      broken: true,
      summaryOnly: true,
      placed: false,
      pinned: false,
      region: 'scrolling',
      movable: false,
    });

    const reordered = reorderColumns(leadingRows, 'owner', 0);
    expect(reordered).toEqual([
      'id',
      'gone',
      'owner',
      'title',
      'state',
      'createdAt',
    ]);
    expect(reorderColumns(leadingRows, 'createdAt', 0)).toEqual([
      'id',
      'gone',
      'title',
      'owner',
      'createdAt',
      'state',
    ]);

    // `gone` sitting between two movable pinned columns also stays in place.
    const middleRows = columnSettingRows({
      fields: panelFields,
      columns: ['id', 'title', 'gone', 'owner', 'state', 'createdAt'],
      rowKey: 'id',
      summaryFields: [],
      pinnedOf,
      hiddenOf: () => false,
      summaryOf: () => null,
    });
    expect(reorderColumns(middleRows, 'owner', 0)).toEqual([
      'id',
      'owner',
      'gone',
      'title',
      'state',
      'createdAt',
    ]);

    // When a later definition offers `gone` again, `projectRecord` draws it at
    // its remembered slot (index 1, after `id`), while preserving the user's
    // swap of `owner` before `title`.
    const restoredDefinition: DataViewDefinition = {
      id: 'tickets',
      title: 'Tickets',
      kind: 'data',
      source: 'tickets',
      fields: fieldsWithGone,
      fieldGroups: INTERLEAVED_GROUPS,
      record: { rowKey: 'id', layouts: ['table'], paging: 'paged' },
    };
    const configOf = (list: readonly string[]): RecordViewConfig => ({
      kind: 'record',
      filter: { op: 'and', children: [] },
      filterMode: 'simple',
      refresh: { interval: null },
      sort: [],
      pageSize: 20,
      layout: 'table',
      summaries: [],
      table: {
        columns: list.map(field =>
          pinnedOf(field) ? { field, pinned: true } : { field },
        ),
      },
      card: { title: 'id', fields: [] },
    });
    const before = projectRecord(restoredDefinition, configOf(leadingColumns), {
      list: [],
      total: 0,
      exact: true,
    }).columns.map(column => column.field);
    const after = projectRecord(restoredDefinition, configOf(reordered!), {
      list: [],
      total: 0,
      exact: true,
    }).columns.map(column => column.field);

    expect(before).toEqual([
      'id',
      'gone',
      'title',
      'owner',
      'state',
      'createdAt',
    ]);
    expect(after).toEqual([
      'id',
      'gone',
      'owner',
      'title',
      'state',
      'createdAt',
    ]);
  });

  it('omits Not pinned when every non-rowKey column is hidden and counts renderedCount as 1', async () => {
    const user = userEvent.setup();
    const columns = ['id', 'title', 'state', 'createdAt'];
    const hiddenOf = (field: string) => field !== 'id';
    const rows = columnSettingRows({
      fields: INTERLEAVED_FIELDS.slice(0, 4),
      columns,
      rowKey: 'id',
      summaryFields: [],
      pinnedOf: () => false,
      hiddenOf,
      summaryOf: () => null,
    });

    expect(renderedCount(rows)).toBe(1);

    const table = tableController({ columnFields: columns, hiddenOf });
    render(
      <ColumnSettings
        table={table}
        fields={INTERLEAVED_FIELDS.slice(0, 4)}
        fieldGroups={INTERLEAVED_GROUPS}
        rowKey="id"
      />,
    );
    await user.click(screen.getByRole('button', { name: /Columns/ }));

    // `Not pinned` (`scrolling`) is omitted; only `Pinned left` and `Not shown`
    // (with its catalogue groups) render.
    expect(
      document.querySelector(
        '[data-slot="column-region"][data-region="scrolling"]',
      ),
    ).toBeNull();
    expect(headings()).toEqual([
      'Pinned left',
      'Not shown',
      'Basic',
      'Status',
      'Time',
    ]);
    expect(listed()).toEqual(['id', 'title', 'state', 'createdAt']);
  });

  it('keeps keyboard focus on the row when pinning or hiding/showing a column (#9930)', async () => {
    const user = userEvent.setup();
    function LiveColumns() {
      const [pinned, setPinned] = useState<ReadonlySet<string>>(
        () => new Set(),
      );
      const [hidden, setHidden] = useState<ReadonlySet<string>>(
        () => new Set(),
      );
      const columnFields = ['id', 'title', 'state'];
      const table = tableController({
        columnFields,
        pinnedOf: field => pinned.has(field),
        hiddenOf: field => hidden.has(field),
        setPinned: (field, on) =>
          setPinned(prev => {
            const next = new Set(prev);
            if (on) next.add(field);
            else next.delete(field);
            return next;
          }),
        setColumns: visible =>
          setHidden(
            new Set(columnFields.filter(field => !visible.includes(field))),
          ),
      });
      return (
        <ColumnSettings
          table={table}
          fields={INTERLEAVED_FIELDS.slice(0, 3)}
          fieldGroups={INTERLEAVED_GROUPS}
          rowKey="id"
        />
      );
    }

    render(<LiveColumns />);
    await user.click(screen.getByRole('button', { name: /Columns/ }));

    // Pin Title -> moves from scrolling to pinned; focus stays on Pin Title.
    const pinTitle = screen.getByRole('button', { name: 'Pin Title' });
    pinTitle.focus();
    await user.keyboard('{Enter}');
    expect(document.activeElement).toBe(
      screen.getByRole('button', { name: 'Pin Title' }),
    );

    // Hide Title -> moves from pinned to hidden; focus stays on Show Title checkbox.
    const showTitle = screen.getByRole('checkbox', { name: 'Show Title' });
    showTitle.focus();
    await user.keyboard(' ');
    expect(document.activeElement).toBe(
      screen.getByRole('checkbox', { name: 'Show Title' }),
    );

    // Show Title again -> moves back to pinned; focus stays on Show Title checkbox.
    await user.keyboard(' ');
    expect(document.activeElement).toBe(
      screen.getByRole('checkbox', { name: 'Show Title' }),
    );
  });
});
