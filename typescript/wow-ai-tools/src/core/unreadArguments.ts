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

import { ownValue } from './ownKeys.js';
import { isPlainObject } from './textUtils.js';

/**
 * What a call gives that its tool does not read (internal). Passed over, it
 * makes the answer one to another question: the events of one order become
 * the first twenty of all orders (#10461). A tool lists the parts of its call
 * with what it reads of each, and refuses the rest by name before it runs.
 */

/** Whether a member of a part is read, or changes nothing at this value. */
export type ReadsMember = (member: string, value: unknown) => boolean;

/** One object of a call. */
export interface CallPart {
  /** Where it stands in the call: `pagination`; empty for the call itself. */
  readonly name: string;
  readonly given: unknown;
  readonly reads: ReadsMember;
  /** What to write instead of a member that is not read. */
  readonly instead?: (member: string) => string | undefined;
}

/**
 * The members a part reads, by name: each of them, or at the values alone
 * that the tool answers for anyway, as page 1 where it knows no pages.
 */
export type ReadMembers = Readonly<
  Record<string, true | ((value: unknown) => boolean)>
>;

/** Every one of `names` read, whatever it holds. */
export function allOf(...names: readonly string[]): ReadMembers {
  return Object.fromEntries(names.map(name => [name, true as const]));
}

/** Reads the members of `reads`, and no other that says something. */
export function onlyMembers(reads: ReadMembers): ReadsMember {
  return (member, value) => {
    const read = ownValue(reads, member);
    return (
      read === true || saysNothing(value) || (read !== undefined && read(value))
    );
  };
}

/** Whether a value asks nothing: none, blank, `false`, or empty at any depth. */
export function saysNothing(value: unknown): boolean {
  if (value === undefined || value === null || value === false) return true;
  if (typeof value === 'string') return value.trim() === '';
  if (Array.isArray(value)) return value.length === 0;
  return isPlainObject(value) && Object.values(value).every(saysNothing);
}

/** What says no condition alone: a group's operator, or every record. */
const NO_CONDITION: ReadonlySet<unknown> = new Set([
  'and',
  'or',
  'nor',
  'match-all',
]);

/**
 * Whether a filter holds no condition, so that nothing of it is lost unread.
 * Merged into another one it changes nothing; put in its place it clears it.
 */
export function holdsNoCondition(filter: unknown): boolean {
  return (
    saysNothing(filter) ||
    (isPlainObject(filter) &&
      Object.entries(filter).every(
        ([key, value]) =>
          saysNothing(value) ||
          (key === 'mode' && value === 'merge') ||
          ((key === 'op' || key === 'logic') &&
            NO_CONDITION.has(String(value).toLowerCase())),
      ))
  );
}

/**
 * Why a call cannot be carried out as it was given: every member of `parts`
 * that is not read, by name, and what to write instead. `undefined` where all
 * are read. A part that is no object has no members to name.
 */
export function unreadRefusal(
  asked: string,
  parts: readonly CallPart[],
): string | undefined {
  const unread = new Map<string, string[]>();
  for (const { name, given, reads, instead } of parts) {
    if (!isPlainObject(given)) continue;
    for (const [member, value] of Object.entries(given)) {
      if (reads(member, value)) continue;
      const to = instead?.(member) ?? '';
      const path = `"${member}"${name && ` of ${name}`}`;
      unread.set(to, [...(unread.get(to) ?? []), path]);
    }
  }
  if (unread.size === 0) return undefined;
  const said = [...unread].map(
    ([to, paths]) => `${paths.join(', ')}${to && `: ${to}`}`,
  );
  return `${asked} does not read ${said.join('; ')}. Passed over, the answer could be to another question, so nothing was done.`;
}
