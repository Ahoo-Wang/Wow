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
  currencyPathOf,
  expressionFieldsOf,
  isWithheldField,
} from '@ahoo-wang/wow-view-engine/spi';
import { isRecordObject } from './text.js';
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
 * field as it was named before its source last described itself.
 */
export function currentPath(
  definition: DataViewDefinition,
  path: string,
): string {
  return canonicalFieldPath(path, definition.narrowing?.renamed ?? {});
}

/** The members of a view's configuration, and of a condition, that name fields. */
const NAMES_FIELDS: ReadonlySet<string> = new Set([
  'field',
  'fields',
  'from',
  'image',
  'lane',
  'orderBy',
  'to',
]);

/** An expansion's steps, each path written from the one above it, by {@link currentPath}. */
function currentSteps(
  definition: DataViewDefinition,
  steps: readonly unknown[],
): unknown[] {
  let above = '';
  return steps.map(step => {
    if (!isRecordObject(step) || typeof step.path !== 'string') return step;
    const from = above === '' ? '' : `${currentPath(definition, above)}.`;
    above = above === '' ? step.path : `${above}.${step.path}`;
    const path = currentPath(definition, above);
    return path.startsWith(from)
      ? { ...step, path: path.slice(from.length) }
      : step;
  });
}

/**
 * `given`, a view's configuration or a filter, also one a model wrote, naming
 * each field as `definition` does now ({@link currentPath}): a model asks by
 * the names the definition declares too, and the engine reads a view by either.
 */
export function underCurrentNames<T extends object>(
  definition: DataViewDefinition,
  given: T,
): T {
  if (definition.narrowing?.renamed === undefined) return given;
  const read = (value: unknown, key: string): unknown => {
    // A chart names the columns of the answer, and no field.
    if (key === 'chart') return value;
    if (typeof value === 'string')
      return NAMES_FIELDS.has(key) ? currentPath(definition, value) : value;
    if (Array.isArray(value)) {
      const each = value.map(entry => read(entry, key));
      return key === 'elements' ? currentSteps(definition, each) : each;
    }
    return isRecordObject(value) ? within(value) : value;
  };
  const within = (record: object): Record<string, unknown> =>
    Object.fromEntries(
      Object.entries(record).map(([key, value]) => [key, read(value, key)]),
    );
  const config = within(given);
  // The title of a card is a field, where any other is words.
  const { card } = config;
  if (isRecordObject(card) && 'title' in card)
    config.card = { ...card, title: read(card.title, 'field') };
  return config as T;
}

/**
 * Whether `definition` names a path, by its name now or, but for what holds a
 * field, the one before ({@link currentPath}): as a field or the currency of
 * one, as what holds a field, or as a part of a field it names no part of. A
 * stored config may give anything in place of a path, which names nothing.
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
    const currency = currencyPathOf(field, path);
    if (currency !== undefined) names.add(currency);
  }
  const holders = new Set([...names].flatMap(above));
  const isNamed = (path: string) =>
    names.has(path) ||
    holders.has(path) ||
    above(path).some(at => names.has(at) && !holders.has(at));
  return path =>
    typeof path === 'string' &&
    (isNamed(path) || isNamed(currentPath(definition, path)));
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
