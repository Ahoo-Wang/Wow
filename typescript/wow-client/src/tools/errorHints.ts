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

import type { QueryModelDescriptor } from '../dsl/descriptor.js';
import type { ToolJsonObject } from '../dsl/toolContract.js';
import type { WowToolErrorOutput } from './types.js';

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
  const violations = readViolations(error);
  const message = error.message;

  const unknownFieldMatch = /Unknown logical field \[([^\]]+)\]/i.exec(message);
  if (unknownFieldMatch) {
    const badField = unknownFieldMatch[1];
    const declared = context?.descriptor?.fields.map(f => f.path) ?? [];
    const suggestions = suggestClosestNames(badField, declared);
    const suggestionSuffix =
      suggestions.length > 0
        ? ` Closest/sample declared fields: ${suggestions.join(', ')}.`
        : '';
    appendUniqueHint(
      hints,
      `Field "${badField}" is not declared on this model. Call catalog_discover(action: "model_descriptor") and use only declared filterable/sortable/aggregatable field paths.${suggestionSuffix}`,
    );
    const elemPaths = context?.descriptor?.elements.map(e => e.path) ?? [];
    const duplicatedElem = elemPaths.find(
      ep =>
        badField.startsWith(`${ep}.${ep}.`) || badField.startsWith(`${ep}.`),
    );
    const segments = badField.split('.');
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
    error.code === 'conflict' ||
    /version conflict/i.test(message)
  ) {
    appendUniqueHint(
      hints,
      'Aggregate version or state conflict detected. Re-read the latest aggregate state/version with wow_query(mode: "state") before retrying.',
    );
  }

  if (error.code === 'rejected') {
    appendUniqueHint(
      hints,
      'The domain aggregate rejected this command. Review the message/violations and inspect current aggregate state with wow_query(mode: "state") before adjusting arguments.',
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
    !unknownFieldMatch &&
    (/(?:invalid|missing)[^\n]*\[[^\n]*\.time\]/i.test(message) ||
      /\bBEFORE_TODAY\b[^\n]*\btime\b/i.test(message))
  ) {
    appendUniqueHint(
      hints,
      'Use { "op": "before-today", "field": "<field>", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "<field>" } for anything before the current instant.',
    );
  }

  if (
    !unknownFieldMatch &&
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
