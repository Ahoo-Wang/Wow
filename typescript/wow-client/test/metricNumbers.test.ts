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

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type AggregateType,
  DatasetClient,
  EventQueryClient,
  FrameworkErrorCodes,
  SnapshotQueryClient,
} from '../src/index.js';
import {
  aggregation,
  type AggregationMetric,
  type AggregationQuery,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import { problemResponse } from './fixtures/clients.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub.js';

// A plain field's MIN, MAX and SUM are answered exactly by the server
// (`reference/query-language.md`), so a metric over a field the client reads
// exactly is read exactly too (#9021): past 2^53 as its digits, never a
// double's other value. Below it a metric stays the `number` it is on
// `main`, whatever the field's own mark: a row's int64 value is text, its
// MAXIMUM a number up to 2^53.

const KEY = '9007199254740993';
const SAFE = '9007199254740991';

/**
 * A type whose `state.id`, each line's `sku` and `OrderPaid`'s `amount` are
 * int64 and `state.price` decimal, as the generator marks them;
 * `state.count` is not marked.
 */
const ORDER: AggregateType = {
  context: 'shop',
  name: 'order',
  textNumbers: {
    state: { id: true, price: true, lines: { '*': { sku: true } } },
    events: { 'shop.order.OrderPaid': { amount: true } },
  },
};

/**
 * A dataset whose `member` is an integer column, read by its alias
 * `memberId` too; `code` may hold an integer or a string; `score` is a
 * decimal.
 */
const MEMBERS = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  fields: [
    {
      path: 'member',
      types: [QueryValueTypes.INTEGER],
      aliases: ['memberId'],
    },
    { path: 'code', types: [QueryValueTypes.INTEGER, QueryValueTypes.STRING] },
    { path: 'score', types: [QueryValueTypes.DECIMAL] },
  ].map(field => ({
    kind: QueryValueKind.SCALAR,
    nullable: true,
    project: true,
    aliases: [],
    ...field,
  })),
  elements: [],
  dynamic: [],
} as unknown as QueryModelDescriptor;

const json = (text: string) =>
  new Response(text, { headers: { 'Content-Type': 'application/json' } });

afterEach(() => vi.unstubAllGlobals());

type Read = (
  query: AggregationQuery<string, string>,
) => Promise<{ readonly rows: readonly Record<string, unknown>[] }>;

const snapshots: Read = query =>
  new SnapshotQueryClient<unknown, string>(ORDER, {
    fetcher: testFetcher(),
  }).aggregate(query);
const events: Read = query =>
  new EventQueryClient(ORDER, { fetcher: testFetcher() }).aggregate(
    query as Parameters<EventQueryClient['aggregate']>[0],
  );
const dataset: Read = query =>
  new DatasetClient({ fetcher: testFetcher() })
    .dataset('shop', 'members')
    .aggregate(query);

/**
 * The one row `read` reads where the service answers each metric's alias
 * with its value in `values`, unquoted as JSON writes a number.
 */
async function answered(
  read: Read,
  metrics: readonly AggregationMetric[],
  values: readonly string[],
  elements?: AggregationQuery<string, string>['elements'],
): Promise<Record<string, unknown> | undefined> {
  const body = `{"rows":[{${metrics
    .map((metric, index) => `"${metric.alias}":${values[index]}`)
    .join(',')}}]}`;
  stubFetch(request =>
    request.method === 'GET' ? json(JSON.stringify(MEMBERS)) : json(body),
  );
  const query = {
    ...(elements ? { elements } : {}),
    metrics: metrics as [AggregationMetric, ...AggregationMetric[]],
  };
  return (await read(query)).rows[0];
}

const field = aggregation.field;

