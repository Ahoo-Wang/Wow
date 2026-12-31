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

/** A dataset entry's path is sent on the service's own address, or not at all. */

import { readFileSync } from 'node:fs';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { DatasetClient } from '../src/index.js';
import { jsonResponse, stubFetch, testFetcher } from './fixtures/fetchStub.js';

afterEach(() => vi.unstubAllGlobals());

const REFUSED = [
  'https://elsewhere.example/wow/dataset/shop/orders/query',
  'HTTP:/elsewhere.example/q',
  '//elsewhere.example/q',
  '/\\elsewhere.example/q',
  '/\t/elsewhere.example/q',
  '\n//elsewhere.example/q',
  ' //elsewhere.example/q',
  'wow/dataset/shop/orders/query',
  '?q=1',
];

describe.each(REFUSED)('a dataset entry at %j', path => {
  it('is refused, and nothing is sent: fromEntry and open', async () => {
    const { requests } = stubFetch(() => jsonResponse({}));
    const datasets = new DatasetClient({ fetcher: testFetcher() });
    const entry = {
      name: 'shop.orders',
      context: 'shop',
      dataset: 'orders',
      path,
    };
    expect(() => datasets.fromEntry(entry)).toThrow(TypeError);
    await expect(datasets.open(entry)).rejects.toThrow(TypeError);
    expect(requests).toEqual([]);
  });
});

it.each([
  ['a service’s own', '/wow/dataset/shop/orders/query'],
  [
    'one a dataset gateway rewrites under its prefix',
    '/api/datasets/ordering/wow/dataset/shop/orders/query',
  ],
])('sends to the path a Wow server lists: %s', async (_whose, path) => {
  const { requests } = stubFetch(() =>
    jsonResponse({ total: 0, list: [], nextCursor: null }),
  );
  const client = new DatasetClient({ fetcher: testFetcher() }).fromEntry({
    path,
  });
  expect(client.path).toBe(path);
  await client.describe().catch(() => undefined);
  expect(requests).toHaveLength(1);
  expect(new URL(requests[0].url, 'https://own.example').pathname).toBe(path);
});

it('keeps a path of the service as it is, a gateway’s prefix included', () => {
  const datasets = new DatasetClient({ fetcher: testFetcher() });
  for (const path of ['/wow/dataset/a/b/query', '/gw/up-1/a//b'])
    expect(datasets.fromEntry({ path }).path).toBe(path);
});

it('matches the shared cross-language same-origin paths fixture', async () => {
  const table = JSON.parse(
    readFileSync(
      new URL(
        '../../../edge/client/src/test/resources/same-origin-paths.json',
        import.meta.url,
      ),
      'utf8',
    ),
  ) as {
    readonly cases: readonly {
      readonly what: string;
      readonly value: string;
      readonly allowed: boolean;
    }[];
  };
  expect(table.cases.length).toBeGreaterThan(0);
  const { requests } = stubFetch(() => jsonResponse({}));
  const datasets = new DatasetClient({ fetcher: testFetcher() });
  for (const row of table.cases) {
    const entry = {
      name: 'shop.orders',
      context: 'shop',
      dataset: 'orders',
      path: row.value,
    };
    if (row.allowed) {
      expect(datasets.fromEntry(entry).path, row.what).toBe(row.value);
    } else {
      expect(() => datasets.fromEntry(entry), row.what).toThrow(TypeError);
      await expect(datasets.open(entry), row.what).rejects.toThrow(TypeError);
    }
  }
  expect(requests).toEqual([]);
});
