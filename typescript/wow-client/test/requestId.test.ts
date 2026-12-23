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
 * The request id the client generates: a UUIDv7 (RFC 9562), so that the ids
 * a service indexes arrive in the order they were made; and the one a failed
 * call answers to who sends it again, the id it was sent with.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandFailedError,
  CommandRejectedError,
  FrameworkErrorCodes,
  newRequestId,
  requestIdOf,
  WowHeaders,
  WowProblemError,
} from '../src/index.js';
import { client, problemResponse, result } from './fixtures/clients';
import { stubFetch } from './fixtures/fetchStub';
import { TEST_MANIFEST } from './fixtures/manifest';
import { ServiceRoutes } from '../src/routes.js';

/** The 128 bits of a UUID, from its text. */
function bitsOf(id: string): bigint {
  return BigInt(`0x${id.replace(/-/g, '')}`);
}

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe('newRequestId', () => {
  it('is a UUIDv7: version 7, variant 10', () => {
    for (let index = 0; index < 1_000; index++) {
      const bits = bitsOf(newRequestId());
      expect((bits >> 76n) & 0xfn).toBe(7n);
      expect((bits >> 62n) & 0x3n).toBe(0b10n);
    }
  });

  it('starts with the Unix milliseconds it was made in, big-endian', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    for (const time of [0, 1, 1_762_920_000_123, 2 ** 48 - 1]) {
      vi.setSystemTime(time);
      expect(bitsOf(newRequestId()) >> 80n).toBe(BigInt(time));
    }
    vi.setSystemTime(1_762_920_000_123);
    expect(newRequestId().slice(0, 13)).toBe('019a7638-6a7b');
  });

  it('sorts by the millisecond it was made in, as text and as bits', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const ids = [
      255, 256, 65_535, 65_536, 1_762_920_000_000, 1_762_920_000_001,
    ].map(time => {
      vi.setSystemTime(time);
      return newRequestId();
    });
    expect([...ids].sort()).toEqual(ids);
    expect(ids.map(bitsOf)).toEqual(
      ids.map(bitsOf).sort((left, right) => (left < right ? -1 : 1)),
    );
  });

  it('makes no id twice over a large sample, within the same millisecond too', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(1_762_920_000_000);
    const ids = new Set(Array.from({ length: 100_000 }, () => newRequestId()));
    expect(ids.size).toBe(100_000);
  });

  it('keeps its shape without crypto.getRandomValues', () => {
    vi.stubGlobal('crypto', undefined);
    const bits = bitsOf(newRequestId());
    expect((bits >> 76n) & 0xfn).toBe(7n);
    expect((bits >> 62n) & 0x3n).toBe(0b10n);
  });
});

describe('the request id of a failed call', () => {
  const PARKED = FrameworkErrorCodes.SUBSCRIPTION_PARKED;
  const ROUTES = {
    format: 1,
    contexts: [
      {
        name: 'shop',
        routes: [
          {
            name: 'checkout',
            route: { method: 'POST', path: '/shop/checkout' },
          },
        ],
      },
    ],
  };
  /** The result a wait past a saga ends with: that of a command the saga derived, with a request id of its own. */
  const derived = (status: 'failed' | 'rejected') => ({
    ...result(status),
    commandId: 'c2',
    correlationId: 'c1',
    requestId: 'of-the-saga',
    hop: { stage: 'handled', subscription: 'wow.snapshot' },
    error: { code: PARKED, message: 'parked' },
  });
  const commands = () =>
    new CommandClient(client(), { manifest: TEST_MANIFEST });
  const COMMAND = { command: 'c.a.X', aggregateId: '1' };

  it.each<
    [
      string,
      'failed' | 'rejected',
      (requestId?: string) => Promise<unknown>,
      new (...args: never[]) => Error,
    ]
  >([
    [
      'a problem',
      'failed',
      requestId => commands().wait({ ...COMMAND, requestId }),
      WowProblemError,
    ],
    [
      'a rejection',
      'rejected',
      requestId => commands().wait({ ...COMMAND, requestId }),
      CommandRejectedError,
    ],
    [
      'a failure asked for as one',
      'failed',
      requestId =>
        commands().wait({ ...COMMAND, requestId, throwOnFailed: true }),
      CommandFailedError,
    ],
    [
      'a stream that is refused',
      'rejected',
      requestId => commands().stream({ ...COMMAND, requestId }),
      WowProblemError,
    ],
    [
      'a route that passes the problem of its command on',
      'failed',
      requestId =>
        new ServiceRoutes(client(), { manifest: ROUTES }).call(
          'shop',
          'checkout',
          {},
          { requestId },
        ),
      WowProblemError,
    ],
  ])(
    'is the one it was sent with, not the one a derived command’s result names: %s',
    async (_how, status, call, kind) => {
      const { requests } = stubFetch(() =>
        problemResponse(500, PARKED, { result: derived(status) }),
      );

      for (const given of ['mine', undefined]) {
        const failure = await call(given).catch((error: unknown) => error);

        const sent = requests[requests.length - 1].headers.get(
          WowHeaders.REQUEST_ID,
        );
        if (given !== undefined) expect(sent).toBe(given);
        expect(failure).toBeInstanceOf(kind);
        expect(requestIdOf(failure)).toBe(sent);
        expect((failure as WowProblemError).requestId).toBe(sent);
        expect((failure as WowProblemError).result?.requestId).toBe(
          'of-the-saga',
        );
      }
    },
  );

  it('is the result’s for an error made by hand, of no call the client sent', () => {
    const problem = new WowProblemError({
      status: 500,
      code: PARKED,
      result: derived('failed'),
    } as never);
    expect(requestIdOf(problem)).toBe('of-the-saga');
    for (const made of [
      new CommandRejectedError(derived('rejected') as never),
      new CommandFailedError(derived('failed') as never),
    ])
      expect(made.requestId).toBe('of-the-saga');
  });
});
