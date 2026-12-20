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
 * refused by every reader of a model's filter, search or row.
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

/** What keeps a condition whose value is not shown, said with its refusal. */
export const KEEP_WITHHELD_HINT =
  'A condition in force keeps its value: to change the others, use filter.mode "merge" and leave that field out. To replace it, pass the value the user gives.';

/** Why a filter input that gives the mask as a value is refused, if it does. */
export function shownMaskRefusal(input: unknown): string | undefined {
  if (!holdsShownMask(input)) return undefined;
  const field = maskedField(input);
  return `The condition${field === undefined ? '' : ` on "${field}"`} was given the mask its value is shown as, not a value. ${KEEP_WITHHELD_HINT} Nothing was changed.`;
}

/** The field of the innermost condition that holds the mask. */
function maskedField(input: unknown): string | undefined {
  const entries = Array.isArray(input)
    ? input
    : isRecordObject(input)
      ? Object.values(input)
      : [];
  for (const entry of entries) {
    if (typeof entry === 'string' || !holdsShownMask(entry)) continue;
    const inner = maskedField(entry);
    if (inner !== undefined) return inner;
  }
  return isRecordObject(input) && typeof input.field === 'string'
    ? input.field
    : undefined;
}

/** A filter that cannot be read, refused with what to do instead. */
export function filterRefusal(refused: string): ToolJsonObject {
  return toolError('invalid_arguments', refused, {
    hint: refused.includes(KEEP_WITHHELD_HINT)
      ? KEEP_WITHHELD_HINT
      : 'Use op "and", "or" or "nor" for a filter group.',
  });
}

/** The refusal of a search for the mask, if `text` is one. */
export function maskedSearchRefusal(text: string): ToolJsonObject | undefined {
  return holdsShownMask(text)
    ? toolError(
        'invalid_arguments',
        'The search was given the mask its text is shown as, not a text to look for.',
        {
          hint: 'Leave search out to keep the one in force, or pass the text the user gives.',
        },
      )
    : undefined;
}

/** The refusal of a `manage_filter` whose default is given as the mask. */
export function maskedDefaultRefusal(
  args: ToolJsonObject,
): ToolJsonObject | undefined {
  return isRecordObject(args.filterSpec) &&
    holdsShownMask(args.filterSpec.defaultValue)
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
