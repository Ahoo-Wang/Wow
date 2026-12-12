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

import { Fetcher, type FetchRequestInit } from '@ahoo-wang/fetcher';
import { setWowClientOptions } from '@ahoo-wang/wow-client';
import { describe, expect, it, vi } from 'vitest';
import { WowDatasetWordings, WowViewStore } from '../src/index.js';

describe('WowViewStore and WowDatasetWordings timeout option', () => {
  it('applies default timeout to requests while preserving fetcher-scoped client defaults', async () => {
    const seen: Array<{ url: string; request?: FetchRequestInit }> = [];
    const fetcher = new Fetcher({ baseURL: 'http://localhost' });
    setWowClientOptions(fetcher, { basePath: '/gw' });
    vi.spyOn(fetcher, 'fetch').mockImplementation(async (url, request) => {
      seen.push({ url, request });
      return new Response(JSON.stringify({ items: [], nextCursor: null }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });

    try {
      const store = new WowViewStore({ fetcher, timeout: 4500 });
      await store.get('missing-id').catch(() => undefined);
      expect(seen[0]?.url).toContain('/gw/');
      expect(seen[0]?.request?.timeout).toBe(4500);

      const wordings = new WowDatasetWordings({ fetcher, timeout: 3200 });
      await wordings.list().catch(() => undefined);
      expect(seen[1]?.request?.timeout).toBe(3200);
    } finally {
      setWowClientOptions(fetcher, undefined);
    }
  });

  it('rejects invalid timeout values with RangeError', () => {
    const fetcher = new Fetcher({ baseURL: 'http://localhost' });
    expect(() => new WowViewStore({ fetcher, timeout: 0 })).toThrow(RangeError);
    expect(() => new WowViewStore({ fetcher, timeout: -100 })).toThrow(
      RangeError,
    );
    expect(() => new WowViewStore({ fetcher, timeout: Number.NaN })).toThrow(
      RangeError,
    );
    expect(
      () =>
        new WowDatasetWordings({ fetcher, timeout: Number.POSITIVE_INFINITY }),
    ).toThrow(RangeError);
  });
});
