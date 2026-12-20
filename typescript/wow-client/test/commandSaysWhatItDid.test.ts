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

/** A command call says what the command did: failed, refused before sending, or answered. */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandResultStatus,
  isCommandFailedError,
  isWowProblemError,
  type RoutingManifest,
} from '../src/index.js';
import { commandResultOf } from '../src/testing.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub.js';
import { problemResponse } from './fixtures/clients.js';

afterEach(() => vi.unstubAllGlobals());

const MANIFEST: RoutingManifest = {
  format: 1,
  contexts: [
    {
      name: 'shop',
      aggregates: [
        {
          name: 'order',
          commands: [
            {
              name: 'CreateOrder',
              routes: [{ method: 'POST', path: '/shop/order/create' }],
            },
          ],
        },
      ],
    },
  ],
};

const FAILED = commandResultOf(
  { type: { context: 'shop', name: 'order' }, id: 'order-1', tenantId: 't1' },
  {
    requestId: 'req-failed-1',
    commandId: 'cmd-1',
    status: CommandResultStatus.FAILED,
    error: { code: 'shop.order.boom', message: 'Downstream unavailable' },
  },
);

describe('#9882 a failed command rejects as the flag says, on the shape the service sends', () => {
  const commands = () => {
    stubFetch(() =>
      problemResponse(500, 'wow.command.failed', { result: FAILED }),
    );
    return new CommandClient(
      { fetcher: testFetcher() },
      { manifest: MANIFEST },
    );
  };

  it('rejects with CommandFailedError when throwOnFailed is true', async () => {
    const error = await commands()
      .wait({
        command: 'shop.order.CreateOrder',
        body: {},
        throwOnFailed: true,
      })
      .catch((e: unknown) => e);
    expect(isCommandFailedError(error)).toBe(true);
    if (!isCommandFailedError(error)) return;
    expect(error.code).toBe('shop.order.boom');
    expect(error.requestId).toBe('req-failed-1');
    expect(error.problem?.status).toBe(500);
  });

  it('rejects with a WowProblemError carrying the result otherwise', async () => {
    const error = await commands()
      .wait({ command: 'shop.order.CreateOrder', body: {} })
      .catch((e: unknown) => e);
    expect(isCommandFailedError(error)).toBe(false);
    expect(isWowProblemError(error)).toBe(true);
    if (!isWowProblemError(error)) return;
    expect(error.result?.status).toBe(CommandResultStatus.FAILED);
  });
});

describe('#9883 a header a request cannot carry is refused before anything is sent', () => {
  it.each([
    ['a space beyond Latin-1', { space: '华东' }],
    ['a request id with a line break', { requestId: 'id\n1' }],
    ['a header with a NUL', { headers: { 'X-Trace': 'a\u0000b' } }],
    ['a header named with a space', { headers: { 'X Trace': 'a' } }],
  ])('refuses %s, and sends nothing', async (_n, extra) => {
    const fetch = vi.fn(async () => new Response(null, { status: 500 }));
    stubFetch(fetch);
    const commands = new CommandClient(
      { fetcher: testFetcher() },
      { manifest: MANIFEST },
    );
    const error = await commands
      .wait({ command: 'shop.order.CreateOrder', body: {}, ...extra })
      .catch((e: unknown) => e);
    expect(error).toBeInstanceOf(TypeError);
    expect(String((error as Error).message)).toContain('nothing was sent');
    expect(fetch).not.toHaveBeenCalled();
  });
});
