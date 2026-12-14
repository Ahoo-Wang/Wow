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

/**
 * Joining currency readings holds `mixed > unknown > one` (#8043): an unread
 * operand or row never masks an already-proven currency conflict in
 * `joinCurrencies`, `currencyOfRows`, `settleRow`, `rowCurrency`, record page
 * summaries, or a metric card's `summed` whole; and `summed` checks and stamps
 * currencies over the same in-reach measured buckets it adds.
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CurrencyReading,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { rowCurrency } from '../src/analysis/index.js';
import { currencyOfRows, joinCurrencies } from '../src/model/currency.js';
import { pageSummaries, projectSummaries } from '../src/record/summaries.js';
import { shapeChart } from '../src/analysis/chart.js';
import { analysisCellText } from '../src/ui/analysis/tableColumns.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { analysisConfig, ordersDefinition, recordConfig } from './fixtures.js';
import { formattersFor } from './fixtures/columns.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-25T00:00:00Z') };
const EN_MESSAGES = formattersFor(defaultMessages);
const EN_DISPLAY = { locale: 'en-US', timeZone: 'UTC' };

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const sum = (
  alias: string,
  field: string,
  extra?: Partial<AnalysisMetric>,
): AnalysisMetric =>
  ({
    type: AggregationMetricType.NUMERIC,
    alias,
    function: AggregationFunction.SUM,
    expression: { type: AggregationExpressionType.FIELD, field },
    ...extra,
  }) as AnalysisMetric;

const A = sum('a', 'amount');
const B = sum('b', 'refunded');
const C = sum('c', 'fee');

const ABC: AnalysisMetric = {
  type: AggregationMetricType.DERIVED,
  alias: 'abc',
  format: { style: 'currency' },
  expression: {
    type: DerivedExpressionType.BINARY,
    operator: AggregationExpressionOperator.ADD,
    left: {
      type: DerivedExpressionType.BINARY,
      operator: AggregationExpressionOperator.SUBTRACT,
      left: { type: DerivedExpressionType.METRIC_REF, metric: 'a' },
      right: { type: DerivedExpressionType.METRIC_REF, metric: 'b' },
    },
    right: { type: DerivedExpressionType.METRIC_REF, metric: 'c' },
  },
};

const AB: AnalysisMetric = {
  type: AggregationMetricType.DERIVED,
  alias: 'ab',
  format: { style: 'currency' },
  expression: {
    type: DerivedExpressionType.BINARY,
    operator: AggregationExpressionOperator.SUBTRACT,
    left: { type: DerivedExpressionType.METRIC_REF, metric: 'a' },
    right: { type: DerivedExpressionType.METRIC_REF, metric: 'b' },
  },
};

function definition(): DataViewDefinition {
  const rowMoney = (name: string, label: string) => ({
    name,
    label,
    kind: 'number' as const,
    summary: [AggregationFunction.SUM],
    numeric: { type: 'money' as const, scale: 2, currencyField: 'currency' },
  });
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      rowMoney('amount', 'Amount'),
      rowMoney('refunded', 'Refunded'),
      rowMoney('fee', 'Fee'),
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'refunded', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'fee', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
    },
  });
}

describe('joining currency readings holds mixed > unknown > one (#8043)', () => {
  const one = (code: string): CurrencyReading => ({ type: 'one', code });
  const mixed = (count: number): CurrencyReading => ({ type: 'mixed', count });

  it.each<{
    name: string;
    readings: readonly (CurrencyReading | undefined)[];
    expected: CurrencyReading | undefined;
  }>([
    { name: 'empty', readings: [], expected: undefined },
    { name: 'only unknown', readings: [undefined], expected: undefined },
    {
      name: 'same code',
      readings: [one('USD'), one('USD')],
      expected: one('USD'),
    },
    {
      name: 'one code beside unknown stays unknown',
      readings: [one('USD'), undefined],
      expected: undefined,
    },
    {
      name: 'two codes beside unknown is mixed',
      readings: [one('USD'), one('JPY'), undefined],
      expected: mixed(2),
    },
    {
      name: 'unknown before two codes is still mixed',
      readings: [undefined, one('USD'), one('JPY')],
      expected: mixed(2),
    },
    {
      name: 'already mixed beside unknown is mixed',
      readings: [mixed(2), undefined],
      expected: mixed(2),
    },
    {
      name: 'already mixed keeps highest count beside codes and unknown',
      readings: [mixed(3), one('USD'), one('JPY'), undefined],
      expected: mixed(3),
    },
  ])('joinCurrencies: $name', ({ readings, expected }) => {
    expect(joinCurrencies(readings)).toEqual(expected);
  });

  it.each<{
    name: string;
    rows: RecordData[];
    expected: CurrencyReading | undefined;
  }>([
    {
      name: 'same currency across rows',
      rows: [
        { amount: 10, currency: 'USD' },
        { amount: 20, currency: 'usd' },
      ],
      expected: one('USD'),
    },
    {
      name: 'one currency plus unread row stays unknown',
      rows: [
        { amount: 10, currency: 'USD' },
        { amount: 5, currency: null },
      ],
      expected: undefined,
    },
    {
      name: 'two currencies plus unread row is mixed',
      rows: [
        { amount: 10, currency: 'USD' },
        { amount: 20, currency: 'JPY' },
        { amount: 5, currency: null },
      ],
      expected: mixed(2),
    },
    {
      name: 'unread row before two currencies is still mixed',
      rows: [
        { amount: 5, currency: null },
        { amount: 10, currency: 'USD' },
        { amount: 20, currency: 'JPY' },
      ],
      expected: mixed(2),
    },
    {
      name: 'non-numeric amount row is ignored',
      rows: [
        { amount: null, currency: 'EUR' },
        { amount: 10, currency: 'USD' },
      ],
      expected: one('USD'),
    },
  ])('currencyOfRows: $name', ({ rows, expected }) => {
    expect(
      currencyOfRows(
        rows,
        row => row.amount,
        row => row.currency,
      ),
    ).toEqual(expected);
  });
});

describe('derived metrics and page summaries withhold mixed amounts beside unread currencies (#8043)', () => {
  const rowThree: RecordData = {
    day: Date.parse(D1),
    a: 100,
    a__currencies: 1,
    a__currency: 'USD',
    b: 200,
    b__currencies: 1,
    b__currency: 'JPY',
    c: 50,
    c__currencies: 0,
    c__currency: null,
    abc: -50,
  };

  it('settleRow, rowCurrency, analysisCellText, totals and card last-period withhold a - b + c with USD, JPY and unread', () => {
    const config = analysisConfig({
      groups: [DAY],
      metrics: [A, B, C, ABC],
      table: { columns: [], totals: true },
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: { metric: 'abc', trend: { x: 'day' } },
      },
    });
    const projection = projectAnalysis(definition(), config, [rowThree], {
      totals: [rowThree],
      context: CONTEXT,
    });
    const column = projection.columns.find(one => one.alias === 'abc')!;
    expect(projection.rows[0].abc).toBeNull();
    expect(projection.totals?.abc).toBeNull();
    expect((projection.chart as MetricCardData).value).toBeNull();
    expect(rowCurrency(projection.rows[0], column)).toEqual({
      type: 'mixed',
      count: 2,
    });
    expect(
      analysisCellText(
        projection.rows[0].abc,
        column,
        EN_MESSAGES,
        EN_DISPLAY,
        projection.rows[0],
      ),
    ).toBe(defaultMessages['label.value.mixed-currencies']);
    expect(column.numberFormat?.currency).toBeUndefined();
  });

  it('withholds a two-operand derived metric when one operand is mixed and the other is unread', () => {
    const row: RecordData = {
      day: Date.parse(D1),
      a: 100,
      a__currencies: 2,
      a__currency: 'USD',
      b: 50,
      b__currencies: 0,
      b__currency: null,
      ab: 50,
    };
    const projection = projectAnalysis(
      definition(),
      analysisConfig({ groups: [DAY], metrics: [A, B, AB] }),
      [row],
      { context: CONTEXT },
    );
    const column = projection.columns.find(one => one.alias === 'ab')!;
    expect(projection.rows[0].ab).toBeNull();
    expect(rowCurrency(projection.rows[0], column)).toEqual({
      type: 'mixed',
      count: 2,
    });
  });

  it('keeps single-known + unread as unknown rather than stamping the known currency', () => {
    const row: RecordData = {
      day: Date.parse(D1),
      a: 100,
      a__currencies: 1,
      a__currency: 'USD',
      b: 50,
      b__currencies: 0,
      b__currency: null,
      ab: 50,
    };
    const projection = projectAnalysis(
      definition(),
      analysisConfig({ groups: [DAY], metrics: [A, B, AB] }),
      [row],
      { context: CONTEXT },
    );
    const column = projection.columns.find(one => one.alias === 'ab')!;
    expect(projection.rows[0].ab).toBe(50);
    expect(rowCurrency(projection.rows[0], column)).toBeUndefined();
    expect(column.numberFormat?.currency).toBeUndefined();
  });

  it('record pageSummaries and projectSummaries withhold mixed page sums beside a null-currency row', () => {
    const def = definition();
    const cfg = recordConfig({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    const rows: RecordData[] = [
      { id: '1', amount: 10, currency: 'USD' },
      { id: '2', amount: 20, currency: 'JPY' },
      { id: '3', amount: 5, currency: null },
    ];
    const fromProject = projectSummaries(def, cfg, { scope: 'page', rows });
    expect(fromProject.cells[0].value).toBeNull();
    expect(fromProject.cells[0].currency).toEqual({ type: 'mixed', count: 2 });

    const fromPage = pageSummaries(
      fromProject.cells,
      rows.map((data, index) => ({ key: String(index), data })),
    );
    expect(fromPage.cells[0].value).toBeNull();
    expect(fromPage.cells[0].currency).toEqual({ type: 'mixed', count: 2 });
  });
});

describe('metric card summed whole reads one set of in-reach measured buckets (#8043)', () => {
  const datedA = sum('a', 'amount', {
    filter: {
      op: 'and',
      children: [
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: { type: 'absolute', from: '2026-09-01', to: '2026-09-01' },
        },
      ],
    },
  });

  const wholeConfig = (compare: string): AnalysisViewConfig =>
    analysisConfig({
      groups: [DAY],
      metrics: [datedA, B],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'a',
          trend: { x: 'day', headline: 'whole' },
          compare: { metric: compare, mode: 'delta' },
        },
      },
    });

  const rowsWithOutOfReachJpy: RecordData[] = [
    {
      day: Date.parse(D1),
      a: 10,
      a__currencies: 1,
      a__currency: 'USD',
      b: 1000,
      b__currencies: 1,
      b__currency: 'JPY',
    },
    {
      day: Date.parse(D2),
      a: 20,
      a__currencies: 1,
      a__currency: 'JPY',
      b: 2000,
      b__currencies: 1,
      b__currency: 'JPY',
    },
  ];

  it('ignores out-of-reach buckets in both currenciesAcross and currency stamp (projectAnalysis and shapeChart)', () => {
    const config = wholeConfig('b');
    const viaProject = projectAnalysis(
      definition(),
      config,
      rowsWithOutOfReachJpy,
      { context: CONTEXT },
    ).chart as MetricCardData;
    expect(viaProject.value).toBe(10);
    expect(viaProject.compare).toEqual({
      value: 3000,
      delta: null,
      mixedCurrency: true,
    });

    const viaShape = shapeChart(config, rowsWithOutOfReachJpy, undefined, {
      timeZone: 'UTC',
      now: CONTEXT.now,
    }) as MetricCardData;
    expect(viaShape.value).toBe(10);
    expect(viaShape.compare).toEqual({
      value: 3000,
      delta: null,
      mixedCurrency: true,
    });
  });

  it('withholds a three-operand derived metric in summed when two currencies disagree beside an unread operand', () => {
    const config = analysisConfig({
      groups: [DAY],
      metrics: [A, B, C, ABC],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: { metric: 'abc', trend: { x: 'day', headline: 'whole' } },
      },
    });
    const rows: RecordData[] = [
      {
        day: Date.parse(D1),
        a: 100,
        a__currencies: 1,
        a__currency: 'USD',
        b: 200,
        b__currencies: 1,
        b__currency: 'JPY',
        c: 50,
        c__currencies: 0,
        c__currency: null,
        abc: -50,
      },
    ];
    const data = shapeChart(config, rows, undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
    expect(data.value).toBeNull();
  });

  it('leaves the sum null and unstamped when an in-reach bucket is unmeasured', () => {
    const config = analysisConfig({
      groups: [DAY],
      metrics: [A, B],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'a',
          trend: { x: 'day', headline: 'whole' },
          compare: { metric: 'b', mode: 'delta' },
        },
      },
    });
    const rows: RecordData[] = [
      {
        day: Date.parse(D1),
        a: 10,
        a__currencies: 1,
        a__currency: 'USD',
        b: 100,
        b__currencies: 1,
        b__currency: 'USD',
      },
      {
        day: Date.parse(D2),
        a: null,
        a__currencies: 2,
        b: 200,
        b__currencies: 1,
        b__currency: 'USD',
      },
    ];
    const data = shapeChart(config, rows, undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
    expect(data.value).toBeNull();
    expect(data.compare).toEqual({ value: 300, delta: null });
  });
});
