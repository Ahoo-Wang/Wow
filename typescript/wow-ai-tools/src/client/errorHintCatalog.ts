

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

const DEFAULT_MAX_SUGGESTIONS = 10;
const MAX_OPERATOR_LIST = 20;

function normalizeToken(value: string): string {
  return value.toLowerCase().replace(/[^a-z0-9]+/g, '');
}

function suffixOf(path: string): string {
  const dot = path.lastIndexOf('.');
  return dot >= 0 ? path.slice(dot + 1) : path;
}

/** Computes Levenshtein edit distance between two normalized strings. */
export function editDistance(a: string, b: string): number {
  const m = a.length;
  const n = b.length;
  let prev = Array.from({ length: n + 1 }, (_, j) => j);
  for (let i = 1; i <= m; i += 1) {
    const curr = new Array<number>(n + 1);
    curr[0] = i;
    for (let j = 1; j <= n; j += 1) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost);
    }
    prev = curr;
  }
  return prev[n];
}

function sharedPrefixLength(
  a: readonly string[],
  b: readonly string[],
): number {
  const limit = Math.min(a.length, b.length);
  let count = 0;
  while (count < limit && a[count] === b[count]) {
    count += 1;
  }
  return count;
}

/**
 * Returns up to `max` closest-matching (or sample) candidate names for an
 * unknown field, command, or property path so an LLM can self-correct in one step.
 */
export function suggestClosestNames(
  unknownName: string,
  candidates: readonly string[],
  max = DEFAULT_MAX_SUGGESTIONS,
): readonly string[] {
  const unique = [...new Set(candidates)];
  if (unique.length === 0 || max <= 0) return [];
  const needle = normalizeToken(unknownName);
  const needleLeaf = normalizeToken(suffixOf(unknownName));
  if (needle === '') {
    return unique.slice(0, max);
  }
  const unknownLower = unknownName.toLowerCase();
  const unknownParent = unknownLower.split('.').slice(0, -1);
  const scored = unique.map((candidate, index) => {
    const norm = normalizeToken(candidate);
    const leaf = normalizeToken(suffixOf(candidate));
    const candLower = candidate.toLowerCase();
    const candParent = candLower.split('.').slice(0, -1);
    const sharedParent = sharedPrefixLength(unknownParent, candParent);
    const isExactParent =
      unknownParent.length > 0 &&
      sharedParent === unknownParent.length &&
      candParent.length === unknownParent.length;
    const isUnderParent =
      unknownParent.length > 0 &&
      sharedParent === unknownParent.length &&
      candParent.length > unknownParent.length;
    const isContainerAncestor = unknownLower.startsWith(`${candLower}.`);

    const leafDist = editDistance(leaf, needleLeaf);
    let leafScore = 1000;
    if (norm === needle) {
      leafScore = 0;
    } else if (leaf === needleLeaf) {
      leafScore = 1;
    } else if (
      norm.includes(needle) ||
      (!isContainerAncestor && needle.includes(norm)) ||
      (needleLeaf.length >= 2 &&
        (leaf.includes(needleLeaf) || needleLeaf.includes(leaf)))
    ) {
      leafScore = 10;
    } else {
      const dist = Math.min(editDistance(norm, needle), leafDist);
      if (dist <= Math.max(3, Math.floor(needleLeaf.length / 2))) {
        leafScore = 20 + dist;
      }
    }

    let score: number;
    if (leafScore === 0) {
      score = 0;
    } else if (leafScore === 1) {
      score = isUnderParent ? 2 : Math.max(3, 6 - sharedParent);
    } else if (isExactParent) {
      score = leafScore <= 40 ? 10 + leafScore : 50 + Math.min(40, leafDist);
    } else if (isUnderParent) {
      score =
        leafScore <= 40
          ? 15 + leafScore
          : 120 +
            (candParent.length - unknownParent.length) * 10 +
            Math.min(40, leafDist);
    } else if (leafScore <= 40) {
      score = 80 + leafScore - Math.min(20, sharedParent * 5);
    } else if (sharedParent > 0) {
      score = 500 - Math.min(400, sharedParent * 50) + Math.min(40, leafDist);
    } else {
      score = 1000;
    }
    return { candidate, score, index };
  });
  scored.sort((a, b) => a.score - b.score || a.index - b.index);
  return scored.slice(0, max).map(entry => entry.candidate);
}

