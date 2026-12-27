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

import type { ReadFreshness } from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../core/contract.js';
import { hasOwnKey } from '../core/ownKeys.js';
import {
  containsMarkerValue as containsRedactedMarker,
  formatBoundedList,
  suggestClosestNames,
} from '../core/textUtils.js';
import {
  formatAllowedOperators,
  HINT_OUTCOME_UNKNOWN,
  PROBLEM_CODE_HINTS,
  VIOLATION_HINTS,
} from './errorHintCatalog.js';
import {
  isConfidentialSensitivity,
  isSensitiveFieldPath,
} from './fieldLookup.js';
import type { WowToolErrorOutput } from './types.js';

export {
  containsRedactedMarker,
  formatAllowedOperators,
  formatBoundedList,
  suggestClosestNames,
};

interface ErrorViolationLike {
  readonly path?: string;
  readonly code?: string;
  readonly message?: string;
}

function detailsObject(error: WowToolErrorOutput): ToolJsonObject | undefined {
  const details = error.details;
  return details !== null &&
    typeof details === 'object' &&
    !Array.isArray(details)
    ? (details as ToolJsonObject)
    : undefined;
}

function readHttpStatus(error: WowToolErrorOutput): number | undefined {
  const status = detailsObject(error)?.status;
  return typeof status === 'number' ? status : undefined;
}

function readProblemCode(error: WowToolErrorOutput): string | undefined {
  const obj = detailsObject(error);
  if (!obj) return undefined;
  if (typeof obj.problemCode === 'string') return obj.problemCode;
  if (typeof obj.errorCode === 'string') return obj.errorCode;
  return undefined;
}

