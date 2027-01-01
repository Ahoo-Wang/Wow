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
 * A command's whole answer is bounded by its wait and a grace, as the Kotlin
 * client's is (#6888), and an answer lost or unreadable after its head is an
 * unknown outcome. Against a real HTTP server on 127.0.0.1, so the abort
 * closes a real connection.
 */

import { Fetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandRejectedError,
  mayHaveCommitted,
  requestIdOf,
  WaitPlan,
  WowProblemError,
  WowRequestError,
} from '../src/index.js';
import { commandResultOf, problemOf, problemResponse } from '../src/testing.js';
import {
  BASE_URL,
  hangUntilAborted,
  jsonResponse,
  type SentRequest,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { serve, within } from './fixtures/httpServer';
import { TEST_MANIFEST } from './fixtures/manifest';

const REF = { type: { context: 'c', name: 'a' }, tenantId: 't', id: '1' };

/** The grace after a command's wait, as the Kotlin client's `RESPONSE_GRACE`. */
const GRACE_MS = 5_000;

/** Slack for a loaded machine, on top of a wait and its grace. */
const SLACK_MS = 1_500;

const WAIT_MS = 100;
const BOUND_MS = WAIT_MS + GRACE_MS + SLACK_MS;

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

/** That `failure` is the unknown outcome of the command sent with `sent`. */
function expectUnknownOutcome(failure: unknown, sent: string | undefined) {
  expect(failure).toBeInstanceOf(WowProblemError);
  expect(failure).toMatchObject({
    code: 'wow.command.unknown',
    retry: 'same-request',
  });
  expect(sent).toBeDefined();
  expect(requestIdOf(failure)).toBe(sent);
}

const settle = (pending: Promise<unknown>) =>
  pending.then(
    () => 'resolved',
    (error: unknown) => error,
  );

const accepted = JSON.stringify(
  commandResultOf(REF, { hop: { stage: 'accepted', context: 'c' } as never }),
);

describe('a refusal whose body is lost, or says nothing', () => {
  const X = { command: 'c.a.X', aggregateId: '1' };

  /** Each way to send a command, until its head is answered. */
  const SENDS: ReadonlyArray<
    [string, (commands: CommandClient, requestId: string) => Promise<unknown>]
  > = [
    ['wait', (commands, requestId) => commands.wait({ ...X, requestId })],
    ['send', (commands, requestId) => commands.send({ ...X, requestId })],
    ['stream', (commands, requestId) => commands.stream({ ...X, requestId })],
  ];

  /** Answers a 422 with `body`: the whole text, or a stream `error` cuts off. */
  const refuseWith = (body: string | { readonly error: unknown }) =>
    stubFetch(
      () =>
        new Response(
          typeof body === 'string'
            ? body
            : new ReadableStream({
                start: controller => controller.error(body.error),
              }),
          { status: 422, statusText: 'Unprocessable Entity' },
        ),
    );

  /** A server whose connection drops in the middle of a 422's body. */
  const dropping = () =>
    serve((_, response) => {
      response.writeHead(422, {
        'Content-Type': 'application/problem+json',
        'Content-Length': '200',
      });
      response.write('{"type":"urn:wow:error:c.a.refused","status":422,', () =>
        response.socket?.destroy(),
      );
    });

  const sentBy = (
    fetcher: Fetcher,
    send: (typeof SENDS)[number][1],
    requestId: string,
  ) =>
    settle(
      send(
        new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }),
        requestId,
      ),
    );

  /** That `failure` is the problem of its status alone, of `requestId`. */
  function expectStatusOnly(failure: unknown, requestId: string) {
    expect(failure).toBeInstanceOf(WowProblemError);
    expect((failure as WowProblemError).problem).toEqual({
      type: 'about:blank',
      title: 'Unprocessable Entity',
      status: 422,
    });
    expect(mayHaveCommitted(failure)).toBe(false);
    expect(requestIdOf(failure)).toBe(requestId);
  }

  it.each(SENDS)(
    'rejects a %s whose connection is lost in the body of its 422 as an unknown outcome, which may have committed, the loss its cause',
    async (name, send) => {
      const { fetcher, received } = await dropping();
      const failure = await sentBy(fetcher, send, `lost-${name}`);
      expectUnknownOutcome(failure, `lost-${name}`);
      expect(received.map(request => request.requestId)).toEqual([
        `lost-${name}`,
      ]);
      expect(mayHaveCommitted(failure)).toBe(true);
      expect((failure as WowProblemError).cause).toBeInstanceOf(Error);
      expect((failure as WowProblemError).problem.detail).toContain(
        'its refusal was lost',
      );
    },
  );

  it.each(SENDS)(
    'rejects a %s so too when its fetcher answers a 422 rather than reject with it',
    async (name, send) => {
      const terminated = new TypeError('terminated');
      refuseWith({ error: terminated });
      const lenient = new Fetcher({
        baseURL: BASE_URL,
        headers: {},
        validateStatus: () => true,
      });
      const failure = await sentBy(lenient, send, `lenient-${name}`);
      expectUnknownOutcome(failure, `lenient-${name}`);
      expect(mayHaveCommitted(failure)).toBe(true);
      expect((failure as WowProblemError).cause).toBe(terminated);
    },
  );

  it.each(SENDS)(
    'takes no error that cut the body of a %s off for a refusal to send it, and keeps its exchange out of the cause',
    async (name, send) => {
      const cut = Object.assign(new WowRequestError('The body was cut off.'), {
        exchange: { request: { headers: { Authorization: 'Bearer secret' } } },
      });
      refuseWith({ error: cut });
      const failure = await sentBy(testFetcher(), send, `cut-${name}`);
      expectUnknownOutcome(failure, `cut-${name}`);
      expect(mayHaveCommitted(failure)).toBe(true);
      const { cause } = failure as WowProblemError;
      expect(cause).not.toBeInstanceOf(WowRequestError);
      expect(cause).toMatchObject({ message: 'The body was cut off.' });
      expect('exchange' in (cause as object)).toBe(false);
      expect('exchange' in (cause as { cause: object }).cause).toBe(false);
    },
  );

  describe.each([
    ['is no JSON', '<html>Bad Gateway</html>'],
    ['is empty', ''],
  ])('when the whole body %s', (_, body) => {
    it.each(SENDS)(
      'rejects a %s with the problem of its status',
      async (name, send) => {
        refuseWith(body);
        const failure = await sentBy(testFetcher(), send, `whole-${name}`);
        expectStatusOnly(failure, `whole-${name}`);
      },
    );
  });

  it.each(SENDS)(
    'rejects a %s whose 422 an interceptor read before with the problem of its status',
    async (name, send) => {
      refuseWith(JSON.stringify(problemOf(422, 'c.a.refused')));
      const fetcher = testFetcher();
      const read: Array<[string, boolean]> = [];
      fetcher.interceptors.response.use({
        name: 'body-reader',
        order: 0,
        async intercept({ requiredResponse: response }) {
          const text = await response.text();
          read.push([text, response.bodyUsed]);
        },
      });
      const failure = await sentBy(fetcher, send, `read-${name}`);
      expect(read).toEqual([[expect.stringContaining('c.a.refused'), true]]);
      expectStatusOnly(failure, `read-${name}`);
    },
  );
});

