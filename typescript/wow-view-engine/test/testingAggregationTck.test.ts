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
 * The aggregation cases of Wow's query TCK, answered by the in-memory source:
 * `SnapshotAggregationCases` in
 * `query/query-tck/src/main/kotlin/me/ahoo/wow/query/tck/SnapshotAggregationCases.kt`.
 * Each copied case keeps its Kotlin `@Test` name and runs against the TCK's
 * own fixtures (`SnapshotQueryFixtures.orders()` etc.); cases where
 * `memorySource` diverges are listed in `NOT_COPIED` with their reason. The
 * last test holds the names against `SnapshotAggregationCases.kt` so any case
 * added, renamed or removed in Kotlin turns this suite red.
 */

import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import {
  AGGREGATION_LIMITS,
  AggregationDateUnit,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  DeletionState,
  FilterOperator,
  SortDirection,
  type AggregationGroup,
  type AggregationMetric,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../src/index.js';
import {
  DIVIDE,
  MULTIPLY,
  any,
  ask,
  avg,
  binary,
  condition,
  constant,
  count,
  distinct,
  eq,
  f,
  field,
  gte,
  histogram,
  isIn,
  max,
  memoryRecords,
  min,
  sum,
  terms,
} from './fixtures/wowTck.js';

const SNAPSHOT_AGGREGATION_CASES = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../../query/query-tck/src/main/kotlin/me/ahoo/wow/query/tck/SnapshotAggregationCases.kt',
);

/** 2026-01-05T00:00:00Z, a Monday — `QueryBackendSpec.T0`. */
const T0 = Date.parse('2026-01-05T00:00:00Z');
const DAY = 86_400_000;
const OVER = 1.0e308;
const TINY = 1.0e-200;

/**
 * `SnapshotQueryFixtures` runs at the backend layer (before the HTTP default
 * `DELETION: ACTIVE` scope), so `MatchAllFilter` there sees deleted records
 * too. Passing `DELETION: ALL` asks `memorySource` the same question.
 */
const ALL: FilterExpression = f({
  op: FilterOperator.DELETION,
  state: DeletionState.ALL,
});

const ACTIVE: FilterExpression = f({
  op: FilterOperator.DELETION,
  state: DeletionState.ACTIVE,
});

function tckSnapshot(
  aggregateId: string,
  state: RecordData,
  extra: RecordData = {},
): RecordData {
  return {
    aggregateId,
    deleted: false,
    version: 1,
    lastEventTime: T0,
    ...extra,
    state,
  };
}

/** `SnapshotQueryFixtures.orders()`. */
function orders(): RecordData[] {
  return [
    tckSnapshot('o1', {
      name: 'Alpha',
      status: 'PAID',
      amount: 10.5,
      quantity: 1,
      createdAt: T0,
      keywords: ['a', 'b'],
      lines: [
        { sku: 'A', price: 5.0, quantity: 1 },
        { sku: 'B', price: 5.5, quantity: 2 },
      ],
    }),
    tckSnapshot(
      'o2',
      {
        name: 'Beta',
        status: 'PAID',
        amount: 20,
        quantity: 2,
        createdAt: T0 + DAY,
        keywords: ['b'],
        lines: [{ sku: 'A', price: 20, quantity: 1 }],
      },
      { version: 2, lastEventTime: T0 + DAY },
    ),
    tckSnapshot(
      'o3',
      {
        name: 'Gamma',
        status: 'NEW',
        amount: 30,
        quantity: 2,
        createdAt: T0 + 2 * DAY,
        keywords: [],
        lines: [],
      },
      { version: 3, lastEventTime: T0 + 2 * DAY },
    ),
    tckSnapshot(
      'o4',
      {
        name: 'Delta',
        status: 'NEW',
        amount: 40,
        quantity: 3,
        createdAt: T0 + 3 * DAY,
        lines: [{ sku: 'C', price: 40, quantity: 4 }],
      },
      { deleted: true, version: 4, lastEventTime: T0 + 3 * DAY },
    ),
    tckSnapshot(
      'o5',
      {
        name: 'Epsilon',
        status: 'CANCELLED',
        amount: 50,
        quantity: 3,
        createdAt: T0 + 4 * DAY,
        lines: [{ sku: 'B', price: 10, quantity: 5 }],
      },
      { version: 5, lastEventTime: T0 + 4 * DAY },
    ),
  ];
}

