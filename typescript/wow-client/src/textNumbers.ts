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
 * Which numbers of a JSON value a client reads and writes as their exact
 * text: an `int64`, `bigint` or `decimal` field of a Manifest, which
 * JavaScript's `number` would round. The wire keeps JSON numbers (decision
 * D122); such a field is a `string` in the generated types, its digits
 * normalized to plain decimal spelling with its scale kept (exponents up to
 * 400 digits expanded, e.g. `1E-7` as `0.0000001`, `0E-8` as `0.00000000`). A
 * generated client carries the marks of its Manifest; a hand-written one writes
 * them in these forms:
 *
 * - `true`: this value is such a number — `{ price: true }`.
 * - Members: the marks of an object's members by name, `'*'` for every item
 *   of an array — `{ lines: { '*': { amount: true } } }`.
 * - {@link textNumbersMap}: the marks of a map's dynamic values, optionally
 *   beside declared members — `textNumbersMap(true)` or `textNumbersMap(true,
 *   { color: {} })`.
 * - Lazy, `() => marks`: marks read only when a value reaches them, for a
 *   recursive type — `const tree: TextNumbers = { amount: true, children:
 *   { '*': () => tree } }`.
 * - {@link textNumbersOr}: a number read exactly, or an object or array
 *   marked as given — `textNumbersOr({ amount: true })` for a `decimal |
 *   { amount: decimal }`.
 * - {@link textNumbersBy}: the marks of an object chosen by the string value
 *   of one of its members — `textNumbersBy('kind', { decimal: { amount: true
 *   } })` for a union its `kind` tells apart.
 */
export type TextNumbers =
  | true
  | (() => TextNumbers)
  | TextNumbersOr
  | TextNumbersByName
  | TextNumbersMap
  | { readonly [member: string]: TextNumbers };

/** The key of a {@link TextNumbersOr}: a symbol, so no member name is mistaken for it. */
const OR: unique symbol = Symbol('wow.textNumbersOr');

/** The key of a {@link TextNumbersByName}: a symbol, so no member name is mistaken for it. */
const BY: unique symbol = Symbol('wow.textNumbersBy');

/** The key of a {@link TextNumbersMap}: a symbol, so no member name is mistaken for it. */
const MAP: unique symbol = Symbol('wow.textNumbersMap');

/**
 * The key of the marks of a number read as its text only where a double
 * would not hold it: {@link pastSafeIntegers}. A symbol, so no member name
 * is mistaken for it; no caller writes it.
 */
const PAST_SAFE: unique symbol = Symbol('wow.textNumbersPastSafe');

/**
 * The key of the marks of a number read as its text only where a double
 * does not hold it: {@link pastDoubles}. A symbol, so no member name
 * is mistaken for it; no caller writes it.
 */
const PAST_DOUBLE: unique symbol = Symbol('wow.textNumbersPastDouble');

/**
 * The marks of a value that is either a number, read as its text only when
 * it is an integer `Number.isSafeInteger` refuses (past ±(2^53 − 1)), or an
 * object or array its `members` mark (internal, #8975). A dataset's client
 * reads its integer fields so: a safe integer stays the `number` it always
 * was, and only one a double would round is kept as its digits. These
 * marks read a JSON text; a body is written with the `true` marks
 * `filterNumbers` gives a filter's operands on such a field.
 */
export function pastSafeIntegers(
  members: Readonly<Record<string, TextNumbers>> = {},
): TextNumbers {
  return { ...members, [PAST_SAFE]: true } as TextNumbers;
}

/** Whether `marks`, of one kind, are {@link pastSafeIntegers}' (internal). */
export function pastSafe(marks: TextNumbers | undefined): boolean {
  return typeof marks === 'object' && PAST_SAFE in marks;
}

/**
 * The marks of a value that is either a number, read as its text only when
 * a double does not hold it (`Number(text)` writes back as another value),
 * or an object or array its `members` mark (internal, #9023). A dataset's
 * client reads its decimal fields so: a float, which ClickHouse writes as
 * its shortest text, and a decimal of few digits stay the `number` they
 * always were, and only a value a double would change is kept, in plain
 * digits with its scale. They combine with {@link pastSafeIntegers} for a
 * field that may hold either.
 */
export function pastDoubles(
  members: Readonly<Record<string, TextNumbers>> = {},
): TextNumbers {
  return { ...members, [PAST_DOUBLE]: true } as TextNumbers;
}

/** Whether `marks`, of one kind, are {@link pastDoubles}' (internal). */
export function pastDouble(marks: TextNumbers | undefined): boolean {
  return typeof marks === 'object' && PAST_DOUBLE in marks;
}

/**
 * The marks of a number alone, of the kinds named: {@link pastSafeIntegers}'
 * and {@link pastDoubles}', either or both; `undefined` for neither
 * (internal).
 */
