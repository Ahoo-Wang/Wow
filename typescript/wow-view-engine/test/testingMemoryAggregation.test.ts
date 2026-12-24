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
 * Additional aggregation coverage for `memorySource` beyond
 * `SnapshotAggregationCases` (`test/testingAggregationTck.test.ts`):
 * date parts, `DATE_DIFF`, `STDDEV` / `VARIANCE` / `PERCENTILE`, nested
 * multi-level `elements`, `SECOND` / `WEEK` histograms, arithmetic edge cases,
 * `ANY`, and filtered `FIRST` / `LAST`.
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  DateDiffUnit,
  FilterOperator,
  SortDirection,
  type AggregationExpression,
  type AggregationGroup,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../src/index.js';
import {
  ADD,
  DIVIDE,
  HOUR,
  MULTIPLY,
  STATES,
  SUBTRACT,
  any,
  anyNullState,
  ask,
  avg,
  binary,
  constant,
  count,
  dateHistogram,
  datePart,
  distinct,
  edge,
  eq,
  f,
  field,
  gate,
  gt,
  gte,
  histogram,
  isIn,
  line,
  lines,
  lte,
  max,
  memoryRecords,
  min,
  ms,
  percentile,
  pick,
  snapshot,
  stddev,
  sum,
  terms,
  variance,
  withinRankBounds,
} from './fixtures/wowTck.js';

