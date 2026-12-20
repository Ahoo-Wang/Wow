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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import {
  describeFilter,
  isFilterLeaf,
  walkFilterShape,
} from '../filter/index.js';

import type { DashboardRuntime, ViewEngine } from '../runtime/index.js';
import { withheldFilterReason } from './lookupModes.js';
import { maskedOrNull, REDACTED_VALUE } from './redact.js';
import { formatBoundedList, toolError } from './text.js';
import type { DashboardSurfaceBinding } from './types.js';

/** The names of a board's filters whose values are withheld. */
function withheldFilters(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Set<string> {
  return new Set(
    runtime.fields
      .filter(field => withheldFilterReason(field, runtime, engine) !== null)
      .map(field => field.name),
  );
}

/** The filters' values as a tool shows them: a withheld filter's masked. */
export function heldValuesShown(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Record<string, unknown> {
  const withheld = withheldFilters(runtime, engine);
  return Object.fromEntries(
    Object.entries(runtime.getSnapshot().filters.values).map(
      ([name, value]) => [
        name,
        withheld.has(name) ? maskedOrNull(value) : value,
      ],
    ),
  );
}

/** The draft's fixed conditions in words, a withheld filter's value masked. */
export function fixedScopeShown(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string[] {
  const { fixed } = runtime.getSnapshot().draft;
  const withheld = withheldFilters(runtime, engine);
  const named = [...walkFilterShape(fixed)].some(
    ({ node }) => isFilterLeaf(node) && withheld.has(node.field),
  );
  return describeFilter(runtime.fields, fixed, runtime.kinds).map(item => {
    if (item.field === undefined) return named ? REDACTED_VALUE : item.text;
    return withheld.has(item.field)
      ? `${item.label ?? item.field}: ${REDACTED_VALUE}`
      : item.text;
  });
}

/**
 * Runs a draft edit, and takes it back where it would leave a filter no
 * longer withheld at a value it took while it was: a press set it from the
 * withheld field, and taking the wire off does not make it the assistant's
 * to read.
 */
export function keepingWithheld(
  { runtime, engine }: DashboardSurfaceBinding,
  edit: () => ToolJsonObject,
): ToolJsonObject {
  const before = withheldFilters(runtime, engine);
  const answer = edit();
  if (before.size === 0 || answer.ok !== true) return answer;
  const after = withheldFilters(runtime, engine);
  const { values } = runtime.getSnapshot().filters;
  const shown = [...before].filter(
    name => !after.has(name) && values[name] != null,
  );
  if (shown.length === 0) return answer;
  runtime.undo();
  return toolError(
    'forbidden',
    `Filter ${formatBoundedList(shown)} holds a value of a sensitive field; the dashboard was left as it was.`,
    {
      hint: 'Clear the filter first (set_filter with filterValue: null), or ask the user to make this change in the interface.',
    },
  );
}
