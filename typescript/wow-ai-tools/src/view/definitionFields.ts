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
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import {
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
