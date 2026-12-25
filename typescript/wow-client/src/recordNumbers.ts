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
  parseJson,
  pastSafeIntegers,
  textNumbersBy,
  textNumbersMap,
  undeclaredNumbers,
  type TextNumbers,
} from './exactJson.js';
import { isJsonNumber } from './jsonNumber.js';
import type { AggregateType } from './wire.js';

/** The marks of an object's members, by name. */
type MemberNumbers = Readonly<Record<string, TextNumbers>>;

/**
 * The marks of a record's `members` that mark something, by member, or
 * `undefined` when none does.
 */
export function recordNumbers(
  members: Readonly<Record<string, TextNumbers | undefined>>,
): MemberNumbers | undefined {
  const marked = Object.entries(members).filter(
    (entry): entry is [string, TextNumbers] => entry[1] !== undefined,
  );
  return marked.length === 0 ? undefined : Object.fromEntries(marked);
}

/** The mark of an operand that goes on the wire as the number it spells. */
export function exactOperand(operand: unknown): true | undefined {
  return typeof operand === 'string' && isJsonNumber(operand)
    ? true
    : undefined;
}

/** The marks of each item of `items` by its index, those that mark something. */
export function indexedNumbers<T>(
  items: readonly T[] | undefined,
  marks: (item: T, index: number) => TextNumbers | undefined,
): TextNumbers | undefined;
export function indexedNumbers(
  items: unknown,
  marks: (item: unknown, index: number) => TextNumbers | undefined,
): TextNumbers | undefined;
export function indexedNumbers(
  items: unknown,
  marks: (item: unknown, index: number) => TextNumbers | undefined,
): TextNumbers | undefined {
  return Array.isArray(items)
    ? recordNumbers(
        Object.fromEntries(
          items.map((item, index) => [String(index), marks(item, index)]),
        ),
      )
    : undefined;
}

/**
 * The marks of a command's result, wherever one is read: its `results`, and
 * the `extensions` a rejection gives, are the service's own values, which the
 * Manifest gives no schema. Its other numbers are the framework's, which a
 * `number` holds.
 */
export const RESULT_NUMBERS: TextNumbers = {
  results: undeclaredNumbers,
  error: { extensions: undeclaredNumbers },
};

/** The members of a problem that are not extension members. */
export const PROBLEM_MEMBERS: ReadonlySet<string> = new Set([
  'type',
  'title',
  'status',
  'detail',
  'instance',
  'code',
  'retry',
  'violations',
  'result',
  'resultUnreadable',
  'version',
  'extensions',
]);

/**
 * The marks of a problem: every member Wow does not name
 * ({@link PROBLEM_MEMBERS}) is an extension of the service's own
 * (`Problem.extensions`), and the command's result it may carry is read as an
 * answered one. The others are the framework's, which a `number` holds.
 */
export const PROBLEM_NUMBERS: TextNumbers = textNumbersMap(undeclaredNumbers, {
  ...Object.fromEntries([...PROBLEM_MEMBERS].map(name => [name, {}])),
  extensions: undeclaredNumbers,
  result: RESULT_NUMBERS,
});

/** A problem's JSON text, read by its marks. */
export function parseProblem(text: string): unknown {
  return parseJson(text, PROBLEM_NUMBERS);
}

/**
 * The marks of a snapshot whose type has none: the integers of its schedules'
 * rules, whose shape is the framework's ({@link ScheduleRule}), as the last
 * instant there is (`Long.MAX_VALUE`) of a rule `at`.
 */
export const SNAPSHOT_NUMBERS: MemberNumbers = {
  schedules: textNumbersMap({
    epochMillis: pastSafeIntegers(),
    millis: pastSafeIntegers(),
  }),
};

/**
 * The marks of a commit's events, each by its name in `named`, or by `'*'`
 * where that names it not. The framework's `ScheduleSet` is described as an
 * object alone: its rule, and the command it will send, are read as what no
 * schema describes.
 */
export function eventNumbers(named: MemberNumbers): MemberNumbers {
  const scheduled = { rule: undeclaredNumbers, command: undeclaredNumbers };
  return {
    '*': textNumbersBy('name', {
      'wow.schedule.ScheduleSet': { body: scheduled },
      ...named,
    }),
  };
}

/** The marks of a commit whose type has none: its events' ({@link eventNumbers}). */
export const COMMIT_NUMBERS: MemberNumbers = { events: eventNumbers({}) };

/**
 * The exact numbers ({@link TextNumbers}) of a snapshot of `type`, whichever
 * read gives it: its state's, its access attributes' and its schedules'.
 */
export function snapshotNumbers({ textNumbers }: AggregateType): MemberNumbers {
  const { state, access } = textNumbers ?? {};
  return state === undefined && access === undefined
    ? SNAPSHOT_NUMBERS
    : { ...recordNumbers({ state, access }), ...SNAPSHOT_NUMBERS };
}

/**
 * The exact numbers of a commit of `type`, whichever read gives it: its
 * events' and its access attributes'.
 */
export function commitNumbers({ textNumbers }: AggregateType): MemberNumbers {
  const { events, access } = textNumbers ?? {};
  if (events === undefined && access === undefined) return COMMIT_NUMBERS;
  const bodies = Object.entries(events ?? {});
  return {
    ...recordNumbers({ access }),
    events: eventNumbers(
      Object.fromEntries(bodies.map(([name, body]) => [name, { body }])),
    ),
  };
}