describe('a command bounded by its wait and a grace', () => {
  it(
    'ends a wait whose answer stops after its head at its wait and a grace, as an unknown outcome, and closes its connection',
    async () => {
      const { fetcher, received } = await serve((_, response) => {
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.write('{"format":1,');
      });
      const settled = await within(
        settle(
          new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).wait({
            command: 'c.a.X',
            aggregateId: '1',
            timeout: WAIT_MS,
          }),
        ),
        BOUND_MS,
      );
      expect(settled).not.toBe('pending');
      expectUnknownOutcome(settled, received[0]?.requestId);
      await vi.waitFor(() => expect(received[0]?.closed).toBe(true));
    },
    BOUND_MS + 3_000,
  );

  it(
    'ends a wait whose node never answers at its wait and a grace, as an unknown outcome',
    async () => {
      const { fetcher, received } = await serve(() => {
        // Takes the request and never answers, as a node gone silent.
      });
      const settled = await within(
        settle(
          new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).wait({
            command: 'c.a.X',
            aggregateId: '1',
            timeout: WAIT_MS,
          }),
        ),
        BOUND_MS,
      );
      expect(settled).not.toBe('pending');
      expectUnknownOutcome(settled, received[0]?.requestId);
    },
    BOUND_MS + 3_000,
  );

  it(
    'ends a command stream answered with one JSON document that stops after its head at its wait and a grace, as an over-long stream ends, and closes its connection (#7894)',
    async () => {
      const { fetcher, received } = await serve((_, response) => {
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.write('{"format":1,');
      });
      const reader = (
        await new CommandClient(
          { fetcher },
          { manifest: TEST_MANIFEST },
        ).stream({
          command: 'c.a.X',
          aggregateId: '1',
          wait: WaitPlan.COMMITTED,
          timeout: WAIT_MS,
        })
      ).getReader();
      const settled = await within(settle(reader.read()), BOUND_MS);
      expect(settled).not.toBe('pending');
      expectUnknownOutcome(settled, received[0]?.requestId);
      expect((settled as WowProblemError).problem.detail).toContain('within');
      await vi.waitFor(() => expect(received[0]?.closed).toBe(true));
    },
    BOUND_MS + 3_000,
  );

  it(
    'ends a command stream that goes silent after a result at its wait and a grace, as an unknown outcome',
    async () => {
      const { fetcher, received } = await serve((_, response) => {
        response.writeHead(200, { 'Content-Type': 'text/event-stream' });
        response.write(`id:0\nevent:accepted\ndata:${accepted}\n\n`);
      });
      const reader = (
        await new CommandClient(
          { fetcher },
          { manifest: TEST_MANIFEST },
        ).stream({
          command: 'c.a.X',
          aggregateId: '1',
          wait: WaitPlan.COMMITTED,
          timeout: WAIT_MS,
        })
      ).getReader();
      await expect(reader.read()).resolves.toMatchObject({
        value: { hop: { stage: 'accepted' } },
      });
      const settled = await within(settle(reader.read()), BOUND_MS);
      expect(settled).not.toBe('pending');
      expectUnknownOutcome(settled, received[0]?.requestId);
    },
    BOUND_MS + 3_000,
  );

  it('bounds a command by the wait its plan states and 5 s more, and one with no plan by the longest default wait, a minute, and 5 s more', async () => {
    const delays: number[] = [];
    const real = globalThis.setTimeout;
    vi.spyOn(globalThis, 'setTimeout').mockImplementation(((
      handler: () => void,
      ms?: number,
    ) => {
      delays.push(ms ?? 0);
      return real(handler, ms);
    }) as typeof setTimeout);
    stubFetch(hangUntilAborted);
    const commands = new CommandClient(
      { fetcher: testFetcher() },
      { manifest: TEST_MANIFEST },
    );
    // Only a bound is that long: the waits of `vi.waitFor` are shorter.
    const bounds = () => delays.filter(ms => ms >= GRACE_MS);
    const patient = new CommandClient(
      { fetcher: testFetcher(), defaultWaitMs: 120_000 },
      { manifest: TEST_MANIFEST },
    );
    const requests = [
      { commands, request: { timeout: 2_000 } },
      { commands, request: { wait: WaitPlan.COMMITTED.within(3_000) } },
      { commands, request: {} },
      // A plan states its own timeout, 10 seconds, as Kotlin's client does.
      { commands, request: { wait: WaitPlan.COMMITTED } },
      // A client told its service waits longer by default: what states no
      // wait is bounded by that; a stated wait still by itself.
      { commands: patient, request: {} },
      { commands: patient, request: { timeout: 2_000 } },
    ];
    for (const [index, { commands, request }] of requests.entries()) {
      const abort = new AbortController();
      const sent = commands.wait({
        command: 'c.a.X',
        aggregateId: '1',
        ...request,
        signal: abort.signal,
      });
      await vi.waitFor(() => expect(bounds()).toHaveLength(index + 1));
      abort.abort(new Error('done'));
      await sent.catch(() => undefined);
    }
    expect(bounds()).toEqual([7_000, 8_000, 65_000, 15_000, 125_000, 7_000]);
  });

  /** Answers the command `ms` after it is sent, unless it is aborted first. */
  const answersAfter = (ms: number) => (request: SentRequest) =>
    new Promise<Response>((resolve, reject) => {
      const timer = setTimeout(() => resolve(jsonResponse(resultOf())), ms);
      request.signal?.addEventListener('abort', () => {
        clearTimeout(timer);
        reject(request.signal?.reason);
      });
    });
  const resultOf = () => commandResultOf(REF);

  it('answers a command that states no wait after a minute and more when the client says its service waits that long by default, and cuts it at a minute and 5 s otherwise', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      stubFetch(answersAfter(70_000));
      const patient = new CommandClient(
        { fetcher: testFetcher(), defaultWaitMs: 120_000 },
        { manifest: TEST_MANIFEST },
      );
      const answered = settle(
        patient.wait({ command: 'c.a.X', aggregateId: '1' }),
      );
      await vi.advanceTimersByTimeAsync(70_000);
      expect(await answered).toBe('resolved');

      const { requests } = stubFetch(answersAfter(70_000));
      const hasty = new CommandClient(
        { fetcher: testFetcher() },
        { manifest: TEST_MANIFEST },
      );
      const cut = settle(hasty.wait({ command: 'c.a.X', aggregateId: '1' }));
      await vi.advanceTimersByTimeAsync(65_000);
      expectUnknownOutcome(
        await cut,
        requests[0]?.headers.get('Wow-Request-Id') ?? undefined,
      );
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('an answer lost or unreadable after its head', () => {
  it('rejects a wait whose connection is lost after its head as an unknown outcome, the loss its cause', async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.write('{"format":1,', () => response.socket?.destroy());
    });
    const failure = await settle(
      new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).wait({
        command: 'c.a.X',
        aggregateId: '1',
      }),
    );
    expectUnknownOutcome(failure, received[0]?.requestId);
    expect((failure as WowProblemError).cause).toBeDefined();
  });

  it('rejects a wait answered 200 with what is no JSON as an unknown outcome', async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end('<html><body>Sign in</body></html>');
    });
    const failure = await settle(
      new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).wait({
        command: 'c.a.X',
        aggregateId: '1',
      }),
    );
    expectUnknownOutcome(failure, received[0]?.requestId);
  });

  it('rejects a command stream whose event holds no result as an unknown outcome', async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'text/event-stream' });
      response.end('id:0\nevent:accepted\ndata:not a result\n\n');
    });
    const stream = await new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    ).stream({ command: 'c.a.X', aggregateId: '1' });
    const failure = await settle(stream.getReader().read());
    expectUnknownOutcome(failure, received[0]?.requestId);
  });

  it("rejects a wait the caller aborts after its head as an unknown outcome, the abort's reason its cause", async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.write('{"format":1,');
    });
    const abort = new AbortController();
    const left = new Error('The caller left.');
    const pending = settle(
      new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).wait({
        command: 'c.a.X',
        aggregateId: '1',
        signal: abort.signal,
      }),
    );
    await vi.waitFor(() => expect(received).toHaveLength(1));
    abort.abort(left);
    const failure = await pending;
    expectUnknownOutcome(failure, received[0]?.requestId);
    expect((failure as WowProblemError).cause).toBe(left);
    expect(mayHaveCommitted(failure)).toBe(true);
  });

  it('fails a command stream answered with one JSON document that the caller aborts mid-read as an unknown outcome (#7894)', async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.write('{"format":1,');
    });
    const abort = new AbortController();
    const left = new Error('The caller left.');
    const reader = (
      await new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).stream({
        command: 'c.a.X',
        aggregateId: '1',
        signal: abort.signal,
      })
    ).getReader();
    const pending = settle(reader.read());
    abort.abort(left);
    const failure = await pending;
    expectUnknownOutcome(failure, received[0]?.requestId);
    expect((failure as WowProblemError).cause).toBe(left);
    expect(mayHaveCommitted(failure)).toBe(true);
    await vi.waitFor(() => expect(received[0]?.closed).toBe(true));
  });

  it('rejects a command stream answered with one JSON document whose connection is lost after its head as an unknown outcome, the loss its cause (#7894)', async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.write('{"format":1,', () => response.socket?.destroy());
    });
    const stream = await new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    ).stream({ command: 'c.a.X', aggregateId: '1' });
    const failure = await settle(stream.getReader().read());
    expectUnknownOutcome(failure, received[0]?.requestId);
    expect((failure as WowProblemError).cause).toBeDefined();
  });

  it('fails a command stream the caller aborts mid-read as an unknown outcome, and closes its connection', async () => {
    const { fetcher, received } = await serve((_, response) => {
      response.writeHead(200, { 'Content-Type': 'text/event-stream' });
      response.write(`id:0\nevent:accepted\ndata:${accepted}\n\n`);
    });
    const abort = new AbortController();
    const left = new Error('The caller left.');
    const reader = (
      await new CommandClient({ fetcher }, { manifest: TEST_MANIFEST }).stream({
        command: 'c.a.X',
        aggregateId: '1',
        wait: WaitPlan.COMMITTED,
        signal: abort.signal,
      })
    ).getReader();
    await reader.read();
    const pending = settle(reader.read());
    abort.abort(left);
    const failure = await pending;
    expectUnknownOutcome(failure, received[0]?.requestId);
    expect((failure as WowProblemError).cause).toBe(left);
    expect(mayHaveCommitted(failure)).toBe(true);
    await vi.waitFor(() => expect(received[0]?.closed).toBe(true));
  });
});

