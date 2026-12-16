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
  AggregationGroupType,
  AggregationMetricType,
  type AggregationQuery,
} from '../dsl/aggregation/index.js';
import {
  collectExpressionFields,
  type FieldLookup,
  isPlainObject,
} from './descriptorValidation.js';
import { isSensitiveKey } from './redact.js';

const ELEMENT_ALLOWED_KEYS: readonly string[] = ['path', 'filter'];

const GROUP_ALLOWED_KEYS: Readonly<Record<string, readonly string[]>> = {
  [AggregationGroupType.TERMS]: [
    'type',
    'alias',
    'field',
    'expression',
    'missingKey',
    'scope',
  ],
  [AggregationGroupType.HISTOGRAM]: [
    'type',
    'alias',
    'field',
    'expression',
    'interval',
    'scope',
  ],
  [AggregationGroupType.DATE_HISTOGRAM]: [
    'type',
    'alias',
    'field',
    'unit',
    'timeZone',
    'dense',
    'scope',
  ],
  [AggregationGroupType.DATE_PART]: [
    'type',
    'alias',
    'field',
    'part',
    'timeZone',
    'dense',
    'scope',
  ],
};

const METRIC_ALLOWED_KEYS: Readonly<Record<string, readonly string[]>> = {
  [AggregationMetricType.COUNT]: ['type', 'alias', 'filter'],
  [AggregationMetricType.NUMERIC]: [
    'type',
    'alias',
    'function',
    'expression',
    'filter',
  ],
  [AggregationMetricType.DISTINCT_COUNT]: [
    'type',
    'alias',
    'expression',
    'filter',
  ],
  [AggregationMetricType.PERCENTILE]: [
    'type',
    'alias',
    'expression',
    'percentile',
    'filter',
  ],
  [AggregationMetricType.ANY]: ['type', 'alias', 'field', 'filter'],
  [AggregationMetricType.FIRST]: [
    'type',
    'alias',
    'field',
    'orderBy',
    'filter',
  ],
  [AggregationMetricType.LAST]: ['type', 'alias', 'field', 'orderBy', 'filter'],
  [AggregationMetricType.DERIVED]: ['type', 'alias', 'expression'],
};

const VALID_GROUP_TYPES = Object.keys(GROUP_ALLOWED_KEYS).join('", "');
const VALID_METRIC_TYPES = Object.keys(METRIC_ALLOWED_KEYS).join('", "');

/** Result of client-side key validation for `wow_aggregate` `elements`, `groupBy`, and `metrics`. */
export type AggregateInputValidationResult =
  | {
      readonly ok: true;
      readonly elements: AggregationElement[] | undefined;
    }
  | {
      readonly ok: false;
      readonly issues: readonly string[];
      readonly hints: readonly string[];
    };

/**
 * Validates `elements[]`, `groupBy[]`, and `metrics[]` objects client-side
 * before calling `aggregation.query()` or sending HTTP requests, rejecting
 * undocumented keys with self-correcting allowed-key hints.
 */
