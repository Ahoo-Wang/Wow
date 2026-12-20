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
 * The records of a pressed action (#9963): as they were pressed, which is
 * what the dialog is over and what `run` is handed, and the newest read of
 * each, which is only asked whether it still takes the action.
 */

import { useCallback, useEffect, useMemo, useRef, type RefObject } from 'react';
import type { RecordKey } from '../model/index.js';
import type { RecordRow } from '../record/index.js';
import { rowNameOf } from '../record/path.js';
import type { ActionConfirm, ActionPlace } from '../runtime/actions.js';

export type RowOf = (key: RecordKey) => RecordRow | undefined;

/** The records of a press by key, as they were pressed. */
export function pressedRowOf(pressed: readonly RecordRow[]): RowOf {
  const rows = new Map(pressed.map(row => [row.key, row]));
  return key => rows.get(key);
}

/** The records of `keys` that `rowOf` holds, in their order. */
export function rowsHeld(
  keys: readonly RecordKey[],
  rowOf: RowOf,
): readonly RecordRow[] {
  return keys.map(rowOf).filter((row): row is RecordRow => row !== undefined);
}

/**
 * What the dialog and the outcome line call the records a command is for,
 * where the definition names rows.
 */
export function namesOf(
  keys: readonly RecordKey[],
  rowOf: RowOf,
  rowName: string | undefined,
): ReadonlyMap<RecordKey, string> | undefined {
  return rowName === undefined
    ? undefined
    : new Map(
        keys.map(key => [
          key,
          rowNameOf(rowOf(key) ?? { key, data: {} }, rowName),
        ]),
      );
}

/**
 * The words a run's name is said with: the question's own values and the
 * option picked, and where the question names its answer (`action`), the
 * count and the one record it was answered for, as the answer's button said
 * them — a host's value of that name is not said.
 */
export function answerValues(
  confirm: ActionConfirm | null,
  answered: readonly RecordKey[],
  names: ReadonlyMap<RecordKey, string> | undefined,
  value: string | null,
): Record<string, string> {
  const values: Record<string, string> = { ...confirm?.values };
  if (confirm?.action !== undefined) {
    values.count = String(answered.length);
    if (answered.length === 1)
      values.record = names?.get(answered[0]) ?? String(answered[0]);
  }
  if (value !== null) values.value = value;
  return values;
}

/** The newest read of each record a surface holds. */
export interface NewestRecords {
  /** The one an action is offered by: the page's row where it has one. */
  rowOf: RowOf;
  /** The one a press at `place` is asked of again. */
  newestAt: (place: ActionPlace) => RowOf;
  /** `newestAt` now: a run outlasts the render it started in. */
  newest: RefObject<(place: ActionPlace) => RowOf>;
}

/**
 * The newest reads of the records pressed, of the detail's (`also`) and of
 * the page's. The detail reads its record whole, after the page: its own
 * read speaks for a press there, not the page's row, which is older and
 * holds only the columns shown.
 */
export function useNewestRecords(
  pressed: readonly RecordRow[],
  also: readonly RecordRow[],
  rows: readonly RecordRow[],
): NewestRecords {
  const known = useMemo(
    () => new Map([...pressed, ...also, ...rows].map(row => [row.key, row])),
    [pressed, also, rows],
  );
  const rowOf = useCallback((key: RecordKey) => known.get(key), [known]);
  const newestAt = useCallback(
    (place: ActionPlace): RowOf =>
      key =>
        (place === 'detail' ? also.find(row => row.key === key) : undefined) ??
        rowOf(key),
    [also, rowOf],
  );
  const newest = useRef(newestAt);
  useEffect(() => {
    newest.current = newestAt;
  }, [newestAt]);
  return { rowOf, newestAt, newest };
}
