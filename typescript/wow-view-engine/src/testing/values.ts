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
  doubleHolds,
  exactDecimalAverage,
  exactDecimalBucket,
  exactDecimalSum,
  isExactNumberText,
  settleExact,
} from '../model/values.js';

const BMP_UPPER_START = 0xe000;
const SURROGATES = 0xdfff - 0xd800 + 1;
const BMP_UPPER_SIZE = 0xffff - BMP_UPPER_START + 1;
const ISO_DATE = /^\d{4}-\d{2}-\d{2}(?:[T\s].*)?$/;

function codePointRank(unit: number): number {
  if (unit >= BMP_UPPER_START) return unit - SURROGATES;
  if (unit >= 0xd800) return unit + BMP_UPPER_SIZE;
  return unit;
}

/**
 * Compares two strings by Unicode code point order (matching UTF-8 / `COLLATE "C"`
 * and Kotlin `ValueOrder.compareCodePoints`): characters above U+FFFF (surrogate
 * pairs) sort after U+E000..U+FFFF instead of before them.
 */
export function compareCodePoints(left: string, right: string): number {
  const shorter = Math.min(left.length, right.length);
  for (let index = 0; index < shorter; index += 1) {
    const leftUnit = left.charCodeAt(index);
    const rightUnit = right.charCodeAt(index);
    if (leftUnit !== rightUnit)
      return codePointRank(leftUnit) - codePointRank(rightUnit);
  }
  return left.length - right.length;
}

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

/**
 * All values stored at a dotted path below `document`, descending through
 * arrays of objects (matching Kotlin `InMemoryValues.valuesAt`).
 */
export function valuesAt(document: unknown, path: string): unknown[] {
  return path.split('.').reduce<unknown[]>(
    (found, segment) =>
      found.flatMap(node => {
        if (node === null || typeof node !== 'object') return [];
        if (Array.isArray(node)) {
          const items: readonly unknown[] = node;
          const index = /^\d+$/.test(segment) ? Number(segment) : -1;
          if (index >= 0 && index < items.length) return [items[index]];
          return items
            .filter(
              (item): item is RecordData =>
                item !== null &&
                typeof item === 'object' &&
                !Array.isArray(item),
            )
            .flatMap(item => (segment in item ? [item[segment]] : []));
        }
        return segment in (node as RecordData)
          ? [(node as RecordData)[segment]]
          : [];
      }),
    [document],
  );
}

