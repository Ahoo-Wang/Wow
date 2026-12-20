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

import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../core/contract.js';
import type { WowToolErrorOutput } from './types.js';
import { hasOwnKey } from '../core/ownKeys.js';

const DEFAULT_MAX_SUGGESTIONS = 10;
const MAX_OPERATOR_LIST = 20;

function normalizeToken(value: string): string {
  return value.toLowerCase().replace(/[^a-z0-9]+/g, '');
}

function suffixOf(path: string): string {
  const dot = path.lastIndexOf('.');
  return dot >= 0 ? path.slice(dot + 1) : path;
}

function editDistance(a: string, b: string): number {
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

function readHttpStatus(error: WowToolErrorOutput): number | undefined {
  const details = error.details;
  if (
    details !== null &&
    typeof details === 'object' &&
    !Array.isArray(details)
  ) {
    const status = (details as ToolJsonObject).status;
    if (typeof status === 'number') return status;
  }
  return undefined;
}

interface ErrorViolationLike {
  readonly path?: string;
  readonly code?: string;
  readonly message?: string;
}

function readViolations(
  error: WowToolErrorOutput,
): readonly ErrorViolationLike[] {
  const details = error.details;
  if (
    details !== null &&
    typeof details === 'object' &&
    !Array.isArray(details)
  ) {
    const violations = (details as ToolJsonObject).violations;
    if (Array.isArray(violations)) {
      return violations.filter(
        (v): v is ErrorViolationLike =>
          v !== null && typeof v === 'object' && !Array.isArray(v),
      );
    }
  }
  return [];
}

function deriveElementScopeParts(
  fieldPath: string | undefined,
  descriptor: QueryModelDescriptor | undefined,
): { readonly arrayPath: string; readonly relativeField: string } {
  const elements = descriptor?.elements ?? [];
  if (fieldPath) {
    const matchedElem = elements
      .filter(e => fieldPath.startsWith(`${e.path}.`))
      .sort((a, b) => b.path.length - a.path.length)[0];
    if (matchedElem) {
      return {
        arrayPath: matchedElem.path,
        relativeField: fieldPath.slice(matchedElem.path.length + 1),
      };
    }
    const segments = fieldPath.split('.');
    if (segments[0] === 'state' && segments.length >= 3) {
      return {
        arrayPath: `${segments[0]}.${segments[1]}`,
        relativeField: segments.slice(2).join('.'),
      };
    }
    if (segments.length >= 2) {
      return {
        arrayPath: segments[0],
        relativeField: segments.slice(1).join('.'),
      };
    }
  }
  const fallbackArrayPath =
    elements.find(e => e.aggregate)?.path ?? elements[0]?.path ?? '<arrayPath>';
  return {
    arrayPath: fallbackArrayPath,
    relativeField: 'skuId.brandName',
  };
}

function appendUniqueHint(hints: string[], candidate: string): void {
  if (!hints.includes(candidate)) {
    hints.push(candidate);
  }
}

function readProblemCode(error: WowToolErrorOutput): string | undefined {
  const details = error.details;
  if (
    details !== null &&
    typeof details === 'object' &&
    !Array.isArray(details)
  ) {
    const obj = details as ToolJsonObject;
    if (typeof obj.problemCode === 'string') return obj.problemCode;
    if (typeof obj.errorCode === 'string') return obj.errorCode;
  }
  return undefined;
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

const VIOLATION_HINTS: Readonly<Record<string, string>> = {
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

const PROBLEM_CODE_HINTS: Readonly<Record<string, string>> = {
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

function findDescriptorField(
  descriptor: QueryModelDescriptor | undefined,
  path: string | undefined,
) {
  if (!descriptor || !path) return undefined;
  return descriptor.fields.find(
    f => f.path === path || f.aliases.includes(path),
  );
}

/** Optional context used to specialize HTTP / backend error hints. */
export interface EnrichClientErrorContext {
  readonly descriptor?: QueryModelDescriptor;
  readonly command?: string;
}

/**
 * Enriches a structured {@link WowToolErrorOutput} (typically from
 * `formatClientError`) with actionable 1-step self-correction `hints` based on
 * HTTP status, Wow error code, and backend error messages.
 */
export function enrichClientError(
  error: WowToolErrorOutput,
  context?: EnrichClientErrorContext,
): WowToolErrorOutput {
  if (error.code === 'aborted') {
    return error;
  }
  const hints: string[] = [...(error.hints ?? [])];
  const status = readHttpStatus(error);
  const problemCode = readProblemCode(error);
  const violations = readViolations(error);
  const message = error.message;

  if (problemCode !== undefined && hasOwnKey(PROBLEM_CODE_HINTS, problemCode)) {
    appendUniqueHint(hints, PROBLEM_CODE_HINTS[problemCode]);
  }

  const unknownFieldViolation = violations.find(
    v =>
      v.code === 'unknown-field' && typeof v.path === 'string' && v.path !== '',
  );
  const unknownFieldMatch = /Unknown logical field \[([^\]]+)\]/i.exec(message);
  const badUnknownField = unknownFieldMatch?.[1] ?? unknownFieldViolation?.path;
  if (badUnknownField) {
    const declared = context?.descriptor?.fields.map(f => f.path) ?? [];
    const suggestions = suggestClosestNames(badUnknownField, declared);
    const suggestionSuffix =
      suggestions.length > 0
        ? ` Closest/sample declared fields: ${suggestions.join(', ')}.`
        : '';
    appendUniqueHint(
      hints,
      `Field "${badUnknownField}" is not declared on this model. Call catalog_discover(action: "model_descriptor") and use only declared filterable/sortable/aggregatable field paths.${suggestionSuffix}`,
    );
    const elemPaths = context?.descriptor?.elements.map(e => e.path) ?? [];
    const duplicatedElem = elemPaths.find(
      ep =>
        badUnknownField.startsWith(`${ep}.${ep}.`) ||
        badUnknownField.startsWith(`${ep}.`),
    );
    const segments = badUnknownField.split('.');
    const hasRepeatedPrefix =
      segments.length >= 4 &&
      `${segments[0]}.${segments[1]}` === `${segments[2]}.${segments[3]}`;
    if (duplicatedElem || hasRepeatedPrefix) {
      appendUniqueHint(
        hints,
        'When elements: [{ path }] is active, element fields must be relative to path (do not repeat the element path prefix), and root fields in groupBy require scope: "root".',
      );
    }
  }

  for (const v of violations) {
    if (typeof v.code !== 'string') continue;
    if (v.code === 'unsupported-capability') {
      const desc = findDescriptorField(context?.descriptor, v.path);
      if (desc) {
        const parts: string[] = [];
        if (desc.filter.operators.length > 0) {
          parts.push(
            `filter: ${formatAllowedOperators(desc.filter.operators)}`,
          );
        }
        if (desc.aggregate && desc.aggregate.groups.length > 0) {
          parts.push(`groups: ${desc.aggregate.groups.join(', ')}`);
        }
        if (desc.aggregate && desc.aggregate.functions.length > 0) {
          parts.push(`functions: ${desc.aggregate.functions.join(', ')}`);
        }
        appendUniqueHint(
          hints,
          parts.length > 0
            ? `Field "${desc.path}" supports ${parts.join('; ')}.`
            : `Field "${desc.path}" does not support that query capability; check catalog_discover(action: "model_descriptor").`,
        );
      } else {
        appendUniqueHint(
          hints,
          'Field does not support the requested operator/sort/aggregation capability; inspect allowed capabilities via catalog_discover(action: "model_descriptor").',
        );
      }
      continue;
    }
    if (v.code === 'value-mismatch') {
      const desc = findDescriptorField(context?.descriptor, v.path);
      if (desc) {
        const enumPart =
          Array.isArray(desc.enum) && desc.enum.length > 0
            ? ` Allowed values: ${formatBoundedList(desc.enum.map(entry => String(entry.value)))}.`
            : '';
        appendUniqueHint(
          hints,
          `Value does not match field "${desc.path}" (types: ${desc.types.join('|')}).${enumPart}`,
        );
      } else {
        appendUniqueHint(
          hints,
          'Filter value falls outside the field type or enum domain; inspect field types/enum via catalog_discover(action: "model_descriptor").',
        );
      }
      continue;
    }
    if (hasOwnKey(VIOLATION_HINTS, v.code)) {
      appendUniqueHint(hints, VIOLATION_HINTS[v.code]);
    }
  }

  const unknownPropMatch =
    /Unknown property \[([^\]]+)\]|Unknown property "([^"]+)"/i.exec(message);
  if (unknownPropMatch) {
    const badProp = unknownPropMatch[1] ?? unknownPropMatch[2];
    const isMetricScope =
      badProp === 'scope' &&
      (/\bmetrics\[\d+\]/i.test(message) ||
        violations.some(
          v => typeof v.path === 'string' && /^metrics\[\d+\]/i.test(v.path),
        ));
    if (isMetricScope) {
      appendUniqueHint(
        hints,
        '"scope" is only supported on groupBy items (e.g. { "type": "terms", "field": "...", "scope": "root", "alias": "..." }), not on metrics or metrics[].expression. Remove "scope" from metrics.',
      );
    } else {
      const schemaHint = context?.command
        ? ` Inspect the command schema with catalog_discover(action: "command_schema", command: "${context.command}").`
        : '';
      appendUniqueHint(
        hints,
        `Remove undocumented property "${badProp}" and match the tool parameter schema (do not pass capability metadata such as "aggregations").${schemaHint}`,
      );
    }
  }

  const elemScopeViolation = violations.find(
    v => v.code === 'element-scope-required',
  );
  const elemScopeMsgMatch =
    /Field \[([^\]]+)\] requires its declared element scope/i.exec(message);
  if (
    elemScopeViolation !== undefined ||
    elemScopeMsgMatch !== null ||
    /\belement-scope-required\b/i.test(message)
  ) {
    const failingField =
      (typeof elemScopeViolation?.path === 'string' &&
      elemScopeViolation.path.trim() !== ''
        ? elemScopeViolation.path.trim()
        : undefined) ?? elemScopeMsgMatch?.[1];
    const { arrayPath, relativeField } = deriveElementScopeParts(
      failingField,
      context?.descriptor,
    );
    appendUniqueHint(
      hints,
      `Add elements: [{ "path": "${arrayPath}" }] to wow_aggregate and use relative field names (e.g. "${relativeField}") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).`,
    );
  }

  const hasLocalTargetCheck =
    error.details !== null &&
    typeof error.details === 'object' &&
    !Array.isArray(error.details) &&
    'availableTargets' in (error.details as ToolJsonObject);

  if (
    !hasLocalTargetCheck &&
    (status === 404 ||
      error.code === 'not_found' ||
      /\bno route\b/i.test(message))
  ) {
    appendUniqueHint(
      hints,
      'Call catalog_discover(action: "list") to get exact canonical { context, name } targets; do not guess plural/singular names or repeat the "<context>." prefix in name.',
    );
  }

  if (status === 401 || status === 403 || error.code === 'forbidden') {
    appendUniqueHint(
      hints,
      'Caller lacks permission for this resource or operation. Do not retry the same call; inform the user or pick an authorized target from catalog_discover.',
    );
  }

  if (
    status === 409 ||
    status === 412 ||
    error.code === 'conflict' ||
    /version conflict/i.test(message)
  ) {
    if (
      problemCode === undefined ||
      !hasOwnKey(PROBLEM_CODE_HINTS, problemCode)
    ) {
      appendUniqueHint(
        hints,
        'Aggregate version or state conflict detected. Re-read the latest aggregate state/version with wow_query(mode: "state") before retrying.',
      );
    }
  }

  if (
    status === 410 &&
    !(problemCode && hasOwnKey(PROBLEM_CODE_HINTS, problemCode))
  ) {
    appendUniqueHint(hints, PROBLEM_CODE_HINTS['wow.aggregate.deleted']);
  }

  if (error.code === 'rejected' || status === 422) {
    appendUniqueHint(
      hints,
      'The domain aggregate rejected this command. Review the message/violations and inspect current aggregate state with wow_query(mode: "state") before adjusting arguments.',
    );
  }

  if (
    status === 429 &&
    !(problemCode && hasOwnKey(PROBLEM_CODE_HINTS, problemCode))
  ) {
    appendUniqueHint(hints, PROBLEM_CODE_HINTS['wow.request.rate-limited']);
  }

  if (
    (status === 503 || status === 504) &&
    !(problemCode && hasOwnKey(PROBLEM_CODE_HINTS, problemCode))
  ) {
    appendUniqueHint(
      hints,
      status === 504
        ? 'Request timed out; narrow the query or inspect aggregate state before retrying.'
        : 'Service is temporarily unavailable; retry after a brief delay.',
    );
  }

  if (/AGGREGATE_NUMERIC|does not support numeric/i.test(message)) {
    appendUniqueHint(
      hints,
      'Numeric metrics (sum/avg/min/max) require a numeric field. For date/time fields, use "first"/"last" metrics for earliest/latest values or "date-histogram" in groupBy; call catalog_discover(action: "model_descriptor") to check field aggregate.functions.',
    );
  }

  if (/sort fields must reference aggregation aliases/i.test(message)) {
    appendUniqueHint(
      hints,
      'sort[].field in wow_aggregate must match a declared groupBy or metric alias (not a raw field path).',
    );
  }

  if (
    !badUnknownField &&
    (/(?:invalid|missing)[^\n]*\[[^\n]*\.time\]/i.test(message) ||
      /\bBEFORE_TODAY\b[^\n]*\btime\b/i.test(message))
  ) {
    appendUniqueHint(
      hints,
      'Use { "op": "before-today", "field": "<field>", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "<field>" } for anything before the current instant.',
    );
  }

  if (
    !badUnknownField &&
    (/(?:invalid|missing)[^\n]*\[[^\n]*\.predicate\]/i.test(message) ||
      /\b(?:element-match|ELEMENT_MATCH)\b[^\n]*\bpredicate\b/i.test(message))
  ) {
    appendUniqueHint(
      hints,
      'Use { "op": "element-match", "field": "<arrayField>", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
  }

  if (
    hints.length === (error.hints?.length ?? 0) &&
    (status === 400 || error.code === 'validation_failed')
  ) {
    appendUniqueHint(
      hints,
      'Verify field paths, operators, and parameter types against catalog_discover before retrying.',
    );
  }

  return hints.length > 0 ? { ...error, hints } : error;
}

