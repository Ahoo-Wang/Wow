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
 * A metric card's whole added up over its buckets (`summed`), over money
 * whose currency each record holds, with two amounts each in one currency
 * of its own: orders in dollars, refunds paid back in yen (#8008). The card
 * adds each metric's buckets, which is right — every bucket of it is in one
 * currency — but the row it builds said nothing of those currencies, so:
 *
 * - its difference from another metric subtracted yen from dollars, where
 *   a row the source answered says the two are apart (`apartIn`);
 * - a derived metric was computed off those sums, `total − refund`, where
 *   a row the source answered has none (`settleRow`).
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { analysisConfig } from './fixtures.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const sum = (alias: string, field: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field },
});
const TOTAL = sum('total', 'amount');
const REFUND = sum('refund', 'refunded');
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
const of = (
  alias: string,
  operator: (typeof AggregationExpressionOperator)[keyof typeof AggregationExpressionOperator],
  left: string,
  right: string,
): AnalysisMetric => ({
  type: AggregationMetricType.DERIVED,
  alias,
  expression: {
    type: DerivedExpressionType.BINARY,
    operator,
    left: { type: DerivedExpressionType.METRIC_REF, metric: left },
    right: { type: DerivedExpressionType.METRIC_REF, metric: right },
  },
});
/** What was kept: the orders less what was paid back. */
const NET = of(
  'net',
  AggregationExpressionOperator.SUBTRACT,
  'total',
  'refund',
);
/** What was kept per order: a count among its operands, which has no currency. */
const KEPT_PER_ORDER: AnalysisMetric = {
  type: AggregationMetricType.DERIVED,
  alias: 'keptPerOrder',
  expression: {
    type: DerivedExpressionType.BINARY,
    operator: AggregationExpressionOperator.DIVIDE,
    left: {
      type: DerivedExpressionType.BINARY,
      operator: AggregationExpressionOperator.SUBTRACT,
      left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
      right: { type: DerivedExpressionType.METRIC_REF, metric: 'refund' },
    },
    right: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
  },
};
/** An order's worth, a ratio of a sum and a count. */
const AOV = of('aov', AggregationExpressionOperator.DIVIDE, 'total', 'orders');

/** A day of orders in `total` and refunds in `refund`, each its own currency. */
const day = (
  at: string,
  total: number,
  refund: number,
  refundCurrency: string,
): RecordData => ({
  day: Date.parse(at),
  total,
  total__currencies: 1,
  total__currency: 'USD',
  refund,
  refund__currencies: 1,
  refund__currency: refundCurrency,
  orders: 2,
});

/** The card's whole over its days, no totals row having run. */
const whole = (
  metric: string,
  rows: RecordData[],
  compare?: string,
): MetricCardData =>
  shapeChart(
    analysisConfig({
      groups: [DAY],
      metrics: [TOTAL, REFUND, ORDERS, NET, AOV, KEPT_PER_ORDER],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric,
          trend: { x: 'day', headline: 'whole' },
          ...(compare ? { compare: { metric: compare, mode: 'delta' } } : {}),
        },
      },
    }) as AnalysisViewConfig,
    rows,
    undefined,
    { timeZone: 'UTC' },
  ) as MetricCardData;

const APART = [day(D1, 10, 1000, 'JPY'), day(D2, 20, 2000, 'JPY')];
const ALIKE = [day(D1, 10, 1, 'USD'), day(D2, 20, 2, 'USD')];