export function pastNumbers(
  integers: boolean,
  doubles: boolean,
): TextNumbers | undefined {
  if (!integers && !doubles) return undefined;
  const marks = doubles ? pastDoubles() : {};
  return integers
    ? pastSafeIntegers(marks as Record<string, TextNumbers>)
    : marks;
}

/**
 * The marks of a value no schema describes (internal, #10330): each number in
 * it, at any depth, is its digits where a `number` does not hold it, past
 * ±(2^53 − 1) for an integer, and the `number` it is otherwise.
 */
export const undeclaredNumbers: TextNumbers = {
  '*': () => undeclaredNumbers,
  [PAST_SAFE]: true,
  [PAST_DOUBLE]: true,
} as TextNumbers;

/** A number read exactly, or an object or array marked as given: {@link textNumbersOr}. */
export interface TextNumbersOr {
  readonly [OR]: TextNumbers;
}

/** The marks of an object chosen by the value of one of its members: {@link textNumbersBy}. */
export interface TextNumbersByName {
  readonly [BY]: {
    readonly discriminant: string;
    readonly cases: Readonly<Record<string, TextNumbers>>;
  };
}

/** The marks of an object's dynamic map values, optionally beside declared members: {@link textNumbersMap}. */
export interface TextNumbersMap {
  readonly [MAP]: TextNumbers;
  readonly [member: string]: TextNumbers;
}

/**
 * The marks of a value that is either an exact number or an object or array
 * marked `marks`: `textNumbersOr({ amount: true })` reads `12.50` and
 * `{ "amount": 12.50 }` both as their text.
 */
export function textNumbersOr(marks: TextNumbers): TextNumbersOr {
  return { [OR]: marks };
}

/**
 * The marks of an object chosen by the string value of its member
 * `discriminant`: `textNumbersBy('name', { 'shop.cart.ItemAdded': { body:
 * { price: true } } })` reads an event by its name. An object whose
 * discriminant names no case is marked by the case `'*'`, and has no exact
 * numbers where none is given.
 */
export function textNumbersBy(
  discriminant: string,
  cases: Readonly<Record<string, TextNumbers>>,
): TextNumbersByName {
  return { [BY]: { discriminant, cases } };
}

/**
 * The marks of a map's values (an object's dynamic keys), optionally beside
 * declared `members`: `textNumbersMap(true)` reads every value of a
 * `Record<string, int64>` as its exact text; `textNumbersMap(true, { color:
 * {} })` keeps the declared `color` property unmarked while reading every
 * other key as its exact text (#9030). Unlike `'*'`, which marks an array's
 * items, a map's mark applies only to an object's keys, so filters and
 * aggregations on a key path (`attributes.weight`) know it is a map value.
 */
export function textNumbersMap(
  values: TextNumbers,
  members: Readonly<Record<string, TextNumbers>> = {},
): TextNumbersMap {
  return { ...members, [MAP]: values };
}

/**
 * The discriminant and cases of marks of one kind, where they are a
 * {@link textNumbersBy}'s (internal).
 */
export function chosenBy(
  marks: object,
): TextNumbersByName[typeof BY] | undefined {
  return BY in marks ? (marks as TextNumbersByName)[BY] : undefined;
}

/**
 * The map-value marks of marks of one kind, where they are a
 * {@link textNumbersMap}'s (internal).
 */
export function mapValuesOf(marks: object): TextNumbers | undefined {
  return MAP in marks ? (marks as TextNumbersMap)[MAP] : undefined;
}

/** Whether `marks` marks nothing, so plain `JSON.parse` reads the value. */
export function marksNothing(marks: TextNumbers | undefined): boolean {
  if (marks === undefined) return true;
  // A lazy mark is a recursive type's, which the generator writes only for a
  // type that marks something: following it could go round forever.
  if (
    marks === true ||
    typeof marks === 'function' ||
    OR in marks ||
    PAST_SAFE in marks ||
    PAST_DOUBLE in marks
  ) {
    return false;
  }
  if (MAP in marks && !marksNothing((marks as TextNumbersMap)[MAP])) {
    return false;
  }
  return Object.values(BY in marks ? marks[BY].cases : marks).every(
    marksNothing,
  );
}

/**
 * The marks of a value of one kind, a number or else an object or array:
 * lazy marks read, and the side of a {@link textNumbersOr} that kind takes
 * (internal).
 */
export function kind(
  marks: TextNumbers | undefined,
  compound: boolean,
): TextNumbers | undefined {
  while (typeof marks === 'function') marks = marks();
  return marks !== undefined && marks !== true && OR in marks
    ? compound
      ? kind(marks[OR], true)
      : true
    : marks;
}
