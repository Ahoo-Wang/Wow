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
  child,
  chosenBy,
  kind,
  pastSafe,
  pastSafeIntegers,
  type TextNumbers,
} from './exactJson.js';

// The marks of a dotted path (#9030): whether a filter's operand on it goes
// as the number it spells, and how an aggregation's key or stored value of
// it is read. The parser reads a value it holds; a path has none, so each
// reading of its marks the value may take is read.

/**
 * Whether `marks` mark the value at the dotted `path` as an exact number
 * (internal): the path's members in turn, as the parser reads them (#9030).
 * A member the marks name is read by its own marks: a path names an
 * object's members, never an array's items. Any other is read by `'*'`,
 * which the marks do not say is a map's or an array's (a generated union of
 * an object and an array names members beside its items): as a map's value
 * under that key, and as the member of each item of an array, which a path
 * crosses without naming it. Either may hold, so both are read, but where
 * the marks mark a member `{}`, a property declared beside a map, which
 * makes them an object's, and where the items name the member, which is
 * then each item's, as on `main`. A lazy mark
 * is followed, the object side of a {@link textNumbersOr} is taken, and
 * every case of a {@link textNumbersBy}, an object's, is read: a path names
 * no case, so it is marked where any case marks it (#7615), as the server
 * reads an event body path in every event that declares it.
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
    at = [...new Set(at.flatMap(each => membersOf(each, name)))];
    if (at.length === 0) return undefined;
  }
  return strongest(at.map(each => numberMark(each)));
}

/**
 * The marks of a number `marks` mark: of the number itself, or of an
 * array's items (an own `'*'`), where they are an array of numbers. A
 * recursive mark is read once (`seen`).
 */
function numberMark(
  marks: TextNumbers,
  seen: Set<TextNumbers> = new Set(),
): TextNumbers | undefined {
  const mine = kind(marks, false);
  const number =
    mine === true ? true : pastSafe(mine) ? pastSafeIntegers() : undefined;
  const compound = kind(marks, true);
  if (
    compound === undefined ||
    compound === true ||
    declares(compound) ||
    readBefore(seen, marks, compound)
  ) {
    return number;
  }
  return strongest([
    number,
    // An array's items, where the value may be an array.
    ...(Object.prototype.hasOwnProperty.call(compound, '*')
      ? [numberMark((compound as Record<string, TextNumbers>)['*']!, seen)]
      : []),
  ]);
}

/**
 * Whether marks are an object's beside a map's values: they mark a member
 * `{}`, a property with no exact number, which the generator writes for a
 * property declared beside a map and a dataset for a key its pattern
 * excludes (#9030). Their `'*'` is the map's, never an array's items.
 */
function declares(marks: object): boolean {
  return Object.entries(marks).some(
    ([name, member]) =>
      name !== '*' &&
      typeof member === 'object' &&
      member !== null &&
      Reflect.ownKeys(member).length === 0,
  );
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

/** `true` when any of `marks` is, else a {@link pastSafeIntegers} one, else `undefined`. */
function strongest(
  marks: readonly (TextNumbers | undefined)[],
): TextNumbers | undefined {
  if (marks.includes(true)) return true;
  return marks.find(pastSafe);
}

/**
 * The marks of the member `name` of a value marked `marks`, as the parser
 * reads it ({@link child}): the member the marks name; else `'*'`, a map's
 * value under the key `name`, and also, since `'*'` may be an array's items,
 * the member `name` of each item.
 * Each case of a {@link textNumbersBy}, an object's, is read, but for its
 * discriminant, a string wherever a case applies. A recursive mark is read
 * once (`seen`), so a path ends.
 *
 * @param object - The value is an object: a case of a `textNumbersBy`
 */
function membersOf(
  marks: TextNumbers,
  name: string,
  seen: Set<TextNumbers> = new Set(),
  object = false,
): TextNumbers[] {
  const at = kind(marks, true);
  if (at === undefined || at === true || readBefore(seen, marks, at)) {
    return [];
  }
  const by = chosenBy(at);
  if (by !== undefined) {
    if (name === by.discriminant) return [];
    return Object.values(by.cases).flatMap(each =>
      membersOf(each, name, seen, true),
    );
  }
  const member = child(at, name);
  if (member === undefined) return [];
  // A member the marks name is an object's, as are marks that declare one.
  if (
    object ||
    Object.prototype.hasOwnProperty.call(at, name) ||
    declares(at)
  ) {
    return [member];
  }
  // A member of each item where the items name it, as on `main`; else a
  // map's value under that key too.
  const items = membersOf(member, name, seen);
  return names(member, name) ? items : [member, ...items];
}

/** Whether marks, or any case of them, name the member `name` (#9030). */
function names(marks: TextNumbers, name: string): boolean {
  const at = kind(marks, true);
  if (at === undefined || at === true) return false;
  const by = chosenBy(at);
  return by === undefined
    ? Object.prototype.hasOwnProperty.call(at, name)
    : Object.values(by.cases).some(each => {
        const case_ = kind(each, true);
        return (
          typeof case_ === 'object' &&
          Object.prototype.hasOwnProperty.call(case_, name)
        );
      });
}
