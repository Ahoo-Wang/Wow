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
  derivedMetric,
  derivedText,
  expressionText,
  formulaMetric,
  havingRows,
  isFormula,
  validateAnalysis,
  withHavingRows,
} from '../src/analysis/index.js';
import { metricExactNumbers } from '../src/analysis/metricFormat.js';
import { builtinFieldKindRegistry } from '../src/filter/index.js';
import type {
  AnalysisHavingExpression,
  AnalysisMetric,
  AnalysisViewConfig,
  FieldDefinition,
} from '../src/model/index.js';
import {
  analysisDefinition,
  analysisKernelConfig,
  errorCodes,
} from './fixtures/analysis.js';
import {
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationMetricType,
  ComparisonOperator,
  DerivedExpressionType,
  HavingExpressionType,
} from '@ahoo-wang/wow-client/dsl';

describe('having rows', () => {
  it('reads one comparison, or several under one AND, as rows', () => {
    expect(havingRows(undefined)).toEqual([]);
    const one: AnalysisHavingExpression = {
      type: HavingExpressionType.CONDITION,
      metric: 'total',
      operator: ComparisonOperator.GT,
      value: 10_000,
    };
    expect(havingRows(one)).toEqual([
      { metric: 'total', operator: ComparisonOperator.GT, value: 10_000 },
    ]);
    expect(
      havingRows({
        type: HavingExpressionType.AND,
        operands: [
          one,
          {
            type: HavingExpressionType.CONDITION,
            metric: 'n',
            operator: ComparisonOperator.LTE,
            value: 5,
          },
        ],
      }),
    ).toEqual([
      { metric: 'total', operator: ComparisonOperator.GT, value: 10_000 },
      { metric: 'n', operator: ComparisonOperator.LTE, value: 5 },
    ]);
  });

  it('declines a shape the rows cannot say rather than flattening it', () => {
    expect(
      havingRows({
        type: HavingExpressionType.BETWEEN,
        metric: 'total',
        lower: 1,
        upper: 2,
      }),
    ).toBeNull();
    expect(
      havingRows({
        type: HavingExpressionType.OR,
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'n',
            operator: ComparisonOperator.GT,
            value: 1,
          },
        ],
      }),
    ).toBeNull();
    // A nested AND is a tree, not a list of rows.
    expect(
      havingRows({
        type: HavingExpressionType.AND,
        operands: [
          {
            type: HavingExpressionType.AND,
            operands: [
              {
                type: HavingExpressionType.CONDITION,
                metric: 'n',
                operator: ComparisonOperator.GT,
                value: 1,
              },
            ],
          },
        ],
      }),
    ).toBeNull();
  });

  it('writes the rows back as one condition, an AND of several, or nothing', () => {
    expect(withHavingRows([])).toBeUndefined();
    expect(
      withHavingRows([
        { metric: 'total', operator: ComparisonOperator.GT, value: 1 },
      ]),
    ).toEqual({
      type: HavingExpressionType.CONDITION,
      metric: 'total',
      operator: ComparisonOperator.GT,
      value: 1,
    });
    expect(
      withHavingRows([
        { metric: 'total', operator: ComparisonOperator.GT, value: 1 },
        { metric: 'n', operator: ComparisonOperator.NE, value: 0 },
      ]),
    ).toEqual({
      type: HavingExpressionType.AND,
      operands: [
        {
          type: HavingExpressionType.CONDITION,
          metric: 'total',
          operator: ComparisonOperator.GT,
          value: 1,
        },
        {
          type: HavingExpressionType.CONDITION,
          metric: 'n',
          operator: ComparisonOperator.NE,
          value: 0,
        },
      ],
    });
    // A row still being filled in is the editor's, not the query's.
    expect(
      withHavingRows([
        { metric: 'total', operator: ComparisonOperator.GT, value: null },
        { metric: 'n', operator: ComparisonOperator.NE, value: 0 },
      ]),
    ).toEqual({
      type: HavingExpressionType.CONDITION,
      metric: 'n',
      operator: ComparisonOperator.NE,
      value: 0,
    });
    expect(
      withHavingRows([
        { metric: 'total', operator: ComparisonOperator.GT, value: null },
      ]),
    ).toBeUndefined();
  });

  it('round-trips exact decimal text operands alongside numbers (#9137)', () => {
    const past = '9007199254740993';
    const decimal = '-12345678901234567.125';
    const expression: AnalysisHavingExpression = {
      type: HavingExpressionType.AND,
      operands: [
        {
          type: HavingExpressionType.CONDITION,
          metric: 'maxId',
          operator: ComparisonOperator.GTE,
          value: past,
        },
        {
          type: HavingExpressionType.CONDITION,
          metric: 'total',
          operator: ComparisonOperator.LT,
          value: decimal,
        },
        {
          type: HavingExpressionType.CONDITION,
          metric: 'n',
          operator: ComparisonOperator.GT,
          value: 2,
        },
      ],
    };
    const rows = havingRows(expression);
    expect(rows).toEqual([
      { metric: 'maxId', operator: ComparisonOperator.GTE, value: past },
      { metric: 'total', operator: ComparisonOperator.LT, value: decimal },
      { metric: 'n', operator: ComparisonOperator.GT, value: 2 },
    ]);
    expect(withHavingRows(rows!)).toEqual(expression);
  });
});

