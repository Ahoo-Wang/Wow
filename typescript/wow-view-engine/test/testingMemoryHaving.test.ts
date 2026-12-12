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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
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

  it("meets a metric it computed, a double, with the operand's double", async () => {
    const amounts: RecordData[] = [
      { group: 'both', amount: 0.1 },
      { group: 'both', amount: 0.2 },
      { group: 'big', amount: 9007199254740992 },
    ];
    const sum: [AggregationMetric] = [
      metric(AggregationFunction.SUM, 'amount', 'total'),
    ];
    // 0.1 + 0.2 is the double 0.30000000000000004, which the longer text rounds to.
    expect(
      await kept(amounts, sum, having.eq('total', '0.300000000000000044')),
    ).toEqual(['both']);
    // 2^53 + 1 is the double 2^53.
    expect(await kept(amounts, sum, having.eq('total', PAST))).toEqual(['big']);
    expect(
      await kept(amounts, sum, having.between('total', 0.3, PAST)),
    ).toEqual(['big', 'both']);
    expect(await kept(amounts, sum, having.gt('total', 1))).toEqual(['big']);
  });
});
