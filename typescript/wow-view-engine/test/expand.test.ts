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
  AggregationGroupType,
  AggregationMetricType,
  AggregationFunction,
  AggregationExpressionType,
  FilterOperator,
  AggregationExpressionOperator,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  withoutLevelsFrom,
  withLevel,
  nextExpansion,
  withElements,
} from '../src/analysis/index.js';
import { constructible } from '../src/capabilities/analysis.js';
import { builtinFieldKindRegistry, validateDefinition } from '../src/index.js';
import type { AnalysisViewConfig } from '../src/model/index.js';
import {
  analysisCapability as capability,
  analysisDefinition as definition,
  analysisKernelConfig as config,
} from './fixtures/analysis.js';

/** Orders holding items holding batches: a two-level chain. */
const chained = definition({
  fields: [
    ...definition().fields,
    {
      name: 'items',
      label: 'Items',
      kind: 'array',
      elements: [
        { name: 'sku', label: 'SKU', kind: 'string' },
        { name: 'qty', label: 'Qty', kind: 'number' },
        {
          name: 'batches',
          label: 'Batches',
          kind: 'array',
          elements: [{ name: 'lot', label: 'Lot', kind: 'string' }],
        },
      ],
    },
  ],
  analysis: {
    ...capability,
    elements: [
      {
        path: 'items',
        aggregations: [
          { field: 'sku', groups: [AggregationGroupType.TERMS], functions: [] },
          {
            field: 'qty',
            groups: [],
            functions: [AggregationFunction.SUM as never],
          },
        ],
      },
      {
        path: 'batches',
        aggregations: [
          { field: 'lot', groups: [AggregationGroupType.TERMS], functions: [] },
        ],
      },
    ],
  },
});
const chain = chained.analysis!;

