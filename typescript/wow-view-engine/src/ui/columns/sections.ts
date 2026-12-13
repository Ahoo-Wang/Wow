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

import type { FieldGroupDefinition } from '../../model/index.js';
import { fieldGroups } from '../../filter/index.js';
import {
  regionRows,
  type ColumnRegion,
  type ColumnSettingRow,
} from './rows.js';

/**
 * One block of rows inside an area: the catalogue group it is listed under,
 * or none for the rows no group lists.
 */
interface ColumnSection {
  group: FieldGroupDefinition | undefined;
  rows: ColumnSettingRow[];
}

/**
 * One region's rows as the panel draws them — flat in table order for the
 * two visible areas (`pinned` and `scrolling`), and grouped by the
 * definition's catalogue (`fieldGroups`) inside `hidden` when groups exist.
 *
 * Visible columns are never partitioned by `fieldGroups`: `pinned` and
 * `scrolling` mirror the drawn `<table>` 1:1 so displayed order matches
 * `<thead>` and drag/keyboard reorder moves freely across every scrolling
 * column regardless of which catalogue group declared it.
 *
 * Inside `hidden`, columns are not part of the drawn table order — the user
 * is picking fields to turn on — so `fieldGroups` lays them out the same
 * way every other field picker does (`FieldChecklist`, `FieldMenu`,
 * `SortSettings`): ungrouped fields first and without a heading, then each
 * declared group in the definition's order and in its own `fields` order,
 * omitting empty groups.
 */
export function columnSections(
  rows: readonly ColumnSettingRow[],
  region: ColumnRegion,
  groups: readonly FieldGroupDefinition[],
): ColumnSection[] {
  const own = regionRows(rows, region);
  if (own.length === 0) return [];
  if (region !== 'hidden' || groups.length === 0)
    return [{ group: undefined, rows: own }];
  return fieldGroups(own, groups, row => row.field).map(entry => ({
    group: entry.group,
    rows: entry.items,
  }));
}

/**
 * The rows a search keeps: the ones whose word contains what was typed,
 * ignoring case.
 *
 * Matched on the word the row wears rather than on the field name — that is
 * what the reader is looking at, and it is the only one of the two a
 * definition translates. Every row carries one: a broken column has no
 * label to show, so it wears its own field name.
 *
 * What it does **not** do is change the list: the rows it keeps are in the
 * order they came in, hidden columns among them, so a search can neither
 * reorder a table nor lose a column that happens to be switched off
 * (D17-8). Everything the panel counts — the last column that may not be
 * hidden, where a move lands — is counted over the whole list, never over
 * this one.
 */
export function matchingRows(
  rows: readonly ColumnSettingRow[],
  query: string,
): ColumnSettingRow[] {
  const needle = query.trim().toLocaleLowerCase();
  if (needle === '') return [...rows];
  return rows.filter(row => row.label.toLocaleLowerCase().includes(needle));
}