function keywordOrders(): RecordData[] {
  return [
    ...orders(),
    tckSnapshot('o6', {
      name: 'Zeta',
      status: 'NEW',
      amount: 1,
      quantity: 1,
      createdAt: T0,
      keywords: ['c', 'a', 'c'],
      lines: [],
    }),
  ];
}

function tenthAndFifth(): RecordData[] {
  return [
    tckSnapshot('tenth', { amount: 0.1 }),
    tckSnapshot('fifth', { amount: 0.2 }),
  ];
}

async function listIds(
  documents: RecordData[],
  filter: FilterExpression,
  sort: { field: string; direction: SortDirection }[] = [],
): Promise<string[]> {
  const { list } = await memoryRecords(documents).paged({
    filter,
    sort,
    pagination: { index: 1, size: 100 },
  });
  return list.map(({ aggregateId }) => String(aggregateId));
}

/**
 * Cases of `SnapshotAggregationCases` not copied yet, by factual reason.
 */
const NOT_COPIED: Record<string, string[]> = {
  'mingo DESC sort compares an array holding null by null instead of its greatest element.':
    [
      'an array holding a null sorts first ascending, or the sort is refused where storage cannot',
    ],
  'memorySource computes plain decimal field averages in doubles (0.15000000000000002 instead of 0.15, #10459).':
    [
      "a plain decimal field's sum, average, least and greatest are in its decimals, or doubles where listed",
    ],
};

