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
 * The memory source's `having` compares a metric as the service does
 * (#9037): one it computed, a `number`, is a double and meets the operand's
 * double; one that is a number's exact text, a `MIN` or `MAX` of a field
 * held so, meets the operand exactly.
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  SortDirection,
  aggregation,
  type AggregationMetric,
  type HavingExpression,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../src/index.js';
import { memoryRecords } from './fixtures/wowTck.js';

const PAST = '9007199254740993';
const having = aggregation.having;

const metric = (
  fn: AggregationFunction,
  field: string,
  alias: string,
): AggregationMetric => ({
  type: AggregationMetricType.NUMERIC,
  function: fn,
  expression: { type: AggregationExpressionType.FIELD, field },
  alias,
});

/** The groups of `records` by `group` that `expression` keeps, over `metrics`. */
async function kept(
  records: readonly RecordData[],
  metrics: [AggregationMetric, ...AggregationMetric[]],
  expression: HavingExpression,
): Promise<unknown[]> {
  const { rows } = await memoryRecords(records).aggregate({
    groupBy: [
      { type: AggregationGroupType.TERMS, field: 'group', alias: 'group' },
    ],
    metrics,
    having: expression,
  });
  return rows.map(row => row.group).sort();
}

describe("the memory source's having", () => {
  // Ids held as their exact text, as the client reads an int64 field.
  const ids: RecordData[] = [
    { group: 'past', id: PAST },
    { group: 'even', id: '9007199254740992' },
  ];
  const max: [AggregationMetric] = [
    metric(AggregationFunction.MAX, 'id', 'max'),
  ];

  it("meets a metric held as a number's exact text exactly", async () => {
    expect(await kept(ids, max, having.eq('max', PAST))).toEqual(['past']);
    expect(await kept(ids, max, having.gt('max', 9007199254740992))).toEqual([
      'past',
    ]);
    expect(await kept(ids, max, having.lt('max', PAST))).toEqual(['even']);
    expect(await kept(ids, max, having.ne('max', PAST))).toEqual(['even']);
    expect(await kept(ids, max, having.between('max', PAST, PAST))).toEqual([
      'past',
    ]);
    expect(await kept(ids, max, having.isIn('max', [1, PAST]))).toEqual([
      'past',
    ]);
  });

  it('meets a text metric with an operand a double cannot tell from 0 as 0, as the service does', async () => {
    const zero: RecordData[] = [{ group: 'zero', id: '0' }];
    expect(await kept(zero, max, having.eq('max', '1e-400'))).toEqual(['zero']);
    expect(await kept(zero, max, having.lt('max', '1e-400'))).toEqual([]);
  });

  it('compares a text metric with a number operand, as the service does, where it never matched before', async () => {
    expect(await kept(ids, max, having.gte('max', 5))).toEqual([
      'even',
      'past',
    ]);
    expect(await kept(ids, max, having.isNull('max'))).toEqual([]);
  });

  it("meets a computed metric (expression or AVG), a double, with the operand's double", async () => {
    const amounts: RecordData[] = [
      { group: 'both', amount: 0.1 },
      { group: 'both', amount: 0.2 },
      { group: 'big', amount: 9007199254740992 },
    ];
    const exprSum: [AggregationMetric] = [
      {
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: { type: AggregationExpressionType.FIELD, field: 'amount' },
          right: { type: AggregationExpressionType.CONSTANT, value: 0 },
        },
        alias: 'total',
      },
    ];
    // 0.1 + 0.2 in doubles is 0.30000000000000004, which the longer text rounds to.
    expect(
      await kept(amounts, exprSum, having.eq('total', '0.300000000000000044')),
    ).toEqual(['both']);
    // 2^53 + 1 is the double 2^53.
    expect(await kept(amounts, exprSum, having.eq('total', PAST))).toEqual([
      'big',
    ]);
    expect(
      await kept(amounts, exprSum, having.between('total', 0.3, PAST)),
    ).toEqual(['big', 'both']);
    expect(await kept(amounts, exprSum, having.gt('total', 1))).toEqual([
      'big',
    ]);
  });

  it("computes a plain field's SUM in exact decimals and reads exact number text (#9136)", async () => {
    const records: RecordData[] = [
      { group: 'dec', amount: 0.1 },
      { group: 'dec', amount: 0.2 },
      { group: 'text', amount: '9007199254740992' },
      { group: 'text', amount: '1' },
      { group: 'num', amount: 9007199254740992 },
      { group: 'num', amount: 1 },
      { group: 'even', amount: 9007199254740992 },
      { group: 'empty', amount: 'not-a-number' },
    ];
    const sum: [AggregationMetric] = [
      metric(AggregationFunction.SUM, 'amount', 'total'),
    ];
    const { rows } = await memoryRecords(records).aggregate({
      groupBy: [
        { type: AggregationGroupType.TERMS, field: 'group', alias: 'group' },
      ],
      metrics: [
        ...sum,
        metric(AggregationFunction.AVG, 'amount', 'avg'),
        {
          type: AggregationMetricType.DERIVED,
          alias: 'doubled',
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.MULTIPLY,
            left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
            right: { type: DerivedExpressionType.CONSTANT, value: 2 },
          },
        },
      ],
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });
    const byGroup = Object.fromEntries(rows.map(row => [row.group, row]));
    expect(byGroup.dec.total).toBe(0.3);
    expect(byGroup.text.total).toBe(PAST);
    expect(byGroup.num.total).toBe(PAST);
    expect(byGroup.even.total).toBe(9007199254740992);
    expect(byGroup.empty.total).toBeNull();
    // Plain-field AVG is exact in decimals (34 digits) and answered as the nearest double;
    // derived metrics stay doubles and read exact-text inputs/metrics.
    expect(byGroup.dec.avg).toBe(0.15);
    expect(byGroup.text.avg).toBe(Number(PAST) / 2);
    expect(byGroup.text.doubled).toBe(Number(PAST) * 2);
    // Exact sort orders 9007199254740993 ahead of 9007199254740992 ahead of 0.3.
    expect(rows.map(row => row.group)).toEqual([
      'num',
      'text',
      'even',
      'dec',
      'empty',
    ]);

    // Having compares plain-field AVG in exact 34-digit decimals: 1/3 != double 1/3,
    // and (0.1 + 0.2) / 2 === 0.15 exactly.
    const avgMetric: [AggregationMetric] = [
      metric(AggregationFunction.AVG, 'amount', 'avg'),
    ];
    expect(await kept(records, avgMetric, having.eq('avg', '0.15'))).toEqual([
      'dec',
    ]);
    expect(
      await kept(
        [
          { group: 'third', amount: 1 },
          { group: 'third', amount: 0 },
          { group: 'third', amount: 0 },
        ],
        avgMetric,
        having.eq('avg', 1 / 3),
      ),
    ).toEqual([]);
    expect(
      await kept(
        [
          { group: 'third', amount: 1 },
          { group: 'third', amount: 0 },
          { group: 'third', amount: 0 },
        ],
        avgMetric,
        having.gt('avg', 1 / 3),
      ),
    ).toEqual(['third']);

    // Having compares plain-field SUM exactly: 0.3 != 0.300000000000000044,
    // and 2^53 != 2^53 + 1.
    expect(await kept(records, sum, having.eq('total', '0.3'))).toEqual([
      'dec',
    ]);
    expect(
      await kept(records, sum, having.eq('total', '0.300000000000000044')),
    ).toEqual([]);
    expect(await kept(records, sum, having.eq('total', PAST))).toEqual([
      'num',
      'text',
    ]);
    expect(
      await kept(records, sum, having.gt('total', 9007199254740992)),
    ).toEqual(['num', 'text']);
  });

  it("orders a field's MIN and MAX numerically for exact number texts (#9136)", async () => {
    const records: RecordData[] = [
      { group: 'digits', amount: '9' },
      { group: 'digits', amount: '10' },
      { group: 'digits', amount: '2' },
      { group: 'big', amount: '9007199254740992' },
      { group: 'big', amount: PAST },
      { group: 'mixed', amount: 10 },
      { group: 'mixed', amount: '9' },
      { group: 'iso', amount: '2026-09-01T00:00:00Z' },
      { group: 'iso', amount: '2026-09-10T00:00:00Z' },
    ];
    const minMax: [AggregationMetric, AggregationMetric] = [
      metric(AggregationFunction.MIN, 'amount', 'min'),
      metric(AggregationFunction.MAX, 'amount', 'max'),
    ];
    const { rows } = await memoryRecords(records).aggregate({
      groupBy: [
        { type: AggregationGroupType.TERMS, field: 'group', alias: 'group' },
      ],
      metrics: minMax,
    });
    const byGroup = Object.fromEntries(rows.map(row => [row.group, row]));
    expect(byGroup.digits).toEqual({ group: 'digits', min: '2', max: '10' });
    expect(byGroup.big).toEqual({
      group: 'big',
      min: '9007199254740992',
      max: PAST,
    });
    expect(byGroup.mixed).toEqual({ group: 'mixed', min: '9', max: 10 });
    expect(byGroup.iso).toEqual({
      group: 'iso',
      min: '2026-09-01T00:00:00Z',
      max: '2026-09-10T00:00:00Z',
    });

    // Having over MAX('9', '10') sees '10', not '9'.
    expect(await kept(records, minMax, having.eq('max', 10))).toEqual([
      'digits',
      'mixed',
    ]);
    expect(await kept(records, minMax, having.eq('max', PAST))).toEqual([
      'big',
    ]);
  });
});
