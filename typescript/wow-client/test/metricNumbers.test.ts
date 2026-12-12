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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type AggregateType,
  DatasetClient,
  SnapshotQueryClient,
} from '../src/index.js';
import {
  aggregation,
  type AggregationQuery,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub.js';

// A plain field's MIN, MAX and SUM are answered exactly by the server
// (`reference/query-language.md`), so a metric over a field the client reads
// exactly is read exactly too (#9021): past 2^53 it is the field's digits,
// never a double's other value.

const KEY = '9007199254740993';

/** A type whose `state.id` is int64, as the generator marks it; `state.count` is not. */
const ORDER: AggregateType = {
  context: 'shop',
  name: 'order',
  textNumbers: { state: { id: true } },
};

/** A dataset whose `member` is an integer column; `score` is not. */
const MEMBERS = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  fields: [
    { path: 'member', types: [QueryValueTypes.INTEGER] },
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

/** The one row an aggregation reads where the service answers `values` by alias, unquoted. */
async function answered(
  read: (
    query: AggregationQuery<string, string>,
  ) => Promise<{ readonly rows: readonly Record<string, unknown>[] }>,
  query: AggregationQuery<string, string>,
  values: Record<string, string>,
): Promise<Record<string, unknown> | undefined> {
  const body = `{"rows":[{${Object.entries(values)
    .map(([alias, value]) => `"${alias}":${value}`)
    .join(',')}}]}`;
  stubFetch(request =>
    request.method === 'GET' ? json(JSON.stringify(MEMBERS)) : json(body),
  );
  return (await read(query)).rows[0];
}

describe("an aggregation's metric over a field read exactly (#9021)", () => {
  it('reads a snapshot MAX and SUM over an int64 field past 2^53 as their digits', async () => {
    const orders = new SnapshotQueryClient(ORDER, { fetcher: testFetcher() });
    const row = await answered(
      query => orders.aggregate(query),
      aggregation.query({
        metrics: [
          aggregation.max(aggregation.field('state.id'), 'max'),
          aggregation.sum(aggregation.field('state.id'), 'sum'),
        ],
      }),
      { max: KEY, sum: KEY },
    );
    expect(row).toEqual({ max: KEY, sum: KEY });
  });

  it('reads a dataset MAX and SUM over an integer column past 2^53 as their digits', async () => {
    const members = new DatasetClient({ fetcher: testFetcher() }).dataset(
      'shop',
      'members',
    );
    const row = await answered(
      query => members.aggregate(query),
      aggregation.query({
        metrics: [
          aggregation.max(aggregation.field('member'), 'max'),
          aggregation.sum(aggregation.field('member'), 'sum'),
        ],
      }),
      { max: KEY, sum: KEY },
    );
    expect(row).toEqual({ max: KEY, sum: KEY });
  });
});