export function validateAggregationInputs(
  rawElements: unknown,
  rawGroupBy: unknown,
  rawMetrics: readonly unknown[],
): AggregateInputValidationResult {
  const issues: string[] = [];
  const hintSet = new Set<string>();
  let sanitizedElements: AggregationElement[] | undefined;

  if (Array.isArray(rawElements) && rawElements.length > 0) {
    const allowedSet = new Set(ELEMENT_ALLOWED_KEYS);
    const built: AggregationElement[] = [];
    for (let i = 0; i < rawElements.length; i += 1) {
      const rawElem = rawElements[i];
      if (
        !isPlainObject(rawElem) ||
        typeof rawElem.path !== 'string' ||
        rawElem.path.trim() === ''
      ) {
        issues.push(
          `elements[${i}] must be an object with a non-empty string "path" (and optional "filter").`,
        );
        hintSet.add(
          `elements[] allowed keys: ${ELEMENT_ALLOWED_KEYS.join(', ')} (e.g. { "path": "state.items", "filter"?: FilterExpression }).`,
        );
        continue;
      }
      const unknownKeys = Object.keys(rawElem).filter(
        key => !allowedSet.has(key),
      );
      if (unknownKeys.length > 0) {
        issues.push(
          `elements[${i}] contains unsupported property "${unknownKeys.join('", "')}". Allowed keys: ${ELEMENT_ALLOWED_KEYS.join(', ')} (do not copy capability metadata such as "aggregations").`,
        );
        hintSet.add(
          `elements[] allowed keys: ${ELEMENT_ALLOWED_KEYS.join(', ')} (e.g. { "path": "state.items", "filter"?: FilterExpression }).`,
        );
        continue;
      }
      built.push(rawElem as unknown as AggregationElement);
    }
    sanitizedElements = built;
  }

  if (Array.isArray(rawGroupBy) && rawGroupBy.length > 0) {
    for (let i = 0; i < rawGroupBy.length; i += 1) {
      const rawGroup = rawGroupBy[i];
      if (!isPlainObject(rawGroup) || typeof rawGroup.type !== 'string') {
        issues.push(
          `groupBy[${i}] must be an object with a valid string "type" ("${VALID_GROUP_TYPES}") and "alias".`,
        );
        hintSet.add(
          `groupBy[] requires "type" in ["${VALID_GROUP_TYPES}"] and "alias".`,
        );
        continue;
      }
      const allowed = GROUP_ALLOWED_KEYS[rawGroup.type];
      if (!allowed) {
        issues.push(
          `groupBy[${i}].type "${rawGroup.type}" is not supported. Allowed group types: "${VALID_GROUP_TYPES}".`,
        );
        hintSet.add(`groupBy[] allowed types: "${VALID_GROUP_TYPES}".`);
        continue;
      }
      const allowedSet = new Set(allowed);
      const unknownKeys = Object.keys(rawGroup).filter(
        key => !allowedSet.has(key),
      );
      if (unknownKeys.length > 0) {
        issues.push(
          `groupBy[${i}] (type "${rawGroup.type}") contains unsupported property "${unknownKeys.join('", "')}". Allowed keys for "${rawGroup.type}": ${allowed.join(', ')}.`,
        );
        hintSet.add(
          `groupBy[] "${rawGroup.type}" allowed keys: ${allowed.join(', ')}.`,
        );
      }
    }
  }

  for (let i = 0; i < rawMetrics.length; i += 1) {
    const rawMetric = rawMetrics[i];
    if (!isPlainObject(rawMetric) || typeof rawMetric.type !== 'string') {
      issues.push(
        `metrics[${i}] must be an object with a valid string "type" ("${VALID_METRIC_TYPES}") and "alias".`,
      );
      hintSet.add(
        `metrics[] requires "type" in ["${VALID_METRIC_TYPES}"] and "alias".`,
      );
      continue;
    }
    const allowed = METRIC_ALLOWED_KEYS[rawMetric.type];
    if (!allowed) {
      issues.push(
        `metrics[${i}].type "${rawMetric.type}" is not supported. Allowed metric types: "${VALID_METRIC_TYPES}".`,
      );
      hintSet.add(`metrics[] allowed types: "${VALID_METRIC_TYPES}".`);
      continue;
    }
    const allowedSet = new Set(allowed);
    const unknownKeys = Object.keys(rawMetric).filter(
      key => !allowedSet.has(key),
    );
    if (unknownKeys.length > 0) {
      issues.push(
        `metrics[${i}] (type "${rawMetric.type}") contains unsupported property "${unknownKeys.join('", "')}". Allowed keys for "${rawMetric.type}": ${allowed.join(', ')}.`,
      );
      hintSet.add(
        `metrics[] "${rawMetric.type}" allowed keys: ${allowed.join(', ')}.`,
      );
    }
  }

  if (issues.length > 0) {
    return { ok: false, issues, hints: [...hintSet] };
  }
  return { ok: true, elements: sanitizedElements };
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
