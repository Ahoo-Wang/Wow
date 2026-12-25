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
import {
  CommandClient,
  EventQueryClient,
  readProblem,
  SnapshotQueryClient,
  StateClient,
  WowProblemError,
} from '../src/index.js';
import {
  jsonResponse,
  readAll,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { result } from './fixtures/clients';
import { TEST_MANIFEST } from './fixtures/manifest';

const PRODUCT = { context: 'eshop-catalog', name: 'product' };
const client = () => ({ fetcher: testFetcher() });

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('client edges', () => {
  it('goes through the default fetcher and passes the signal', async () => {
    const { requests } = stubFetch(() => jsonResponse(result()));
    const controller = new AbortController();
    await new CommandClient({}, { manifest: TEST_MANIFEST }).wait({
      command: 'c.a.X',
      signal: controller.signal,
    });
    expect(requests[0].url).toBe('/c/a/x');
    expect(requests[0].signal).toBeDefined();
  });

  it('rethrows a failure no server answered on reads, and maps one on a command to wow.command.unknown (#8437)', async () => {
    stubFetch(() => {
      throw new TypeError('network');
    });
    const readError = await new StateClient(PRODUCT, client())
      .get('p1')
      .catch((e: unknown) => e);
    expect(readError).not.toBeInstanceOf(WowProblemError);
    expect(readError).toBeInstanceOf(Error);

    const commandError = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    })
      .wait({ command: 'c.a.X' })
      .catch((e: unknown) => e);
    expect(commandError).toBeInstanceOf(WowProblemError);
    expect(commandError).toMatchObject({
      code: 'wow.command.unknown',
      retry: 'same-request',
    });
  });

  it('keeps a problem without a type, or with a type of its own', async () => {
    expect(
      await readProblem(
        new Response(JSON.stringify({ status: 500 }), {
          status: 500,
          statusText: 'Error',
        }),
      ),
    ).toEqual({ type: 'about:blank', title: 'Error', status: 500 });
    expect(
      await readProblem(
        new Response(
          JSON.stringify({ type: 'https://x', title: 'X', status: 400 }),
          { status: 400 },
        ),
      ),
    ).toEqual({ type: 'https://x', title: 'X', status: 400 });
  });

  it('answers a 304 without an ETag with the version held', async () => {
    stubFetch(() => new Response(null, { status: 304 }));
    expect(
      await new SnapshotQueryClient(PRODUCT, client()).describe('v9'),
    ).toEqual({ notModified: true, version: 'v9' });
    expect(await new SnapshotQueryClient(PRODUCT, client()).describe()).toEqual(
      { notModified: true, version: '' },
    );
    expect(
      await new StateClient(PRODUCT, client()).read('p1', {
        ifNoneMatch: '4-0123456789abcdef',
      }),
    ).toEqual({ notModified: true, version: 4, etag: '4-0123456789abcdef' });
  });

  it('reads a data field with or without a space after the colon alike', async () => {
    // The writer's spelling: Spring Framework 7.0 wrote `data:{…}`, 7.1 writes `data: {…}`.
    for (const colon of ['data:', 'data: ']) {
      const body =
        `event:row\n${colon}{"a":1}\n\nevent:row\n${colon}{"a":2}\n\n` +
        `event:end\n${colon}{"reason":"complete","resumable":false}\n\n`;
      stubFetch(() => sseResponse(body));
      const stream = await new EventQueryClient(PRODUCT, client()).stream({
        filter: filter.eq('aggregateId', 'p1'),
      });
      expect(await readAll(stream)).toEqual([{ a: 1 }, { a: 2 }]);
    }
  });

  it('reads row events and skips unnamed or unknown events', async () => {
    stubFetch(() =>
      sseResponse(
        'data:{"ignored":0}\n\nevent:row\ndata:{"a":1}\n\nevent:other\ndata:{"b":2}\n\n' +
          'event:end\ndata:{"reason":"complete","resumable":false}\n\n',
      ),
    );
    const stream = await new EventQueryClient(PRODUCT, client()).stream({
      filter: filter.eq('aggregateId', 'p1'),
    });
    expect(await readAll(stream)).toEqual([{ a: 1 }]);
  });
});