/** Formats a bounded comma-separated list of values with an overflow suffix. */
export function formatBoundedList(
  items: readonly string[],
  max = DEFAULT_MAX_SUGGESTIONS,
): string {
  if (items.length <= max) return items.join(', ');
  return `${items.slice(0, max).join(', ')} (+${items.length - max} more)`;
}

/** Formats a bounded list of allowed filter operators. */
export function formatAllowedOperators(operators: readonly string[]): string {
  return formatBoundedList(operators, MAX_OPERATOR_LIST);
}

const HINT_MODEL_DESC =
  'Inspect fields/capabilities via catalog_discover(action: "model_descriptor").';
const HINT_RETRY_LATER =
  'Service or storage temporarily unavailable; retry shortly.';
const HINT_BUSY_RETRY =
  'Service is busy or rate-limited; wait (respecting retryAfterMs) and retry.';
const HINT_COMMAND_SCHEMA =
  'Command body failed validation; inspect schema via catalog_discover(action: "command_schema").';
const HINT_OUTCOME_UNKNOWN =
  'Command timed out or outcome unknown; check wow_query(mode: "state") before retrying.';
const HINT_METRIC_FILTER =
  'Metric filters only allow scalar predicates (no "search", "element-match", or array fields); move to top-level filter or elements[].filter.';
const HINT_SORT_LIMITS =
  'Remove duplicate sort[] fields and stay within descriptor maxSortFields.';
const HINT_PROTECTED_FIELD =
  'Field is protected or not projectable; pick accessible fields from model_descriptor.';
const HINT_TEMPORAL_FIELD =
  'Temporal filters/groups require a date/epoch field (e.g. firstEventTime); check model_descriptor.';
const HINT_TOO_MANY_GROUPS =
  'Unsorted aggregation exceeded limit; add sort ([{ "field": "<metricAlias>", "direction": "desc" }]), narrow filter, or raise limit.';
const HINT_CURSOR_RESET =
  'Restart cursor pagination from page 1 (omit cursor) with unique cursor-sortable fields, or use mode: "paged".';
const HINT_FRESH_RETRY =
  'Request ID conflict or expired reservation; retry as a fresh call.';
const HINT_ROUTE_SCHEMA =
  'Request inputs failed validation; inspect schema via catalog_discover(action: "routes").';
const HINT_AGGREGATE_DELETED =
  'Aggregate is deleted and takes no command until it is restored, which RestoreAggregate does where the host allows it; its record is read with deletion: "deleted"|"all".';
const HINT_SINGLE_VALUE_METRIC =
  '"any"/"first"/"last" metrics require a single-valued field; expand arrays via elements[] or pick a scalar field.';

/** Maps server RFC 9457 `ProblemDetails.violations[].code` to concise LLM recovery hints. */
export const VIOLATION_HINTS: Readonly<Record<string, string>> = {
  'unknown-type':
    'Use lowercase kebab-case V10 discriminators for filter "op", groupBy[].type, metrics[].type, and expression.type.',
  'unknown-value':
    'Use lowercase kebab-case wire enums (asc|desc, day, active|deleted|all).',
  'invalid-value': `Check missing or mistyped JSON fields at the violation path. ${HINT_MODEL_DESC}`,
  'count-requires-filter':
    'Unfiltered counts are forbidden; add a filter or set pagination.totalMode: "none".',
  'too-many-groups': HINT_TOO_MANY_GROUPS,
  'residual-groups-exceeded':
    'Post-grouping having/sort exceeded group budget; narrow the top-level filter.',
  'size-out-of-range':
    'Keep pagination.size/limit within descriptor limits and pagination.index >= 1.',
  'filter-too-large':
    'Simplify the filter/having tree or split large "in" lists within descriptor limits.',
  'expensive-operator-disabled':
    'Expensive features (expressions, dense, elements, first/last) are disabled; simplify per model_descriptor.',
  'invalid-cursor': HINT_CURSOR_RESET,
  'cursor-not-allowed': HINT_CURSOR_RESET,
  'cursor-sort-duplicate': HINT_SORT_LIMITS,
  'cursor-sort-too-many': HINT_SORT_LIMITS,
  'protected-aggregation': HINT_PROTECTED_FIELD,
  'protected-comparison': HINT_PROTECTED_FIELD,
  'not-projectable':
    'Field cannot be used in projection; omit "projection" or select projectable parent/sibling fields from model_descriptor.',
  'incomplete-projection':
    'Pass projection.include with projectable fields from model_descriptor.',
  'temporal-representation-required': HINT_TEMPORAL_FIELD,
  'temporal-aggregation-unsupported': HINT_TEMPORAL_FIELD,
  'metric-filter-search': HINT_METRIC_FILTER,
  'metric-filter-element-match': HINT_METRIC_FILTER,
  'metric-filter-array-field': HINT_METRIC_FILTER,
  'not-collection': `Collection operators require an array field. ${HINT_MODEL_DESC}`,
  'not-single-string': `String operators require a single string field. ${HINT_MODEL_DESC}`,
  'array-equality':
    'Use "in" or "contains-all" (with "values" array) instead of "eq"/"ne" with an array.',
  'parallel-array-sort':
    'Cannot sort by two independent arrays; sort by root fields or one array.',
  'any-requires-single-value': HINT_SINGLE_VALUE_METRIC,
  'missing-key-requires-string':
    'Remove "missingKey" from this terms group: "missingKey" is only supported on single-valued string fields.',
  'first-last-requires-single-value': HINT_SINGLE_VALUE_METRIC,
  'first-last-requires-order-by':
    'Specify a sortable "orderBy" field on "first"/"last" metrics.',
  'sort-too-many': HINT_SORT_LIMITS,
  'sort-field-duplicate': HINT_SORT_LIMITS,
  'model-search-unsupported':
    'Full-text "search" is unsupported; use "contains", "starts-with", or "eq".',
  'replay-too-long':
    'State read exceeds replay limit; narrow trace versions or read current state.',
  'previous-unshiftable':
    '"previous" window needs any filter on its date-histogram field as a top-level AND instant range.',
  'identity-undefined':
    'Model has no record identity; avoid "id"/"ids" filters and cursor mode.',
  'storage-unsupported': `Feature unsupported by storage backend. ${HINT_MODEL_DESC}`,
};

