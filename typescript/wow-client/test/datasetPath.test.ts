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

/** A dataset entry's paths are sent on the service's own address, or not at all. */

import { afterEach, describe, expect, it, vi } from 'vitest';
import { DatasetActionsClient, DatasetClient } from '../src/index.js';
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
  it('is refused, and nothing is sent: fromEntry, open, and the row actions', async () => {
    const { requests } = stubFetch(() => jsonResponse({}));
    const fetcher = testFetcher();
    const datasets = new DatasetClient({ fetcher });
    const entry = {
      name: 'shop.orders',
      context: 'shop',
      dataset: 'orders',
      path,
      actionsPath: path,
    };
    expect(() => datasets.fromEntry(entry)).toThrow(TypeError);
    await expect(datasets.open(entry)).rejects.toThrow(TypeError);
    const actions = new DatasetActionsClient({ fetcher });
    await expect((async () => actions.list(entry))()).rejects.toThrow(
      TypeError,
    );
    await expect((async () => actions.list(path))()).rejects.toThrow(TypeError);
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
  const actions = path.replace(/query$/, 'actions');
  await new DatasetActionsClient({ fetcher: testFetcher() })
    .list(actions)
    .catch(() => undefined);
  expect(new URL(requests[1].url, 'https://own.example').pathname).toBe(
    actions,
  );
});

it('keeps a path of the service as it is, a gateway’s prefix included', () => {
  const datasets = new DatasetClient({ fetcher: testFetcher() });
  for (const path of ['/wow/dataset/a/b/query', '/gw/up 1/a//b?x=//y'])
    expect(datasets.fromEntry({ path }).path).toBe(path);
});