describe('a card’s whole added up over its days', () => {
  it('adds each amount in its own currency, as before', () => {
    expect(whole('total', APART).value).toBe(30);
    expect(whole('refund', APART).value).toBe(3000);
  });

  it('has no difference from an amount in another currency', () => {
    expect(whole('total', APART, 'refund').compare).toEqual({
      value: 3000,
      delta: null,
      mixedCurrency: true,
    });
    expect(whole('total', ALIKE, 'refund').compare).toEqual({
      value: 3,
      delta: 27,
    });
  });

  it('computes no metric off sums in different currencies and marks mixedCurrency', () => {
    const withheld = whole('net', APART);
    expect(withheld.value).toBeNull();
    expect(withheld.mixedCurrency).toBe(true);
    const computed = whole('net', ALIKE);
    expect(computed.value).toBe(27);
    expect(computed.mixedCurrency).toBeUndefined();
  });

  it('computes none though a count, which has no currency, is among its operands', () => {
    const withheld = whole('keptPerOrder', APART);
    expect(withheld.value).toBeNull();
    expect(withheld.mixedCurrency).toBe(true);
    // 27 dollars kept over 4 orders.
    expect(whole('keptPerOrder', ALIKE).value).toBe(6.75);
  });

  it('reads the currency of the days anybody could read', () => {
    // One day's refund holds no currency: the other day's yen is still
    // what the refunds are in, as `currenciesAcross` reads it.
    const partly = [APART[0], { ...APART[1], refund__currencies: 0 }];
    expect(whole('total', partly, 'refund').compare).toEqual({
      value: 3000,
      delta: null,
      mixedCurrency: true,
    });
  });

  it('marks mixedCurrency when a summed additive metric crosses currencies across buckets (#8052)', () => {
    const acrossDays = [
      day(D1, 10, 1, 'USD'),
      { ...day(D2, 2000, 1, 'USD'), total__currency: 'JPY' },
    ];
    const card = whole('total', acrossDays);
    expect(card.value).toBeNull();
    expect(card.mixedCurrency).toBe(true);
  });

  it('marks mixedCurrency on a source-answered totals row or last period (#8052)', () => {
    const totalsRow: RecordData = {
      total: 30,
      total__currencies: 1,
      total__currency: 'USD',
      refund: 3000,
      refund__currencies: 1,
      refund__currency: 'JPY',
      net: null,
      orders: 4,
    };
    const fromTotals = (metric: string, compare?: string) =>
      shapeChart(
        analysisConfig({
          groups: [DAY],
          metrics: [TOTAL, REFUND, ORDERS, NET],
          layout: 'chart',
          chart: {
            type: 'metric',
            metric: {
              metric,
              trend: { x: 'day', headline: 'whole' },
              ...(compare
                ? { compare: { metric: compare, mode: 'delta' } }
                : {}),
            },
          },
        }) as AnalysisViewConfig,
        APART,
        totalsRow,
        { timeZone: 'UTC' },
      ) as MetricCardData;

    const derived = fromTotals('net');
    expect(derived.value).toBeNull();
    expect(derived.mixedCurrency).toBe(true);

    const compared = fromTotals('total', 'refund');
    expect(compared.value).toBe(30);
    expect(compared.mixedCurrency).toBeUndefined();
    expect(compared.compare).toEqual({
      value: 3000,
      delta: null,
      mixedCurrency: true,
    });

    // Last period vs previous period across currencies (USD day after JPY day).
    const crossPeriod = shapeChart(
      analysisConfig({
        groups: [DAY],
        metrics: [TOTAL],
        layout: 'chart',
        chart: {
          type: 'metric',
          metric: { metric: 'total', trend: { x: 'day' } },
        },
      }) as AnalysisViewConfig,
      [
        { ...day(D1, 1000, 0, 'JPY'), total__currency: 'JPY' },
        day(D2, 20, 0, 'USD'),
      ],
      undefined,
      { timeZone: 'UTC' },
    ) as MetricCardData;
    expect(crossPeriod.value).toBe(20);
    expect(crossPeriod.period?.change).toBeNull();
    expect(crossPeriod.period?.mixedCurrency).toBe(true);
  });

  it('computes a ratio of an amount and a count, which has one currency', () => {
    // 30 dollars over 4 orders.
    expect(whole('aov', APART).value).toBe(7.5);
  });

  it('computes off sums whose currency nobody could read, as before', () => {
    // A refund whose records hold no currency says nothing either way.
    const unread = APART.map(row => ({ ...row, refund__currencies: 0 }));
    expect(whole('net', unread).value).toBe(-2970);
    expect(whole('total', unread, 'refund').compare).toEqual({
      value: 3000,
      delta: -2970,
    });
  });
});