describe('pre-head transport, timeout and abort outcomes (#8437)', () => {
  it('maps a connection reset before the response head to wow.command.unknown with requestId and sanitized cause', async () => {
    const fetcher = new Fetcher({
      baseURL: BASE_URL,
      headers: { Authorization: 'Bearer secret-pre-head-reset' },
    });
    const reset = Object.assign(new TypeError('socket hang up'), {
      code: 'ECONNRESET',
    });
    stubFetch(() => Promise.reject(reset));
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );

    const failure = await commands
      .wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'req-reset-1',
      })
      .catch((error: unknown) => error);
    expectUnknownOutcome(failure, 'req-reset-1');
    const problem = failure as WowProblemError;
    expect(problem.problem.detail).toContain('before a response began');
    expect(problem.cause).toBeInstanceOf(Error);
    expect((problem.cause as Error).name).toBe('ExchangeError');
    expect((problem.cause as { cause?: unknown }).cause).toBe(reset);
    expect('exchange' in (problem.cause as object)).toBe(false);
    expect(JSON.stringify(problem)).not.toContain('secret-pre-head-reset');
  });

  it('maps a shorter fetcher timeout before the response head to wow.command.unknown with requestId and sanitized cause', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      const fetcher = new Fetcher({
        baseURL: BASE_URL,
        timeout: 2_000,
        headers: { Authorization: 'Bearer secret-fetcher-timeout' },
      });
      stubFetch(() => new Promise<Response>(() => undefined));
      const commands = new CommandClient(
        { fetcher },
        { manifest: TEST_MANIFEST },
      );

      // Command bound is 15_000 ms (10 s + 5 s), longer than fetcher's 2_000 ms timeout.
      const pending = commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          wait: WaitPlan.COMMITTED,
          requestId: 'req-short-fetcher',
        })
        .catch((error: unknown) => error);
      await vi.advanceTimersByTimeAsync(2_000);
      const failure = await pending;
      expectUnknownOutcome(failure, 'req-short-fetcher');
      const problem = failure as WowProblemError;
      const cause = problem.cause as Error & { cause?: Error };
      expect(cause.name).toBe('ExchangeError');
      expect(cause.cause?.name).toBe('FetchTimeoutError');
      expect('exchange' in cause).toBe(false);
      expect('request' in (cause.cause as object)).toBe(false);
      expect(vi.getTimerCount()).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });

  it("maps the caller's own abort of a sent command before the response head to wow.command.unknown, the abort's reason its cause", async () => {
    const { requests } = stubFetch(hangUntilAborted);
    const controller = new AbortController();
    const reason = new DOMException('User navigated away', 'AbortError');
    const pending = new CommandClient(
      { fetcher: testFetcher() },
      { manifest: TEST_MANIFEST },
    )
      .wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'req-caller-abort',
        signal: controller.signal,
      })
      .catch((error: unknown) => error);
    await vi.waitFor(() => expect(requests).toHaveLength(1));
    controller.abort(reason);
    const failure = await pending;
    expectUnknownOutcome(failure, 'req-caller-abort');
    expect((failure as WowProblemError).cause).toBe(reason);
    expect(mayHaveCommitted(failure)).toBe(true);
  });

  it('propagates ProblemError and CommandRejectedError responses with sanitized causes', async () => {
    const fetcher = new Fetcher({
      baseURL: BASE_URL,
      headers: { Authorization: 'Bearer secret-problem-token' },
    });
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );

    stubFetch(() => problemResponse(problemOf(503, 'wow.storage.unavailable')));
    const unavailable = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-503' })
      .catch((error: unknown) => error);
    expect(unavailable).toBeInstanceOf(WowProblemError);
    expect(unavailable).toMatchObject({
      code: 'wow.storage.unavailable',
      status: 503,
    });
    expect(requestIdOf(unavailable)).toBe('req-503');
    expect(
      'exchange' in ((unavailable as WowProblemError).cause as object),
    ).toBe(false);

    stubFetch(() =>
      problemResponse(
        problemOf(422, 'c.a.invalid', {
          result: commandResultOf(REF, {
            status: 'rejected',
            error: { code: 'c.a.invalid', message: 'Invalid' },
          }),
        }),
      ),
    );
    const rejected = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-422' })
      .catch((error: unknown) => error);
    expect(rejected).toBeInstanceOf(CommandRejectedError);
    const innerProblem = (rejected as CommandRejectedError)
      .cause as WowProblemError;
    expect(innerProblem).toBeInstanceOf(WowProblemError);
    expect('exchange' in (innerProblem.cause as object)).toBe(false);
  });

  it('rejects without sending when AnswerBound expires right as commandOf resolves, and keeps pre-send TypeError intact', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      const { requests } = stubFetch(() => jsonResponse(commandResultOf(REF)));
      const commands = new CommandClient(
        { fetcher: testFetcher() },
        { manifest: TEST_MANIFEST },
      );

      // Bound expires before the post-commandOf continuation runs: nothing is sent,
      // and the failure is a Manifest/pre-send bound error rather than wow.command.unknown.
      const raced = commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          timeout: 1_000,
          requestId: 'req-raced-bound',
        })
        .catch((error: unknown) => error);
      vi.advanceTimersByTime(6_000);
      const racedFailure = (await raced) as Error;
      expect(racedFailure).toBeInstanceOf(Error);
      expect(racedFailure).not.toBeInstanceOf(WowProblemError);
      expect(racedFailure.message).toContain(
        "The service's Manifest (GET /wow/manifest) could not be read within 6000 ms.",
      );
      expect(requestIdOf(racedFailure)).toBe('req-raced-bound');
      expect(requests).toHaveLength(0);

      // A TypeError from commandOf (unknown command) is never rewritten into manifestBoundError even if the bound expired.
      const unknownCmd = commands
        .wait({
          command: 'c.a.NoSuchCommand',
          aggregateId: '1',
          timeout: 1_000,
          requestId: 'req-unknown-cmd',
        })
        .catch((error: unknown) => error);
      vi.advanceTimersByTime(6_000);
      const unknownCmdFailure = await unknownCmd;
      expect(unknownCmdFailure).toBeInstanceOf(TypeError);
      expect(String(unknownCmdFailure)).toContain(
        'The Manifest lists no command NoSuchCommand',
      );
      expect(requestIdOf(unknownCmdFailure)).toBe('req-unknown-cmd');

      // A TypeError from prepareCall (forbidden header) is never rewritten into manifestBoundError or wow.command.unknown.
      const badHeaderFailure = await commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-bad-header',
          headers: { 'Wow-Request-Id': 'duplicate' },
        })
        .catch((error: unknown) => error);
      expect(badHeaderFailure).toBeInstanceOf(TypeError);
      expect(String(badHeaderFailure)).toContain('requestId');
      expect(requestIdOf(badHeaderFailure)).toBe('req-bad-header');
      expect(requests).toHaveLength(0);
      expect(vi.getTimerCount()).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });
});
