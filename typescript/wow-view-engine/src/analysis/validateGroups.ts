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
  DEFAULT_RUNTIME_LIMITS,
  dateDiffUnitsOf,
  datePartsOf,
  isSingleStringField,
  type AnalysisGroup,
  type RuntimeLimits,
  type AnalysisCapability,
  type AnalysisViewConfig,
  type Issue,
  type IssuePath,
  AggregationGroupTypes,
} from '../model/index.js';
import { issue, type FieldKindRegistry } from '../filter/index.js';
import {
  isRootGroup,
  unknownOrOutside,
  type AnalysisScope,
} from './capability.js';
import { displayNameIssues } from './validateAliases.js';
import { budgetedExpressionIssues } from './expressions.js';
import type { BudgetCounter } from './budget.js';

export function validateGroups(
  config: AnalysisViewConfig,
  scope: AnalysisScope,
  kinds: FieldKindRegistry,
  analysis?: Pick<
    AnalysisCapability,
    'dense' | 'expressions' | 'dateDiffUnits'
  >,
  limits: RuntimeLimits = DEFAULT_RUNTIME_LIMITS,
): Issue[] {
  // Every group's expression is one more tree in the query's budget.
  const counted: BudgetCounter = { nodes: 0 };
  return [
    ...groupIssues(config, scope, kinds, analysis, limits, counted),
    ...rootSortIssues(config, scope),
  ];
}

/**
 * A sort that orders by an element dimension ahead of a dimension over a
 * root field. Wow reads the root records' keys before their elements' and
 * refuses a ROOT group sorted after an element group; the dimensions no sort
 * names are sent root first, so only an explicit sort can break the order.
 */
function rootSortIssues(
  config: AnalysisViewConfig,
  scope: AnalysisScope,
): Issue[] {
  if (scope.rootAggregations.size === 0) return [];
  const root = new Map(
    config.groups.map(group => [group.alias, isRootGroup(scope, group.field)]),
  );
  const placed = new Set<string>();
  let element: number | undefined;
  const issues: Issue[] = [];
  config.sort.forEach((sort, index) => {
    const isRoot = root.get(sort.alias);
    if (isRoot === undefined) return;
    if (!isRoot) element ??= index;
    else if (element !== undefined) issues.push(rootSortIssue(config, element));
    placed.add(sort.alias);
  });
  if (
    element !== undefined &&
    issues.length === 0 &&
    [...root].some(([alias, isRoot]) => isRoot && !placed.has(alias))
  )
    issues.push(rootSortIssue(config, element));
  return issues.slice(0, 1);
}

function rootSortIssue(config: AnalysisViewConfig, index: number): Issue {
  return issue('analysis.sort.root-group-first', ['sort', index, 'alias'], {
    alias: config.sort[index].alias,
  });
}

