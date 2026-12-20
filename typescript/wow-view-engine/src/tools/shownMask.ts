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
 * The mask a withheld value is shown as, given back as a value. Run, it would
 * look for the mask itself and find nothing, which reads as an answer: it is
 * refused wherever a model's filter, search, default or row is read. On a
 * field that is shown it is a text like any other.
 */

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import { REDACTED_VALUE } from './redact.js';
import { formatBoundedList, isRecordObject, toolError } from './text.js';

/** Whether `value` is, or holds at any depth, the mask. */
export function holdsShownMask(value: unknown): boolean {
  if (typeof value === 'string') return value.trim() === REDACTED_VALUE;
  if (Array.isArray(value)) return value.some(holdsShownMask);
  return isRecordObject(value) && Object.values(value).some(holdsShownMask);
}

/**
 * The refusal of a condition, at any depth of `inputs`, that gives the mask
 * as its value or is marked withheld and stands for none in force: it names
 * the field, and what keeps the value it holds.
 */
export function shownMaskRefusal(
  withholds: (path: string) => boolean,
  ...inputs: readonly unknown[]
): ToolJsonObject | undefined {
  const name = maskedName(inputs, withholds);
  return name === undefined
    ? undefined
    : toolError(
        'invalid_arguments',
        `The condition on "${name}" was given the mask its value is shown as, not a value. Nothing was changed.`,
        {
          hint: 'A condition in force keeps its value: to change the others, use filter.mode "merge" and leave that field out, or send back a metric or a having with its withheld conditions as view_inspect shows them. To replace it, pass the value the user gives.',
        },
      );
}

/** The field, or the metric, of the first condition that gives the mask. */
function maskedName(
  input: unknown,
  withholds: (path: string) => boolean,
): string | undefined {
  if (Array.isArray(input)) {
    for (const entry of input) {
      const found = maskedName(entry, withholds);
      if (found !== undefined) return found;
    }
    return undefined;
  }
  if (!isRecordObject(input)) return undefined;
  const { field, metric } = input;
  const name = typeof field === 'string' ? field : metric;
  if (
    typeof name === 'string' &&
    (input.withheld === true ||
      (typeof field === 'string' && holdsShownMask(input) && withholds(field)))
  )
    return name;
  return maskedName(Object.values(input), withholds);
}

/** The refusal of a withheld search given the mask as its text. */
export const MASKED_SEARCH: ToolJsonObject = toolError(
  'invalid_arguments',
  'The search was given the mask its text is shown as, not a text to look for.',
  {
    hint: 'Leave search out to keep the one in force, or pass the text the user gives.',
  },
);

/** The refusal of a `manage_filter` whose default is given as the mask. */
export function maskedDefaultRefusal(
  args: ToolJsonObject,
  hides: (name: string) => boolean,
): ToolJsonObject | undefined {
  const spec = args.filterSpec;
  return isRecordObject(spec) &&
    holdsShownMask(spec.defaultValue) &&
    typeof spec.name === 'string' &&
    hides(spec.name)
    ? toolError(
        'invalid_arguments',
        'filterSpec.defaultValue was given the mask a withheld value is shown as, not a value.',
        {
          hint: 'Leave defaultValue out to keep the one set, or pass the value the user gives.',
        },
      )
    : undefined;
}

/**
 * The refusal of a row whose group is masked, among `aliases`: which group it
 * is cannot be read off the mask.
 */
export function maskedGroupRefusal(
  aliases: readonly string[],
  ...rows: readonly (Readonly<Record<string, unknown>> | null)[]
): ToolJsonObject | undefined {
  const masked = aliases.filter(alias =>
    rows.some(row => row !== null && holdsShownMask(row[alias])),
  );
  return masked.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `The row's group ${formatBoundedList(masked)} is withheld: the mask shown in its place does not say which group it is.`,
        {
          hint: 'Ask the user to press the group in the interface, or group by a field that is not withheld.',
        },
      );
}