/** Builds structured `warnings` for `wow_query` responses when caveats apply. */
export function buildQueryWarnings(options: {
  readonly outputTruncated: boolean;
  readonly exact?: boolean;
  readonly limited?: boolean;
  readonly limit?: number;
  readonly traceOmittedState?: boolean;
  readonly redacted?: boolean;
}): readonly string[] {
  const warnings: string[] = [];
  if (options.outputTruncated) {
    warnings.push(
      'Output was truncated to fit the response byte budget. Narrow the filter, reduce pagination.size, or select fewer fields with projection.include.',
    );
  }
  if (options.exact === false) {
    warnings.push(
      'Total count is approximate (exact: false). Pass pagination.totalMode: "exact" or narrow the filter if an exact total is required.',
    );
  }
  if (options.limited === true) {
    warnings.push(
      `Results hit the query limit (${options.limit ?? 'default'}); more matching rows may exist. Narrow the filter or use mode: "paged" / "cursor".`,
    );
  }
  if (options.traceOmittedState === true) {
    warnings.push(
      'Trace commits omit per-commit state snapshots (includeState: false). Pass includeState: true (optionally bounded by stateOptions.fromVersion / toVersion) when state snapshots are needed.',
    );
  }
  if (options.redacted === true) {
    warnings.push(
      'One or more confidential/sensitive fields were redacted ([REDACTED]) in this response.',
    );
  }
  return warnings;
}

/** Checks whether a redacted `ToolJsonValue` contains any `[REDACTED]` markers. */
export function containsRedactedMarker(
  value: unknown,
  marker: string,
): boolean {
  if (value === marker) return true;
  if (Array.isArray(value)) {
    return value.some(item => containsRedactedMarker(item, marker));
  }
  if (value !== null && typeof value === 'object') {
    return Object.values(value).some(item =>
      containsRedactedMarker(item, marker),
    );
  }
  return false;
}
