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

import { describe, expect, it } from 'vitest';
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  QuerySemanticTypes,
  QueryValueTypes,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  type QueryModelDescriptor,
  type SemanticMetricDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  defineDataset,
  synthesizeDefaultDatasetViews,
  validateAnalysis,
  type AnalysisViewConfig,
} from '../src/index.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

/** What a field aggregates by: `groups` and `functions`, the rest admitted. */
function aggregates(
  groups: AggregationGroupType[],
  functions: AggregationFunction[] = [],
): FieldAggregateDescriptor {
  return { ...describedField('any').aggregate!, groups, functions };
}

function descriptorWith(
  metrics: readonly SemanticMetricDescriptor[],
  fields: readonly FieldDescriptor[] = [
    describedField('city', {
      filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
      aggregate: aggregates([AggregationGroupType.TERMS]),
    }),
    describedField('status', {
      filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
      aggregate: aggregates([AggregationGroupType.TERMS]),
    }),
    describedField('amount', {
      types: [QueryValueTypes.DECIMAL],
      filter: { operators: [FilterOperator.EQ, FilterOperator.GT] },
      semantic: { type: QuerySemanticTypes.DECIMAL, scale: 2 },
      aggregate: aggregates(
        [],
        [AggregationFunction.SUM, AggregationFunction.AVG],
      ),
    }),
  ],
): QueryModelDescriptor {
  return ordersDescriptor({
    version: 'sha256:test',
    fields: [describedField('id', { aggregate: aggregates([]) }), ...fields],
    metrics: [...metrics],
  });
}

describe('synthesizeDefaultDatasetViews (RT-04 & RT-05)', () => {
  it('never drops raw.filter on a semantic KPI when synthesizing the overview (RT-04)', () => {
    const descriptor = descriptorWith([
      {
        name: 'paid_orders',
        metric: {
          type: AggregationMetricType.COUNT,
          alias: 'paid_orders',
          filter: {
            op: FilterOperator.EQ,
            field: 'status',
            value: 'PAID',
          },
        },
      },
      {
        name: 'total_amount',
        metric: {
          type: AggregationMetricType.NUMERIC,
          alias: 'total_amount',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
        },
      },
    ]);
    const definition = defineDataset(descriptor, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
    });
    const views = synthesizeDefaultDatasetViews(descriptor, { definition });
    const overview = views.find(v => v.id === 'overview')
      ?.config as AnalysisViewConfig;
    expect(overview).toBeDefined();
    const metric = overview.metrics[0]!;
    // Either the filtered KPI preserved its filter faithfully OR it was skipped
    // in favor of the unfiltered KPI — never emitted as an unfiltered COUNT!
    if (metric.type === AggregationMetricType.COUNT) {
      expect('filter' in metric && metric.filter).toBeDefined();
      expect(JSON.stringify(metric.filter)).toContain('PAID');
    } else {
      expect(metric.alias).toBe('total_amount');
    }
    const errors = validateAnalysis(
      definition,
      overview,
      builtinFieldKindRegistry,
    ).filter(i => i.severity === 'error');
    expect(errors).toEqual([]);
  });

  it.each([
    'Paid Orders',
    '2024_gmv',
    'foo_currency',
    '_wow_foo',
    '订单',
    'city',
  ])(
    'sanitizes invalid, reserved, or colliding semantic metric name %j so overview passes validation (RT-05)',
    name => {
      const descriptor = descriptorWith([
        {
          name,
          metric: {
            type: AggregationMetricType.COUNT,
            alias: name,
          },
        },
      ]);
      const definition = defineDataset(descriptor, {
        id: 'orders',
        source: 'orders',
        title: 'Orders',
      });
      const views = synthesizeDefaultDatasetViews(descriptor, { definition });
      const overview = views.find(v => v.id === 'overview')
        ?.config as AnalysisViewConfig;
      expect(overview).toBeDefined();
      const errors = validateAnalysis(
        definition,
        overview,
        builtinFieldKindRegistry,
      ).filter(i => i.severity === 'error');
      expect(errors).toEqual([]);
    },
  );

  it('sanitizes a group field whose fieldAliasSegment hits a reserved suffix (RT-05)', () => {
    const descriptor = descriptorWith(
      [],
      [
        describedField('foo_currency', {
          filter: { operators: [FilterOperator.EQ] },
          aggregate: aggregates([AggregationGroupType.TERMS]),
        }),
      ],
    );
    const definition = defineDataset(descriptor, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
    });
    const views = synthesizeDefaultDatasetViews(descriptor, { definition });
    const overview = views.find(v => v.id === 'overview')
      ?.config as AnalysisViewConfig;
    expect(overview).toBeDefined();
    const errors = validateAnalysis(
      definition,
      overview,
      builtinFieldKindRegistry,
    ).filter(i => i.severity === 'error');
    expect(errors).toEqual([]);
  });
});
