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

import { pascalCase, toTypeIdentifier } from '../naming/naming';

/** What the keys of Wow's own classes start with, in every context: `wow.result.CommandResult`. */
const WOW = 'wow';

/**
 * The name of the type of `key`: its simple name, or the one `preferredNames`
 * gives it (`<Aggregate>State` of an aggregate's state, keyed by
 * `<context>.<aggregate>`), after `depth` of the names that qualify it: the
 * nearest first (`CartItem` of `shop.cart.Item`), and `wow` first for a class
 * of Wow's own (`WowHop` of `wow.result.Hop`). A parameterized key is named by
 * its class, then `Of` and its arguments' names.
 */
export function qualifiedName(
  key: string,
  depth: number,
  preferredNames?: ReadonlyMap<string, string>,
): string {
  const open = key.indexOf('(');
  const segments = (open < 0 ? key : key.slice(0, open)).split('.');
  const preferred = preferredNames?.get(key);
  const simple =
    preferred !== undefined
      ? [preferred]
      : segments[segments.length - 1].split('$');
  const qualifiers = segments.slice(0, -1);
  const qualifier =
    qualifiers[0] === WOW
      ? qualifiers.slice(0, depth)
      : qualifiers.slice(Math.max(0, qualifiers.length - depth));
  return toTypeIdentifier(
    [...qualifier, ...simple, ...argumentParts(key)].map(part =>
      /^[a-z]/.test(part) ? pascalCase(part) : part,
    ),
  );
}

/** How many packages qualify `key`'s class: those of a parameterized key's class, not of its arguments. */
export function packagesOf(key: string): number {
  const open = key.indexOf('(');
  return (open < 0 ? key : key.slice(0, open)).split('.').length - 1;
}

/**
 * The parts of a parameterized key's name that follow its class's: `Of`, then
 * each argument's simple name, nested arguments in their place, several
 * joined by `And`, nullability (`?`) left out. `a.Node(java.lang.String)`
 * gives `Of String` (`NodeOfString`), `a.b.Page(a.b.Item)` `Of Item`, and
 * `java.util.Map(java.lang.String,java.util.List(a.Item?))`
 * `Of String And List Of Item` (`MapOfStringAndListOfItem`), so two
 * arguments never read as one nested name; a plain key gives none.
 */
function argumentParts(key: string): string[] {
  const parts: string[] = [];
  let at = key.indexOf('(');
  if (at < 0) return parts;
  /** The arguments in parentheses at `at`, `at` left after the closing one. */
  const typeArguments = (): void => {
    at += 1;
    parts.push('Of');
    for (let first = true; at < key.length && key[at] !== ')';) {
      if (key[at] === ',') {
        at += 1;
        continue;
      }
      if (!first) parts.push('And');
      first = false;
      typeArgument();
    }
    at += 1;
  };
  /** One argument at `at`: its simple name, then its own arguments. */
  const typeArgument = (): void => {
    const start = at;
    while (at < key.length && !'(),?'.includes(key[at])) at += 1;
    parts.push(...key.slice(start, at).trim().split('.').pop()!.split('$'));
    if (key[at] === '(') typeArguments();
    if (key[at] === '?') at += 1;
  };
  typeArguments();
  return parts;
}