describe('the aggregation TCK (SnapshotAggregationCases)', () => {
  it('aggregation summarizes every record with count, sum, avg, min and max', async () => {
    const [row] = await ask(
      {
        filter: ACTIVE,
        metrics: [
          count('count'),
          sum('state.amount', 'total'),
          avg('state.amount', 'average'),
          min('state.amount', 'minimum'),
          max('state.amount', 'maximum'),
        ],
      },
      orders(),
    );
    expect(row).toEqual({
      count: 4,
      total: 110.5,
      average: 27.625,
      minimum: 10.5,
      maximum: 50,
    });
  });

  it('aggregation returns one empty summary row', async () => {
    const [row] = await ask(
      {
        filter: f({ op: FilterOperator.AGGREGATE_ID, value: 'none' }),
        metrics: [count('count'), sum('state.amount', 'total')],
      },
      orders(),
    );
    expect(row).toEqual({ count: 0, total: null });
  });

  it('aggregation groups by terms in group order', async () => {
    const rows = await ask(
      {
        filter: ALL,
        groupBy: [terms('state.status', 'status')],
        metrics: [count('count'), sum('state.amount', 'total')],
      },
      orders(),
    );
    expect(rows.map(row => row.status)).toEqual(['CANCELLED', 'NEW', 'PAID']);
    expect(rows.map(row => row.count)).toEqual([1, 2, 2]);
    expect(rows.map(row => row.total)).toEqual([50, 70, 30.5]);
  });

  it('aggregation groups numbers by value, whatever their JSON form', async () => {
    const rows = await ask(
      {
        filter: ALL,
        groupBy: [terms('state.quantity', 'quantity')],
        metrics: [count('count')],
        sort: [{ field: 'quantity', direction: SortDirection.ASC }],
      },
      [
        tckSnapshot('q1', { quantity: 1 }),
        tckSnapshot('q2', { quantity: 1.0 }),
        tckSnapshot('q3', { quantity: 2 }),
      ],
    );
    expect(rows).toEqual([
      { quantity: 1, count: 2 },
      { quantity: 2, count: 1 },
    ]);
  });

  it('aggregation groups a string array by each of its values, or refuses it where storage cannot', async () => {
    const rows = await ask(
      {
        filter: ALL,
        groupBy: [terms('state.keywords', 'keyword')],
        metrics: [count('count'), sum('state.amount', 'total')],
      },
      keywordOrders(),
    );
    const byKey = Object.fromEntries(
      rows.map(row => [
        String(row.keyword),
        { count: row.count, total: row.total },
      ]),
    );
    expect(byKey).toEqual({
      a: { count: 2, total: 11.5 },
      b: { count: 2, total: 30.5 },
      c: { count: 1, total: 1 },
      null: { count: 3, total: 120 },
    });
  });

  it('a string array sorts by its least value ascending, or refuses the sort where storage cannot', async () => {
    const ids = await listIds(
      keywordOrders(),
      f({
        op: FilterOperator.AND,
        operands: [
          ALL,
          f({ op: FilterOperator.AGGREGATE_IDS, values: ['o1', 'o2', 'o6'] }),
        ],
      }),
      [
        { field: 'state.keywords', direction: SortDirection.ASC },
        { field: 'aggregateId', direction: SortDirection.ASC },
      ],
    );
    expect(ids).toEqual(['o1', 'o6', 'o2']);
  });

  it('aggregation sorts groups by a metric and takes the top N', async () => {
    const rows = await ask(
      {
        filter: ALL,
        groupBy: [terms('state.status', 'status')],
        metrics: [sum('state.amount', 'total')],
        sort: [{ field: 'total', direction: SortDirection.DESC }],
        limit: 2,
      },
      orders(),
    );
    expect(rows.map(row => row.status)).toEqual(['NEW', 'CANCELLED']);
  });

  it('groups ordered by a metric of values of several kinds come in the order a list gives them', async () => {
    const values: [string, unknown, boolean][] = [
      ['m1', 'text', true],
      ['m2', 42, true],
      ['m3', 7, true],
      ['m4', true, true],
      ['m5', undefined, false],
      ['m6', null, true],
    ];
    const docs = values.map(([id, value, present], index) =>
      tckSnapshot(id, {
        name: id,
        createdAt: T0 + index * DAY,
        ...(present ? { probeMixed: value } : {}),
      }),
    );
    const idsFilter = f({
      op: FilterOperator.AND,
      operands: [
        ALL,
        f({
          op: FilterOperator.AGGREGATE_IDS,
          values: values.map(([id]) => id),
        }),
      ],
    });
    const listed = (direction: SortDirection) =>
      listIds(docs, idsFilter, [
        { field: 'state.probeMixed', direction },
        { field: 'aggregateId', direction: SortDirection.ASC },
      ]);
    expect(await listed(SortDirection.ASC)).toEqual([
      'm5',
      'm6',
      'm3',
      'm2',
      'm1',
      'm4',
    ]);
    expect(await listed(SortDirection.DESC)).toEqual([
      'm4',
      'm1',
      'm2',
      'm3',
      'm5',
      'm6',
    ]);

    const metrics: AggregationMetric[] = [
      any('state.probeMixed', 'value'),
      {
        type: AggregationMetricType.FIRST,
        field: 'state.probeMixed',
        alias: 'value',
        orderBy: 'state.createdAt',
      },
      {
        type: AggregationMetricType.LAST,
        field: 'state.probeMixed',
        alias: 'value',
        orderBy: 'state.createdAt',
      },
    ];
    const groups: AggregationGroup[] = [
      terms('state.name', 'group'),
      {
        type: AggregationGroupType.DATE_HISTOGRAM,
        field: 'state.createdAt',
        unit: AggregationDateUnit.DAY,
        alias: 'group',
        dense: true,
      },
    ];
    for (const direction of [SortDirection.ASC, SortDirection.DESC]) {
      const want = await listed(direction);
      for (const group of groups) {
        for (const metric of metrics) {
          for (const limit of [values.length, 3]) {
            const rows = await ask(
              {
                filter: idsFilter,
                groupBy: [group],
                metrics: [metric],
                sort: [
                  { field: 'value', direction },
                  { field: 'group', direction: SortDirection.ASC },
                ],
                limit,
              },
              docs,
            );
            const got = rows.map(row =>
              typeof row.group === 'string'
                ? row.group
                : values[((row.group as number) - T0) / DAY][0],
            );
            expect(got).toEqual(want.slice(0, limit));
          }
        }
      }
    }
  });

  it('aggregation without a sort refuses more groups than its limit, and returns every group within it', async () => {
    const docs = orders();
    const byStatus = (limit: number) => ({
      filter: ALL,
      groupBy: [terms('state.status', 'status')],
      metrics: [count('count')],
      limit,
    });
    await expect(ask(byStatus(2), docs)).rejects.toMatchObject({
      code: 'wow.query.too-many-groups',
      violations: [
        {
          path: 'limit',
          code: 'too-many-groups',
          message: expect.stringContaining('[2]'),
        },
      ],
    });
    expect((await ask(byStatus(3), docs)).map(row => row.status)).toEqual([
      'CANCELLED',
      'NEW',
      'PAID',
    ]);

    const least = 1000;
    const defaultLimit = AGGREGATION_LIMITS.DEFAULT_LIMIT;
    const many = Array.from({ length: defaultLimit + 1 }, (_, offset) => {
      const amount = least + offset;
      return tckSnapshot(`g${amount}`, { name: `n${amount}`, amount });
    });
    const sorted = (by: string, limit?: number, from = least) => ({
      filter: f({
        op: FilterOperator.AND,
        operands: [ALL, gte('state.amount', from)],
      }),
      groupBy: [terms('state.name', 'name')],
      metrics: [count('count'), sum('state.amount', 'total')],
      sort: [{ field: by, direction: SortDirection.DESC }],
      ...(limit === undefined ? {} : { limit }),
    });
    for (const by of ['name', 'count', 'total']) {
      await expect(ask(sorted(by), many)).rejects.toMatchObject({
        code: 'wow.query.too-many-groups',
        violations: [
          {
            path: 'limit',
            code: 'too-many-groups',
            message: expect.stringContaining(`[${defaultLimit}]`),
          },
        ],
      });
      expect(await ask(sorted(by, undefined, least + 1), many)).toHaveLength(
        defaultLimit,
      );
      expect(await ask(sorted(by, defaultLimit), many)).toHaveLength(
        defaultLimit,
      );
    }
  });

  it('aggregation HAVING keeps the matching groups', async () => {
    const rows = await ask(
      {
        filter: ALL,
        groupBy: [terms('state.status', 'status')],
        metrics: [count('count')],
        having: condition('count', ComparisonOperator.GTE, 2),
      },
      orders(),
    );
    expect(rows.map(row => row.status)).toEqual(['NEW', 'PAID']);
  });

  it('aggregation HAVING that matches no group returns no row', async () => {
    const byStatus = {
      filter: ALL,
      groupBy: [terms('state.status', 'status')],
      metrics: [count('count')],
      having: condition('count', ComparisonOperator.GTE, 10),
    };
    expect(await ask(byStatus, orders())).toEqual([]);
    expect(
      await ask(
        {
          ...byStatus,
          filter: f({ op: FilterOperator.AGGREGATE_ID, value: 'none' }),
        },
        orders(),
      ),
    ).toEqual([]);
  });

  it('aggregation metric filters count a subset of each group', async () => {
    const [row] = await ask(
      {
        filter: ALL,
        metrics: [
          count('all'),
          count('paid', eq('state.status', 'PAID')),
          sum('state.amount', 'paidTotal', isIn('state.status', ['PAID'])),
        ],
      },
      orders(),
    );
    expect(row).toEqual({ all: 5, paid: 2, paidTotal: 30.5 });
  });

  it('aggregation expands elements and sums each element group', async () => {
    const rows = await ask(
      {
        filter: ALL,
        elements: [{ path: 'state.lines' }],
        groupBy: [terms('sku', 'sku')],
        metrics: [count('lines'), sum('quantity', 'quantity')],
      },
      orders(),
    );
    expect(rows.map(row => row.sku)).toEqual(['A', 'B', 'C']);
    expect(rows.map(row => row.lines)).toEqual([2, 2, 1]);
    expect(rows.map(row => row.quantity)).toEqual([2, 7, 4]);
  });

  it('aggregation groups the elements by a field of their root record', async () => {
    const rows = await ask(
      {
        filter: ALL,
        elements: [{ path: 'state.lines' }],
        groupBy: [
          {
            ...terms('state.status', 'status'),
            scope: AggregationGroupScope.ROOT,
          } as AggregationGroup,
        ],
        metrics: [count('lines')],
      },
      orders(),
    );
    expect(rows).toEqual([
      { status: 'CANCELLED', lines: 1 },
      { status: 'NEW', lines: 1 },
      { status: 'PAID', lines: 3 },
    ]);
  });

  it('a histogram and an expression group put the records without a value in the null group', async () => {
    const docs = [
      tckSnapshot('h1', { amount: 12, quantity: 2 }),
      tckSnapshot('h2', { amount: null, quantity: 1 }),
      tckSnapshot('h3', { quantity: 1 }),
      tckSnapshot('h4', { amount: 4, quantity: 0 }),
    ];
    const perUnit = binary(
      DIVIDE,
      field('state.amount'),
      field('state.quantity'),
    );
    const grouped = (group: AggregationGroup) =>
      ask(
        {
          filter: ALL,
          groupBy: [group],
          metrics: [count('count')],
          sort: [{ field: 'key', direction: SortDirection.ASC }],
        },
        docs,
      );
    expect(await grouped(histogram('state.amount', 10, 'key'))).toEqual([
      { key: null, count: 2 },
      { key: 0, count: 1 },
      { key: 10, count: 1 },
    ]);
    expect(
      await grouped({
        type: AggregationGroupType.HISTOGRAM,
        alias: 'key',
        interval: 5,
        expression: perUnit,
      }),
    ).toEqual([
      { key: null, count: 3 },
      { key: 5, count: 1 },
    ]);
    expect(
      await grouped({
        type: AggregationGroupType.TERMS,
        alias: 'key',
        expression: perUnit,
      } as AggregationGroup),
    ).toEqual([
      { key: null, count: 3 },
      { key: 6, count: 1 },
    ]);
  });

  it('aggregation counts distinct values', async () => {
    const [row] = await ask(
      {
        filter: ALL,
        metrics: [distinct('state.status', 'statuses')],
      },
      orders(),
    );
    expect(row).toEqual({ statuses: 3 });
  });

  it('aggregation FIRST and LAST pick among the records that hold a value', async () => {
    const docs = [
      tckSnapshot('e1', { name: null, status: 'PAID', createdAt: T0 }),
      tckSnapshot('e2', { name: 'Beta', status: 'PAID', createdAt: T0 + DAY }),
      tckSnapshot('e3', { status: 'PAID', createdAt: T0 + 2 * DAY }),
      tckSnapshot('e4', { name: null, status: 'NEW', createdAt: T0 }),
      tckSnapshot('e5', { status: 'NEW', createdAt: T0 + DAY }),
    ];
    const rows = await ask(
      {
        filter: ALL,
        groupBy: [terms('state.status', 'status')],
        metrics: [
          {
            type: AggregationMetricType.FIRST,
            field: 'state.name',
            alias: 'first',
            orderBy: 'state.createdAt',
          },
          {
            type: AggregationMetricType.LAST,
            field: 'state.name',
            alias: 'last',
            orderBy: 'state.createdAt',
          },
        ],
        sort: [{ field: 'status', direction: SortDirection.ASC }],
      },
      docs,
    );
    expect(rows).toEqual([
      { status: 'NEW', first: null, last: null },
      { status: 'PAID', first: 'Beta', last: 'Beta' },
    ]);
  });

  it('aggregation groups an epoch field by day', async () => {
    const rows = await ask(
      {
        filter: f({
          op: FilterOperator.AND,
          operands: [ALL, gte('state.createdAt', T0 + DAY)],
        }),
        groupBy: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'state.createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
        ],
        metrics: [count('count')],
      },
      orders(),
    );
    expect(rows.map(row => row.day)).toEqual([
      T0 + DAY,
      T0 + 2 * DAY,
      T0 + 3 * DAY,
      T0 + 4 * DAY,
    ]);
  });

  it('a computed comparison over a decimal field', async () => {
    const docs = [
      ...tenthAndFifth(),
      tckSnapshot('threeTenths', { amount: 0.3 }),
    ];
    const tripled = binary(MULTIPLY, field('state.amount'), constant(3.0));
    const tenths = binary(DIVIDE, field('state.amount'), constant(0.1));
    expect(
      (
        await listIds(
          docs,
          f({
            op: FilterOperator.AND,
            operands: [
              ALL,
              f({
                op: FilterOperator.EXPRESSION,
                expression: tripled,
                comparison: ComparisonOperator.GT,
                value: 0.3,
              }),
            ],
          }),
        )
      ).sort(),
    ).toEqual(['fifth', 'tenth', 'threeTenths']);
    expect(
      (
        await listIds(
          docs,
          f({
            op: FilterOperator.AND,
            operands: [
              ALL,
              f({
                op: FilterOperator.EXPRESSION,
                expression: tenths,
                comparison: ComparisonOperator.LT,
                value: 3.0,
              }),
            ],
          }),
        )
      ).sort(),
    ).toEqual(['fifth', 'tenth', 'threeTenths']);
  });

  it('a sum and an average over an expression are doubles on every backend', async () => {
    const tripled = binary(MULTIPLY, field('state.amount'), constant(3.0));
    const [row] = await ask(
      {
        filter: ALL,
        metrics: [sum(tripled, 'sum'), avg(tripled, 'avg')],
      },
      tenthAndFifth(),
    );
    expect(row).toEqual({
      sum: 0.9000000000000001,
      avg: 0.45000000000000007,
    });
  });

  it('a computed value beyond a double is no value and an underflow 0, or the query is refused where listed', async () => {
    const docs = [
      tckSnapshot('tenth', { amount: 0.1 }),
      tckSnapshot('two', { amount: 2 }),
    ];
    const beyond = binary(MULTIPLY, field('state.amount'), constant(OVER));
    const under = binary(
      MULTIPLY,
      binary(MULTIPLY, field('state.amount'), constant(TINY)),
      constant(TINY),
    );
    expect(
      await listIds(
        docs,
        f({
          op: FilterOperator.AND,
          operands: [
            ALL,
            f({
              op: FilterOperator.EXPRESSION,
              expression: beyond,
              comparison: ComparisonOperator.GT,
              value: 0,
            }),
          ],
        }),
      ),
    ).toEqual(['tenth']);
    expect(
      (
        await listIds(
          docs,
          f({
            op: FilterOperator.AND,
            operands: [
              ALL,
              f({
                op: FilterOperator.EXPRESSION,
                expression: under,
                comparison: ComparisonOperator.EQ,
                value: 0,
              }),
            ],
          }),
        )
      ).sort(),
    ).toEqual(['tenth', 'two']);
    const [row] = await ask(
      { filter: ALL, metrics: [sum(beyond, 'sum')] },
      docs,
    );
    expect(row).toEqual({ sum: 1.0000000000000001e307 });
    const [derivedRow] = await ask(
      {
        filter: ALL,
        metrics: [
          sum(field('state.amount'), 'total'),
          {
            type: 'derived',
            alias: 'same',
            expression: {
              type: 'binary',
              operator: MULTIPLY,
              left: { type: 'metric-ref', metric: 'total' },
              right: { type: 'constant', value: 1 },
            },
          },
          {
            type: 'derived',
            alias: 'overflow',
            expression: {
              type: 'binary',
              operator: MULTIPLY,
              left: { type: 'metric-ref', metric: 'total' },
              right: { type: 'constant', value: OVER },
            },
          },
        ],
      },
      docs,
    );
    expect(derivedRow).toEqual({ total: 2.1, same: 2.1, overflow: null });
  });

  it('a subnormal constant is computed, or the query refused where listed', async () => {
    const docs = [
      tckSnapshot('tenth', { amount: 0.1 }),
      tckSnapshot('two', { amount: 2 }),
    ];
    expect(
      (
        await listIds(
          docs,
          f({
            op: FilterOperator.AND,
            operands: [
              ALL,
              f({
                op: FilterOperator.EXPRESSION,
                expression: field('state.amount'),
                comparison: ComparisonOperator.GT,
                value: Number.MIN_VALUE,
              }),
            ],
          }),
        )
      ).sort(),
    ).toEqual(['tenth', 'two']);
  });

  it('copies every case of SnapshotAggregationCases once, or says why not', () => {
    const stated = [
      ...readFileSync(SNAPSHOT_AGGREGATION_CASES, 'utf8').matchAll(
        /@Test\s+fun `([^`]+)`\(/g,
      ),
    ].map(([, name]) => name);
    const copied = [
      ...readFileSync(fileURLToPath(import.meta.url), 'utf8').matchAll(
        /^\s+it\((?:'([^']+)'|"([^"]+)")/gm,
      ),
    ]
      .map(([, single, double]) => single ?? double)
      .filter(
        name =>
          name !==
          'copies every case of SnapshotAggregationCases once, or says why not',
      );
    const all = [...copied, ...Object.values(NOT_COPIED).flat()];
    expect(stated.length).toBeGreaterThanOrEqual(24);
    expect(new Set(all).size).toBe(all.length);
    expect(all.sort()).toEqual(stated.sort());
  });
});
