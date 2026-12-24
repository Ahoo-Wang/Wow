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
  derivedText,
  expressionText,
  formulaFormat,
  metricReferenceText,
  withElements,
  wordReferences,
} from '../src/analysis/index.js';
import { derivedOperandFormat } from '../src/analysis/metricFormat.js';
import type {
  AnalysisDerivedExpression,
  AnalysisExpression,
  AnalysisViewConfig,
} from '../src/model/index.js';
import {
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { analysisConfig, ordersDefinition } from './fixtures.js';

describe('wordReferences', () => {
  const word = (fn: string, label: string) => `[${fn}:${label}]`;

  it('words every marked reference, wherever it stands in the text', () => {
    const text = `(${metricReferenceText(AggregationFunction.SUM, 'Amount')} − ${metricReferenceText(
      AggregationFunction.SUM,
      'Cost',
    )}) ÷ ${metricReferenceText(AggregationMetricType.COUNT, 'orders')}`;
    expect(wordReferences(text, word)).toBe(
      '([sum:Amount] − [sum:Cost]) ÷ [count:orders]',
    );
  });

  it('leaves text with nothing marked as it is', () => {
    expect(wordReferences('Margin', word)).toBe('Margin');
    expect(wordReferences('', word)).toBe('');
  });

  it('keeps a label with spaces and signs whole', () => {
    expect(
      wordReferences(
        `${metricReferenceText(AggregationFunction.AVG, 'Amount − Cost (net)')} × 2`,
        word,
      ),
    ).toBe('[avg:Amount − Cost (net)] × 2');
  });
});

describe('malformed metric expressions (#10543)', () => {
  const id = (name: string) => name;
  const unknownExpr = { type: 'unknown' } as unknown as AnalysisExpression;
  const unknownDerived = {
    type: 'unknown',
  } as unknown as AnalysisDerivedExpression;
  const cny = { style: 'currency' as const, currency: 'CNY' };

  it('expressionText returns empty text for missing, non-object, unstringifiable constant, or unknown expressions', () => {
    expect(expressionText(undefined, id)).toBe('');
    expect(expressionText('bad' as unknown as AnalysisExpression, id)).toBe('');
    expect(expressionText(unknownExpr, id)).toBe('');
    expect(
      expressionText(
        {
          type: AggregationExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: {
            type: AggregationExpressionType.CONSTANT,
            value: Object.create(null) as number,
          },
          right: undefined as unknown as AnalysisExpression,
        },
        id,
      ),
    ).toBe('[object Object] + ');
  });

  it('derivedText returns empty text for missing, non-object, unstringifiable constant, or unknown expressions', () => {
    expect(derivedText(undefined, id)).toBe('');
    expect(derivedText('bad' as unknown as AnalysisDerivedExpression, id)).toBe(
      '',
    );
    expect(derivedText(unknownDerived, id)).toBe('');
    expect(
      derivedText(
        {
          type: DerivedExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: {
            type: DerivedExpressionType.CONSTANT,
            value: Object.create(null) as number,
          },
          right: undefined as unknown as AnalysisDerivedExpression,
        },
        id,
      ),
    ).toBe('[object Object] + ');
  });

  it('formulaFormat and derivedOperandFormat ignore missing, non-object, or unknown expressions', () => {
    const fieldFmt = (field: string) => (field === 'amount' ? cny : undefined);
    const metricFmt = (alias: string) => (alias === 'rev' ? cny : undefined);

    expect(
      formulaFormat(undefined as unknown as AnalysisExpression, fieldFmt),
    ).toBeUndefined();
    expect(
      formulaFormat('bad' as unknown as AnalysisExpression, fieldFmt),
    ).toBeUndefined();
    expect(formulaFormat(unknownExpr, fieldFmt)).toBeUndefined();
    expect(
      formulaFormat(
        {
          type: AggregationExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: { type: AggregationExpressionType.FIELD, field: 'amount' },
          right: undefined as unknown as AnalysisExpression,
        },
        fieldFmt,
      ),
    ).toBeUndefined();

    expect(derivedOperandFormat(undefined, metricFmt)).toBeUndefined();
    expect(
      derivedOperandFormat(
        'bad' as unknown as AnalysisDerivedExpression,
        metricFmt,
      ),
    ).toBeUndefined();
    expect(
      derivedOperandFormat(
        {
          type: DerivedExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: { type: DerivedExpressionType.METRIC_REF, metric: 'rev' },
          right: undefined as unknown as AnalysisDerivedExpression,
        },
        metricFmt,
      ),
    ).toEqual(cny);
  });

  it('withElements tolerates a NUMERIC metric whose expression or operand is missing', () => {
    const definition = ordersDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'missing_expr',
          function: AggregationFunction.SUM,
        } as unknown as AnalysisViewConfig['metrics'][number],
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'broken_binary',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.ADD,
            left: { type: AggregationExpressionType.FIELD, field: 'amount' },
            right: undefined as unknown as AnalysisExpression,
          },
        },
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'out_of_scope',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'nonexistent',
          },
        },
      ],
    });
    const rescoped = withElements(config, [], definition, definition.analysis!);
    expect(rescoped.metrics.map(m => m.alias)).toEqual([
      'missing_expr',
      'broken_binary',
    ]);
    expect(rescoped.dropped.metrics.map(m => m.alias)).toEqual([
      'out_of_scope',
    ]);
  });
});
