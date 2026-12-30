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
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  projectAnalysis,
  type AnalysisViewConfig,
  type DataViewDefinition,
} from '../src/index.js';
import { foldsSplit } from '../src/analysis/splitOther.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

function taggedDefinition(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'tags',
        label: 'Tags',
        kind: 'string',
        list: true,
      },
    ],
    analysis: {
      ...base.analysis!,
      fields: [
        ...base.analysis!.fields,
        {
          field: 'tags',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
      ],
    },
  };
}

const SUM_AMOUNT = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
} as const;

describe('overlapping list-field groupings (BI-01)', () => {
  it('withholds pie chart over a FieldDefinition.list group instead of summing overlapping slices', () => {
    const def = taggedDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [
        { type: AggregationGroupType.TERMS, field: 'tags', alias: 'tags' },
      ],
      metrics: [SUM_AMOUNT],
      layout: 'chart',
      chart: {
        type: 'pie',
        pie: { category: 'tags', value: 'total', donut: true },
      },
    });
    const projection = projectAnalysis(
      def,
      config,
      [
        { tags: 'vip', total: 80 },
        { tags: 'rush', total: 70 },
      ],
      { kinds: builtinFieldKindRegistry },
    );

    expect(projection.chart).toBeUndefined();
  });

  it('withholds treemap and waterfall charts over a FieldDefinition.list group', () => {
    const def = taggedDefinition();
    for (const chart of [
      {
        type: 'treemap' as const,
        treemap: { category: 'tags', value: 'total' },
      },
      {
        type: 'waterfall' as const,
        waterfall: { x: 'tags', value: 'total' },
      },
    ]) {
      const config = analysisConfig({
        groups: [
          { type: AggregationGroupType.TERMS, field: 'tags', alias: 'tags' },
        ],
        metrics: [SUM_AMOUNT],
        layout: 'chart',
        chart,
      });
      const projection = projectAnalysis(
        def,
        config,
        [
          { tags: 'vip', total: 80 },
          { tags: 'rush', total: 70 },
        ],
        { kinds: builtinFieldKindRegistry },
      );
      expect(projection.chart).toBeUndefined();
    }
  });

  it('does not fold splitBy into Other when splitBy is a FieldDefinition.list group', () => {
    const config = analysisConfig({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'warehouse',
        },
        { type: AggregationGroupType.TERMS, field: 'tags', alias: 'tags' },
      ],
      metrics: [SUM_AMOUNT],
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          splitBy: 'tags',
          series: [{ metric: 'total' }],
        },
      },
    });
    const rows = Array.from({ length: 10 }, (_, i) => ({
      warehouse: 'CN',
      tags: `tag-${i}`,
      total: 100,
    }));

    expect(
      (
        foldsSplit as (
          cfg: AnalysisViewConfig,
          r: readonly Record<string, unknown>[],
          overlapping?: ReadonlySet<string>,
        ) => boolean
      )(config, rows, new Set(['tags'])),
    ).toBe(false);
  });

  it('still draws a plain unstacked bar chart over a list field', () => {
    const def = taggedDefinition();
    const config = analysisConfig({
      groups: [
        { type: AggregationGroupType.TERMS, field: 'tags', alias: 'tags' },
      ],
      metrics: [SUM_AMOUNT],
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: { x: 'tags', series: [{ metric: 'total' }] },
      },
    });
    const projection = projectAnalysis(
      def,
      config,
      [
        { tags: 'vip', total: 80 },
        { tags: 'rush', total: 70 },
      ],
      { kinds: builtinFieldKindRegistry },
    );

    expect(projection.chart?.type).toBe('cartesian');
  });
});