function groupIssues(
  config: AnalysisViewConfig,
  scope: AnalysisScope,
  kinds: FieldKindRegistry,
  analysis:
    | Pick<AnalysisCapability, 'dense' | 'expressions' | 'dateDiffUnits'>
    | undefined,
  limits: RuntimeLimits,
  counted: BudgetCounter,
): Issue[] {
  return config.groups.flatMap((group, index) => {
    const path: IssuePath = ['groups', index];
    // A band of a number computed per record (N3): its expression is held
    // to the rules a formula's is, and its width to a band's.
    if (group.field === undefined)
      return [
        ...displayNameIssues(group, path),
        ...(group.type === AggregationGroupTypes.HISTOGRAM &&
        'expression' in group
          ? budgetedExpressionIssues(
              group.expression,
              scope,
              [...path, 'expression'],
              analysis?.expressions === true,
              limits,
              counted,
              dateDiffUnitsOf(analysis),
            )
          : [issue('analysis.config.malformed', [...path, 'field'])]),
        ...intervalIssues(group, path),
      ];
    // With `rootGroups`, a dimension over a root field groups the elements by
    // the record they belong to.
    const capability =
      scope.aggregations.get(group.field) ??
      scope.rootAggregations.get(group.field);
    if (!capability)
      return [
        // With `elements`, a dimension buckets the entries of the innermost
        // element and Wow reaches no further out; a root field named there is
        // not a typo, so it does not read as one.
        issue(unknownOrOutside(scope, group.field), [...path, 'field'], {
          field: group.field,
        }),
      ];
    if (!capability.groups.includes(group.type))
      return [
        issue('analysis.group.unsupported', [...path, 'type'], {
          field: group.field,
          type: group.type,
        }),
      ];

    const issues: Issue[] = [
      ...displayNameIssues(group, path),
      ...intervalIssues(group, path),
    ];
    if (group.type === AggregationGroupTypes.DATE_HISTOGRAM) {
      if (!capability.dateUnits?.includes(group.unit))
        issues.push(
          issue('analysis.group.unit-unsupported', [...path, 'unit'], {
            unit: group.unit,
          }),
        );
    }
    if (group.type === AggregationGroupTypes.DATE_PART) {
      if (!datePartsOf(capability).includes(group.part))
        issues.push(
          issue('analysis.group.part-unsupported', [...path, 'part'], {
            part: group.part,
          }),
        );
    }
    if (
      group.type === AggregationGroupTypes.DATE_HISTOGRAM ||
      group.type === AggregationGroupTypes.DATE_PART
    ) {
      // A calendar dimension fills in every bucket its range — or its part's
      // domain — implies rather than only the ones that have rows, and a
      // second dimension would multiply that filling out across each of its
      // own keys. Wow refuses it.
      if (
        group.type === AggregationGroupTypes.DATE_HISTOGRAM &&
        group.dense === true &&
        analysis?.dense === false
      )
        issues.push(
          issue('analysis.group.dense-unsupported', [...path, 'dense']),
        );
      else if (group.dense === true && config.groups.length !== 1)
        issues.push(
          issue('analysis.group.dense-not-alone', [...path, 'dense']),
        );
      // Only the blank check, which is Wow's own. The server owns this zone,
      // so the browser's zone table has no standing over it: a name the
      // backend knows, or a fixed offset such as `UTC+8`, must not be refused
      // because this client's ICU does not recognize it — anything needing the
      // zone's clock is left out where the browser cannot read it (#10778). A
      // filter value is the opposite case — it is resolved here against dayjs,
      // so an unknown zone there is an error.
      if (group.timeZone !== undefined) {
        if (typeof group.timeZone !== 'string')
          issues.push(
            issue('analysis.config.malformed', [...path, 'timeZone']),
          );
        else if (group.timeZone.trim() === '')
          issues.push(
            issue('analysis.group.blank-time-zone', [...path, 'timeZone']),
          );
      }
    }
    if (group.type === AggregationGroupTypes.TERMS) {
      if (group.missingKey !== undefined) {
        if (typeof group.missingKey !== 'string')
          issues.push(
            issue('analysis.config.malformed', [...path, 'missingKey']),
          );
        else if (group.missingKey.trim() === '')
          issues.push(
            issue('analysis.group.blank-missing-key', [...path, 'missingKey']),
          );
        // Wow allows a sentinel bucket on single-valued string fields only —
        // nullable ones being the case it exists for — and refuses
        // multi-valued, numeric and boolean fields at schema validation. The
        // kind answers what shape its values have, and the field's own
        // candidates can still veto it: a closed set of numeric codes is a
        // numeric field whatever its kind is called.
        else if (!missingKeyAllowed(scope, group.field, kinds))
          issues.push(
            issue(
              'analysis.group.missing-key-unsupported',
              [...path, 'missingKey'],
              { field: group.field },
            ),
          );
      }
    }
    return issues;
  });
}

/**
 * Whether this dimension's field can carry a sentinel bucket key.
 *
 * A field the definition no longer declares says nothing either way: the
 * aggregation capability admitted the name, and inventing a second finding
 * over a missing declaration would bury the first one.
 */
function missingKeyAllowed(
  scope: AnalysisScope,
  name: string,
  kinds: FieldKindRegistry,
): boolean {
  // The source keeps no such bucket, whatever the field holds.
  const capability =
    scope.aggregations.get(name) ?? scope.rootAggregations.get(name);
  if (capability?.missingKey === false) return false;
  const field =
    scope.fields.get(name) ??
    scope.rootFields.find(field => field.name === name);
  if (!field) return true;
  return isSingleStringField(field, kinds.get(field.kind));
}

/** A band must be wider than nothing. */
function intervalIssues(group: AnalysisGroup, path: IssuePath): Issue[] {
  return group.type === AggregationGroupTypes.HISTOGRAM &&
    !(Number.isFinite(group.interval) && group.interval > 0)
    ? [issue('analysis.group.interval-not-positive', [...path, 'interval'])]
    : [];
}
