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
import { filter } from '../src/dsl.js';
import { SnapshotQueryClient } from '../src/index.js';
import {
  readAll,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';

/**
 * A streamed list is complete once it has read its limit (#7500), as the
 * Kotlin client's is (`HttpQueryApi.Streamed.read`, which stops at the row
 * that reaches the limit): what follows that row, an end event, a cut-off, a
 * lost connection or rows past the limit, changes nothing. The client failed
 * such a stream with `wow.peer.unavailable` when it was cut before its end
 * event, so a host retried or reported a list it had in full.
 */

const PRODUCT = { context: 'eshop-catalog', name: 'product' };
const query = { filter: filter.matchAll() };

afterEach(() => vi.unstubAllGlobals());

function row(id: string): string {
  return `id:${id}\nevent:row\ndata:{"id":"${id}"}\n\n`;
}

/** A stream the test feeds and fails by hand, once the client has read what it sent. */
function controlled() {
  let feed!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      feed = controller;
    },
  });
  return {
    response: new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }),
    send: (text: string) => feed.enqueue(new TextEncoder().encode(text)),
    fail: (error: Error) => feed.error(error),
  };
}

/** The ids of the rows a stream of `limit` reads, from the one answer `answer`. */
async function read(
  answer: () => Response,
  limit: number,
  resume?: false,
): Promise<string[]> {
  const { requests } = stubFetch(answer);
  const stream = await new SnapshotQueryClient(PRODUCT, {
    fetcher: testFetcher(),
  }).stream({ ...query, limit }, resume === undefined ? undefined : { resume });
  const rows: unknown[] = await readAll(stream);
  expect(requests, 'requests').toHaveLength(1);
  return rows.map(r => (r as { id: string }).id);
}

describe('a streamed list that has read its limit', () => {
  it('is complete when it is cut off before its end event, resumable or not', async () => {
    for (const resume of [undefined, false] as const)
      expect(
        await read(() => sseResponse(row('p1') + row('p2')), 2, resume),
        String(resume),
      ).toEqual(['p1', 'p2']);
  });

  it('is complete when its connection is lost after the row that reaches it', async () => {
    for (const resume of [undefined, false] as const) {
      const body = controlled();
      const { requests } = stubFetch(() => body.response);
      const reader = (
        await new SnapshotQueryClient(PRODUCT, {
          fetcher: testFetcher(),
        }).stream(
          { ...query, limit: 2 },
          resume === undefined ? undefined : { resume },
        )
      ).getReader();
      body.send(row('p1') + row('p2'));
      expect((await reader.read()).value).toEqual({ id: 'p1' });
      expect((await reader.read()).value).toEqual({ id: 'p2' });
      const next = reader.read();
      body.fail(new TypeError('network error'));
      expect(await next, String(resume)).toEqual({
        done: true,
        value: undefined,
      });
      expect(requests).toHaveLength(1);
    }
  });

  it('reads no row past its limit', async () => {
    expect(
      await read(
        () =>
          sseResponse(
            row('p1') +
              row('p2') +
              row('p3') +
              'event:end\ndata:{"reason":"complete","resumable":false}\n\n',
          ),
        2,
      ),
    ).toEqual(['p1', 'p2']);
  });
});