/** Maps Wow RFC 9457 `problemCode` / `errorCode` values to concise LLM recovery hints. */
export const PROBLEM_CODE_HINTS: Readonly<Record<string, string>> = {
  'wow.aggregate.deleted': HINT_AGGREGATE_DELETED,
  'wow.aggregate.exists':
    'Aggregate ID already exists; omit aggregateId or supply a new ID.',
  'wow.aggregate.version-mismatch':
    'Version mismatch; re-read state with wow_query(mode: "state") before retrying.',
  'wow.command.invalid': HINT_COMMAND_SCHEMA,
  'wow.command.malformed': HINT_COMMAND_SCHEMA,
  'wow.command.unhandled':
    'Aggregate does not handle this command; verify name/targetAggregate via catalog_discover(action: "list", scope: "commands").',
  'wow.wait.invalid':
    'Set wait to "default", "accepted", "committed", or "snapshot".',
  'wow.command.request-id-reused': HINT_FRESH_RETRY,
  'wow.command.request-voided': HINT_FRESH_RETRY,
  'wow.command.contended': HINT_BUSY_RETRY,
  'wow.command.busy': HINT_BUSY_RETRY,
  'wow.request.rate-limited': HINT_BUSY_RETRY,
  'wow.query.busy': HINT_BUSY_RETRY,
  'wow.command.unknown': HINT_OUTCOME_UNKNOWN,
  'wow.wait.timeout': HINT_OUTCOME_UNKNOWN,
  'wow.command.decide-timeout': HINT_OUTCOME_UNKNOWN,
  'wow.query.timeout':
    'Query timed out; narrow filter, reduce size/limit, or simplify groupBy.',
  'wow.query.too-many-groups': HINT_TOO_MANY_GROUPS,
  'wow.query.out-of-range':
    'Expression overflowed numeric range; narrow operands or filter extreme values.',
  'wow.query.dataset-not-found':
    'Dataset not found; call catalog_discover(action: "list", scope: "datasets") for canonical { context, name }.',
  'wow.query.dataset-unavailable': HINT_RETRY_LATER,
  'wow.query.indexes-unsettled': HINT_RETRY_LATER,
  'wow.query.min-version-not-reached':
    'Aggregate has not reached minVersion yet; retry shortly or lower minVersion.',
  'wow.route.malformed': HINT_ROUTE_SCHEMA,
  'wow.request.invalid': HINT_ROUTE_SCHEMA,
  'wow.request.malformed': HINT_ROUTE_SCHEMA,
  'wow.storage.unavailable': HINT_RETRY_LATER,
  'wow.peer.unavailable': HINT_RETRY_LATER,
  'wow.auth.unavailable': HINT_RETRY_LATER,
  'wow.node.closing': HINT_RETRY_LATER,
  'wow.node.standby': HINT_RETRY_LATER,
  'wow.node.starting': HINT_RETRY_LATER,
};
