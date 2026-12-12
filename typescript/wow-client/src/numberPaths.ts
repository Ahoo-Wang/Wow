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
  chosenBy,
  kind,
  pastSafe,
  pastSafeIntegers,
  type TextNumbers,
} from './exactJson.js';

/**
 * Whether `marks` mark the value at the dotted `path` as an exact number
 * (internal): the path's members in turn, through an array's items (`*`),
 * a lazy mark followed, the object side of a {@link textNumbersOr}, and
 * every case of a {@link textNumbersBy}: a path names no case, so it is
 * marked where any case marks it (#7615), as the server reads an event body
 * path in every event that declares it. A map of numbers, marks of `'*'`
 * alone over a number, reads every key as one of its values, as the parser
 * reads a row (#9030).
 *
 * @param marks - The marks of the value the path starts at
 * @param path - The path, `state.ownerKey`
 */
export function marksNumberAt(
  marks: TextNumbers | undefined,
  path: string,
): boolean {
  return numberMarkAt(marks, path) !== undefined;
}

/**
 * The marks of a number at the dotted `path`, as {@link marksNumberAt}
 * finds it (internal): `true` where any marks read it as its text, else
 * {@link pastSafeIntegers}' where any read it so, else `undefined`. An
 * aggregation's key or stored value of the field is read with them.
 */
export function numberMarkAt(
  marks: TextNumbers | undefined,
  path: string,
): TextNumbers | undefined {
  let at: readonly TextNumbers[] = marks === undefined ? [] : [marks];
  for (const name of path.split('.')) {
    at = at.flatMap(each => membersOf(each, name));
    if (at.length === 0) return undefined;
  }
  return strongest(at.map(each => numberMark(each)));
}

/**
 * The marks of a number `marks` mark: of a field of numbers, of an array of
 * them by its items. A recursive mark is read once (`seen`).
 */
function numberMark(
  marks: TextNumbers,
  seen: Set<TextNumbers> = new Set(),
): TextNumbers | undefined {
  const compound = kind(marks, true);
  if (
    compound !== undefined &&
    compound !== true &&
    !readBefore(seen, marks, compound)
  ) {
    const items = membersOf(marks, '*');
    if (items.length > 0) {
      return strongest(items.map(each => numberMark(each, seen)));
    }
  }
  return ownNumber(marks);
}

/** The marks of a number `marks` read as itself: `true`, past-safe, or none. */
function ownNumber(marks: TextNumbers): TextNumbers | undefined {
  const mine = kind(marks, false);
  return mine === true ? true : pastSafe(mine) ? pastSafeIntegers() : undefined;
}

/** `true` when any of `marks` is, else a {@link pastSafeIntegers} one, else `undefined`. */
function strongest(
  marks: readonly (TextNumbers | undefined)[],
): TextNumbers | undefined {
  if (marks.includes(true)) return true;
  return marks.find(pastSafe);
}

/**
 * Whether the marks, as given or as read, are in `seen`; adds them. A lazy
 * mark is known by its function as well as by what it returns, which a
 * hand-written one may build anew at each call.
 */
function readBefore(
  seen: Set<TextNumbers>,
  given: TextNumbers,
  read: TextNumbers,
): boolean {
  if (seen.has(given) || seen.has(read)) return true;
  seen.add(given).add(read);
  return false;
}

/**
 * Whether marks of an object or array are a map of numbers: `'*'` alone,
 * over a number read exactly (#9030). A generated `Record<string, int64>`
 * is marked so, as is a dataset's `{key}` pattern declared an integer that
 * excludes no key. The parser reads any key of such a value as a number;
 * marks of `'*'` over anything else are written alike for an array and a
 * map, and are read through the items only.
 */
function mapOfNumbers(members: Readonly<Record<string, TextNumbers>>): boolean {
  return (
    Object.keys(members).every(name => name === '*') &&
    ownNumber(members['*']!) !== undefined
  );
}

/**
 * The marks of the member `name` of a value marked `marks`, through array
 * items, a map of numbers' values, and of that member in each case of a
 * {@link textNumbersBy}. A recursive mark is read once (`seen`), so a path
 * ends.
 */
function membersOf(
  marks: TextNumbers,
  name: string,
  seen: Set<TextNumbers> = new Set(),
): TextNumbers[] {
  const at = kind(marks, true);
  if (at === undefined || at === true || readBefore(seen, marks, at)) {
    return [];
  }
  const by = chosenBy(at);
  if (by !== undefined) {
    return Object.values(by.cases).flatMap(each => membersOf(each, name, seen));
  }
  const members = at as Readonly<Record<string, TextNumbers>>;
  if (Object.prototype.hasOwnProperty.call(members, name)) {
    return [members[name]!];
  }
  if (name === '*' || !Object.prototype.hasOwnProperty.call(members, '*')) {
    return [];
  }
  const items = members['*']!;
  return [
    ...(mapOfNumbers(members) ? [items] : []),
    ...membersOf(items, name, seen),
  ];
}