/** Unwraps array values into their scalar elements (matching Kotlin `flattened`). */
export function flattened(values: readonly unknown[]): unknown[] {
  return values.flatMap((value): unknown[] =>
    Array.isArray(value) ? (value as unknown[]) : [value],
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
 * The ordering value for `FIRST` / `LAST`: the named `orderBy` field (numbers,
 * exact number texts past double precision, ISO date instants, or strings in
 * code-point order), or a snapshot's `lastEventTime` / event stream's
 * `commitTime` when omitted.
 */
export function orderValueOf(
  unit: unknown,
  orderBy?: string,
  exactAsNumbers = false,
): number | string | boolean | null {
  if (orderBy === undefined) {
    return instantOf(
      valueAt(unit, 'lastEventTime') ?? valueAt(unit, 'commitTime'),
    );
  }
  const raw = valueAt(unit, orderBy);
  if (raw === null || raw === undefined) return null;
  if (exactAsNumbers) {
    const exact = exactHeldNumber(raw);
    if (exact !== null) return exact;
  } else if (typeof raw === 'number') {
    return Number.isFinite(raw) ? raw : null;
  }
  if (typeof raw === 'string')
    return ISO_DATE.test(raw) ? (instantOf(raw) ?? raw) : raw;
  if (typeof raw === 'boolean') return raw;
  return null;
}

/**
 * A finite JS `number`, or an exact number text that a double or JS safe
 * integer cannot hold without loss (`!doubleHolds`, or an integer past
 * `Number.MAX_SAFE_INTEGER`) — the exact string encodings `wow-client`
 * produces for numeric fields (`pastDoubles` / `pastSafeIntegers`). Plain
 * digit strings like `'10'` or `'9'` return `null` so untyped sorts, ranges
 * and `orderBy` keep them as text.
 */
export function exactHeldNumber(value: unknown): number | `${number}` | null {
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  if (!isExactNumberText(value)) return null;
  if (!doubleHolds(value)) return value;
  return !value.includes('.') && !Number.isSafeInteger(Number(value))
    ? value
    : null;
}

/**
 * Whether a column's values represent exact-held numbers (numbers and/or
 * exact number texts past double or safe-integer precision, with at least one
 * such text and no plain non-exact string). A text column holding `'1001'`
 * beside an 18-digit code `'202601010000000001'` contains a plain string and
 * returns `false`, keeping every value in Unicode code-point order. Without a
 * schema, a column whose visible values are all long integer strings is
 * indistinguishable from an int64 column and orders numerically.
 */
export function isExactNumberColumn(values: Iterable<unknown>): boolean {
  let hasExactText = false;
  for (const raw of values) {
    const items = Array.isArray(raw) ? raw : [raw];
    for (const value of items) {
      if (value === null || value === undefined || typeof value === 'number')
        continue;
      if (typeof value === 'string' && exactHeldNumber(value) !== null) {
        hasExactText = true;
        continue;
      }
      return false;
    }
  }
  return hasExactText;
}

/** Order of two finite numbers or exact-held number texts, fast-pathing doubles. */
export function compareHeldNumbers(
  left: number | `${number}`,
  right: number | `${number}`,
): number {
  if (typeof left === 'number' && typeof right === 'number')
    return left < right ? -1 : left > right ? 1 : 0;
  return compareNumbers(left, right);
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
 * `SUM`, `AVG`, `MIN`, `MAX` and `HISTOGRAM` so exact decimals and integers
 * past 2^53 keep their precision (#9136, #10459).
 */
export function exactNumberOf(value: unknown): number | `${number}` | null {
  if (Array.isArray(value))
    return value.length === 1 ? exactNumberOf(value[0]) : null;
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  return isExactNumberText(value) ? value : null;
}

/** MongoDB's order of the BSON types a JSON document holds: null first. */
function typeRank(value: unknown, exactAsNumbers: boolean): number {
  if (value === null || value === undefined) return 0;
  if (
    typeof value === 'number' ||
    (exactAsNumbers && exactHeldNumber(value) !== null)
  )
    return 1;
  if (typeof value === 'string') return 2;
  if (Array.isArray(value)) return 4;
  if (typeof value === 'object') return 3;
  return 5;
}

/**
 * Two values in Wow's total order: BSON type rank (null first, numbers before
 * strings), numbers by value, and strings by Unicode code point. When
 * `exactAsNumbers` is true (a numeric column carrying exact number text past
 * double or safe-integer precision), exact number texts join the number rank
 * and compare as exact decimals.
 */
export function compareValues(
  left: unknown,
  right: unknown,
  exactAsNumbers = false,
): number {
  const ranks =
    typeRank(left, exactAsNumbers) - typeRank(right, exactAsNumbers);
  if (ranks !== 0) return ranks;
  if (left === null || left === undefined) return 0;
  if (exactAsNumbers) {
    const leftNum = exactHeldNumber(left);
    if (leftNum !== null)
      return compareHeldNumbers(leftNum, exactHeldNumber(right)!);
  } else if (typeof left === 'number') {
    const b = right as number;
    return left < b ? -1 : left > b ? 1 : 0;
  }
  if (typeof left === 'string') return compareCodePoints(left, right as string);
  if (typeof left === 'boolean') return Number(left) - Number(right);
  if (Array.isArray(left)) {
    const other = right as unknown[];
    const shorter = Math.min(left.length, other.length);
    for (let index = 0; index < shorter; index += 1) {
      const by = compareValues(left[index], other[index], exactAsNumbers);
      if (by !== 0) return by;
    }
    return left.length - other.length;
  }
  if (typeof left === 'object') {
    const leftEntries = Object.entries(left);
    const rightEntries = Object.entries(right as object);
    const shorter = Math.min(leftEntries.length, rightEntries.length);
    for (let index = 0; index < shorter; index += 1) {
      const byKey = compareCodePoints(
        leftEntries[index][0],
        rightEntries[index][0],
      );
      if (byKey !== 0) return byKey;
      const byVal = compareValues(
        leftEntries[index][1],
        rightEntries[index][1],
        exactAsNumbers,
      );
      if (byVal !== 0) return byVal;
    }
    return leftEntries.length - rightEntries.length;
  }
  return compareCodePoints(JSON.stringify(left), JSON.stringify(right));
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
 * everything else falls back to Wow's total value order.
 */
export function compareNumericValues(left: unknown, right: unknown): number {
  if (isNumericValue(left) && isNumericValue(right))
    return compareNumbers(left, right);
  return compareValues(left, right);
}

/**
 * The sort key of `path` on `document` in `ascending` order (matching Kotlin
 * `InMemoryValues.sortKey`): arrays sort by their least element ascending (with
 * `null` lowest) and their greatest element descending; empty arrays sort as `null`.
 */
export function sortKeyOf(
  document: RecordData,
  path: string,
  ascending: boolean,
  exactAsNumbers = false,
): unknown {
  const elements = flattened(valuesAt(document, path));
  if (
    ascending &&
    elements.some(element => element === null || element === undefined)
  )
    return null;
  const present = elements.filter(
    element => element !== null && element !== undefined,
  );
  if (present.length === 0) return null;
  let best = present[0];
  for (let index = 1; index < present.length; index += 1) {
    const next = present[index];
    const order = compareValues(next, best, exactAsNumbers);
    if (ascending ? order < 0 : order > 0) best = next;
  }
  return best;
}

function compareOptionalText(left: unknown, right: unknown): number {
  if (typeof left === 'string' && typeof right === 'string')
    return compareCodePoints(left, right);
  return compareValues(left, right);
}

/**
 * Record-key tie order for `ANY`, `FIRST`, and `LAST` (#10459): compares
 * `aggregateId` and `tenantId` strictly as text by Unicode code point (never
 * numerically), then `version` (whenever present on a snapshot or event
 * stream), read from each unit's root record. Missing key fields sort
 * null-first; returns `0` when all three tie (or are absent on both records),
 * leaving input array order to decide.
 */
export function tieOrder(
  left: RecordData,
  right: RecordData,
  rootOf: ReadonlyMap<RecordData, RecordData>,
): number {
  const leftRecord = rootOf.get(left) ?? left;
  const rightRecord = rootOf.get(right) ?? right;
  if (leftRecord === rightRecord) return 0;
  const byAggregate = compareOptionalText(
    leftRecord.aggregateId,
    rightRecord.aggregateId,
  );
  if (byAggregate !== 0) return byAggregate;
  const byTenant = compareOptionalText(
    leftRecord.tenantId,
    rightRecord.tenantId,
  );
  if (byTenant !== 0) return byTenant;
  return compareValues(leftRecord.version, rightRecord.version);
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
 * `AVG` of a plain field in exact 34-digit decimal arithmetic (#10459): kept
 * as exact decimal text through HAVING and sorting, then converted to the
 * nearest finite double when answering rows.
 */
export function avgField(
  members: readonly RecordData[],
  field: string,
): `${number}` | null {
  const values: (number | `${number}`)[] = [];
  for (const unit of members) {
    const value = exactNumberOf(valueAt(unit, field));
    if (value !== null) values.push(value);
  }
  return exactDecimalAverage(values);
}

/** Plain-field histogram bucket as exact decimal text (#10459). */
export function histogramBucket(
  value: unknown,
  interval: number,
): `${number}` | null {
  const exact = exactNumberOf(value);
  return exact === null ? null : exactDecimalBucket(exact, interval);
}

/**
 * `MIN` / `MAX` of a plain field: exact numbers and exact number texts compare
 * as decimals (`compareNumbers`, #9136), and other strings (such as ISO
 * timestamps) compare in code point order. Null and missing fields are skipped;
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
