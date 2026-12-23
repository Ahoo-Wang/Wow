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
  mapValuesOf,
  pastDouble,
  pastNumbers,
  pastSafe,
  type TextNumbers,
  undeclaredNumbers,
} from './exactJson.js';

/**
 * Whether `marks` mark the value at the dotted `path` as an exact number
 * (internal): the path's members in turn, through an array's items (`*`),
 * a map's values ({@link textNumbersMap}, where the segment is not an own
 * member), a lazy mark followed, the object side of a {@link textNumbersOr},
 * and every case of a {@link textNumbersBy}: a path names no case, so it is
 * marked where any case marks it (#7615, #9030), as the server reads an
 * event body path in every event that declares it.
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
 * the kinds of number any read past a double ({@link pastSafeIntegers},
 * `pastDoubles`), else `undefined`. An
 * aggregation's key or stored value of the field is read with them.
 */
export function numberMarkAt(
  marks: TextNumbers | undefined,
  path: string,
): TextNumbers | undefined {
  let at: readonly TextNumbers[] = marks === undefined ? [] : [marks];
  for (const name of path.split('.')) {
    const next = new Set<TextNumbers>();
    for (const each of at) {
      for (const member of membersOf(each, name)) {
        // What no schema describes is no field a query names.
        if (member !== undeclaredNumbers) next.add(member);
      }
    }
    at = [...next];
    if (at.length === 0) return undefined;
  }
  return strongest(at.map(each => numberMark(each)));
}

/**
 * The marks of a number `marks` mark: of a field of numbers, of an array of
 * them by its items (`*`), never by a map's values. Marks already read
 * (`seen`) are read as a number only: a mark that refers to itself through
 * `'*'` ends.
 */
function numberMark(
  marks: TextNumbers,
  seen: Set<TextNumbers> = new Set(),
): TextNumbers | undefined {
  const mine = kind(marks, false);
  const own =
    mine === true ? true : pastNumbers(pastSafe(mine), pastDouble(mine));
  const compound = kind(marks, true);
  if (
    compound === undefined ||
    compound === true ||
    readBefore(seen, marks, compound)
  ) {
    return own;
  }
  const items = membersOf(marks, '*');
  if (items.length === 0) return own;
  return strongest([own, ...items.map(each => numberMark(each, seen))]);
}

/**
 * `true` when any of `marks` is, else the kinds of number any of them reads
 * past a double (`pastNumbers`), else `undefined`.
 */
function strongest(
  marks: readonly (TextNumbers | undefined)[],
): TextNumbers | undefined {
  if (marks.includes(true)) return true;
  return pastNumbers(marks.some(pastSafe), marks.some(pastDouble));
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
 * The marks of the member `name` of a value marked `marks`: an own member
 * or (when not an own member) a {@link textNumbersMap}'s values, through any
 * array items (`*`), and of that member in each case of a
 * {@link textNumbersBy} (except its string discriminant). Marks already read
 * (`seen`) hold no more of it: a mark that refers to itself through `'*'`
 * ends.
 */
function membersOf(
  marks: TextNumbers | undefined,
  name: string,
  seen: Set<TextNumbers> = new Set(),
): TextNumbers[] {
  const at = kind(marks, true);
  if (at === undefined || at === true || readBefore(seen, marks!, at)) {
    return [];
  }
  const by = chosenBy(at);
  if (by !== undefined) {
    if (name === by.discriminant) return [];
    return Object.values(by.cases).flatMap(each => membersOf(each, name, seen));
  }
  const members = at as Readonly<Record<string, TextNumbers>>;
  const found: TextNumbers[] = [];
  if (Object.prototype.hasOwnProperty.call(members, name)) {
    found.push(members[name]!);
  } else if (name !== '*') {
    const map = mapValuesOf(at);
    if (map !== undefined) found.push(map);
  }
  if (name !== '*' && Object.prototype.hasOwnProperty.call(members, '*')) {
    found.push(...membersOf(members['*'], name, seen));
  }
  return found;
}
