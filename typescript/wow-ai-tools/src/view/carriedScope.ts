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
import { FilterOperators } from './wire.js';
import type {
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FilterLeaf,
  FilterTree,
  Issue,
} from '@ahoo-wang/wow-view-engine';
import {
  validateFilter,
  type FieldKindRegistry,
} from '@ahoo-wang/wow-view-engine';
import { validateDataConfig } from '@ahoo-wang/wow-view-engine/spi';
import {
  scopeRefusal,
  withoutScopeModeWarning,
  withScopeFilter,
} from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { formatBoundedList, toolError } from './text.js';

/**
 * What a view of `definition` running `config` would refuse of `scope`, as
 * a runtime admits a scope (D17-5): a runtime leaves a refused scope out
 * and runs un-narrowed, so a tool that carries a host's scope onto another
 * dataset asks first and refuses rather than hand over one that would not
 * hold there.
 */
export function carriedScopeRefusal(
  definition: DataViewDefinition,
  config: DataViewConfig,
  scope: FilterTree,
  engine: Pick<ViewEngine, 'kinds' | 'limits'>,
): Issue[] {
  const context = { definition, kinds: engine.kinds, limits: engine.limits };
  const own = validateDataConfig(context, config);
  const merged = withoutScopeModeWarning(
    validateDataConfig(context, withScopeFilter(config, scope)),
    config,
    scope,
  );
  return scopeRefusal(own, merged);
}

/**
 * Whether a condition carried onto `fields` is admitted there as written:
 * a field of the same name and filter type may still refuse its operator
 * or its value (an enum without that option).
 */
export function admittedOn(
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): (leaf: FilterLeaf) => boolean {
  return leaf =>
    !validateFilter(
      fields,
      { op: FilterOperators.AND, children: [leaf] },
      kinds,
    ).some(found => found.severity === 'error');
}

/** The refusal of a scope that cannot be carried onto `targetId` whole. */
export function scopeNotCarried(
  targetId: string,
  why: readonly string[],
): ToolJsonObject {
  return toolError(
    'forbidden',
    `The view's scope cannot be carried onto "${targetId}": ${formatBoundedList(why)}.`,
    {
      hint: 'Query the target dataset within its own scope, or ask the user to open it from the application.',
    },
  );
}

/** What a refusal of a carried scope says, one code per finding. */
export function refusedFor(issues: readonly Issue[]): string[] {
  return [...new Set(issues.map(found => `"${found.code}" is refused there`))];
}