describe('metricExactNumbers', () => {
  const fields: Record<string, Pick<FieldDefinition, 'exactNumbers'>> = {
    id: { exactNumbers: 'integer' },
    amount: { exactNumbers: 'decimal' },
    score: {},
  };
  const fieldOf = (name: string) => fields[name];
  const numeric = (fn: AggregationFunction, field: string): AnalysisMetric => ({
    type: AggregationMetricType.NUMERIC,
    alias: 'm',
    function: fn,
    expression: { type: AggregationExpressionType.FIELD, field },
  });

  it('keeps field exactness for MIN, MAX and SUM of a plain field only', () => {
    for (const fn of [
      AggregationFunction.MIN,
      AggregationFunction.MAX,
      AggregationFunction.SUM,
    ]) {
      expect(metricExactNumbers(numeric(fn, 'id'), fieldOf)).toBe('integer');
      expect(metricExactNumbers(numeric(fn, 'amount'), fieldOf)).toBe(
        'decimal',
      );
      expect(metricExactNumbers(numeric(fn, 'score'), fieldOf)).toBeUndefined();
      expect(
        metricExactNumbers(numeric(fn, 'unknown'), fieldOf),
      ).toBeUndefined();
    }
    for (const fn of [
      AggregationFunction.AVG,
      AggregationFunction.STDDEV,
      AggregationFunction.VARIANCE,
    ]) {
      expect(metricExactNumbers(numeric(fn, 'id'), fieldOf)).toBeUndefined();
    }
    expect(
      metricExactNumbers(
        { type: AggregationMetricType.COUNT, alias: 'c' },
        fieldOf,
      ),
    ).toBeUndefined();
    expect(
      metricExactNumbers(
        formulaMetric('id', 'id', AggregationFunction.SUM, []),
        fieldOf,
      ),
    ).toBeUndefined();
    expect(
      metricExactNumbers(derivedMetric('a', 'b', []), fieldOf),
    ).toBeUndefined();
  });
});

