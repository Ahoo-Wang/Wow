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
  columnPinned,
  isFieldlessKind,
  summaryFunctionsOf,
  type FieldDefinition,
  type SummaryFunction,
} from '../../model/index.js';

/**
 * The three regions the column settings list columns under: what is held
 * against the left edge (`pinned`), what scrolls (`scrolling`), and what is
 * currently hidden (`hidden`).
 *
 * The two visible areas mirror the table's layout (`projectRecord`, D19)
 * 1:1 — `pinned` (with the row key first) followed by `scrolling` — so the
 * displayed list is always the exact order `<table>` draws and cross-group
 * drag-and-drop works freely across the whole scrolling area. Hidden
 * columns (both switched-off config columns that keep their slot under
 * D17-8 and unplaced fields the config has never named) live in `hidden`,
 * where `fieldGroups` organizes them as a picker catalogue without
 * disturbing the table's column order.
 *
 * There is no right-pinned area, because the table's right edge is not a
 * pinning anybody chose: it holds the host's action column, or — where
 * there is none — whichever column happens to be drawn last (D13). Neither
 * of those is a row in this list.
 */
export type ColumnRegion = 'pinned' | 'scrolling' | 'hidden';

/** The regions in the order the column settings panel lists them. */
export const REGIONS: readonly ColumnRegion[] = [
  'pinned',
  'scrolling',
  'hidden',
];

/** The two table areas in the order `projectRecord` draws them. */
const TABLE_AREAS = ['pinned', 'scrolling'] as const;
type TableArea = (typeof TABLE_AREAS)[number];

/** One line of the column settings, with everything its controls need. */
export interface ColumnSettingRow {
  /** The field's name. */
  field: string;
  label: string;
  region: ColumnRegion;
  /** Whether the table shows this column. */
  visible: boolean;
  /**
   * Whether the config knows this column, and it therefore has a place in
   * the table's order.
   *
   * It is not `visible`: a column switched off keeps its entry in
   * `table.columns` (D17-8), so its config slot, width and remembered
   * pinning survive while it is listed under `hidden`, and switching it
   * back on restores it in place. A summary-only row (D17-9) is shown and
   * is in no column list at all. What else has no place is a field the
   * definition offers that the config has never mentioned — it joins the
   * end of the list when it is switched on.
   */
  placed: boolean;
  /** Whether the config holds this column against the left edge. */
  pinned: boolean;
  /**
   * The row key — the one column whose place is decided for the user rather
   * than by them, and so the one row whose checkbox and pin toggle are
   * shown in the state they are in and disabled: a row without the key is a
   * row nobody can read (D13), and the key leads the held area for the same
   * reason. A control that silently does nothing is worse than one that
   * says it cannot.
   */
  primary: boolean;
  /**
   * Summary functions this column really offers: what the field declares,
   * less what its values cannot answer (`summaryFunctionsOf`). The select
   * has to stop offering exactly where admission starts refusing, or a pick
   * is taken here and then blocks the query and the save.
   */
  functions: readonly SummaryFunction[];
  /**
   * How this column reads its cells — the field's own `cell`, else its
   * kind's. It is what names the functions in the column's vocabulary: the
   * earliest of a date column, the smallest of a number one
   * (`summaryFunctionKey`). Absent on a row that is not a column at all.
   */
  cell?: string;
  /** The function the config summarises this column with, if any. */
  summary: SummaryFunction | null;
  /** Whether this row may be dragged or moved with the arrow keys. */
  movable: boolean;
  /**
   * True for a column the definition no longer offers — a field it dropped,
   * or one whose kind is a handle rather than something a row holds.
   *
   * It is listed precisely because it is broken: `validateRecord` refuses
   * the config over it, which blocks the query and the save, and a row that
   * is not in the list is a column nobody can take out. It carries no
   * controls but its checkbox, which is the repair.
   */
  broken: boolean;
  /**
   * True for a broken row that is not a column at all: nothing but
   * `config.summaries` names the field (D17-9).
   *
   * It is `visible` because the setting it stands for is in force, but it is
   * in no table order and in no column list — unticking it takes the summary
   * out and touches no column.
   */
  summaryOnly: boolean;
}

interface ColumnSettingInput {
  /** The definition's fields, in its order. */
  fields: readonly FieldDefinition[];
  /** The draft's columns, in the order the table shows them. */
  columns: readonly string[];
  /** The field holding each row's identity, when the definition declares one. */
  rowKey?: string;
  /** Every field `config.summaries` names, in the order it names them. */
  summaryFields: readonly string[];
  pinnedOf(field: string): boolean;
  /** Whether the config has this column switched off. */
  hiddenOf(field: string): boolean;
  summaryOf(field: string): SummaryFunction | null;
}

