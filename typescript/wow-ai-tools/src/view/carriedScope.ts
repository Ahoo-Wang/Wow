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
import {
  scopeRefusal,
  targetFieldOf,
  validateDataConfig,
  withoutScopeModeWarning,
  withScopeFilter,
} from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { collectDefinitionFields, currentPath } from './definitionFields.js';
import { formatBoundedList, toolError } from './text.js';
import {
  holdsNothing,
  leavesIn,
  withheldPaths,
  type WithholdsPath,
} from './withheldConditions.js';

/**
 * What a view of `definition` running `config` would refuse of `scope`, as
 * a runtime admits a scope (D17-5): a view opened on one it refuses asks
 * nothing, so a tool that carries a host's scope onto another dataset asks
 * first and refuses, rather than open a view that shows nothing.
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

/**
 * `target` with each field its source has renamed by the name `source` still
 * gives it, so that what one question asks is carried onto the other's field;
 * what comes of it is read by `underCurrentNames`.
 */
export function namedAsIn(
  source: DataViewDefinition,
  target: DataViewDefinition,
): DataViewDefinition {
  const names = new Map<string, string>();
  for (const { name } of source.fields) {
    const now = currentPath(target, name);
    // The name `target` declares goes before the one its source gives.
    if (now !== name || !names.has(now)) names.set(now, name);
  }
  return {
    ...target,
    fields: target.fields.map(field => ({
      ...field,
      name: names.get(field.name) ?? field.name,
    })),
  };
}

/**
 * Returns a predicate identifying fields that are withheld in `source` but
 * would map onto a non-withheld field in `target`. A field whose entries
 * have fields of their own is such a field where any withheld path under it
 * would land on a path that is not withheld there.
 */
export function shownAcross(
  source: DataViewDefinition,
  target: DataViewDefinition,
): WithholdsPath {
  const sourceWithholds = withheldPaths(source);
  const targetWithholds = withheldPaths(target);
  const bySource = new Map(source.fields.map(field => [field.name, field]));
  const paths = new Map<string, FieldDefinition>();
  collectDefinitionFields(source.fields, '', paths);
  return name => {
    const field = bySource.get(name);
    const mapped = field ? targetFieldOf(field, target.fields) : undefined;
    if (mapped === undefined) return false;
    return [...paths.keys()].some(
      path =>
        (path === name || path.startsWith(`${name}.`)) &&
        sourceWithholds(path) &&
        !targetWithholds(`${mapped.name}${path.slice(name.length)}`),
    );
  };
}

/**
 * Wraps a `mapFilterAcross` admission predicate so a non-empty condition on a
 * field withheld in `source` is never carried onto a non-withheld field in
 * `target`.
 */
export function admitsUnshown(
  admits: (leaf: FilterLeaf) => boolean,
  source: DataViewDefinition,
  target: DataViewDefinition,
): (leaf: FilterLeaf) => boolean {
  const exposes = shownAcross(source, target);
  const exposedTargets = new Set<string>();
  for (const field of source.fields) {
    if (!exposes(field.name)) continue;
    const mapped = targetFieldOf(field, target.fields);
    if (mapped) exposedTargets.add(mapped.name);
  }
  return leaf => {
    if (exposedTargets.has(leaf.field) && !holdsNothing(leaf.value)) {
      return false;
    }
    return admits(leaf);
  };
}

/** Explains why each unmapped source field could not be carried onto `target`. */
export function whyNotCarried(
  unmapped: readonly string[],
  filter: FilterTree | null,
  source: DataViewDefinition,
  target: DataViewDefinition,
): string[] {
  const exposes = shownAcross(source, target);
  const heldFields = new Set(leavesIn(filter, exposes).map(leaf => leaf.field));
  return unmapped.map(field =>
    heldFields.has(field)
      ? `${field} is withheld in "${source.id}" and would be shown in "${target.id}"; only the user can open it, in the interface`
      : `${field} has no field there that admits it`,
  );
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