describe('validateHaving exact decimal text operands (#9137)', () => {
  const check = (overrides: Partial<AnalysisViewConfig>) =>
    errorCodes(
      validateAnalysis(
        analysisDefinition(),
        analysisKernelConfig(overrides),
        builtinFieldKindRegistry,
      ),
    );

  it('admits exact decimal text operands and refuses malformed, sparse, or reversed ones', () => {
    const past = '9007199254740993';
    const even = '9007199254740992';
    expect(
      check({
        having: {
          type: HavingExpressionType.AND,
          operands: [
            {
              type: HavingExpressionType.CONDITION,
              metric: 'orders',
              operator: ComparisonOperator.GTE,
              value: past,
            },
            {
              type: HavingExpressionType.BETWEEN,
              metric: 'orders',
              lower: even,
              upper: past,
            },
            {
              type: HavingExpressionType.BETWEEN,
              metric: 'orders',
              lower: 9007199254740992,
              upper: past,
            },
            {
              type: HavingExpressionType.IN,
              metric: 'orders',
              values: [1, '-12345678901234567.125', past],
            },
          ],
        },
      }),
    ).toEqual([]);

    // Reversed bounds past 2^53 are caught by exact decimal comparison, not doubles.
    expect(
      check({
        having: {
          type: HavingExpressionType.BETWEEN,
          metric: 'orders',
          lower: past,
          upper: even,
        },
      }),
    ).toEqual(['analysis.having.malformed']);
    expect(
      check({
        having: {
          type: HavingExpressionType.BETWEEN,
          metric: 'orders',
          lower: past,
          upper: 9007199254740992,
        },
      }),
    ).toEqual(['analysis.having.malformed']);

    // Malformed strings and sparse arrays are refused.
    for (const bad of ['abc', '', '01', '+5', '1e3', '9'.repeat(309)]) {
      expect(
        check({
          having: {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.EQ,
            value: bad,
          },
        }),
      ).toEqual(['analysis.having.malformed']);
      expect(
        check({
          having: {
            type: HavingExpressionType.BETWEEN,
            metric: 'orders',
            lower: bad,
            upper: past,
          },
        }),
      ).toEqual(['analysis.having.malformed']);
      expect(
        check({
          having: {
            type: HavingExpressionType.IN,
            metric: 'orders',
            values: [1, bad],
          },
        }),
      ).toEqual(['analysis.having.malformed']);
    }

    const sparse = new Array<number | string>(2);
    sparse[1] = 1;
    expect(
      check({
        having: {
          type: HavingExpressionType.IN,
          metric: 'orders',
          values: sparse as [number | string, ...(number | string)[]],
        },
      }),
    ).toEqual(['analysis.having.malformed']);
  });
});

describe('formulas', () => {
  it('starts a formula as two fields subtracted and summed, and a derived metric as a quotient', () => {
    const formula = formulaMetric('amount', 'cost', AggregationFunction.SUM, [
      'formula_1',
    ]);
    expect(formula).toEqual({
      type: AggregationMetricType.NUMERIC,
      alias: 'formula_2',
      function: AggregationFunction.SUM,
      expression: {
        type: AggregationExpressionType.BINARY,
        operator: AggregationExpressionOperator.SUBTRACT,
        left: { type: AggregationExpressionType.FIELD, field: 'amount' },
        right: { type: AggregationExpressionType.FIELD, field: 'cost' },
      },
    });
    expect(isFormula(formula)).toBe(true);
    expect(
      isFormula({
        type: AggregationMetricType.NUMERIC,
        alias: 'a',
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      }),
    ).toBe(false);
    expect(derivedMetric('total', 'customers', [])).toEqual({
      type: AggregationMetricType.DERIVED,
      alias: 'derived_1',
      expression: {
        type: DerivedExpressionType.BINARY,
        operator: AggregationExpressionOperator.DIVIDE,
        left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
        right: { type: DerivedExpressionType.METRIC_REF, metric: 'customers' },
      },
    });
  });

  it('says a formula the way its author would, naming fields and metrics', () => {
    const names: Record<string, string> = {
      amount: '金额',
      cost: '成本',
      total: '金额总和',
      customers: '客户数',
    };
    const nameOf = (key: string) => names[key] ?? key;
    expect(
      expressionText(
        {
          type: AggregationExpressionType.BINARY,
          operator: AggregationExpressionOperator.SUBTRACT,
          left: { type: AggregationExpressionType.FIELD, field: 'amount' },
          right: { type: AggregationExpressionType.FIELD, field: 'cost' },
        },
        nameOf,
      ),
    ).toBe('金额 − 成本');
    // Nested arithmetic is parenthesised, a constant printed as it is.
    expect(
      expressionText(
        {
          type: AggregationExpressionType.BINARY,
          operator: AggregationExpressionOperator.MULTIPLY,
          left: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.SUBTRACT,
            left: { type: AggregationExpressionType.FIELD, field: 'amount' },
            right: { type: AggregationExpressionType.FIELD, field: 'cost' },
          },
          right: { type: AggregationExpressionType.CONSTANT, value: 1.13 },
        },
        nameOf,
      ),
    ).toBe('(金额 − 成本) × 1.13');
    expect(
      derivedText(
        {
          type: AggregationExpressionType.BINARY,
          operator: AggregationExpressionOperator.DIVIDE,
          left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
          right: {
            type: DerivedExpressionType.METRIC_REF,
            metric: 'customers',
          },
        },
        nameOf,
      ),
    ).toBe('金额总和 ÷ 客户数');
  });
});