/**
 * Every column the settings can offer, preserving config order for placed
 * columns and definition order for unplaced fields.
 *
 * The config's columns come first, **switched-off ones among them**: a
 * column the user hid keeps its entry and therefore its config slot and
 * remembered pinning (D17-8), while `region` routes it to `'hidden'` so the
 * visible `'pinned'` and `'scrolling'` regions match the drawn `<table>`
 * 1:1. After them come the summaries that are not columns at all (D17-9),
 * and then the fields that could be columns and are not — neither has a
 * place in `table.columns`, and a field joins the end of the list when it
 * is switched on. Field-less kinds (a search box, a tenant handle) are left
 * out entirely: their name addresses an editor, not something a row holds,
 * so a column on one would be empty for every record ever shown.
 */
export function columnSettingRows(
  input: ColumnSettingInput,
): ColumnSettingRow[] {
  const candidates = input.fields.filter(field => !isFieldlessKind(field.kind));
  const byName = new Map(candidates.map(field => [field.name, field]));
  const seen = new Set<string>();
  // In the order the table shows them, and one row per column: a config
  // that lists a field twice is two columns claiming one identity, and one
  // checkbox takes both of them out.
  const placed = input.columns.flatMap(name => {
    if (seen.has(name)) return [];
    seen.add(name);
    const field = byName.get(name);
    return [field ? row(field, true, input) : broken(name, input)];
  });
  // A summary may name a field that is neither a column nor something the
  // definition still declares. `validateSummaries` refuses the config over
  // it, which blocks the query and the save, and until this row existed
  // nothing on screen could take it back: the settings list columns, and
  // this is not one (D17-9). Listed next to the broken columns, because it
  // is the same kind of leftover and wears the same repair.
  const orphans = [...new Set(input.summaryFields)]
    .filter(name => !seen.has(name) && !byName.has(name))
    .map(name => broken(name, input, true));
  const unplaced = candidates
    .filter(field => !seen.has(field.name))
    .map(field => row(field, false, input));

  // The host's action column is **not** listed. It is a render slot rather
  // than a column the config names, it is always last and always held
  // against the right edge (D13), and none of that is part of "how do I
  // want to look at this" (D19) — so its row carried four controls nobody
  // could press, which is noise rather than an explanation.
  return [...placed, ...orphans, ...unplaced];
}

/**
 * A column the definition no longer offers, listed so it can be taken out.
 *
 * There is no label to show — the field is gone — so it wears its own name,
 * and it carries no control but its checkbox: ordering, pinning and
 * summarising a column that cannot render are all answers to a question
 * nobody asked. Hiding it is the repair, and `setColumns` takes its summary
 * with it.
 *
 * `summaryOnly` is the same row for a field that is not a column either —
 * only a summary names it — where the checkbox removes that summary alone.
 */
function broken(
  field: string,
  input: ColumnSettingInput,
  summaryOnly = false,
): ColumnSettingRow {
  const placed = !summaryOnly;
  return {
    field,
    label: field,
    region: 'scrolling',
    primary: false,
    // A broken column can be switched off like any other — and unlike any
    // other, switching it off takes it out of the config rather than hiding
    // it, because a column the definition dropped has nowhere to come back
    // to. A summary-only row is not a column at all, so it is shown because
    // the setting it stands for is in force, and it is in no column order:
    // `placed` is what keeps it out of the one the panel writes back.
    visible: summaryOnly || !input.hiddenOf(field),
    placed,
    // Carry the remembered pin so `placedOf` keeps a broken column in its
    // saved config slot when pinned columns reorder, while `region` keeps it
    // listed in `scrolling` for repair (#9219). A summary-only row is not a
    // column and holds no pin.
    pinned: placed && columnPinned(input.pinnedOf(field)),
    functions: [],
    summary: input.summaryOf(field),
    movable: false,
    broken: true,
    summaryOnly,
  };
}

function row(
  field: FieldDefinition,
  placed: boolean,
  input: ColumnSettingInput,
): ColumnSettingRow {
  const visible = placed && !input.hiddenOf(field.name);
  const primary = field.name === input.rowKey;
  // The key shows the pinning it is held by rather than what the config
  // happens to say, so the two never disagree on screen. The rest is read
  // through `columnPinned` even though the controller already normalises
  // it: the area a row is listed in is computed from this, and the panel is
  // the second line of defence for a config that stored `pinned: 'left'`.
  //
  // A field with no place in the config is held nowhere, the key included:
  // the table is not drawing it at all, so a pin toggle reading "pinned"
  // over a row listed among the scrolling ones would be two answers to one
  // question.
  const pinned =
    placed && (primary || columnPinned(input.pinnedOf(field.name)));
  // Visible columns sit in the table area their pinning asks for so the
  // visible lists match `<table>` 1:1; every switched-off or unplaced
  // field sits in `hidden`, keeping its remembered `pinned` and config
  // slot intact for when it is switched back on (D17-8).
  const region: ColumnRegion = !visible
    ? 'hidden'
    : pinned
      ? 'pinned'
      : 'scrolling';
  return {
    field: field.name,
    label: field.label,
    region,
    visible,
    placed,
    pinned,
    primary,
    functions: summaryFunctionsOf(field),
    cell: field.cell ?? field.kind,
    summary: input.summaryOf(field.name),
    // Only visible non-primary columns can be reordered: hidden rows sit
    // outside the table order under `Not shown`, and the row key always
    // leads the pinned area.
    movable: visible && !primary,
    broken: false,
    summaryOnly: false,
  };
}

