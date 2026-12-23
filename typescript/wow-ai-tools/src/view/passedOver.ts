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
 * What a call names that a record view does not have: a column, a lane, a row.
 * The rest of the call runs, and the answer says what of it was passed over.
 */

import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { formatBoundedList, formatUnknownArg, isRecordObject } from './text.js';

/** What of `names` is none that `isKnown`, each said once. */
function unknownAmong(
  names: unknown,
  isKnown: (name: unknown) => boolean,
): string[] {
  const list: readonly unknown[] = Array.isArray(names) ? names : [];
  return [
    ...new Set(list.filter(name => !isKnown(name)).map(formatUnknownArg)),
  ];
}

/** Of the columns a call shows, hides, orders or pins: those with no field. */
export function unknownColumns(
  columns: unknown,
  validFields: ReadonlySet<string>,
): string[] {
  if (!isRecordObject(columns)) return [];
  const unknown = unknownAmong(
    ['show', 'hide', 'order', 'pin', 'unpin'].flatMap(op =>
      Array.isArray(columns[op]) ? (columns[op] as readonly unknown[]) : [],
    ),
    name => typeof name === 'string' && validFields.has(name),
  );
  return unknown.length === 0
    ? []
    : [
        `The view has no field for the columns ${formatBoundedList(unknown)}, which were passed over.`,
      ];
}

/** That the board shows no lane `laneId` with more cards than it has loaded. */
export function unknownLane(
  runtime: RecordViewRuntime,
  laneId: string,
): string[] {
  const data = runtime.getSnapshot().result?.data;
  const lanes = data?.kind === 'record' ? data.view.lanes : undefined;
  return lanes?.find(lane => lane.id === laneId)?.next
    ? []
    : [
        `No more cards were loaded: the view shows no lane "${laneId}" that has more.`,
      ];
}

/** Of the rows a call selected: those that are not on the page. */
export function unselectedKeys(
  runtime: RecordViewRuntime,
  keys: unknown,
): string[] {
  const selected = new Set<unknown>(runtime.getSnapshot().selection);
  const missed = unknownAmong(keys, key => selected.has(key));
  return missed.length === 0
    ? []
    : [
        `No row of this page has the keys ${formatBoundedList(missed)}, so they were not selected.`,
      ];
}
