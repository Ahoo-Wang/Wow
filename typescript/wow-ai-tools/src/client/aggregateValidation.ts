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
  type AggregationElement,
  type AggregationExpression,
  AggregationGroupType,
  AggregationMetricType,
  type AggregationQuery,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { isSensitiveKey } from '../core/sensitiveKey.js';
import {
  checkAggregatableField,
  collectExpressionFields,
  type FieldLookup,
  isPlainObject,
  supportsMissingKey,
  validateFilterExpression,
} from './descriptorValidation.js';

function isNonEmptyString(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

const VALID_GROUP_TYPES: ReadonlySet<string> = new Set<string>(
  Object.values(AggregationGroupType),
);

const VALID_METRIC_TYPES: ReadonlySet<string> = new Set<string>(
  Object.values(AggregationMetricType),
);

/** Result of minimal client-side shape validation for `wow_aggregate` inputs. */
export type AggregateInputValidationResult =
  | {
      readonly ok: true;
      readonly elements: AggregationElement[] | undefined;
      readonly metrics: readonly unknown[];
      readonly warnings: readonly string[];
    }
  | {
      readonly ok: false;
      readonly issues: readonly string[];
      readonly hints: readonly string[];
    };

function normalizeNumericMetrics(
  rawMetrics: readonly unknown[],
  issues: string[],
  hints: Set<string>,
): {
  readonly metrics: readonly unknown[];
  readonly warnings: readonly string[];
} {
  const warnings: string[] = [];
  let changed = false;
  const normalized = rawMetrics.map((rawMetric, i) => {
    if (
      !isPlainObject(rawMetric) ||
      rawMetric.type !== AggregationMetricType.NUMERIC ||
      !('field' in rawMetric)
    ) {
      return rawMetric;
    }
    if (rawMetric.expression !== undefined) {
      issues.push(
        `metrics[${i}] (type "numeric") cannot specify both "expression" and top-level "field".`,
      );
      hints.add(
        'Pass either expression: { type: "field", field: "<path>" } or top-level field on numeric metrics, not both.',
      );
      return rawMetric;
    }
    if (!isNonEmptyString(rawMetric.field)) {
      issues.push(`metrics[${i}].field must be a non-empty string field path.`);
      hints.add(
        'Example numeric metric: { "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }.',
      );
      return rawMetric;
    }
    changed = true;
    const { field, ...rest } = rawMetric;
    const trimmedField = field.trim();
    warnings.push(
      `Normalized metrics[${i}] (type "numeric"): moved top-level "field" ("${trimmedField}") to expression: { type: "field", field: "${trimmedField}" }. Prefer the expression form directly.`,
    );
    return {
      ...rest,
      expression: { type: 'field', field: trimmedField },
    };
  });
  return {
    metrics: changed ? normalized : rawMetrics,
    warnings,
  };
}

/**
 * Minimal client-side JSON shape preflight for `wow_aggregate` inputs plus
 * ergonomic normalization of numeric metrics with a top-level `field`.
 * All semantic grammar, expression, window, having, and capability validation
 * is delegated to the authoritative Wow server (RFC 9457 `ProblemDetails`).
 */
export function validateAggregationInputs(
  rawElements: unknown,
  rawGroupBy: unknown,
  rawMetrics: readonly unknown[],
  rawHaving?: unknown,
  rawSort?: unknown,
): AggregateInputValidationResult {
  const issues: string[] = [];
  const hintSet = new Set<string>();
  let elements: AggregationElement[] | undefined;

  if (rawElements !== undefined) {
    if (!Array.isArray(rawElements)) {
      issues.push('"elements" must be an array of { path, filter? } objects.');
      hintSet.add(
        'Pass elements as [{ "path": "<arrayField>", "filter"?: ... }].',
      );
    } else {
      elements = [];
      for (let i = 0; i < rawElements.length; i += 1) {
        const entry = rawElements[i];
        if (!isPlainObject(entry) || !isNonEmptyString(entry.path)) {
          issues.push(
            `elements[${i}] must be an object with a non-empty string "path".`,
          );
          hintSet.add(
            'Pass elements as [{ "path": "<arrayField>", "filter"?: ... }].',
          );
          continue;
        }
        const extraKeys = Object.keys(entry).filter(
          key => key !== 'path' && key !== 'filter',
        );
        if (extraKeys.length > 0) {
          issues.push(
            `elements[${i}] contains unsupported property "${extraKeys.join('", "')}". Only "path" and "filter" are allowed.`,
          );
          hintSet.add(
            'Pass elements as [{ "path": "<arrayField>", "filter"?: ... }] (allowed keys: path, filter).',
          );
          continue;
        }
        if (entry.filter !== undefined && !isPlainObject(entry.filter)) {
          issues.push(`elements[${i}].filter must be a filter object.`);
          continue;
        }
        elements.push(entry as unknown as AggregationElement);
      }
    }
  }

  if (rawGroupBy !== undefined) {
    if (!Array.isArray(rawGroupBy)) {
      issues.push('"groupBy" must be an array of group specification objects.');
    } else {
      for (let i = 0; i < rawGroupBy.length; i += 1) {
        const entry = rawGroupBy[i];
        if (!isPlainObject(entry) || !isNonEmptyString(entry.type)) {
          issues.push(
            `groupBy[${i}] must be an object with a non-empty string "type".`,
          );
          hintSet.add(
            'Use lowercase kebab-case groupBy[].type (e.g. "terms", "date-histogram", "histogram").',
          );
        } else if (!VALID_GROUP_TYPES.has(entry.type)) {
          issues.push(
            `groupBy[${i}].type "${entry.type}" is not a supported group type.`,
          );
          hintSet.add(
            `Supported groupBy[].type values: ${[...VALID_GROUP_TYPES].join(', ')}.`,
          );
        }
      }
    }
  }

  if (!Array.isArray(rawMetrics) || rawMetrics.length === 0) {
    issues.push('"metrics" must be a non-empty array of metric objects.');
    hintSet.add(
      'Pass at least one metric, e.g. [{ "type": "count", "alias": "count" }].',
    );
  }
  const { metrics: normalizedMetrics, warnings } = normalizeNumericMetrics(
    Array.isArray(rawMetrics) ? rawMetrics : [],
    issues,
    hintSet,
  );
  for (let i = 0; i < normalizedMetrics.length; i += 1) {
    const entry = normalizedMetrics[i];
    if (!isPlainObject(entry) || !isNonEmptyString(entry.type)) {
      issues.push(
        `metrics[${i}] must be an object with a non-empty string "type".`,
      );
      hintSet.add(
        'Use lowercase kebab-case metrics[].type (e.g. "count", "numeric", "distinct-count", "derived").',
      );
    } else if (!VALID_METRIC_TYPES.has(entry.type)) {
      issues.push(
        `metrics[${i}].type "${entry.type}" is not a supported metric type.`,
      );
      hintSet.add(
        `Supported metrics[].type values: ${[...VALID_METRIC_TYPES].join(', ')}.`,
      );
    } else if (!isNonEmptyString(entry.alias)) {
      issues.push(`metrics[${i}] is missing a non-empty string "alias".`);
    }
  }

  if (rawHaving !== undefined && !isPlainObject(rawHaving)) {
    issues.push('"having" must be a JSON object.');
  }

  if (rawSort !== undefined) {
    if (!Array.isArray(rawSort)) {
      issues.push('"sort" must be an array of { field, direction } objects.');
    } else {
      for (let i = 0; i < rawSort.length; i += 1) {
        const entry = rawSort[i];
        if (!isPlainObject(entry) || !isNonEmptyString(entry.field)) {
          issues.push(
            `sort[${i}] must be an object with a non-empty string "field".`,
          );
        }
      }
    }
  }

  if (issues.length > 0) {
    return {
      ok: false,
      issues,
      hints:
        hintSet.size > 0
          ? [...hintSet]
          : [
              'Check elements[], groupBy[], metrics[], having, and sort[] JSON shapes against the tool schema.',
            ],
    };
  }

  return {
    ok: true,
    elements: elements && elements.length > 0 ? elements : undefined,
    metrics: normalizedMetrics,
    warnings,
  };
}

function collectDerivedMetricRefs(expr: unknown, out: string[]): void {
  if (!isPlainObject(expr)) return;
  if (typeof expr.metric === 'string') {
    out.push(expr.metric);
    return;
  }
  if (expr.type === 'binary') {
    collectDerivedMetricRefs(expr.left, out);
    collectDerivedMetricRefs(expr.right, out);
  }
}

function isProtectedSourcePath(
  path: string,
  confidential: ReadonlySet<string>,
  lookup: FieldLookup,
  scope?: string,
): boolean {
  if (lookup.isMasked(path, scope)) return true;
  if (confidential.has(path)) return true;
  if (scope !== undefined && confidential.has(`${scope}.${path}`)) return true;
  if (path.split('.').some(segment => isSensitiveKey(segment))) return true;
  const desc = lookup.resolve(path, scope);
  return desc !== undefined && confidential.has(desc.path);
}

/**
 * Expands `confidential` paths with every group/metric/derived alias whose
 * underlying source field is confidential, masked, or sensitive-named so
 * aliased aggregation rows cannot leak plaintext values.
 */
export function buildEffectiveConfidentialPaths(
  admitted: AggregationQuery,
  confidential: ReadonlySet<string>,
  lookup: FieldLookup,
): ReadonlySet<string> {
  const effective = new Set<string>(confidential);
  const innerScope =
    admitted.elements && admitted.elements.length > 0
      ? admitted.elements[admitted.elements.length - 1].path
      : undefined;

  const hasProtectedSource = (
    paths: readonly string[],
    scope?: string,
  ): boolean =>
    paths.some(path =>
      isProtectedSourcePath(path, confidential, lookup, scope),
    );

  for (const group of admitted.groupBy ?? []) {
    const scope = group.scope === 'root' ? undefined : innerScope;
    const sourceFields: string[] = [];
    if (typeof group.field === 'string') {
      sourceFields.push(group.field);
    }
    if ('expression' in group && group.expression !== undefined) {
      collectExpressionFields(group.expression, sourceFields);
    }
    if (hasProtectedSource(sourceFields, scope)) {
      effective.add(group.alias);
    }
  }

  for (const metric of admitted.metrics) {
    if (metric.type === AggregationMetricType.DERIVED) {
      const refs: string[] = [];
      collectDerivedMetricRefs(metric.expression, refs);
      if (refs.some(ref => effective.has(ref))) {
        effective.add(metric.alias);
      }
      continue;
    }
    const sourceFields: string[] = [];
    if ('field' in metric && typeof metric.field === 'string') {
      sourceFields.push(metric.field);
    }
    if ('orderBy' in metric && typeof metric.orderBy === 'string') {
      sourceFields.push(metric.orderBy);
    }
    if ('expression' in metric && metric.expression !== undefined) {
      collectExpressionFields(metric.expression, sourceFields);
    }
    if (hasProtectedSource(sourceFields, innerScope)) {
      effective.add(metric.alias);
    }
  }

  return effective;
}

/**
 * Minimal client-side descriptor security preflight for aggregations: blocks
 * masked, confidential, and non-aggregatable fields before sending over the
 * wire. Semantic capability checks (group/metric/window/dateUnit/having
 * support) are delegated to the authoritative server (RFC 9457 ProblemDetails).
 */
export function validateAggregationAgainstDescriptor(
  query: AggregationQuery,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
): string[] {
  const issues: string[] = [];
  const innerScope =
    query.elements && query.elements.length > 0
      ? query.elements[query.elements.length - 1].path
      : undefined;

  for (const elem of query.elements ?? []) {
    if (elem.filter !== undefined) {
      issues.push(
        ...validateFilterExpression(elem.filter, descriptor, lookup, elem.path),
      );
    }
  }

  for (const group of query.groupBy ?? []) {
    const scope = group.scope === 'root' ? undefined : innerScope;
    if (typeof group.field === 'string') {
      const protectedIssue = checkAggregatableField(group.field, lookup, scope);
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('expression' in group && group.expression !== undefined) {
      const groupFields: string[] = [];
      collectExpressionFields(group.expression, groupFields);
      for (const f of groupFields) {
        const protectedIssue = checkAggregatableField(f, lookup, scope);
        if (protectedIssue) issues.push(protectedIssue);
      }
    }
  }

  for (const metric of query.metrics) {
    if ('field' in metric && typeof metric.field === 'string') {
      const protectedIssue = checkAggregatableField(
        metric.field,
        lookup,
        innerScope,
      );
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('orderBy' in metric && typeof metric.orderBy === 'string') {
      const protectedIssue = checkAggregatableField(
        metric.orderBy,
        lookup,
        innerScope,
      );
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('expression' in metric) {
      const exprFields: string[] = [];
      collectExpressionFields(
        metric.expression as AggregationExpression,
        exprFields,
      );
      for (const f of exprFields) {
        const protectedIssue = checkAggregatableField(f, lookup, innerScope);
        if (protectedIssue) issues.push(protectedIssue);
      }
    }
    if ('filter' in metric && metric.filter !== undefined) {
      issues.push(
        ...validateFilterExpression(
          metric.filter,
          descriptor,
          lookup,
          innerScope,
        ),
      );
    }
  }

  return issues;
}

export function normalizeGroupByMissingKeys(
  rawGroupBy: unknown,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  innerScope: string | undefined,
): {
  readonly groupBy: unknown;
  readonly warnings: readonly string[];
} {
  if (!Array.isArray(rawGroupBy) || rawGroupBy.length === 0) {
    return { groupBy: rawGroupBy, warnings: [] };
  }
  const elementPaths = new Set(descriptor.elements.map(e => e.path));
  const warnings: string[] = [];
  let changed = false;
  const normalized = rawGroupBy.map((rawGroup, i) => {
    if (
      !isPlainObject(rawGroup) ||
      rawGroup.type !== AggregationGroupType.TERMS ||
      rawGroup.missingKey === undefined ||
      typeof rawGroup.field !== 'string' ||
      rawGroup.field.trim() === ''
    ) {
      return rawGroup;
    }
    const scope = rawGroup.scope === 'root' ? undefined : innerScope;
    const desc = lookup.resolve(rawGroup.field, scope);
    if (desc === undefined || supportsMissingKey(desc, elementPaths)) {
      return rawGroup;
    }
    changed = true;
    const rest: Record<string, unknown> = { ...rawGroup };
    delete rest.missingKey;
    warnings.push(
      `Ignored groupBy[${i}].missingKey for field "${rawGroup.field}": missingKey is only supported on single-valued string fields.`,
    );
    return rest;
  });
  return {
    groupBy: changed ? normalized : rawGroupBy,
    warnings,
  };
}
