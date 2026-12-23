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
  textNumbersBy,
  textNumbersMap,
  undeclaredNumbers,
  type TextNumbers,
} from './exactJson.js';
import type { AggregateType } from './wire.js';

/**
 * The marks of a record's `members` that mark something, by member, or
 * `undefined` when none does.
 */
export function recordNumbers(
  members: Readonly<Record<string, TextNumbers | undefined>>,
): TextNumbers | undefined {
  const marked = Object.entries(members).filter(
    (entry): entry is [string, TextNumbers] => entry[1] !== undefined,
  );
  return marked.length === 0 ? undefined : Object.fromEntries(marked);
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

/**
 * The marks of a problem: the command's result it may carry is read as an
 * answered one, and every member Wow does not name is an extension of the
 * service's own (`Problem.extensions`).
 */
const PROBLEM_NUMBERS = textNumbersMap(undeclaredNumbers, {
  status: {},
  version: {},
  violations: {},
  result: RESULT_NUMBERS,
});

/** A problem's JSON text, read by its marks. */
export function parseProblem(text: string): unknown {
  return parseJson(text, PROBLEM_NUMBERS);
}

/**
 * The exact numbers ({@link TextNumbers}) of an aggregate type's events: each
 * event's `body` by its `name`, or every event's by the marks of `'*'`.
 */
export function eventNumbers(type: AggregateType): TextNumbers | undefined {
  const events = type.textNumbers?.events;
  const every = events?.['*'];
  if (every !== undefined) return { body: every };
  return events === undefined
    ? undefined
    : textNumbersBy(
        'name',
        Object.fromEntries(
          Object.entries(events).map(([name, body]) => [name, { body }]),
        ),
      );
}
