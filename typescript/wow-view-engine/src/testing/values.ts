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

import dayjs from 'dayjs';
import type { RecordData } from '../model/record.js';
import {
  compareNumbers,
  exactDecimalSum,
  isExactNumberText,
  settleExact,
} from '../model/values.js';

/** A field of a document by its dotted path; `undefined` where the path ends early. */
export function valueAt(document: unknown, path: string): unknown {
  return path
    .split('.')
    .reduce<unknown>(
      (held, segment) =>
        held !== null && typeof held === 'object'
          ? (held as RecordData)[segment]
          : undefined,
      document,
    );
}

/** A time as epoch milliseconds, or `null` for what names no instant. */
export function instantOf(at: unknown): number | null {
  if (typeof at === 'number') return Number.isFinite(at) ? at : null;
  if (typeof at !== 'string') return null;
  const parsed = dayjs(at).valueOf();
  return Number.isFinite(parsed) ? parsed : null;
}

/**
 * The ordering instant for `FIRST` / `LAST`: the named `orderBy` field, or a
 * snapshot's `lastEventTime` / event stream's `commitTime` when omitted.
 */
export function orderInstantOf(unit: unknown, orderBy?: string): number | null {
  return instantOf(
    orderBy !== undefined
      ? valueAt(unit, orderBy)
      : (valueAt(unit, 'lastEventTime') ?? valueAt(unit, 'commitTime')),
  );
}

/**
 * The number a metric reads off one value, as `wow-mongo` reads it: a finite
 * number, a number's exact text parsed as a finite double, or the one number
 * of an array that holds exactly one — an array of several is no number; null
 * for anything else.
 */
export function numberOf(value: unknown): number | null {
  if (Array.isArray(value))
    return value.length === 1 ? numberOf(value[0]) : null;
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  if (isExactNumberText(value)) {
    const parsed = Number(value);
    return Number.isFinite(parsed) ? parsed : null;
  }
  return null;
}

/**
 * A finite number or a number's exact text, or the sole element of a
 * singleton array holding one; `null` for anything else. Used by plain-field
 * `SUM`, `MIN` and `MAX` so exact decimals and integers past 2^53 keep their
 * precision (#9136).
 */
export function exactNumberOf(value: unknown): number | `${number}` | null {
  if (Array.isArray(value))
    return value.length === 1 ? exactNumberOf(value[0]) : null;
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  return isExactNumberText(value) ? value : null;
}

/** MongoDB's order of the BSON types a JSON document holds: null first. */
function typeRank(value: unknown): number {
  if (value === null || value === undefined) return 0;
  if (typeof value === 'number') return 1;
  if (typeof value === 'string') return 2;
  if (Array.isArray(value)) return 4;
  if (typeof value === 'object') return 3;
  return 5;
}

/** Two values in MongoDB's order, which is the one `ANY`'s `$max` reads. */
export function compareValues(left: unknown, right: unknown): number {
  const ranks = typeRank(left) - typeRank(right);
  if (ranks !== 0) return ranks;
  const [a, b] =
    typeof left === 'number' ||
    typeof left === 'string' ||
    typeof left === 'boolean'
      ? [left, right as typeof left]
      : [JSON.stringify(left), JSON.stringify(right)];
  return a < b ? -1 : a > b ? 1 : 0;
}

export function mod(value: number, by: number): number {
  return ((value % by) + by) % by;
}

export function isNumericValue(value: unknown): value is number | `${number}` {
  return typeof value === 'number' || isExactNumberText(value);
}

/**
 * Compares two values for `MIN`/`MAX` or sorting exact metrics: exact numbers
 * and exact number texts compare as decimals (`compareNumbers`, #9136), and
 * everything else falls back to MongoDB's value order.
 */
export function compareNumericValues(left: unknown, right: unknown): number {
  if (isNumericValue(left) && isNumericValue(right))
    return compareNumbers(left, right);
  return compareValues(left, right);
}

/**
 * `SUM` of a plain field in exact decimal arithmetic (#9136): reads numbers
 * and exact number texts as the decimals they spell, returning a `number` when
 * a double holds the exact sum and exact text otherwise.
 */
export function sumField(
  members: readonly RecordData[],
  field: string,
): number | `${number}` | null {
  const values: (number | `${number}`)[] = [];
  for (const unit of members) {
    const value = exactNumberOf(valueAt(unit, field));
    if (value !== null) values.push(value);
  }
  if (values.length === 0) return null;
  return settleExact(exactDecimalSum(values));
}

/**
 * `MIN` / `MAX` of a plain field: exact numbers and exact number texts compare
 * as decimals (`compareNumbers`, #9136), and other strings (such as ISO
 * timestamps) compare in MongoDB's order. Null and missing fields are skipped;
 * an array counts as its one value, or not at all.
 */
export function extremeField(
  members: readonly RecordData[],
  field: string,
  greatest: boolean,
): unknown {
  let best: number | string | null = null;
  for (const unit of members) {
    const raw = valueAt(unit, field);
    const value = exactNumberOf(raw) ?? (typeof raw === 'string' ? raw : null);
    if (value === null) continue;
    const by = best === null ? 1 : compareNumericValues(value, best);
    if (greatest ? by > 0 : by < 0 || best === null) best = value;
  }
  return best;
}
