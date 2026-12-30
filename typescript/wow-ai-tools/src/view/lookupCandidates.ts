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

import type { ToolJsonObject } from '../core/contract.js';
import { GROUPS_HIDDEN } from '../core/groupsHidden.js';
import { toToolJsonObject } from './text.js';
import { withheldSafeError } from './withheldConditions.js';

/**
 * Searches a `valueCandidates` source and formats its `mode: "value_candidates"` response. Where the groups of few
 * records are left out, the list is never `complete`, whether the answer says so or only the definition does, as with
 * a source a host wrote itself.
 */
export async function buildValueCandidatesResponse(params: {
  readonly meta: Readonly<Record<string, unknown>>;
  readonly field: string;
  readonly search: () => Promise<{
    readonly complete: boolean;
    readonly hidesGroups?: boolean;
    readonly values: readonly {
      readonly value: unknown;
      readonly count: number;
    }[];
  }>;
  readonly scope: Parameters<typeof withheldSafeError>[1];
  readonly limit: number;
  readonly signal: AbortSignal;
  /** Whether the definition the values are of says that its source hides small groups. */
  readonly hidesGroups?: boolean;
}): Promise<ToolJsonObject> {
  const read = await withheldSafeError(
    params.search,
    params.scope,
    params.signal,
  );
  if ('error' in read) return read.error;
  const found = read.value;
  const hidesGroups = params.hidesGroups === true || found.hidesGroups === true;
  const cut = found.values.length > params.limit;
  const complete = !hidesGroups && found.complete && !cut;
  const warnings = [
    ...(hidesGroups ? [GROUPS_HIDDEN] : []),
    // A narrower query does not bring back what the source hides.
    ...(cut || (!found.complete && !hidesGroups)
      ? [
          'Value candidates are incomplete (complete: false); pass a narrower query string to search for specific values.',
        ]
      : []),
  ];
  return toToolJsonObject({
    ok: true,
    ...params.meta,
    field: params.field,
    mode: 'value_candidates',
    complete,
    ...(hidesGroups ? { hidesGroups: true } : {}),
    values: found.values.slice(0, params.limit).map(item => ({
      value: item.value,
      count: item.count,
    })),
    ...(warnings.length > 0 ? { warnings } : {}),
  });
}
