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
 * The Manifest a CommandClient reads when it is given none: one read for
 * every send waiting on it, each send's wait its own (#5485, #5538).
 */

import { Fetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  fetchManifest,
  mayHaveCommitted,
  requestIdOf,
  StateClient,
  WowProblemError,
} from '../src/index.js';
import { MANIFEST_TIMEOUT_MS } from '../src/manifest.js';
import { ServiceRoutes } from '../src/routes.js';
import { commandResultOf, problemOf, problemResponse } from '../src/testing.js';
import {
  BASE_URL,
  hangUntilAborted,
  jsonResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { TEST_MANIFEST } from './fixtures/manifest';

const REF = { type: { context: 'c', name: 'a' }, tenantId: 't', id: '2' };

const client = () => ({ fetcher: testFetcher() });

/** What a send rejected with, and what it explains. */
type Failure = Error & { readonly cause?: unknown };

/** That `failure` is an abort of the call's own for `reason`, of a command that was never sent. */
function expectOwnAbort(failure: unknown, reason: unknown) {
  expect(failure).not.toBe(reason);
  expect(failure).toBeInstanceOf(Error);
  expect((failure as Failure).name).toBe('AbortError');
  expect((failure as Failure).cause).toBe(reason);
  expect(mayHaveCommitted(failure)).toBe(false);
}

afterEach(() => vi.unstubAllGlobals());

describe("the service's Manifest a CommandClient reads", () => {
  it('rejects each send of a failed shared Manifest read with an error of its own, carrying its own request id', async () => {
    let answer!: (response: Response) => void;
    const { requests } = stubFetch(
      () => new Promise<Response>(resolve => (answer = resolve)),
    );
    const commands = new CommandClient(client());
    const sends = [
      commands.wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'write-a',
      }),
      commands.wait({
        command: 'c.a.X',
        aggregateId: '2',
        requestId: 'write-b',
      }),
    ].map(sending => sending.catch((error: unknown) => error));
    await vi.waitFor(() => expect(requests).toHaveLength(1));
    answer(
      problemResponse(problemOf(503, 'wow.storage.unavailable'), {
        headers: { 'Retry-After': '2' },
      }),
    );
    const [first, second] = (await Promise.all(sends)) as WowProblemError[];
    expect(first).not.toBe(second);
    expect([first, second].map(requestIdOf)).toEqual(['write-a', 'write-b']);
    for (const failure of [first, second]) {
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({
        status: 503,
        code: 'wow.storage.unavailable',
        retry: 'same-request',
        retryAfterMs: 2000,
      });
      // The read's own error, the same for both, explains each.
      expect(failure.cause).toBe(first.cause);
      expect(failure.cause).toBeInstanceOf(WowProblemError);
    }
    expect(requests).toHaveLength(1);
  });

  it('rejects each send of a Manifest read no server answered with an error of its own that names the read', async () => {
    const down = new TypeError('Failed to fetch');
    stubFetch(() => Promise.reject(down));
    const commands = new CommandClient(client());
    const failures = (await Promise.all(
      ['write-a', 'write-b'].map(requestId =>
        commands
          .wait({ command: 'c.a.X', aggregateId: '1', requestId })
          .catch((error: unknown) => error),
      ),
    )) as Failure[];
    expect(failures[0]).not.toBe(failures[1]);
    expect(failures.map(requestIdOf)).toEqual(['write-a', 'write-b']);
    for (const failure of failures) {
      expect(failure.message).toBe(
        "The service's Manifest (GET /wow/manifest) could not be read: Failed to fetch",
      );
      // As the fetcher rejects a request no server answered: its name, the network's error as its cause.
      expect(failure.name).toBe('ExchangeError');
      expect(failure.cause).toBe(down);
    }
  });

  it("rejects each send of a Manifest read that timed out under the timeout's name", async () => {
    vi.useFakeTimers();
    try {
      stubFetch(() => new Promise<Response>(() => undefined));
      const commands = new CommandClient({
        fetcher: new Fetcher({ baseURL: BASE_URL, timeout: 1000 }),
      });
      const failures = ['write-a', 'write-b'].map(requestId =>
        commands
          .wait({ command: 'c.a.X', aggregateId: '1', requestId })
          .catch((error: unknown) => error as Failure),
      );
      await vi.advanceTimersByTimeAsync(1000);
      const [first, second] = (await Promise.all(failures)) as Failure[];
      expect(first).not.toBe(second);
      expect([first, second].map(requestIdOf)).toEqual(['write-a', 'write-b']);
      for (const failure of [first!, second!]) {
        // As a command whose own request timed out: an exchange that failed, the timeout its cause.
        expect(failure.name).toBe('ExchangeError');
        expect((failure.cause as Error).name).toBe('FetchTimeoutError');
        expect(failure.message).toBe(
          "The service's Manifest (GET /wow/manifest) could not be read: Request timeout of 1000ms exceeded for GET http://localhost:8080/wow/manifest",
        );
      }
      // Matches a non-command request whose fetcher timed out.
      const readTimedOut = new StateClient(
        { context: 'c', name: 'a' },
        { fetcher: new Fetcher({ baseURL: BASE_URL, timeout: 1000 }) },
      )
        .get('1')
        .catch((error: unknown) => error as Failure);
      await vi.advanceTimersByTimeAsync(1000);
      const readFailure = (await readTimedOut) as Failure;
      expect([readFailure.name, (readFailure.cause as Error).name]).toEqual([
        first!.name,
        (first!.cause as Error).name,
      ]);

      // A command whose fetcher times out before the response head becomes
      // wow.command.unknown, with the same sanitized exchange/timeout cause (#8437).
      const own = new CommandClient(
        { fetcher: new Fetcher({ baseURL: BASE_URL, timeout: 1000 }) },
        { manifest: TEST_MANIFEST },
      )
        .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'cmd-timeout' })
        .catch((error: unknown) => error as Failure);
      await vi.advanceTimersByTimeAsync(1000);
      const timedOut = (await own) as WowProblemError;
      expect(timedOut).toBeInstanceOf(WowProblemError);
      expect(timedOut).toMatchObject({
        code: 'wow.command.unknown',
        retry: 'same-request',
      });
      expect(requestIdOf(timedOut)).toBe('cmd-timeout');
      const cause = timedOut.cause as Failure;
      expect([cause.name, (cause.cause as Error).name]).toEqual([
        first!.name,
        (first!.cause as Error).name,
      ]);
    } finally {
      vi.useRealTimers();
    }
  });

  it('ends a send waiting for the shared Manifest once its signal aborts, while the others wait on and send', async () => {
    let answer!: (response: Response) => void;
    const { requests } = stubFetch(request =>
      request.url.endsWith('/wow/manifest')
        ? new Promise<Response>(resolve => (answer = resolve))
        : jsonResponse(commandResultOf(REF)),
    );
    const commands = new CommandClient(client());
    const cancellation = new AbortController();
    const abandoned = commands.wait({
      command: 'c.a.X',
      aggregateId: '1',
      requestId: 'cancelled',
      signal: cancellation.signal,
    });
    const continuing = commands.wait({ command: 'c.a.X', aggregateId: '2' });
    await vi.waitFor(() => expect(requests).toHaveLength(1));
    const reason = new DOMException('Left the page', 'AbortError');
    cancellation.abort(reason);
    // Settled with the Manifest still unanswered.
    const failure = await abandoned.catch((error: unknown) => error);
    expectOwnAbort(failure, reason);
    expect(requestIdOf(failure)).toBe('cancelled');
    answer(jsonResponse(TEST_MANIFEST));
    await expect(continuing).resolves.toMatchObject({ status: 'succeeded' });
    expect(requests.map(r => r.url)).toEqual([
      `${BASE_URL}/wow/manifest`,
      `${BASE_URL}/c/a/2/x`,
    ]);
  });

  it('sends nothing for a send whose signal aborted before it began, not even the Manifest read', async () => {
    const { requests } = stubFetch(() => jsonResponse(TEST_MANIFEST));
    const reason = new DOMException('Left the page', 'AbortError');
    const failure = await new CommandClient(client())
      .wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'never-sent',
        signal: AbortSignal.abort(reason),
      })
      .catch((error: unknown) => error);
    expectOwnAbort(failure, reason);
    expect(requestIdOf(failure)).toBe('never-sent');
    expect(requests).toEqual([]);
  });

  it('bounds a stalled shared Manifest read, resets the shared promise on timeout, and lets the next call succeed (#8437)', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      let manifestCalls = 0;
      const { requests } = stubFetch(request => {
        if (request.url.endsWith('/wow/manifest')) {
          manifestCalls++;
          // First read hangs forever (even if fetch ignores abort); second succeeds.
          return manifestCalls === 1
            ? new Promise<Response>(() => undefined)
            : jsonResponse(TEST_MANIFEST);
        }
        return jsonResponse(commandResultOf(REF));
      });
      const commands = new CommandClient(client());
      const stalled = commands
        .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'stalled-1' })
        .catch((error: unknown) => error);
      await vi.advanceTimersByTimeAsync(MANIFEST_TIMEOUT_MS);
      const failure = (await stalled) as Failure;
      expect(failure).toBeInstanceOf(Error);
      expect(failure).not.toBeInstanceOf(WowProblemError);
      expect(failure.message).toContain(
        `No answer within ${MANIFEST_TIMEOUT_MS} ms`,
      );
      expect(requestIdOf(failure)).toBe('stalled-1');
      expect(requests[0].signal?.aborted).toBe(true);
      expect(vi.getTimerCount()).toBe(0);

      // The shared promise was reset: the next command fetches a fresh Manifest and succeeds.
      await expect(
        commands.wait({ command: 'c.a.X', aggregateId: '2' }),
      ).resolves.toMatchObject({ status: 'succeeded' });
      expect(requests.map(r => r.url)).toEqual([
        `${BASE_URL}/wow/manifest`,
        `${BASE_URL}/wow/manifest`,
        `${BASE_URL}/c/a/2/x`,
      ]);
    } finally {
      vi.useRealTimers();
    }
  });

  it('aborts and resets the shared Manifest read when the sole caller aborts its signal, without wedging later callers (#8437)', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      let manifestCalls = 0;
      let started!: () => void;
      const firstStarted = new Promise<void>(resolve => (started = resolve));
      const { requests } = stubFetch(request => {
        if (request.url.endsWith('/wow/manifest')) {
          manifestCalls++;
          if (manifestCalls === 1) {
            started();
            return hangUntilAborted(request);
          }
          return jsonResponse(TEST_MANIFEST);
        }
        return jsonResponse(commandResultOf(REF));
      });
      const commands = new CommandClient(client());
      const controller = new AbortController();
      const reason = new DOMException('Cancelled', 'AbortError');
      const first = commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'sole-abort',
          signal: controller.signal,
        })
        .catch((error: unknown) => error);
      await firstStarted;
      expect(requests).toHaveLength(1);
      controller.abort(reason);
      const failure = await first;
      expectOwnAbort(failure, reason);
      expect(requestIdOf(failure)).toBe('sole-abort');
      expect(requests[0].signal?.aborted).toBe(true);
      expect(vi.getTimerCount()).toBe(0);

      // Subsequent call starts a new Manifest read and succeeds.
      await expect(
        commands.wait({ command: 'c.a.X', aggregateId: '2' }),
      ).resolves.toMatchObject({ status: 'succeeded' });
      expect(manifestCalls).toBe(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it("bounds the Manifest read inside a command's AnswerBound without misreporting unsent commands as unknown (#8437)", async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      let manifestCalls = 0;
      const { requests } = stubFetch(request => {
        if (request.url.endsWith('/wow/manifest')) {
          manifestCalls++;
          return manifestCalls === 1
            ? hangUntilAborted(request)
            : jsonResponse(TEST_MANIFEST);
        }
        return jsonResponse(commandResultOf(REF));
      });
      const commands = new CommandClient(client());
      // Command timeout 1_000 ms -> AnswerBound is 6_000 ms (< MANIFEST_TIMEOUT_MS 30_000 ms).
      const pending = commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          timeout: 1_000,
          requestId: 'short-bound',
        })
        .catch((error: unknown) => error);
      await vi.advanceTimersByTimeAsync(6_000);
      const failure = (await pending) as Error;
      expect(failure).toBeInstanceOf(Error);
      expect(failure).not.toBeInstanceOf(WowProblemError);
      expect(failure.message).toContain(
        "The service's Manifest (GET /wow/manifest) could not be read within 6000 ms.",
      );
      expect(requestIdOf(failure)).toBe('short-bound');
      expect(requests).toHaveLength(1);
      expect(requests[0].signal?.aborted).toBe(true);
      expect(vi.getTimerCount()).toBe(0);

      // Next command recovers cleanly on a fresh Manifest read.
      await expect(
        commands.wait({ command: 'c.a.X', aggregateId: '2' }),
      ).resolves.toMatchObject({ status: 'succeeded' });
      expect(manifestCalls).toBe(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('bounds a stalled Manifest read for ServiceRoutes and direct fetchManifest (#8437)', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      let manifestCalls = 0;
      const routeManifest = {
        format: 1,
        contexts: [
          {
            name: 'shop',
            routes: [
              {
                name: 'summary',
                route: { method: 'GET', path: '/shop/summary' },
              },
            ],
          },
        ],
      };
      const { requests } = stubFetch(request => {
        if (request.url.endsWith('/wow/manifest')) {
          manifestCalls++;
          return manifestCalls === 1
            ? new Promise<Response>(() => undefined)
            : jsonResponse(routeManifest);
        }
        return jsonResponse({ ok: true });
      });

      const routes = new ServiceRoutes(client());
      const first = routes
        .call('shop', 'summary', {}, { requestId: 'route-stalled' })
        .catch((error: unknown) => error);
      await vi.advanceTimersByTimeAsync(MANIFEST_TIMEOUT_MS);
      const routeFailure = (await first) as Error;
      expect(routeFailure).toBeInstanceOf(Error);
      expect(routeFailure.message).toContain(
        `No answer within ${MANIFEST_TIMEOUT_MS} ms`,
      );
      expect(requestIdOf(routeFailure)).toBe('route-stalled');
      expect(vi.getTimerCount()).toBe(0);

      await expect(routes.call('shop', 'summary')).resolves.toEqual({
        ok: true,
      });
      expect(manifestCalls).toBe(2);
      expect(requests).toHaveLength(3);

      // Direct fetchManifest also respects MANIFEST_TIMEOUT_MS and pre-aborted signals.
      const reason = new DOMException('Already aborted', 'AbortError');
      await expect(
        fetchManifest(client(), { signal: AbortSignal.abort(reason) }),
      ).rejects.toBe(reason);

      const { requests: directRequests } = stubFetch(
        () => new Promise<Response>(() => undefined),
      );
      const direct = fetchManifest(client()).catch((error: unknown) => error);
      await vi.advanceTimersByTimeAsync(MANIFEST_TIMEOUT_MS);
      const directError = (await direct) as Error;
      expect(directError).toBeInstanceOf(Error);
      expect(directError.message).toContain(`${MANIFEST_TIMEOUT_MS} ms`);
      expect(directRequests[0].signal?.aborted).toBe(true);
      expect(vi.getTimerCount()).toBe(0);

      // Direct fetchManifest with a caller signal aborts when the caller aborts.
      const controller = new AbortController();
      let signalStarted!: () => void;
      const directSignalStarted = new Promise<void>(
        resolve => (signalStarted = resolve),
      );
      stubFetch(request => {
        signalStarted();
        return hangUntilAborted(request);
      });
      const withSignal = fetchManifest(client(), {
        signal: controller.signal,
      }).catch((error: unknown) => error);
      await directSignalStarted;
      controller.abort(new Error('caller cancelled'));
      const cancelled = (await withSignal) as Error;
      expect(cancelled.message).toContain('caller cancelled');
      expect(vi.getTimerCount()).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });
});
