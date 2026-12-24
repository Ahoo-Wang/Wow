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

import type {
  AnalysisDerivedExpression,
  AnalysisMetric,
  DataViewDefinition,
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import {
  canonicalFieldPath,
  expressionFieldsOf,
  isWithheldField,
} from '@ahoo-wang/wow-view-engine/spi';
import { AggregationMetricTypes, DerivedExpressionTypes } from './wire.js';

/** Recursively collects fields (including dot-qualified nested `elements` fields) into `out`. */
export function collectDefinitionFields(
  fields: readonly FieldDefinition[],
  prefix = '',
  out: Map<string, FieldDefinition> = new Map(),
): Map<string, FieldDefinition> {
  for (const field of fields) {
    const qualified = prefix === '' ? field.name : `${prefix}.${field.name}`;
    const existing = out.get(qualified);
    if (existing === undefined || !isWithheldField(existing)) {
      out.set(qualified, { ...field, name: qualified });
    }
    if (field.elements) {
      collectDefinitionFields(field.elements, qualified, out);
    }
  }
  return out;
}

/** The fields of `definition` by path, and those in `reachable` by theirs. */
export function fieldsByPath(
  definition: DataViewDefinition,
  reachable: ReadonlyMap<string, FieldDefinition> = new Map(),
): ReadonlyMap<string, FieldDefinition> {
  const byPath = collectDefinitionFields(definition.fields);
  for (const [path, field] of reachable) byPath.set(path, field);
  return byPath;
}

/**
 * `path` as `definition` names it now: a question and its answer still name a
 * field as it was named before its source's descriptor came.
 */
export function currentPath(
  definition: DataViewDefinition,
  path: string,
): string {
  return canonicalFieldPath(path, definition.narrowing?.renamed ?? {});
}

/** Where a record holds the currency of the money `field` reads at `path`. */
export function currencyPathAt(
  path: string,
  field: FieldDefinition | undefined,
): string | undefined {
  const numeric = field?.numeric;
  return numeric?.type === 'money' && numeric.currencyField !== undefined
    ? `${path.slice(0, path.lastIndexOf('.') + 1)}${numeric.currencyField}`
    : undefined;
}

/**
 * Whether `definition` names a path, by its name now or the one before
 * ({@link currentPath}): as a field or the currency of one, as what holds a
 * field, or as a part of a field it names no part of.
 */
export function namedPaths(
  definition: DataViewDefinition,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): (path: string) => boolean {
  const above = (path: string) =>
    path.split('.').map((_, at, all) => all.slice(0, at).join('.'));
  const names = new Set<string>();
  for (const [path, field] of fieldsByPath(definition, reachable)) {
    names.add(path);
    const currency = currencyPathAt(path, field);
    if (currency !== undefined) names.add(currency);
  }
  const holders = new Set([...names].flatMap(above));
  const isNamed = (path: string) =>
    names.has(path) ||
    holders.has(path) ||
    above(path).some(at => names.has(at) && !holders.has(at));
  return path => isNamed(path) || isNamed(currentPath(definition, path));
}

/**
 * The fields of one element of `field`, named as a condition of an element
 * match names them: from outside, `lines.sku`.
 */
export function elementFieldsOf(
  field: FieldDefinition,
): readonly FieldDefinition[] {
  return (field.elements ?? []).map(element => ({
    ...element,
    name: `${field.name}.${element.name}`,
  }));
}

/** Collects metric aliases referenced by a derived metric expression. */
export function collectDerivedMetricRefs(
  expression: AnalysisDerivedExpression,
  out: string[],
): void {
  if ('metric' in expression && typeof expression.metric === 'string') {
    out.push(expression.metric);
    return;
  }
  if (expression.type === DerivedExpressionTypes.BINARY) {
    collectDerivedMetricRefs(expression.left, out);
    collectDerivedMetricRefs(expression.right, out);
  }
}

/** Returns the dataset field paths a non-derived metric reads from. */
export function metricSourceFields(metric: AnalysisMetric): readonly string[] {
  const fields: string[] = [];
  if ('field' in metric) fields.push(metric.field);
  if ('orderBy' in metric && typeof metric.orderBy === 'string') {
    fields.push(metric.orderBy);
  }
  if (
    metric.type !== AggregationMetricTypes.DERIVED &&
    'expression' in metric
  ) {
    fields.push(...expressionFieldsOf(metric.expression));
  }
  return fields;
}