/**
 * The rows of one region, in the order they are shown.
 *
 * Inside `pinned`, the row key always leads so the displayed order matches
 * `projectRecord` 1:1 even when a config lists another pinned column first.
 */
export function regionRows(
  rows: readonly ColumnSettingRow[],
  region: ColumnRegion,
): ColumnSettingRow[] {
  const own = rows.filter(entry => entry.region === region);
  if (region !== 'pinned') return own;
  return [
    ...own.filter(entry => entry.primary),
    ...own.filter(entry => !entry.primary),
  ];
}

/** The fields that may be dragged in one area, in their current order. */
export function movableFields(
  rows: readonly ColumnSettingRow[],
  region?: ColumnRegion,
): string[] {
  return rows
    .filter(
      entry =>
        entry.movable && (region === undefined || entry.region === region),
    )
    .map(entry => entry.field);
}

/** The area a field is listed in, or `null` when it is not listed. */
export function regionOf(
  rows: readonly ColumnSettingRow[],
  field: string,
): ColumnRegion | null {
  return rows.find(entry => entry.field === field)?.region ?? null;
}

/** The columns the table actually draws, in the order it draws them. */
function rendered(rows: readonly ColumnSettingRow[]): ColumnSettingRow[] {
  return [
    ...regionRows(rows, 'pinned'),
    ...regionRows(rows, 'scrolling'),
  ].filter(entry => entry.visible && !entry.broken);
}

/**
 * How many columns the table draws, which is what a position is counted
 * against. A broken column is not one of them — `projectRecord` leaves it
 * out — and neither is the host's action column, which is a render slot
 * this list does not carry a row for (D19).
 */
export function renderedCount(rows: readonly ColumnSettingRow[]): number {
  return rendered(rows).length;
}

/** Where a field sits among the columns the table draws, counted from 1. */
export function renderedIndex(
  rows: readonly ColumnSettingRow[],
  field: string,
): number {
  return rendered(rows).findIndex(entry => entry.field === field) + 1;
}

/**
 * The whole table's column order after one move, or `null` when the move
 * changes nothing — the end of an area, a hidden row, an unknown field, a
 * drop on the row it started from.
 *
 * The move happens inside the row's own visible table area — a column joins
 * the other one by being pinned, never by being carried there
 * (`columnDrop`) — and the answer covers every column the config knows, the
 * switched-off ones among them, partitioned by the two config table areas
 * (pinned with the row key first, then scrolling). Non-movable placed rows
 * — the row key, broken columns, and switched-off placed columns — keep
 * their exact config slots while the visible movable columns permute around
 * them, so what is saved and what `projectRecord` draws stay aligned and
 * hidden columns keep the slots and remembered pins they will come back to
 * (D17-8). Unplaced fields and summary-only rows are never emitted.
 */
export function reorderColumns(
  rows: readonly ColumnSettingRow[],
  field: string,
  toIndex: number,
): string[] | null {
  const region = regionOf(rows, field);
  if (region === null || region === 'hidden') return null;
  const movable = movableFields(rows, region);
  const from = movable.indexOf(field);
  if (from < 0 || toIndex < 0 || toIndex >= movable.length || toIndex === from)
    return null;
  const rest = movable.filter((_name, index) => index !== from);
  const moved = [...rest.slice(0, toIndex), field, ...rest.slice(toIndex)];
  let at = 0;
  return TABLE_AREAS.flatMap(area => {
    const placed = placedOf(rows, area);
    return area === region
      ? placed.map(name => (movable.includes(name) ? moved[at++] : name))
      : placed;
  });
}

/**
 * The config columns belonging to one table area (pinned or scrolling), in
 * config order with the row key leading `pinned` — switched-off placed
 * columns included, because a hidden column keeps its slot and remembered
 * pinning in `table.columns` (D17-8) and the order written back preserves
 * them in place.
 *
 * What is *not* one of them is a row that is in no column list: a
 * summary-only row (D17-9) and a field the config has never mentioned are
 * both listed and neither is placed, and letting either into an order that
 * is written straight back would turn it into a column the user never
 * added.
 */
function placedOf(
  rows: readonly ColumnSettingRow[],
  area: TableArea,
): string[] {
  const own = rows.filter(
    entry => entry.placed && (area === 'pinned' ? entry.pinned : !entry.pinned),
  );
  const ordered =
    area === 'pinned'
      ? [
          ...own.filter(entry => entry.primary),
          ...own.filter(entry => !entry.primary),
        ]
      : own;
  return ordered.map(entry => entry.field);
}

/** Where a field sits among the movable rows of its own area, or -1. */
export function movableIndex(
  rows: readonly ColumnSettingRow[],
  field: string,
): number {
  const region = regionOf(rows, field);
  return region === null ? -1 : movableFields(rows, region).indexOf(field);
}