describe('memorySource aggregation features', () => {
  it('calculates arithmetic metrics in the innermost element scope', async () => {
    const net = binary(
      SUBTRACT,
      binary(MULTIPLY, field('amount'), field('quantity')),
      constant(10),
    );
    expect(
      await ask({
        elements: lines(),
        metrics: [
          count('count'),
          sum(net, 'total'),
          avg(net, 'average'),
          min(net, 'minimum'),
          max(net, 'maximum'),
        ],
      }),
    ).toEqual([
      { count: 6, total: 410, average: 82, minimum: 0, maximum: 240 },
    ]);
  });

  it('summarizes elements of each root group with sorting and limit', async () => {
    const root = {
      ...terms('aggregateId', 'aggregate'),
      scope: AggregationGroupScope.ROOT,
    } as AggregationGroup;
    const rows = (products: string[], limit: number) =>
      ask({
        elements: lines(undefined, isIn('productId', products)),
        groupBy: [root],
        metrics: [sum('quantity', 'quantity'), count('lines')],
        sort: [{ field: 'aggregate', direction: SortDirection.DESC }],
        limit,
      });
    expect(await rows(['alpha', 'beta'], 10)).toEqual([
      { aggregate: 'aggregation-b', quantity: 6, lines: 2 },
      { aggregate: 'aggregation-a', quantity: 3, lines: 2 },
    ]);
    expect(await rows(['alpha', 'beta'], 1)).toEqual([
      { aggregate: 'aggregation-b', quantity: 6, lines: 2 },
    ]);
    expect(await rows(['delta'], 10)).toEqual([
      { aggregate: 'aggregation-b', quantity: 5, lines: 1 },
    ]);
  });

  it('ignores invalid arithmetic values and multi-valued numeric arrays', async () => {
    expect(
      await ask({
        elements: lines(undefined, isIn('productId', ['alpha', 'beta'])),
        metrics: [
          sum(
            binary(
              DIVIDE,
              field('amount'),
              binary(SUBTRACT, field('quantity'), constant(2)),
            ),
            'safeDivision',
          ),
          sum(
            binary(
              DIVIDE,
              field('quantity'),
              binary(SUBTRACT, field('quantity'), field('quantity')),
            ),
            'zeroDivision',
          ),
          sum(binary(MULTIPLY, field('missing'), constant(1)), 'missing'),
          sum(
            binary(MULTIPLY, constant(Number.MAX_VALUE), constant(2)),
            'overflow',
          ),
        ],
      }),
    ).toEqual([
      { safeDivision: 5, zeroDivision: null, missing: null, overflow: null },
    ]);
    expect(
      await ask({
        elements: lines(),
        metrics: [
          sum(binary(MULTIPLY, field('samples'), constant(1)), 'total'),
        ],
      }),
    ).toEqual([{ total: 7 }]);
  });

  it('applies two element filters with terms, histogram and day groups', async () => {
    expect(
      await ask({
        elements: lines(eq('status', 'PAID'), gte('quantity', 2)),
        groupBy: [
          terms('productId', 'product'),
          histogram('quantity', 2, 'quantityBucket'),
          dateHistogram(AggregationDateUnit.DAY, 'day'),
        ],
        metrics: [count('count')],
      }),
    ).toEqual([
      { product: 'alpha', quantityBucket: 4, day: 1_767_398_400_000, count: 1 },
      { product: 'beta', quantityBucket: 2, day: 1_767_312_000_000, count: 2 },
      { product: 'delta', quantityBucket: 4, day: 1_769_990_400_000, count: 1 },
    ]);
  });

  it('starts UTC weeks on Monday and supports second date histograms', async () => {
    expect(
      await ask({
        elements: lines(undefined, isIn('productId', ['gamma', 'delta'])),
        groupBy: [dateHistogram(AggregationDateUnit.WEEK, 'week')],
        metrics: [count('count')],
      }),
    ).toEqual([
      { week: 1_769_385_600_000, count: 1 },
      { week: 1_769_990_400_000, count: 1 },
    ]);
    expect(
      await ask({
        elements: lines(undefined, eq('productId', 'beta')),
        groupBy: [dateHistogram(AggregationDateUnit.SECOND, 'second')],
        metrics: [count('count')],
      }),
    ).toEqual([
      { second: ms('2026-01-02T10:00:00Z'), count: 1 },
      { second: ms('2026-01-02T18:00:00Z'), count: 1 },
    ]);
  });

  describe('date parts', () => {
    const parts = async (
      part: AggregationDatePart,
      timeZone = 'UTC',
      dense = false,
    ) =>
      pick(
        await ask({
          elements: lines(),
          groupBy: [datePart(part, 'part', { timeZone, dense })],
          metrics: [count('count')],
        }),
        'part',
        'count',
      );

    it('groups ISO weekdays, wall hours, days of month and months in time zone', async () => {
      expect(await parts(AggregationDatePart.DAY_OF_WEEK)).toEqual([
        [1, 1],
        [4, 1],
        [5, 2],
        [6, 1],
        [7, 1],
      ]);
      expect(
        await parts(AggregationDatePart.DAY_OF_WEEK, 'Asia/Shanghai'),
      ).toEqual([
        [1, 1],
        [4, 1],
        [5, 1],
        [6, 2],
        [7, 1],
      ]);
      expect(await parts(AggregationDatePart.HOUR_OF_DAY)).toEqual([
        [10, 5],
        [18, 1],
      ]);
      expect(
        await parts(AggregationDatePart.HOUR_OF_DAY, 'Asia/Shanghai'),
      ).toEqual([
        [2, 1],
        [18, 5],
      ]);
      expect(await parts(AggregationDatePart.DAY_OF_MONTH)).toEqual([
        [1, 2],
        [2, 3],
        [3, 1],
      ]);
      expect(await parts(AggregationDatePart.MONTH_OF_YEAR)).toEqual([
        [1, 4],
        [2, 2],
      ]);
    });

    it('fills fixed domains for dense date parts and combines weekday by hour', async () => {
      const hours = await parts(AggregationDatePart.HOUR_OF_DAY, 'UTC', true);
      expect(hours.map(([hour]) => hour)).toEqual(
        Array.from({ length: 24 }, (_, hour) => hour),
      );
      expect(hours.filter(([, n]) => (n as number) > 0)).toEqual([
        [10, 5],
        [18, 1],
      ]);
      expect(await parts(AggregationDatePart.DAY_OF_WEEK, 'UTC', true)).toEqual(
        [
          [1, 1],
          [2, 0],
          [3, 0],
          [4, 1],
          [5, 2],
          [6, 1],
          [7, 1],
        ],
      );
      expect(
        pick(
          await ask({
            elements: lines(),
            groupBy: [
              datePart(AggregationDatePart.DAY_OF_WEEK, 'weekday'),
              datePart(AggregationDatePart.HOUR_OF_DAY, 'hour'),
            ],
            metrics: [count('count')],
          }),
          'weekday',
          'hour',
          'count',
        ),
      ).toEqual([
        [1, 10, 1],
        [4, 10, 1],
        [5, 10, 1],
        [5, 18, 1],
        [6, 10, 1],
        [7, 10, 1],
      ]);
    });
  });

  it('reads FIRST/LAST with metric filters and ANY without splitting groups', async () => {
    expect(
      pick(
        await ask({
          elements: lines(),
          groupBy: [terms('productId', 'product')],
          metrics: [
            edge(AggregationMetricType.FIRST, 'amount', 'open'),
            edge(AggregationMetricType.LAST, 'amount', 'close'),
            edge(AggregationMetricType.LAST, 'quantity', 'lastQuantity'),
          ],
        }),
        'product',
        'open',
        'close',
        'lastQuantity',
      ),
    ).toEqual([
      ['alpha', 10, 30, 4],
      ['beta', 20, 20, 2],
      ['delta', 50, 50, 5],
      ['gamma', null, null, 3],
    ]);
    expect(
      await ask({
        elements: lines(),
        metrics: [
          edge(
            AggregationMetricType.FIRST,
            'productId',
            'firstBig',
            gte('quantity', 3),
          ),
          edge(
            AggregationMetricType.LAST,
            'productId',
            'lastSmall',
            lte('quantity', 2),
          ),
        ],
      }),
    ).toEqual([{ firstBig: 'alpha', lastSmall: 'beta' }]);
    const rows = await ask(
      {
        elements: lines(undefined, eq('productId', 'alpha')),
        groupBy: [terms('productId', 'productId')],
        metrics: [any('productName', 'productName'), count('count')],
      },
      [...STATES, anyNullState],
    );
    expect(rows).toHaveLength(1);
    expect(['Alpha', 'Alpha 2026']).toContain(rows[0].productName);
    expect(rows[0].count).toBe(3);
    expect(
      await ask({
        elements: lines(undefined, eq('productId', 'gamma')),
        metrics: [any('productName', 'productName'), count('count')],
      }),
    ).toEqual([{ productName: null, count: 1 }]);
  });

  describe('DATE_DIFF and EXPRESSION filter', () => {
    const start = 1_767_225_600_000;
    const dateDiffs: RecordData[] = [
      ['date-diff-a', 2 * HOUR],
      ['date-diff-b', 30 * HOUR],
      ['date-diff-c', -HOUR],
    ].map(([aggregateId, offset]) => ({
      aggregateId,
      firstEventTime: start,
      eventTime: start + (offset as number),
      state: { createdAt: start },
    }));
    const hours: AggregationExpression = {
      type: AggregationExpressionType.DATE_DIFF,
      from: 'firstEventTime',
      to: 'eventTime',
      unit: DateDiffUnit.HOUR,
    };

    it('measures signed elapsed time in metrics, groups and EXPRESSION filters', async () => {
      expect(
        pick(
          await ask(
            {
              groupBy: [
                {
                  type: AggregationGroupType.HISTOGRAM,
                  alias: 'day',
                  interval: 24,
                  expression: hours,
                },
              ],
              metrics: [count('count'), max(hours, 'hours')],
            },
            dateDiffs,
          ),
          'day',
          'count',
          'hours',
        ),
      ).toEqual([
        [-24, 1, -1],
        [0, 1, 2],
        [24, 1, 30],
      ]);
      const [row] = await ask(
        {
          metrics: [
            sum(hours, 'total'),
            count(
              'late',
              f({
                op: FilterOperator.EXPRESSION,
                expression: hours,
                comparison: ComparisonOperator.GT,
                value: 24,
              }),
            ),
            avg({ ...hours, unit: DateDiffUnit.DAY }, 'days'),
          ],
        },
        dateDiffs,
      );
      expect(row.total).toBe(31);
      expect(row.late).toBe(1);
      expect(row.days).toBeCloseTo(31 / 24 / 3, 9);

      const documents = structuredClone(dateDiffs);
      (documents[0].state as RecordData).createdAt = null;
      const matching = async (
        expression: AggregationExpression,
        comparison: ComparisonOperator,
        value: number,
      ) =>
        (
          await memoryRecords(documents).paged({
            filter: f({
              op: FilterOperator.EXPRESSION,
              expression,
              comparison,
              value,
            }),
          })
        ).list
          .map(({ aggregateId }) => aggregateId)
          .sort();
      expect(await matching(hours, ComparisonOperator.GT, 24)).toEqual([
        'date-diff-b',
      ]);
      expect(await matching(hours, ComparisonOperator.LT, 0)).toEqual([
        'date-diff-c',
      ]);
      expect(await matching(hours, ComparisonOperator.NE, 2)).toEqual([
        'date-diff-b',
        'date-diff-c',
      ]);
      expect(
        await matching(
          {
            type: AggregationExpressionType.DATE_DIFF,
            from: 'state.createdAt',
            to: 'eventTime',
            unit: DateDiffUnit.SECOND,
          },
          ComparisonOperator.NE,
          1e12,
        ),
      ).toEqual(['date-diff-b', 'date-diff-c']);
    });
  });

  it('computes distinct, stddev, variance, percentile and nested 3-level elements', async () => {
    expect(
      pick(
        await ask({
          elements: lines(eq('status', 'PAID')),
          groupBy: [
            terms('productId', 'product'),
            histogram('quantity', 2, 'quantityBucket'),
          ],
          metrics: [count('count')],
          sort: [{ field: 'product', direction: SortDirection.ASC }],
        }),
        'product',
        'quantityBucket',
        'count',
      ),
    ).toEqual([
      ['alpha', 0, 1],
      ['alpha', 4, 1],
      ['beta', 2, 2],
      ['delta', 4, 1],
    ]);
    expect(
      await ask({
        elements: [
          ...lines(eq('status', 'PAID'), gte('quantity', 2)),
          { path: 'discounts', filter: gate(gt('amount', 0)) },
        ],
        groupBy: [terms('type', 'type')],
        metrics: [sum('amount', 'total')],
        sort: [{ field: 'total', direction: SortDirection.DESC }],
        limit: 1,
      }),
    ).toEqual([{ type: 'PROMO', total: 8 }]);
    expect(
      await ask({
        elements: lines(),
        metrics: [
          distinct('productId', 'products'),
          distinct('amount', 'amounts'),
          distinct('samples', 'samples'),
        ],
      }),
    ).toEqual([{ products: 4, amounts: 4, samples: 3 }]);

    const one = (id: string, productId: string, amount: number) =>
      snapshot(id, 1, [
        {
          status: 'PAID',
          lines: [line(productId, 1, amount, '2026-01-01T10:00:00Z', [])],
        },
      ]);
    expect(
      await ask(
        {
          elements: lines(eq('status', 'PAID')),
          metrics: [
            count('count'),
            stddev('amount', 'stddev'),
            variance('amount', 'variance'),
          ],
        },
        [one('stddev-a', 's1', 10), one('stddev-b', 's2', 20)],
      ),
    ).toEqual([{ count: 2, stddev: 5, variance: 25 }]);

    const [pRow] = await ask({
      elements: lines(eq('status', 'PAID')),
      metrics: [
        percentile('amount', 50, 'median'),
        percentile('amount', 95, 'p95'),
        distinct(binary(ADD, field('amount'), constant(0)), 'amounts'),
        percentile(
          binary(MULTIPLY, field('amount'), constant(1)),
          50,
          'medianExpr',
        ),
      ],
    });
    withinRankBounds(pRow.median, [10, 20, 20, 30, 50], 50);
    withinRankBounds(pRow.p95, [10, 20, 20, 30, 50], 95);
    expect(pRow.amounts).toBe(4);
    withinRankBounds(pRow.medianExpr, [10, 20, 20, 30, 50], 50);

    expect(
      await ask({
        elements: lines(eq('status', 'CANCELLED'), eq('productId', 'gamma')),
        metrics: [
          count('count'),
          sum('amount', 'total'),
          avg('amount', 'average'),
          min('amount', 'minimum'),
          max('amount', 'maximum'),
          stddev('amount', 'stddev'),
          variance('amount', 'variance'),
          percentile('amount', 50, 'median'),
          distinct('amount', 'amounts'),
        ],
      }),
    ).toEqual([
      {
        count: 1,
        total: null,
        average: null,
        minimum: null,
        maximum: null,
        stddev: null,
        variance: null,
        median: null,
        amounts: 0,
      },
    ]);
    expect(
      await ask({
        filter: f({ op: FilterOperator.AGGREGATE_ID, value: 'missing' }),
        metrics: [
          count('count'),
          distinct('version', 'versions'),
          percentile('version', 50, 'median'),
        ],
      }),
    ).toEqual([{ count: 0, versions: 0, median: null }]);
    expect(
      pick(
        await ask({
          elements: lines(eq('status', 'PAID')),
          groupBy: [terms('productId', 'product')],
          metrics: [
            distinct('amount', 'amounts'),
            stddev('amount', 'amtStddev'),
          ],
          sort: [{ field: 'amounts', direction: SortDirection.DESC }],
        }),
        'product',
        'amounts',
        'amtStddev',
      ),
    ).toEqual([
      ['alpha', 2, 10],
      ['beta', 1, 0],
      ['delta', 1, 0],
    ]);
  });
});