describe("an aggregation's metric over a field read exactly (#9021)", () => {
  it.each([
    ['snapshot', snapshots, 'state.id'],
    ['snapshot, a decimal field', snapshots, 'state.price'],
    ['dataset', dataset, 'member'],
    ['dataset, by an alias', dataset, 'memberId'],
  ] as const)(
    'reads a %s MIN, MAX and SUM past 2^53 as their digits, and safe ones as numbers',
    async (_, read, path) => {
      const metrics = [
        aggregation.min(field(path), 'min'),
        aggregation.max(field(path), 'max'),
        aggregation.sum(field(path), 'sum'),
        aggregation.min(field(path), 'safeMin'),
        aggregation.max(field(path), 'safeMax'),
        aggregation.sum(field(path), 'safeSum'),
      ];
      const row = await answered(read, metrics, [
        `-${KEY}`,
        KEY,
        KEY,
        `-${SAFE}`,
        SAFE,
        '42',
      ]);
      expect(row).toEqual({
        min: `-${KEY}`,
        max: KEY,
        sum: KEY,
        safeMin: -Number(SAFE),
        safeMax: Number(SAFE),
        safeSum: 42,
      });
    },
  );

  it('preserves a 20-digit decimal MIN, MAX and SUM on a field marked exact (#9897)', async () => {
    const decimal = '1234567890123456.7890';
    const row = await answered(
      snapshots,
      [
        aggregation.min(field('state.price'), 'min'),
        aggregation.max(field('state.price'), 'max'),
        aggregation.sum(field('state.price'), 'sum'),
        aggregation.max(field('state.price'), 'short'),
      ],
      [`-${decimal}`, decimal, decimal, '12.5'],
    );
    expect(row).toEqual({
      min: `-${decimal}`,
      max: decimal,
      sum: decimal,
      short: 12.5,
    });
  });

  it('reads a sum of safe integers that passes 2^53 as its digits, and one that stays safe as a number', async () => {
    // The server adds the stored integers: 4503599627370497 and
    // 4503599627370496, each safe, sum to 9007199254740993.
    const row = await answered(
      dataset,
      [
        aggregation.sum(field('member'), 'passes'),
        aggregation.sum(field('member'), 'stays'),
      ],
      [KEY, SAFE],
    );
    expect(row).toEqual({ passes: KEY, stays: Number(SAFE) });
  });

  it("reads a metric under an element against the element, and an event body's against the events that mark it", async () => {
    expect(
      await answered(
        snapshots,
        [aggregation.max(field('sku'), 'sku')],
        [KEY],
        [aggregation.element('state.lines')],
      ),
    ).toEqual({ sku: KEY });
    expect(
      await answered(
        events,
        [aggregation.sum(field('body.amount'), 'amount')],
        [KEY],
        [aggregation.element('events')],
      ),
    ).toEqual({ amount: KEY });
  });

  it('reads every metric that is not a plain MIN, MAX or SUM of a field read exactly as a number, as on main', async () => {
    const metrics = [
      aggregation.avg(field('state.id'), 'avg'),
      aggregation.stddev(field('state.id'), 'stddev'),
      aggregation.variance(field('state.id'), 'variance'),
      aggregation.percentile(field('state.id'), 'p', { percentile: 50 }),
      aggregation.count('count'),
      aggregation.distinctCount(field('state.id'), 'distinct'),
      aggregation.derived(d => d.ref('count'), 'derived'),
      // A computed value, a double on every backend.
      aggregation.max(
        aggregation.add(field('state.id'), aggregation.constant(0)),
        'computed',
      ),
      // A field the client does not read exactly.
      aggregation.max(field('state.count'), 'unmarked'),
    ];
    const row = await answered(
      snapshots,
      metrics,
      metrics.map(() => KEY),
    );
    expect(row).toEqual(
      Object.fromEntries(metrics.map(metric => [metric.alias, Number(KEY)])),
    );
  });

  it('reads a MAX that Elasticsearch answers as a double, in exponent form, as the number it is', async () => {
    const row = await answered(
      snapshots,
      [aggregation.max(field('state.id'), 'max')],
      ['9.007199254740992E15'],
    );
    expect(row).toEqual({ max: 9007199254740992 });
  });

  it('reads a dataset metric over a field that may hold a string as JSON.parse does, as its rows are read', async () => {
    const row = await answered(
      dataset,
      [aggregation.max(field('code'), 'max')],
      [KEY],
    );
    expect(row).toEqual({ max: Number(KEY) });
  });

  // One rule for a number no type says `string` of (#10330): its digits where
  // a `number` does not hold it, else the `number` it is.
  it.each([
    ['MIN', aggregation.min],
    ['MAX', aggregation.max],
    ['SUM', aggregation.sum],
  ] as const)(
    "reads a dataset decimal's %s past a double as its digits, and any other as a number",
    async (_, metric) => {
      const wide = '123456789012345678.9012';
      const row = await answered(
        dataset,
        [metric(field('score'), 'held'), metric(field('score'), 'wide')],
        ['1234.50', wide],
      );
      expect(row).toEqual({ held: 1234.5, wide });
    },
  );

  it("reads a dataset decimal's average, percentile and metric of an expression as numbers", async () => {
    const wide = '123456789012345678.9012';
    const row = await answered(
      dataset,
      [
        aggregation.avg(field('score'), 'avg'),
        aggregation.percentile(field('score'), 'p', { percentile: 50 }),
        aggregation.sum(
          aggregation.add(field('score'), aggregation.constant(1)),
          'computed',
        ),
      ],
      [wide, wide, wide],
    );
    expect(row).toEqual({
      avg: Number(wide),
      p: Number(wide),
      computed: Number(wide),
    });
  });

  it('sends a numeric metric without an expression, as a caller without types may write it, and rejects with the problem the service answers', async () => {
    const { requests } = stubFetch(() =>
      problemResponse(400, FrameworkErrorCodes.QUERY_MALFORMED),
    );
    await expect(
      snapshots({
        metrics: [{ type: 'numeric', function: 'max', alias: 'max' }],
      } as unknown as AggregationQuery<string, string>),
    ).rejects.toMatchObject({
      status: 400,
      code: FrameworkErrorCodes.QUERY_MALFORMED,
    });
    expect(requests).toHaveLength(1);
  });

  it('is what json-values.md and the queries page say a metric is read as', () => {
    const page = (path: string) =>
      readFileSync(
        fileURLToPath(
          new URL(`../../../documentation/docs/${path}`, import.meta.url),
        ),
        'utf8',
      );
    const en =
      "A row's value of a field marked exact is text, while its `min`, `max` or `sum` is a `number` up to ±(2^53 − 1) and its digits past it; a `min`, `max` or `sum` of a dataset's decimal field is a `number`, read through a double past 15 significant digits (see [#9149](https://github.com/Ahoo-Wang/Wow/issues/9149)).";
    const zh =
      '标记为精确的字段，其行中的值是文本，而它的 `min`、`max` 或 `sum` 在 ±(2^53 − 1) 以内是 `number`，超出时为其数字文本；数据集小数字段的 `min`、`max` 或 `sum` 是 `number`，超过 15 位有效数字时经由 double 读取（见 [#9149](https://github.com/Ahoo-Wang/Wow/issues/9149)）。';
    for (const path of ['reference/json-values.md', 'typescript/queries.md']) {
      expect(page(`en/${path}`)).toContain(en);
      expect(page(`zh/${path}`)).toContain(zh);
    }
  });
});