describe('withElements', () => {
  it('takes the dimensions and metrics of the old unit with it, and starts the metrics again', () => {
    const rescoped = withElements(
      config(),
      withLevel([], 'items'),
      chained,
      chain,
    );
    // The warehouse is the order's; inside an item it names nothing.
    expect(rescoped.elements).toEqual([{ path: 'items' }]);
    expect(rescoped.groups).toEqual([]);
    // The count survives: an item can be counted as an order can.
    expect(rescoped.metrics).toMatchObject([
      { type: AggregationMetricType.COUNT },
    ]);
  });

  it('keeps what still names a field of the new unit, and drops a metric whose condition does not (#9908)', () => {
    const inside: AnalysisViewConfig = config({
      elements: [{ path: 'items' }],
      groups: [
        { type: AggregationGroupType.TERMS, field: 'items.sku', alias: 'sku' },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'qty',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'items.qty',
          },
          filter: {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
            ],
          },
        },
        { type: AggregationMetricType.COUNT, alias: 'n' },
      ],
    });
    const deeper = withElements(
      inside,
      withLevel(inside.elements!, 'batches'),
      chained,
      chain,
    );
    expect(deeper.elements).toEqual([{ path: 'items' }, { path: 'batches' }]);
    // The sku and the quantity are the item's, not the batch's.
    expect(deeper.groups).toEqual([]);
    expect(deeper.metrics).toEqual([
      { type: AggregationMetricType.COUNT, alias: 'n' },
    ]);

    // Back out to the item: the item's own question stands, but a metric
    // whose condition is on the order's warehouse would count every item
    // under the analyst's label: it leaves, and is listed as dropped.
    const back = withElements(
      inside,
      withoutLevelsFrom(inside.elements!, 1),
      chained,
      chain,
    );
    expect(back.groups).toEqual(inside.groups);
    expect(back.metrics).toEqual([
      { type: AggregationMetricType.COUNT, alias: 'n' },
    ]);
    expect(back.dropped.metrics).toEqual([inside.metrics[0]]);
  });

  it('lists a lone conditioned count as dropped, though the fallback counts under its alias (#9908)', () => {
    const counted = config({
      groups: [],
      metrics: [
        {
          type: AggregationMetricType.COUNT,
          alias: 'count',
          filter: {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
            ],
          },
        },
      ],
    });
    const deeper = withElements(counted, [{ path: 'items' }], chained, chain);
    expect(deeper.metrics.map(metric => metric.alias)).toEqual(['count']);
    expect(deeper.dropped.metrics).toEqual(counted.metrics);
  });

  it('takes a derived metric over a conditioned one with it, and lists both (#9908)', () => {
    const shipped = config({
      groups: [],
      metrics: [
        {
          type: AggregationMetricType.COUNT,
          alias: 'shipped',
          filter: {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
            ],
          },
        },
        { type: AggregationMetricType.COUNT, alias: 'n' },
        {
          type: AggregationMetricType.DERIVED,
          alias: 'half',
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: { type: DerivedExpressionType.METRIC_REF, metric: 'shipped' },
            right: { type: DerivedExpressionType.CONSTANT, value: 2 },
          },
        },
      ],
    });
    const deeper = withElements(shipped, [{ path: 'items' }], chained, chain);
    expect(deeper.metrics.map(metric => metric.alias)).toEqual(['n']);
    expect(deeper.dropped.metrics.map(metric => metric.alias)).toEqual([
      'shipped',
      'half',
    ]);
  });

  it('starts from the first thing the unit can count when nothing is countable', () => {
    const uncountable = definition({
      ...chained,
      analysis: { ...chain, count: false },
    });
    const rescoped = withElements(
      config({
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'amount',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
        ],
      }),
      withLevel([], 'items'),
      uncountable,
      uncountable.analysis!,
    );
    expect(rescoped.metrics).toEqual([
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'items_qty_sum',
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'items.qty',
        },
      },
    ]);
  });

  it('drops a derived metric whose operands left', () => {
    const rescoped = withElements(
      config({
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'amount',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
          { type: AggregationMetricType.COUNT, alias: 'n' },
          {
            type: AggregationMetricType.DERIVED,
            alias: 'avg',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator: AggregationExpressionOperator.DIVIDE as never,
              left: {
                type: DerivedExpressionType.METRIC_REF,
                metric: 'amount',
              },
              right: { type: DerivedExpressionType.METRIC_REF, metric: 'n' },
            },
          },
        ],
      }),
      withLevel([], 'items'),
      chained,
      chain,
    );
    expect(rescoped.metrics).toEqual([
      { type: AggregationMetricType.COUNT, alias: 'n' },
    ]);
  });

  it('asks every metric shape which fields it names', () => {
    // Each shape says it differently: an any-value metric names its field
    // outright, a formula names whatever its expression reaches, and a
    // derived metric names no field at all — it reads other metrics. A
    // constant on either side names nothing, and must not be mistaken for
    // something out of scope.
    const measured = config({
      metrics: [
        {
          type: AggregationMetricType.ANY,
          alias: 'anyWarehouse',
          field: 'warehouse',
        },
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'half',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: { type: AggregationExpressionType.FIELD, field: 'amount' },
            right: { type: AggregationExpressionType.CONSTANT, value: 2 },
          },
        },
        {
          type: AggregationMetricType.DERIVED,
          alias: 'twiceHalf',
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.MULTIPLY as never,
            left: { type: DerivedExpressionType.METRIC_REF, metric: 'half' },
            right: { type: DerivedExpressionType.CONSTANT, value: 2 },
          },
        },
      ],
    });

    // Staying at the root: all three still name what they named.
    expect(withElements(measured, [], chained, chain).metrics).toEqual(
      measured.metrics,
    );

    // Inside an item, the warehouse and the amount are the order's, so the
    // any-value and the formula both leave; the derived metric had nothing
    // to read once the formula went, so it leaves too, and the item's
    // question starts again from what an item can be counted by.
    expect(
      withElements(measured, withLevel([], 'items'), chained, chain).metrics,
    ).toMatchObject([{ type: AggregationMetricType.COUNT }]);
  });

  it('does not throw when expanding to a level without a metric under count: false (#10777)', () => {
    const noCountChain = {
      count: false,
      fields: [
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
      ],
    };
    const rescoped = withElements(
      config({
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'amount_sum',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
        ],
      }),
      withLevel([], 'items'),
      chained,
      noCountChain,
    );
    expect(rescoped.metrics).toEqual([]);
    expect(rescoped.dropped.metrics).toHaveLength(1);
  });

  it('refuses count: false when metrics stand only on elements, or when an element level offers none (#10777)', () => {
    const elementOnlyMetric = {
      count: false,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'qty',
              groups: [],
              functions: [AggregationFunction.SUM],
            },
          ],
        },
      ],
    };
    expect(constructible(elementOnlyMetric)).toBe(false);
    expect(
      validateDefinition(
        { ...chained, views: [], analysis: elementOnlyMetric },
        builtinFieldKindRegistry,
      ).map(found => found.code),
    ).toEqual(['definition.analysis.no-metric']);

    expect(
      validateDefinition(
        {
          ...chained,
          views: [],
          analysis: {
            count: false,
            fields: [
              {
                field: 'amount',
                groups: [],
                functions: [AggregationFunction.SUM],
              },
            ],
            elements: [
              {
                path: 'items',
                aggregations: [
                  {
                    field: 'sku',
                    groups: [AggregationGroupType.TERMS],
                    functions: [],
                  },
                ],
              },
            ],
          },
        },
        builtinFieldKindRegistry,
      ),
    ).toEqual([
      expect.objectContaining({
        code: 'definition.analysis.no-metric',
        path: ['analysis', 'elements', 0],
      }),
    ]);
  });

  it('walks the declared chain one step at a time', () => {
    expect(nextExpansion(['items', 'batches'], [])).toBe('items');
    expect(nextExpansion(['items', 'batches'], [{ path: 'items' }])).toBe(
      'batches',
    );
    expect(
      nextExpansion(
        ['items', 'batches'],
        [{ path: 'items' }, { path: 'batches' }],
      ),
    ).toBeUndefined();
    expect(
      withoutLevelsFrom([{ path: 'items' }, { path: 'batches' }], 0),
    ).toEqual([]);
    expect(
      withoutLevelsFrom([{ path: 'items' }, { path: 'batches' }], 1),
    ).toEqual([{ path: 'items' }]);
  });
});