function readViolations(
  error: WowToolErrorOutput,
): readonly ErrorViolationLike[] {
  const violations = detailsObject(error)?.violations;
  if (!Array.isArray(violations)) return [];
  return violations.filter(
    (v): v is ErrorViolationLike =>
      v !== null && typeof v === 'object' && !Array.isArray(v),
  );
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

function findDescriptorField(
  descriptor: QueryModelDescriptor | undefined,
  path: string | undefined,
) {
  if (!descriptor || !path) return undefined;
  return descriptor.fields.find(
    f => f.path === path || f.aliases.includes(path),
  );
}

function suggestProjectableFor(
  descriptor: QueryModelDescriptor | undefined,
  path: string | undefined,
): string {
  if (!descriptor || !path) return VIOLATION_HINTS['not-projectable'];
  const allProjectable = descriptor.fields
    .filter(
      f =>
        !isConfidentialSensitivity(f.sensitivity) &&
        !isSensitiveFieldPath(f.path) &&
        f.project,
    )
    .map(f => f.path);
  const projectableSet = new Set(allProjectable);
  const ancestors: string[] = [];
  const parts = path.split('.');
  for (let len = parts.length - 1; len >= 1; len -= 1) {
    const parent = parts.slice(0, len).join('.');
    if (projectableSet.has(parent) && !ancestors.includes(parent)) {
      ancestors.push(parent);
    }
  }
  const suggested = [
    ...ancestors,
    ...suggestClosestNames(path, allProjectable, 6).filter(
      name => !ancestors.includes(name),
    ),
  ].slice(0, 6);
  const suffix =
    suggested.length > 0
      ? ` Projectable parent/sibling fields: ${suggested.join(', ')}.`
      : '';
  return `Field "${path}" cannot be used in projection; omit "projection" or select projectable parent/sibling fields instead.${suffix}`;
}

function enrichViolation(
  v: ErrorViolationLike,
  hints: string[],
  descriptor: QueryModelDescriptor | undefined,
): void {
  if (typeof v.code !== 'string') return;
  if (v.code === 'unsupported-capability') {
    const desc = findDescriptorField(descriptor, v.path);
    if (desc) {
      const parts: string[] = [];
      if (desc.filter.operators.length > 0) {
        parts.push(`filter: ${formatAllowedOperators(desc.filter.operators)}`);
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
    return;
  }
  if (v.code === 'value-mismatch') {
    const desc = findDescriptorField(descriptor, v.path);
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
    return;
  }
  if (v.code === 'not-projectable') {
    appendUniqueHint(hints, suggestProjectableFor(descriptor, v.path));
    return;
  }
  if (hasOwnKey(VIOLATION_HINTS, v.code)) {
    appendUniqueHint(hints, VIOLATION_HINTS[v.code]);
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
 * authoritative server RFC 9457 `ProblemDetails.violations`, `problemCode`,
 * HTTP status, and descriptor context.
 */
export function enrichClientError(
  error: WowToolErrorOutput,
  context?: EnrichClientErrorContext,
): WowToolErrorOutput {
  if (error.code === 'aborted') {
    return error;
  }
  // Nothing a status or a code says of a retry holds over this.
  if (error.code === 'outcome_unknown') {
    return { ...error, hints: [HINT_OUTCOME_UNKNOWN] };
  }
  // It says all there is to do: a code's own hint would send it again.
  if (detailsObject(error)?.mayBeCarriedOut === true) return error;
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
    enrichViolation(v, hints, context?.descriptor);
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
    detailsObject(error) !== undefined &&
    'availableTargets' in detailsObject(error)!;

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
    (status === 409 ||
      status === 412 ||
      error.code === 'conflict' ||
      /version conflict/i.test(message)) &&
    (problemCode === undefined || !hasOwnKey(PROBLEM_CODE_HINTS, problemCode))
  ) {
    appendUniqueHint(
      hints,
      'Aggregate version or state conflict detected. Re-read the latest aggregate state/version with wow_query(mode: "state") before retrying.',
    );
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

/** Returns a user-facing warning sentence for any non-`'current'` freshness value. */
export function freshnessWarning(
  freshness: ReadFreshness | undefined,
): string | undefined {
  switch (freshness) {
    case 'rebuilding':
      return 'Read model is rebuilding or backfilling (freshness: rebuilding); rows or totals may be incomplete until the rebuild finishes.';
    case 'behind':
      return 'Read model is behind the event log or holds parked entries (freshness: behind); recent commits may be missing.';
    case 'unknown':
      return 'Read model freshness could not be verified (freshness: unknown); data may lag behind recent commits.';
    default:
      return undefined;
  }
}

/** Builds structured `warnings` for `wow_query` responses when caveats apply. */
export function buildQueryWarnings(options: {
  readonly outputTruncated: boolean;
  readonly cursorTruncated?: boolean;
  readonly traceSkippedVersion?: number;
  readonly traceIncludeState?: boolean;
  readonly traceHasNext?: boolean;
  readonly exact?: boolean;
  readonly limited?: boolean;
  readonly limit?: number;
  readonly traceOmittedState?: boolean;
  readonly redacted?: boolean;
  readonly freshness?: ReadFreshness;
}): readonly string[] {
  const warnings: string[] = [];
  const stale = freshnessWarning(options.freshness);
  if (stale !== undefined) {
    warnings.push(stale);
  }
  if (options.cursorTruncated === true) {
    warnings.push(
      'Output was truncated to fit the response byte budget, so nextCursor was omitted to avoid skipping rows. Re-run from the same cursor with a smaller pagination.size or fewer fields in projection.include.',
    );
  } else if (options.traceSkippedVersion !== undefined) {
    const version = options.traceSkippedVersion;
    const continuation =
      options.traceHasNext === true
        ? 'continue from data.next'
        : 'no later commits remain in this range';
    const detail =
      options.traceIncludeState === true
        ? `alone exceeded the response byte budget and was passed over; ${continuation} or inspect version ${version} with includeState: false.`
        : `alone exceeded the response byte budget even with includeState: false and was passed over; ${continuation}.`;
    warnings.push(`Commit version ${version} ${detail}`);
  } else if (options.outputTruncated) {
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
