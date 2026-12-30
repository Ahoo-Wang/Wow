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
  AggregationExpressionOperator,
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
import {
  companionAliases,
  currencyCompanions,
  currencyIssues,
} from '../src/analysis/currency.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

function multiCurrencyDefinition(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'price',
        label: 'Price',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      {
        name: 'cost',
        label: 'Cost',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      {
        name: 'foreignCost',
        label: 'Foreign Cost',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'costCurrency' },
      },
      {
        name: 'usd',
        label: 'Dollars',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currency: 'USD' },
      },
      {
        name: 'cny',
        label: 'Yuan',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currency: 'CNY' },
      },
      { name: 'qty', label: 'Qty', kind: 'number' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      { name: 'costCurrency', label: 'Cost Currency', kind: 'string' },
    ],
    analysis: {
      ...base.analysis!,
      count: true,
      expressions: true,
      fields: [
        ...base.analysis!.fields,
        {
          field: 'price',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'cost',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'foreignCost',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'qty',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'costCurrency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
      ],
    },
  };
}

describe('formula money expressions in currency checking (BI-02)', () => {
  it('checks single-currency formula SUM(price * qty) via companions and masks mixed-currency rows', () => {
    const def = multiCurrencyDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'warehouse',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'revenue',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.MULTIPLY,
            left: { type: AggregationExpressionType.FIELD, field: 'price' },
            right: { type: AggregationExpressionType.FIELD, field: 'qty' },
          },
        },
      ],
    });

    const { companions } = currencyCompanions(def, config);
    expect(companions.map(c => c.metric)).toEqual(['revenue']);

    const aliases = companionAliases('revenue');
    const rows = [
      {
        warehouse: 'CN',
        revenue: 300,
        [aliases.count]: 2,
        [aliases.code]: 'USD',
        [aliases.missing]: 0,
      },
    ];
    const projection = projectAnalysis(def, config, rows, {
      kinds: builtinFieldKindRegistry,
    });
    expect(projection.rows[0]?.revenue).toBeNull();
    expect(currencyIssues(def, config, rows).map(i => i.code)).toContain(
      'analysis.result.mixed-currency',
    );
  });

  it('reports a currency warning for formulas combining two distinct currency fields even when grouped by both', () => {
    const def = multiCurrencyDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'currency',
          alias: 'currency',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'costCurrency',
          alias: 'costCurrency',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'spread',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.SUBTRACT,
            left: { type: AggregationExpressionType.FIELD, field: 'price' },
            right: {
              type: AggregationExpressionType.FIELD,
              field: 'foreignCost',
            },
          },
        },
      ],
    });

    const issues = currencyIssues(def, config, [
      { currency: 'USD', costCurrency: 'CNY', spread: 50 },
    ]);
    expect(issues.length).toBeGreaterThan(0);
  });

  it.each([
    ['usd', 'cny', ['analysis.metric.currency-crossed']],
    ['usd', 'usd', []],
  ])(
    'warns of SUM(%s + %s), both in a fixed currency, only where they differ',
    (left, right, codes) => {
      const def = multiCurrencyDefinition();
      const config: AnalysisViewConfig = analysisConfig({
        groups: [],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'sum',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.BINARY,
              operator: AggregationExpressionOperator.ADD,
              left: { type: AggregationExpressionType.FIELD, field: left },
              right: { type: AggregationExpressionType.FIELD, field: right },
            },
          },
        ],
      });

      // No record holds its currency, so nothing is asked beside it.
      expect(currencyCompanions(def, config)).toEqual({
        companions: [],
        unchecked: codes.length > 0 ? ['sum'] : [],
      });
      expect(
        currencyIssues(def, config, [{ sum: 107 }]).map(found => found.code),
      ).toEqual(codes);
    },
  );

  it('treats same-currency ratio SUM(price / cost) as pure and asks no currency companion', () => {
    const def = multiCurrencyDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'ratio',
          function: AggregationFunction.AVG,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: { type: AggregationExpressionType.FIELD, field: 'price' },
            right: { type: AggregationExpressionType.FIELD, field: 'cost' },
          },
        },
      ],
    });

    const { companions, unchecked } = currencyCompanions(def, config);
    expect(companions).toEqual([]);
    expect(unchecked).toEqual([]);
  });
});
