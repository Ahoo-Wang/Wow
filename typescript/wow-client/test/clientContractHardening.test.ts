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
 * Contract tests for per-command abort error identity, pre-send WowRequestError
 * preservation, concurrent dataset descriptor ordering, resumed stream freshness
 * deterioration, mixed/missing SSE positions, paginated `exact` normalization,
 * and non-null `ref.id` on command success.
 */

import { getEventListeners } from 'node:events';
import type { Fetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  filter,
  type ListQuery,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import {
  CommandClient,
  CommandFailedError,
  CommandRejectedError,
  type CommandRequest,
  type CommandResult,
  DatasetClient,
  failedAfterCommand,
  FrameworkErrorCodes,
  mayHaveCommitted,
  OwnStateClient,
  type Problem,
  type ReadFreshness,
  requestIdOf,
  settlesCommand,
  SnapshotQueryClient,
  StateClient,
  type StreamOptions,
  WaitPlan,
  WowHeaders,
  WowProblemError,
  WowRequestError,
} from '../src/index.js';
import { markUnsent } from '../src/commandOutcome.js';
import { withRequestId } from '../src/requestId.js';
import { readResponseText } from '../src/responseText.js';
import { ServiceRoutes } from '../src/routes.js';
import { commandResultOf } from '../src/testing.js';
import {
  hangUntilAborted,
  jsonResponse,
  readAll,
  type SentRequest,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { TEST_MANIFEST } from './fixtures/manifest';
import { client, PRODUCT, problemResponse, result } from './fixtures/clients';

const REF = { type: { context: 'c', name: 'a' }, tenantId: 't', id: '1' };
const END = 'event:end\ndata:{"reason":"complete"}\n\n';
const ALL = { filter: filter.matchAll() };

const ROUTES_MANIFEST = {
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

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function datasetDescriptor(
  fields: Array<{ path: string; types: string[] }>,
  version = 'sha256:1',
): QueryModelDescriptor {
  return {
    model: QueryModels.DATASET,
    version,
    fields: fields.map(field => ({
      kind: QueryValueKind.SCALAR,
      nullable: true,
      project: true,
      aliases: [],
      ...field,
    })),
    elements: [],
    dynamic: [],
  } as unknown as QueryModelDescriptor;
}

function sseWithFreshness(text: string, freshness: string): Response {
  return new Response(text, {
    status: 200,
    headers: {
      'Content-Type': 'text/event-stream',
      [WowHeaders.FRESHNESS]: freshness,
    },
  });
}

/** An event stream's row at the position `id`, its record's id the same. */
const row = (id: string) => `id:${id}\nevent:row\ndata:{"id":"${id}"}\n\n`;

/** A row whose event names no position. */
const unpositioned = (id: string) => `event:row\ndata:{"id":"${id}"}\n\n`;

/** The end of a response the stream resumes from at once. */
const HELD = 'event:end\ndata:{"reason":"hold-expired","resumable":true}\n\n';

/** Waits until `check` passes, asking often: most of these tests wait for one step of a promise. */
const until = (check: () => void) => vi.waitFor(check, { interval: 1 });

/** What `pending` rejects with; the test fails when it does not. */
const failureOf = (pending: Promise<unknown>): Promise<unknown> =>
  pending.then(
    value => {
      throw new Error(`Expected a failure, got ${JSON.stringify(value)}.`);
    },
    (error: unknown) => error,
  );

/** What `stream` read, and what it failed with, `undefined` when it completed. */
async function drain<T>(stream: ReadableStream<T>) {
  const read: T[] = [];
  let failure: unknown;
  try {
    for await (const item of stream) read.push(item);
  } catch (error) {
    failure = error;
  }
  return { read, failure };
}

/** A response that sends `text` and stays open; `cancelled` once it is let go. */
function heldOpen(text: string, headers: Record<string, string>) {
  let cancelled = false;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(new TextEncoder().encode(text));
    },
    cancel() {
      cancelled = true;
    },
  });
  return {
    response: new Response(body, { status: 200, headers }),
    cancelled: () => cancelled,
  };
}

/** How the stubbed service leaves a request unanswered; `onWait` is told once its caller waits. */
type Unanswered = (
  request: SentRequest,
  onWait: () => void,
) => Response | Promise<Response>;

/** Never answers. */
const beforeHead: Unanswered = (request, onWait) => {
  onWait();
  return hangUntilAborted(request);
};

/** Answers its head and `text`, then nothing more: the abort's reason ends the body, as `fetch` ends it. */
const inBody =
  (text: string, contentType: string, status = 200): Unanswered =>
  (request, onWait) => {
    let pulls = 0;
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        request.signal?.addEventListener('abort', () =>
          controller.error(request.signal?.reason),
        );
      },
      pull(controller) {
        pulls += 1;
        if (pulls === 1) controller.enqueue(new TextEncoder().encode(text));
        // Asked for more: `text` was read.
        else if (pulls === 2) onWait();
      },
    });
    return new Response(body, {
      status,
      headers: { 'Content-Type': contentType },
    });
  };

/** Refusals that stop in their body, read by the fetcher first or by the client alone. */
const CUT_REFUSALS: [string, Unanswered][] = [
  [
    'in the body of a 409 problem',
    inBody('{"code":"c.a.', 'application/problem+json', 409),
  ],
  ['in the body of a 400', inBody('{"code":"c.a.', 'application/json', 400)],
];

/**
 * Refuses with `status` and stops in the body, which stays open after the
 * request's signal aborts, as fetcher 6 leaves it; `cancelled` once it is let
 * go. Its type is one that no fetcher reads before the client does.
 */
function leftOpen(status: number) {
  let cancelled = false;
  const unanswered: Unanswered = (_request, onWait) => {
    let pulls = 0;
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        pulls += 1;
        if (pulls === 1)
          controller.enqueue(new TextEncoder().encode('{"code":"c.a.'));
        else if (pulls === 2) onWait();
      },
      cancel() {
        cancelled = true;
      },
    });
    return new Response(body, {
      status,
      headers: { 'Content-Type': 'application/json' },
    });
  };
  return { unanswered, cancelled: () => cancelled };
}

const problemNaming = (
  code: string,
  extra: Partial<Problem> = {},
): WowProblemError =>
  new WowProblemError({
    type: `urn:wow:error:${code}`,
    title: 'Told to another command',
    status: 409,
    code,
    retry: 'none',
    ...extra,
  });

/** What a caller may abort a signal with, another call's error among them. */
const REASONS: [string, unknown][] = [
  ['an Error', new Error('left')],
  ['a DOMException', new DOMException('left', 'AbortError')],
  ['a string', 'left'],
  ['a number', 7],
  ['null', null],
  ['no reason', undefined],
  [
    "another command's voided request",
    problemNaming(FrameworkErrorCodes.COMMAND_REQUEST_VOIDED),
  ],
  [
    "another command's rejection",
    problemNaming('c.a.invalid', { result: result('rejected') }),
  ],
  [
    "another command's failure",
    problemNaming('c.a.broken', { result: result('failed') }),
  ],
  ["another call's refusal to send", new WowRequestError('Nothing was sent.')],
];

/** That `failure` is an abort of the call's own, which carries its own request id. */
function expectOwnAbort(failure: unknown, reason: unknown, requestId: string) {
  expect(failure).toBeInstanceOf(Error);
  expect(failure).not.toBe(reason);
  expect(failure).not.toBeInstanceOf(WowProblemError);
  expect(failure).not.toBeInstanceOf(CommandRejectedError);
  expect(failure).not.toBeInstanceOf(CommandFailedError);
  expect((failure as Error).name).toBe('AbortError');
  expect((failure as { cause?: unknown }).cause).toBe(reason);
  expect(requestIdOf(failure)).toBe(requestId);
  expect(mayHaveCommitted(failure)).toBe(false);
  expect(settlesCommand(failure)).toBe(false);
}

/** That `failure` is the unknown outcome of the command sent with `requestId`. */
function expectUnknown(failure: unknown, requestId: string) {
  expect(failure).toBeInstanceOf(WowProblemError);
  expect(failure).toMatchObject({
    code: FrameworkErrorCodes.COMMAND_UNKNOWN,
    retry: 'same-request',
  });
  expect(requestIdOf(failure)).toBe(requestId);
  expect(mayHaveCommitted(failure)).toBe(true);
  expect(settlesCommand(failure)).toBe(false);
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('1. shared AbortSignal and per-command error identity', () => {
  it.each<[string, unknown]>([
    ['Error object', new Error('shared abort')],
    ['DOMException', new DOMException('shared abort', 'AbortError')],
    ['primitive string', 'cancelled-by-caller'],
    ['null reason', null],
  ])(
    'gives two concurrent commands sharing one AbortSignal distinct unknown-outcome errors with their own requestIds (%s)',
    async (_label, reason) => {
      const { requests } = stubFetch(hangUntilAborted);
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
      const abort = new AbortController();

      const first = commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-shared-1',
          signal: abort.signal,
        })
        .catch((error: unknown) => error);
      const second = commands
        .wait({
          command: 'c.a.X',
          aggregateId: '2',
          requestId: 'req-shared-2',
          signal: abort.signal,
        })
        .catch((error: unknown) => error);

      await until(() => expect(requests).toHaveLength(2));
      abort.abort(reason);

      const [err1, err2] = await Promise.all([first, second]);
      expect(err1).toBeInstanceOf(WowProblemError);
      expect(err2).toBeInstanceOf(WowProblemError);
      expect(err1).not.toBe(err2);
      expect(err1).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
      expect(err2).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
      expect(requestIdOf(err1)).toBe('req-shared-1');
      expect(requestIdOf(err2)).toBe('req-shared-2');
      expect(mayHaveCommitted(err1)).toBe(true);
      expect(mayHaveCommitted(err2)).toBe(true);
    },
  );

  it('gives two commands aborted before sending distinct AbortErrors with their own requestIds and mayHaveCommitted=false', async () => {
    const { requests } = stubFetch(() => jsonResponse(commandResultOf(REF)));
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
    const reason = new DOMException('Already left', 'AbortError');
    const signal = AbortSignal.abort(reason);

    const err1 = await commands
      .wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'req-presend-1',
        signal,
      })
      .catch((error: unknown) => error);
    const err2 = await commands
      .wait({
        command: 'c.a.X',
        aggregateId: '2',
        requestId: 'req-presend-2',
        signal,
      })
      .catch((error: unknown) => error);

    expect(requests).toHaveLength(0);
    expect(err1).toBeInstanceOf(Error);
    expect(err2).toBeInstanceOf(Error);
    expect(err1).not.toBe(err2);
    expect(err1).not.toBe(reason);
    expect(err1).not.toBeInstanceOf(WowProblemError);
    expect((err1 as Error).name).toBe('AbortError');
    expect((err1 as { cause?: unknown }).cause).toBe(reason);
    expect(requestIdOf(err1)).toBe('req-presend-1');
    expect(requestIdOf(err2)).toBe('req-presend-2');
    expect(mayHaveCommitted(err1)).toBe(false);
    expect(mayHaveCommitted(err2)).toBe(false);
  });

  it('never settles a command when a shared signal is aborted with another command’s request-voided WowProblemError', async () => {
    const { requests } = stubFetch(hangUntilAborted);
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
    const abort = new AbortController();
    const otherVoided = new WowProblemError({
      type: `urn:wow:error:${FrameworkErrorCodes.COMMAND_REQUEST_VOIDED}`,
      title: 'Voided',
      status: 409,
      code: FrameworkErrorCodes.COMMAND_REQUEST_VOIDED,
      retry: 'none',
    });

    const pending = commands
      .wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'req-sibling-b',
        signal: abort.signal,
      })
      .catch((error: unknown) => error);

    await until(() => expect(requests).toHaveLength(1));
    abort.abort(otherVoided);

    const failure = await pending;
    expect(failure).toBeInstanceOf(WowProblemError);
    expect((failure as WowProblemError).code).toBe(
      FrameworkErrorCodes.COMMAND_UNKNOWN,
    );
    expect(requestIdOf(failure)).toBe('req-sibling-b');
    expect(mayHaveCommitted(failure)).toBe(true);
    expect(settlesCommand(failure)).toBe(false);
  });

  it('gives two ServiceRoutes calls sharing one AbortSignal distinct AbortErrors (not wow.command.unknown) with their own requestIds', async () => {
    const { requests } = stubFetch(hangUntilAborted);
    const routes = new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST });
    const abort = new AbortController();
    const reason = 'route-cancelled';

    const first = routes
      .call(
        'shop',
        'checkout',
        {},
        { requestId: 'route-1', signal: abort.signal },
      )
      .catch((error: unknown) => error);
    const second = routes
      .call(
        'shop',
        'checkout',
        {},
        { requestId: 'route-2', signal: abort.signal },
      )
      .catch((error: unknown) => error);

    await until(() => expect(requests).toHaveLength(2));
    abort.abort(reason);

    const [err1, err2] = await Promise.all([first, second]);
    expect(err1).toBeInstanceOf(Error);
    expect(err2).toBeInstanceOf(Error);
    expect(err1).not.toBe(err2);
    expect(err1).not.toBeInstanceOf(WowProblemError);
    expect(err2).not.toBeInstanceOf(WowProblemError);
    expect(requestIdOf(err1)).toBe('route-1');
    expect(requestIdOf(err2)).toBe('route-2');
  });

  type Send = (
    commands: CommandClient,
    request: CommandRequest,
  ) => Promise<unknown>;
  const wait: Send = (commands, request) => commands.wait(request);
  const send: Send = (commands, request) => commands.send(request);
  const stream: Send = (commands, request) =>
    commands.stream(request).then(readAll);
  const CUT_JSON = inBody('{"format":1,', 'application/json');
  const ACCEPTED = JSON.stringify(result('succeeded', 'accepted'));

  const requestOf = (
    requestId: string,
    signal: AbortSignal,
  ): CommandRequest => ({
    command: 'c.a.X',
    aggregateId: '1',
    requestId,
    signal,
  });

  const callRoute = (
    routes: ServiceRoutes,
    requestId: string,
    signal: AbortSignal,
  ) => routes.call('shop', 'checkout', {}, { requestId, signal });

  describe.each(REASONS)('aborted with %s', (_label, given) => {
    it.each<[string, Send, Unanswered]>([
      ['a wait before its head', wait, beforeHead],
      ['a send before its head', send, beforeHead],
      ['a stream before its head', stream, beforeHead],
      ['a wait in its body', wait, CUT_JSON],
      ['a send in its body', send, CUT_JSON],
      [
        'an event stream after a result',
        stream,
        inBody(`event:accepted\ndata:${ACCEPTED}\n\n`, 'text/event-stream'),
      ],
      ['a stream answered whole', stream, CUT_JSON],
      ...CUT_REFUSALS.flatMap(([where, cut]): [string, Send, Unanswered][] => [
        [`a wait ${where}`, wait, cut],
        [`a stream ${where}`, stream, cut],
      ]),
    ])(
      'leaves the outcome of each sent command unknown: %s',
      async (_what, sending, unanswered) => {
        let waiting = 0;
        stubFetch(request => unanswered(request, () => waiting++));
        const commands = new CommandClient(client(), {
          manifest: TEST_MANIFEST,
        });
        const abort = new AbortController();
        const pending = ['sent-1', 'sent-2'].map(id =>
          failureOf(sending(commands, requestOf(id, abort.signal))),
        );
        await until(() => expect(waiting).toBe(2));
        abort.abort(given);

        const failures = await Promise.all(pending);
        expect(failures[0]).not.toBe(failures[1]);
        expectUnknown(failures[0], 'sent-1');
        expectUnknown(failures[1], 'sent-2');
        const reason: unknown = abort.signal.reason;
        for (const failure of failures) {
          expect((failure as WowProblemError).cause).toBe(reason);
        }
        // Nor is the reason given the id of a call it ended.
        if (reason instanceof Error) {
          expect(['sent-1', 'sent-2']).not.toContain(requestIdOf(reason));
        }
      },
    );

    it.each<[string, Send]>([
      ['wait', wait],
      ['send', send],
      ['stream', stream],
    ])(
      'rejects each %s not sent yet with an abort of its own',
      async (_what, sending) => {
        const { requests } = stubFetch(hangUntilAborted);
        const before = AbortSignal.abort(given);
        const routed = new CommandClient(client(), { manifest: TEST_MANIFEST });
        const first = await failureOf(
          sending(routed, requestOf('unsent-1', before)),
        );
        const second = await failureOf(
          sending(routed, requestOf('unsent-2', before)),
        );
        expect(requests).toHaveLength(0);
        expect(first).not.toBe(second);
        expectOwnAbort(first, before.reason, 'unsent-1');
        expectOwnAbort(second, before.reason, 'unsent-2');

        // While both wait for the one read of the service's Manifest.
        const abort = new AbortController();
        const unrouted = new CommandClient(client());
        const pending = ['reading-1', 'reading-2'].map(id =>
          failureOf(sending(unrouted, requestOf(id, abort.signal))),
        );
        await until(() => expect(requests).toHaveLength(1));
        abort.abort(given);
        const [third, fourth] = await Promise.all(pending);
        expect(third).not.toBe(fourth);
        expectOwnAbort(third, abort.signal.reason, 'reading-1');
        expectOwnAbort(fourth, abort.signal.reason, 'reading-2');
        expect(requests).toHaveLength(1);
      },
    );

    it.each<[string, Unanswered, boolean]>([
      ['before its head', beforeHead, true],
      ['in its body', CUT_JSON, true],
      ...CUT_REFUSALS.map(([where, cut]): [string, Unanswered, boolean] => [
        where,
        cut,
        true,
      ]),
      ['while the Manifest is read', beforeHead, false],
    ])(
      'rejects each route call with an abort of its own %s',
      async (_what, unanswered, routed) => {
        let waiting = 0;
        stubFetch(request => unanswered(request, () => waiting++));
        const routes = new ServiceRoutes(
          client(),
          routed ? { manifest: ROUTES_MANIFEST } : {},
        );
        const abort = new AbortController();
        const pending = ['route-1', 'route-2'].map(id =>
          failureOf(callRoute(routes, id, abort.signal)),
        );
        await until(() => expect(waiting).toBe(routed ? 2 : 1));
        abort.abort(given);
        const [first, second] = await Promise.all(pending);
        expect(first).not.toBe(second);
        expectOwnAbort(first, abort.signal.reason, 'route-1');
        expectOwnAbort(second, abort.signal.reason, 'route-2');
      },
    );

    it('rejects a route call whose signal had aborted before it began, sending nothing', async () => {
      const { requests } = stubFetch(() => jsonResponse({}));
      const routes = new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST });
      const signal = AbortSignal.abort(given);
      expectOwnAbort(
        await failureOf(callRoute(routes, 'route-early', signal)),
        signal.reason,
        'route-early',
      );
      expect(requests).toHaveLength(0);
    });

    it('rejects a query, which has no request id, with the reason itself', async () => {
      const queries = new SnapshotQueryClient(PRODUCT, client());
      const list = (signal: AbortSignal) => queries.list(ALL, { signal });
      const reads: [Unanswered, (signal: AbortSignal) => Promise<unknown>][] = [
        [beforeHead, list],
        [beforeHead, signal => queries.streamRows(ALL, { signal })],
        [inBody('{"list":[', 'application/json'), list],
        ...CUT_REFUSALS.map(([, cut]): [Unanswered, typeof list] => [
          cut,
          list,
        ]),
        [
          inBody(row('p1'), 'text/event-stream'),
          signal => queries.streamRows(ALL, { signal }).then(readAll),
        ],
      ];
      for (const [unanswered, read] of reads) {
        let waiting = 0;
        stubFetch(request => unanswered(request, () => waiting++));
        const abort = new AbortController();
        const pending = failureOf(read(abort.signal));
        await until(() => expect(waiting).toBe(1));
        abort.abort(given);
        expect(await pending).toBe(abort.signal.reason);
      }
    });
  });

  it('says what a call was aborted for', async () => {
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
    const messageFor = async (reason: unknown) =>
      (
        (await failureOf(
          commands.wait(requestOf('unsent', AbortSignal.abort(reason))),
        )) as Error
      ).message;
    expect(await messageFor(new Error('The page was left.'))).toBe(
      'The page was left.',
    );
    expect(await messageFor('The page was left.')).toBe('The page was left.');
    for (const silent of [null, 7, '', new Error()]) {
      expect(await messageFor(silent)).toBe('The operation was aborted.');
    }
  });

  it('tells an answer that came before the abort as it is', async () => {
    /** A signal aborted as the service answers with `answer`. */
    const abortedBy = (answer: () => Response) => {
      const abort = new AbortController();
      stubFetch(() => {
        abort.abort(new Error('left'));
        return answer();
      });
      return abort.signal;
    };
    const command = abortedBy(() =>
      problemResponse(422, 'c.a.invalid', { result: result('rejected') }),
    );
    const rejected = await failureOf(
      wait(
        new CommandClient(client(), { manifest: TEST_MANIFEST }),
        requestOf('answered-1', command),
      ),
    );
    expect(rejected).toBeInstanceOf(CommandRejectedError);
    expect(requestIdOf(rejected)).toBe('answered-1');

    const route = abortedBy(() => problemResponse(409, 'shop.checkout.closed'));
    const refused = await failureOf(
      callRoute(
        new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST }),
        'answered-2',
        route,
      ),
    );
    expect(refused).toMatchObject({ code: 'shop.checkout.closed' });
    expect(requestIdOf(refused)).toBe('answered-2');

    // One whose body was read whole and is no JSON, a gateway's page, as well.
    const page = abortedBy(() => new Response('<html>', { status: 409 }));
    expect(
      await failureOf(
        callRoute(
          new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST }),
          'answered-3',
          page,
        ),
      ),
    ).toMatchObject({ name: 'WowProblemError', status: 409 });
  });

  it.each<[unknown, string]>([
    ['cut off', 'cut off'],
    ['', 'Request failed.'],
    [7, 'Request failed.'],
    [null, 'Request failed.'],
  ])(
    'carries the request id of a route call that failed with %j, no abort of its caller, as an Error of it',
    async (thrown, message) => {
      stubFetch(
        () =>
          new Response(
            new ReadableStream({
              pull: controller => controller.error(thrown),
            }),
          ),
      );
      const routes = new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST });
      const failure = await failureOf(
        routes.call('shop', 'checkout', {}, { requestId: 'cut-1' }),
      );
      expect(failure).toBeInstanceOf(Error);
      expect((failure as Error).name).toBe('Error');
      expect((failure as Error).message).toBe(message);
      expect((failure as { cause?: unknown }).cause).toBe(thrown);
      expect(requestIdOf(failure)).toBe('cut-1');
    },
  );

  it.each<[string, Unanswered]>([
    ['ends with its signal', CUT_REFUSALS[0][1]],
    ['stays open', leftOpen(409).unanswered],
  ])(
    'leaves the outcome of a command open whose bound passes in the body of a refusal that %s',
    async (_label, unanswered) => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
      try {
        let waiting = 0;
        stubFetch(request => unanswered(request, () => waiting++));
        const pending = failureOf(
          new CommandClient(client(), { manifest: TEST_MANIFEST }).wait({
            command: 'c.a.X',
            aggregateId: '1',
            requestId: 'late-body',
            timeout: 100,
          }),
        );
        await vi.advanceTimersByTimeAsync(5_000);
        expect(waiting).toBe(1);
        await vi.advanceTimersByTimeAsync(100);
        const failure = await pending;
        expectUnknown(failure, 'late-body');
        expect((failure as Error).message).toContain('within 5100 ms');
      } finally {
        vi.useRealTimers();
      }
    },
  );

  describe.each([409, 503])(
    'in the body of a %i that stays open after an abort',
    status => {
      const reason = new Error('left');
      const OPERATIONS: [
        string,
        (signal: AbortSignal) => Promise<unknown>,
        (failure: unknown) => void,
      ][] = [
        [
          'a command',
          signal =>
            new CommandClient(client(), { manifest: TEST_MANIFEST }).send(
              requestOf('stalled-1', signal),
            ),
          failure => {
            expectUnknown(failure, 'stalled-1');
            expect((failure as WowProblemError).cause).toBe(reason);
          },
        ],
        [
          'a route call',
          signal =>
            callRoute(
              new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST }),
              'stalled-2',
              signal,
            ),
          failure => expectOwnAbort(failure, reason, 'stalled-2'),
        ],
        [
          'a query',
          signal =>
            new SnapshotQueryClient(PRODUCT, client()).list(ALL, { signal }),
          failure => expect(failure).toBe(reason),
        ],
      ];

      it.each(OPERATIONS)(
        'ends %s at once and lets the body go',
        async (_label, call, expectFailure) => {
          let waiting = 0;
          const { unanswered, cancelled } = leftOpen(status);
          stubFetch(request => unanswered(request, () => waiting++));
          const abort = new AbortController();
          const pending = failureOf(call(abort.signal));
          await until(() => expect(waiting).toBe(1));
          expect(cancelled()).toBe(false);
          abort.abort(reason);
          expectFailure(await pending);
          await until(() => expect(cancelled()).toBe(true));
        },
      );

      it.each(OPERATIONS)(
        'waits for no more of it for %s aborted as its head came',
        async (_label, call, expectFailure) => {
          const abort = new AbortController();
          const { unanswered, cancelled } = leftOpen(status);
          stubFetch(request => {
            abort.abort(reason);
            return unanswered(request, () => undefined);
          });
          expectFailure(await failureOf(call(abort.signal)));
          await until(() => expect(cancelled()).toBe(true));
        },
      );
    },
  );

  it('reads the text of a refusal as the response does, and leaves its body and no listener', async () => {
    const { signal } = new AbortController();
    const text = '\uFEFF{"detail":"日本 é"}';
    const bytes = new TextEncoder().encode(text);
    const response = new Response(
      new ReadableStream<Uint8Array>({
        start(controller) {
          for (const byte of bytes) controller.enqueue(Uint8Array.of(byte));
          controller.close();
        },
      }),
      { status: 409 },
    );
    const read = await readResponseText(response, signal);
    expect(read).toBe('{"detail":"日本 é"}');
    expect(getEventListeners(signal, 'abort')).toHaveLength(0);
    expect(await response.text()).toBe(read);

    expect(
      await readResponseText(new Response(null, { status: 503 }), signal),
    ).toBe('');
    expect(await readResponseText(new Response('down'), undefined)).toBe(
      'down',
    );
  });
});

describe('2. pre-send WowRequestError pass-through from request interceptors', () => {
  it('propagates a WowRequestError thrown by a Fetcher request interceptor as itself on wait, send, stream, route, and query', async () => {
    const fetcher = testFetcher();
    let preSendRefusal: WowRequestError | undefined;
    fetcher.interceptors.request.use({
      name: 'pre-send-guard',
      order: 0,
      intercept() {
        preSendRefusal = new WowRequestError(
          'Caller changed before sending: nothing was sent.',
        );
        throw preSendRefusal;
      },
    });
    const { requests } = stubFetch(() => jsonResponse(commandResultOf(REF)));

    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );
    const routes = new ServiceRoutes(
      { fetcher },
      { manifest: ROUTES_MANIFEST },
    );
    const queries = new SnapshotQueryClient(PRODUCT, { fetcher });

    const waitErr = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-pre-1' })
      .catch((error: unknown) => error);
    expect(waitErr).toBe(preSendRefusal);
    expect(waitErr).toBeInstanceOf(WowRequestError);
    expect(waitErr).not.toBeInstanceOf(WowProblemError);
    expect(requestIdOf(waitErr)).toBe('req-pre-1');

    const sendErr = await commands
      .send({ command: 'c.a.X', aggregateId: '1', requestId: 'req-pre-2' })
      .catch((error: unknown) => error);
    expect(sendErr).toBe(preSendRefusal);
    expect(requestIdOf(sendErr)).toBe('req-pre-2');

    const streamErr = await commands
      .stream({ command: 'c.a.X', aggregateId: '1', requestId: 'req-pre-3' })
      .catch((error: unknown) => error);
    expect(streamErr).toBe(preSendRefusal);
    expect(requestIdOf(streamErr)).toBe('req-pre-3');

    const routeErr = await routes
      .call('shop', 'checkout', {}, { requestId: 'req-pre-4' })
      .catch((error: unknown) => error);
    expect(routeErr).toBe(preSendRefusal);
    expect(requestIdOf(routeErr)).toBe('req-pre-4');

    const queryErr = await queries.list(ALL).catch((error: unknown) => error);
    expect(queryErr).toBe(preSendRefusal);

    expect(requests).toHaveLength(0);
  });

  it('propagates a pre-send WowRequestError even if the caller signal is also aborted', async () => {
    const fetcher = testFetcher();
    const abort = new AbortController();
    const preSendRefusal = new WowRequestError('Caller switched before send.');
    fetcher.interceptors.request.use({
      name: 'abort-and-refuse',
      order: 0,
      intercept() {
        abort.abort(new Error('also aborted'));
        throw preSendRefusal;
      },
    });
    const { requests } = stubFetch(() => jsonResponse(commandResultOf(REF)));
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );

    const failure = await commands
      .wait({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'req-pre-abort',
        signal: abort.signal,
      })
      .catch((error: unknown) => error);

    expect(requests).toHaveLength(0);
    expect(failure).toBe(preSendRefusal);
    expect(failure).toBeInstanceOf(WowRequestError);
    expect(failure).not.toBeInstanceOf(WowProblemError);

    // So does a route call's.
    fetcher.interceptors.request.eject('abort-and-refuse');
    const leaving = new AbortController();
    const routeRefusal = new WowRequestError('Caller switched before send.');
    refusing(fetcher, () => {
      leaving.abort(new Error('also aborted'));
      return routeRefusal;
    });
    const routes = new ServiceRoutes(
      { fetcher },
      { manifest: ROUTES_MANIFEST },
    );
    expect(
      await failureOf(
        routes.call('shop', 'checkout', {}, { signal: leaving.signal }),
      ),
    ).toBe(routeRefusal);
    expect(requests).toHaveLength(0);
  });

  /** Has `fetcher` refuse each request `refusal` answers an error for, before it is sent. */
  function refusing(fetcher: Fetcher, refusal: () => Error | undefined) {
    fetcher.interceptors.request.use({
      name: 'refusing',
      order: 0,
      intercept() {
        const error = refusal();
        if (error !== undefined) throw error;
      },
    });
    return fetcher;
  }

  const X = { command: 'c.a.X', aggregateId: '1' };

  it('gives two callers of one Manifest read that was refused a WowRequestError of their own', async () => {
    const { requests } = stubFetch(() => jsonResponse(TEST_MANIFEST));
    const refusal = new WowRequestError('Signed out: nothing was sent.');
    const fetcher = refusing(testFetcher(), () => refusal);
    const commands = new CommandClient({ fetcher });
    const routes = new ServiceRoutes({ fetcher });
    for (const call of [
      (requestId: string) => commands.wait({ ...X, requestId }),
      (requestId: string) => routes.call('shop', 'checkout', {}, { requestId }),
    ]) {
      const [first, second] = await Promise.all(
        ['read-1', 'read-2'].map(id => failureOf(call(id))),
      );
      expect(first).not.toBe(second);
      expect([first, second].map(requestIdOf)).toEqual(['read-1', 'read-2']);
      for (const failure of [first, second]) {
        expect(failure).toBeInstanceOf(WowRequestError);
        expect((failure as Error).message).toBe(refusal.message);
        expect((failure as { cause?: unknown }).cause).toBe(refusal);
        expect(mayHaveCommitted(failure)).toBe(false);
      }
    }
    expect(requests).toHaveLength(0);
  });

  it('fails a stream whose resume was refused before it was sent with the refusal, and asks no more', async () => {
    const { requests } = stubFetch(() => sseResponse(row('p1') + HELD));
    const refusal = new WowRequestError('Signed out: nothing was sent.');
    let asked = 0;
    const fetcher = refusing(testFetcher(), () =>
      ++asked > 1 ? refusal : undefined,
    );
    const { read, failure } = await drain(
      await new SnapshotQueryClient(PRODUCT, { fetcher }).streamRows(ALL, {
        resume: { maxAttempts: 5, backoffMs: 0 },
      }),
    );
    expect(read.map(item => item.position)).toEqual(['p1']);
    expect(failure).toBe(refusal);
    expect(asked).toBe(2);
    expect(requests).toHaveLength(1);
  });

  it('redacts a refusal that carries the request, which stays a WowRequestError', async () => {
    const { requests } = stubFetch(() => jsonResponse({}));
    const headers = { Authorization: 'Bearer secret-token' };
    const refusal = Object.assign(new WowRequestError('Signed out.'), {
      headers,
      cause: Object.assign(new Error('No session.'), { request: { headers } }),
    });
    const fetcher = refusing(testFetcher(), () => refusal);
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );
    const routes = new ServiceRoutes(
      { fetcher },
      { manifest: ROUTES_MANIFEST },
    );
    const queries = new SnapshotQueryClient(PRODUCT, { fetcher });
    for (const pending of [
      commands.wait(X),
      commands.stream(X),
      routes.call('shop', 'checkout'),
      queries.list(ALL),
      // Its Manifest read is what is refused.
      new CommandClient({ fetcher }).wait(X),
    ]) {
      const failure = (await failureOf(pending)) as Error & { cause?: Error };
      expect(failure).toBeInstanceOf(WowRequestError);
      expect(failure.name).toBe('WowRequestError');
      expect(failure.message).toBe('Signed out.');
      for (
        let told: (Error & { cause?: unknown }) | undefined = failure;
        told !== undefined;
        told = told.cause as (Error & { cause?: unknown }) | undefined
      ) {
        expect(told).not.toHaveProperty('headers');
        expect(told).not.toHaveProperty('request');
      }
      expect(failure.cause).toBeInstanceOf(Error);
    }
    // The interceptor's own error is left as it was.
    expect(refusal.headers).toBe(headers);
    expect(requests).toHaveLength(0);
  });

  it('takes a WowRequestError thrown once a response began for no refusal: the request was sent', async () => {
    const { requests } = stubFetch(() => jsonResponse(result()));
    const late = new WowRequestError('Thrown by a response interceptor.');
    const fetcher = testFetcher();
    fetcher.interceptors.response.use({
      name: 'late',
      order: 0,
      intercept() {
        throw late;
      },
    });
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );
    expectUnknown(
      await failureOf(commands.wait({ ...X, requestId: 'late-1' })),
      'late-1',
    );
    expectUnknown(
      await failureOf(commands.stream({ ...X, requestId: 'late-2' })),
      'late-2',
    );
    const routes = new ServiceRoutes(
      { fetcher },
      { manifest: ROUTES_MANIFEST },
    );
    const failure = await failureOf(
      routes.call('shop', 'checkout', {}, { requestId: 'late-3' }),
    );
    expect(failure).not.toBeInstanceOf(WowRequestError);
    expect((failure as { cause?: unknown }).cause).toBe(late);
    expect(requestIdOf(failure)).toBe('late-3');
    expect(requests).toHaveLength(3);
  });

  it('reads a WowRequestError the fetcher passes on unwrapped alike', async () => {
    const fetcher = testFetcher();
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );
    const refusal = new WowRequestError('Nothing was sent.');
    vi.spyOn(fetcher, 'fetch').mockRejectedValue(refusal);
    expect(await failureOf(commands.wait(X))).toBe(refusal);

    // One that carries the response it was thrown for says that the request was sent.
    const response = jsonResponse(result());
    const late = (carried: object) =>
      Object.assign(new WowRequestError('Thrown late.'), carried);
    const failed = (carried: object) =>
      Object.assign(new Error('Failed.'), carried);
    const routes = new ServiceRoutes(
      { fetcher },
      { manifest: ROUTES_MANIFEST },
    );
    for (const thrown of [
      late({ exchange: { response } }),
      late({ response }),
      failed({ cause: late({ response }) }),
      failed({ cause: late({ exchange: { response } }) }),
      failed({ response, cause: late({}) }),
      failed({ exchange: { response }, cause: late({}) }),
    ]) {
      vi.spyOn(fetcher, 'fetch').mockRejectedValue(thrown);
      expectUnknown(
        await failureOf(commands.wait({ ...X, requestId: 'late-4' })),
        'late-4',
      );
      const failure = await failureOf(
        routes.call('shop', 'checkout', {}, { requestId: 'late-5' }),
      );
      expect(failure).not.toBeInstanceOf(WowRequestError);
      expect(requestIdOf(failure)).toBe('late-5');
    }
  });

  it('takes a WowRequestError thrown as the answer of a route is read for no refusal: the route was called', async () => {
    const thrown = new WowRequestError('Thrown late.');
    const routes = new ServiceRoutes(client(), { manifest: ROUTES_MANIFEST });
    const failing = (before: () => void) =>
      new Response(
        new ReadableStream({
          pull(controller) {
            before();
            controller.error(thrown);
          },
        }),
      );

    stubFetch(() => failing(() => undefined));
    const failure = await failureOf(
      routes.call('shop', 'checkout', {}, { requestId: 'late-6' }),
    );
    expect(failure).not.toBeInstanceOf(WowRequestError);
    expect((failure as Error).message).toBe('Thrown late.');
    expect((failure as { cause?: unknown }).cause).toBe(thrown);
    expect(requestIdOf(failure)).toBe('late-6');

    // Nor when its caller aborted the call by then, for a reason of its own or for this one.
    for (const reason of [new Error('left'), thrown]) {
      const abort = new AbortController();
      stubFetch(() => failing(() => abort.abort(reason)));
      expectOwnAbort(
        await failureOf(
          routes.call(
            'shop',
            'checkout',
            {},
            { requestId: 'late-7', signal: abort.signal },
          ),
        ),
        reason,
        'late-7',
      );
    }
  });

  it.each<[string, () => WowRequestError | WowProblemError]>([
    ['a refusal to send', () => new WowRequestError('Signed out.')],
    [
      'a problem',
      () =>
        new WowProblemError(
          { type: 'about:blank', title: 'Token refresh failed', status: 503 },
          { retryAfterMs: 1_500 },
        ),
    ],
  ])(
    'gives concurrent calls that waited for one refresh, which failed with %s, an error of their own each',
    async (_label, failing) => {
      const { requests } = stubFetch();
      const shared = failing();
      const refresh = deferred<never>();
      let waiting = 0;
      const fetcher = testFetcher();
      fetcher.interceptors.request.use({
        name: 'token-refresh',
        order: 0,
        intercept: () => {
          waiting += 1;
          return refresh.promise;
        },
      });
      const commands = new CommandClient(
        { fetcher },
        { manifest: TEST_MANIFEST },
      );
      const routes = new ServiceRoutes(
        { fetcher },
        { manifest: ROUTES_MANIFEST },
      );
      const pending = [
        commands.wait({ ...X, requestId: 'A' }),
        commands.wait({ ...X, requestId: 'B' }),
        routes.call('shop', 'checkout', {}, { requestId: 'R' }),
      ].map(failureOf);
      await until(() => expect(waiting).toBe(3));
      refresh.reject(shared);

      const failures = await Promise.all(pending);
      expect(new Set(failures).size).toBe(3);
      expect(failures.map(requestIdOf)).toEqual(['A', 'B', 'R']);
      for (const failure of failures) {
        expect(failure).toBeInstanceOf(shared.constructor);
        expect(failure).toMatchObject({
          name: shared.name,
          message: shared.message,
        });
        if (failure !== shared) {
          expect((failure as { cause?: unknown }).cause).toBe(shared);
        }
        expect(mayHaveCommitted(failure)).toBe(mayHaveCommitted(shared));
        if (shared instanceof WowProblemError) {
          const { problem, retry, retryAfterMs } = shared;
          expect(failure).toMatchObject({ problem, retry, retryAfterMs });
        }
      }
      expect(requests).toHaveLength(0);
    },
  );

  const REFUSED = problemNaming('c.a.invalid').problem;

  it.each<[string, object, unknown, object]>([
    [
      'a rejection',
      new CommandRejectedError(result('rejected'), { problem: REFUSED }),
      CommandRejectedError,
      { result: result('rejected'), problem: REFUSED },
    ],
    [
      'a failure',
      new CommandFailedError(result('failed'), { problem: REFUSED }),
      CommandFailedError,
      { result: result('failed'), problem: REFUSED },
    ],
    [
      'any other error',
      new RangeError('No more tokens.'),
      Error,
      { name: 'RangeError', message: 'No more tokens.' },
    ],
    [
      'an object that is no error',
      { down: true },
      Error,
      { name: 'Error', message: 'Request failed.' },
    ],
  ])(
    'gives the second of two calls that failed with %s a copy of its own',
    async (_label, shared, type, told) => {
      const failing = (requestId: string) =>
        failureOf(
          withRequestId(requestId, undefined, () => {
            throw shared;
          }),
        );
      expect(await failing('first')).toBe(shared);
      // The same request sent again is no other call.
      expect(await failing('first')).toBe(shared);
      const second = await failing('second');
      expect(second).not.toBe(shared);
      expect(second).toBeInstanceOf(type);
      expect(second).toMatchObject(told);
      expect((second as { cause?: unknown }).cause).toBe(shared);
      expect(requestIdOf(second)).toBe('second');
    },
  );
});

describe('3. concurrent DescribedQueryClient.describe() ordering', () => {
  it('prevents an older describe() response from overwriting newer textNumbers metadata', async () => {
    const olderResponse = deferred<Response>();
    const newerResponse = deferred<Response>();
    let getCall = 0;

    stubFetch(request => {
      if (request.method === 'GET') {
        getCall += 1;
        return getCall === 1 ? olderResponse.promise : newerResponse.promise;
      }
      return new Response(
        '{"list":[{"id":"o-1","member":9007199254740993}],"limited":false}',
        { headers: { 'Content-Type': 'application/json' } },
      );
    });

    const orders = new DatasetClient(client()).dataset('shop', 'orders');

    const older = orders.describe();
    const newer = orders.describe();

    // Newer descriptor declares `member` as integer (int64) and arrives first.
    newerResponse.resolve(
      new Response(
        JSON.stringify(
          datasetDescriptor(
            [
              { path: 'id', types: [QueryValueTypes.STRING] },
              { path: 'member', types: [QueryValueTypes.INTEGER] },
            ],
            'sha256:v2',
          ),
        ),
        {
          headers: { 'Content-Type': 'application/json', ETag: '"sha256:v2"' },
        },
      ),
    );
    await newer;
    expect(orders.readsNumberExactly('member')).toBe(true);

    // Older stale descriptor lacks `member` and arrives later.
    olderResponse.resolve(
      new Response(
        JSON.stringify(
          datasetDescriptor(
            [{ path: 'id', types: [QueryValueTypes.STRING] }],
            'sha256:v1',
          ),
        ),
        {
          headers: { 'Content-Type': 'application/json', ETag: '"sha256:v1"' },
        },
      ),
    );
    await older;

    // Newer textNumbers MUST be preserved so 9007199254740993 is NOT rounded.
    expect(orders.readsNumberExactly('member')).toBe(true);
    const listed = await orders.list(ALL);
    expect(listed.list).toEqual([{ id: 'o-1', member: '9007199254740993' }]);
  });

  /**
   * A dataset whose descriptor reads are answered by `answers` in turn, and
   * whose list holds an int64 a double rounds.
   */
  function dataset(
    ...answers: (
      Response | Promise<Response> | ((request: SentRequest) => Promise<never>)
    )[]
  ) {
    const { requests } = stubFetch(request => {
      if (request.method !== 'GET') {
        return new Response(
          '{"list":[{"id":"o-1","member":9007199254740993}],"limited":false}',
          { headers: { 'Content-Type': 'application/json' } },
        );
      }
      const answer = answers.shift();
      if (answer === undefined) throw new Error('No describe was expected.');
      return typeof answer === 'function' ? answer(request) : answer;
    });
    return {
      orders: new DatasetClient(client()).dataset('shop', 'orders'),
      describes: () => requests.filter(sent => sent.method === 'GET').length,
      lists: () => requests.filter(sent => sent.method === 'POST').length,
    };
  }

  /** The descriptor of `version`, which declares `member` an integer when `exact`. */
  const descriptorOf = (version: string, exact: boolean) =>
    new Response(
      JSON.stringify(
        datasetDescriptor(
          [
            { path: 'id', types: [QueryValueTypes.STRING] },
            ...(exact
              ? [{ path: 'member', types: [QueryValueTypes.INTEGER] }]
              : []),
          ],
          version,
        ),
      ),
      {
        headers: { 'Content-Type': 'application/json', ETag: `"${version}"` },
      },
    );
  const notModified = (version: string) =>
    new Response(null, { status: 304, headers: { ETag: `"${version}"` } });
  /** What a gateway that does not route the descriptor answers. */
  const unserved = () => new Response('no route', { status: 404 });

  const EXACT = [{ id: 'o-1', member: '9007199254740993' }];

  it.each<[string, () => Response]>([
    ['another version', () => descriptorOf('v1', false)],
    ['a 404 of a gateway', unserved],
  ])(
    'reads the descriptor again after a newer 304 overtook %s',
    async (_label, older) => {
      const held = deferred<Response>();
      const { orders, describes } = dataset(
        held.promise,
        notModified('v2'),
        descriptorOf('v2', true),
      );
      const first = orders.describe().catch((error: unknown) => error);
      await expect(orders.describe('v2')).resolves.toMatchObject({
        notModified: true,
      });
      held.resolve(older());
      await first;

      expect((await orders.list(ALL)).list).toEqual(EXACT);
      expect(describes()).toBe(3);
    },
  );

  it('keeps the marks on a 304 of the version they are of, and drops them on one of another', async () => {
    const { orders, describes } = dataset(
      descriptorOf('v1', true),
      notModified('v1'),
      notModified('v2'),
      descriptorOf('v2', false),
    );
    await orders.describe();
    await orders.describe('v1');
    expect((await orders.list(ALL)).list).toEqual(EXACT);
    expect(describes()).toBe(2);

    await orders.describe('v2');
    expect(orders.readsNumberExactly('member')).toBe(false);
    await orders.list(ALL);
    expect(describes()).toBe(4);
  });

  it('describes again before a read whose own describe a newer 304 overtook', async () => {
    const held = deferred<Response>();
    const { orders, describes, lists } = dataset(
      held.promise,
      notModified('v2'),
      descriptorOf('v2', true),
    );
    const listing = orders.list(ALL);
    await until(() => expect(describes()).toBe(1));
    await orders.describe('v2');
    held.resolve(descriptorOf('v1', false));

    expect((await listing).list).toEqual(EXACT);
    expect(describes()).toBe(3);
    expect(lists()).toBe(1);
  });

  it('fails a read whose describe is answered 304 though it named no version', async () => {
    const { orders, describes, lists } = dataset(notModified('v1'));
    expect(await failureOf(orders.list(ALL))).toMatchObject({
      status: 502,
      code: FrameworkErrorCodes.QUERY_FAILED,
      retry: 'none',
    });
    expect(describes()).toBe(1);
    expect(lists()).toBe(0);
  });

  it.each<[string, () => Response]>([
    ['a busy service', () => problemResponse(503, 'wow.storage.unavailable')],
    ['a gateway that does not route it', unserved],
    [
      'a descriptor that cannot be read',
      () => jsonResponse({ model: QueryModels.DATASET }),
    ],
  ])(
    'takes an older descriptor when the newer describe failed for %s',
    async (_label, newer) => {
      const held = deferred<Response>();
      const { orders, describes } = dataset(held.promise, newer());
      const older = orders.describe();
      expect(await failureOf(orders.describe())).toBeInstanceOf(
        WowProblemError,
      );
      held.resolve(descriptorOf('v1', true));
      await older;

      expect((await orders.list(ALL)).list).toEqual(EXACT);
      expect(describes()).toBe(2);
    },
  );

  it.each([404, 405])(
    'fails a read, rather than round, while a descriptor once answered 304 is answered an uncoded %i',
    async status => {
      const gone = () => new Response('no route', { status });
      const { orders, describes, lists } = dataset(
        notModified('v2'),
        gone(),
        gone(),
        descriptorOf('v2', true),
      );
      await orders.describe('v2');
      expect(await failureOf(orders.describe())).toMatchObject({ status });
      const failure = await failureOf(orders.list(ALL));
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({ status });
      expect(describes()).toBe(3);
      expect(lists()).toBe(0);

      // Served again, it is read again.
      expect((await orders.list(ALL)).list).toEqual(EXACT);
    },
  );

  it.each([[[2, 1, 3]], [[2, 3, 1]]])(
    'never reads without marks after overlapping describes answered a descriptor, a 304 and an uncoded 404 in the order %j',
    async order => {
      const held = [1, 2, 3].map(() => deferred<Response>());
      const answers = [descriptorOf('v2', true), notModified('v2'), unserved()];
      const { orders, lists } = dataset(
        ...held.map(({ promise }) => promise),
        unserved(),
        descriptorOf('v2', true),
      );
      const told = [undefined, 'v2', undefined].map(version =>
        orders.describe(version).catch((error: unknown) => error),
      );
      for (const turn of order) {
        held[turn - 1].resolve(answers[turn - 1]);
        await told[turn - 1];
      }
      expect(await failureOf(orders.list(ALL))).toMatchObject({ status: 404 });
      expect(lists()).toBe(0);
      expect((await orders.list(ALL)).list).toEqual(EXACT);
    },
  );

  /** Each order two overlapping describes may be answered in, by their turns. */
  const ORDERS: [string, (0 | 1)[]][] = [
    ['before', [1, 0]],
    ['after', [0, 1]],
  ];

  it.each(
    (
      [
        ['names no fields', () => jsonResponse({ model: QueryModels.DATASET })],
        ['names no model', () => jsonResponse({ fields: [] })],
        ['is no JSON', () => new Response('<html>', { status: 200 })],
        [
          'breaks while its body is read',
          () =>
            new Response(
              new ReadableStream<Uint8Array>({
                start(controller) {
                  controller.enqueue(new TextEncoder().encode('{"model":'));
                  controller.error(new TypeError('terminated'));
                },
              }),
              { status: 200, headers: { 'Content-Type': 'application/json' } },
            ),
        ],
      ] as [string, () => Response][]
    ).flatMap(([what, newer]) =>
      ORDERS.map(([when, order]) => [what, when, newer, order] as const),
    ),
  )(
    'reads the descriptor again, rather than round, when a newer describe answered 200 with what %s came %s an uncoded 404 of an older one',
    async (_what, _when, newer, order) => {
      const held = [deferred<Response>(), deferred<Response>()];
      const answers = [unserved(), newer()];
      const { orders, describes } = dataset(
        ...held.map(({ promise }) => promise),
        descriptorOf('v1', true),
      );
      const told = held.map(() => failureOf(orders.describe()));
      for (const turn of order) {
        held[turn].resolve(answers[turn]);
        await told[turn];
      }
      expect((await orders.list(ALL)).list).toEqual(EXACT);
      expect(describes()).toBe(3);
    },
  );

  it.each(ORDERS)(
    'learns nothing of a gateway’s 502 of the code of an unreadable answer that came %s an uncoded 404',
    async (_when, order) => {
      const held = [deferred<Response>(), deferred<Response>()];
      const answers = [
        unserved(),
        problemResponse(502, FrameworkErrorCodes.QUERY_FAILED),
      ];
      const { orders, describes } = dataset(
        ...held.map(({ promise }) => promise),
      );
      const told = held.map(() => failureOf(orders.describe()));
      for (const turn of order) {
        held[turn].resolve(answers[turn]);
        await told[turn];
      }
      // Nothing ever served the descriptor: read without marks, as before.
      expect((await orders.list(ALL)).list).toEqual([
        { id: 'o-1', member: 9007199254740992 },
      ]);
      expect(describes()).toBe(2);
    },
  );

  it.each([true, false])(
    'keeps the descriptor it read when a later read of it cannot be read, its marks any: %s',
    async exact => {
      const { orders, describes } = dataset(
        descriptorOf('v1', exact),
        jsonResponse({ model: QueryModels.DATASET }),
        new Response('<html>', { status: 200 }),
      );
      await orders.describe();
      await failureOf(orders.describe());
      await failureOf(orders.describe());
      expect(orders.readsNumberExactly('member')).toBe(exact);
      await orders.list(ALL);
      expect(describes()).toBe(3);
    },
  );

  it.each([
    ['200 head first', true],
    ['404 first', false],
  ])(
    'waits for an in-flight describe before falling back to unmarked reads when a prefetch gets 404 (%s)',
    async (_label, headFirst) => {
      const describeHead = deferred<Response>();
      const describeBody = deferred<void>();
      const bodyStarted = deferred<void>();
      const prefetch = deferred<Response>();
      const body200 = new Response(
        new ReadableStream<Uint8Array>(
          {
            async pull(controller) {
              bodyStarted.resolve();
              await describeBody.promise;
              controller.enqueue(
                new TextEncoder().encode(
                  JSON.stringify(
                    datasetDescriptor(
                      [
                        { path: 'id', types: [QueryValueTypes.STRING] },
                        { path: 'member', types: [QueryValueTypes.INTEGER] },
                      ],
                      'v1',
                    ),
                  ),
                ),
              );
              controller.close();
            },
          },
          { highWaterMark: 0 },
        ),
        {
          status: 200,
          headers: { 'Content-Type': 'application/json', ETag: '"v1"' },
        },
      );
      const { orders, lists } = dataset(describeHead.promise, prefetch.promise);
      const describing = orders.describe();
      const listing = orders.list(ALL);
      if (headFirst) {
        describeHead.resolve(body200);
        await bodyStarted.promise;
        prefetch.resolve(unserved());
      } else {
        prefetch.resolve(unserved());
        await until(() => lists() === 0);
        describeHead.resolve(body200);
      }
      await Promise.resolve();
      await Promise.resolve();
      // Must not send POST unmarked while describe() is still in flight.
      expect(lists()).toBe(0);
      describeBody.resolve();
      await describing;
      expect((await listing).list).toEqual(EXACT);
    },
  );

  it('does not block a list on an older stalled describe once a newer descriptor with no wide numbers has answered', async () => {
    const staleBody = deferred<void>();
    const staleStarted = deferred<void>();
    const stale = new Response(
      new ReadableStream<Uint8Array>(
        {
          async pull(controller) {
            staleStarted.resolve();
            await staleBody.promise;
            controller.enqueue(
              new TextEncoder().encode(
                JSON.stringify(
                  datasetDescriptor(
                    [{ path: 'id', types: [QueryValueTypes.STRING] }],
                    'v1',
                  ),
                ),
              ),
            );
            controller.close();
          },
        },
        { highWaterMark: 0 },
      ),
      { status: 200, headers: { 'Content-Type': 'application/json' } },
    );
    const newer = deferred<Response>();
    const prefetch = deferred<Response>();
    const { orders, lists } = dataset(stale, newer.promise, prefetch.promise);
    const staleRead = orders.describe();
    await staleStarted.promise;
    const newerRead = orders.describe();
    const waitingList = orders.list(ALL);
    prefetch.resolve(unserved());
    newer.resolve(descriptorOf('v2', false));
    await newerRead;
    // Both a newly started list and the waiting list proceed immediately without waiting for staleRead.
    const immediate = await orders.list(ALL);
    const resumed = await waitingList;
    expect(immediate.list).toEqual([{ id: 'o-1', member: 9007199254740992 }]);
    expect(resumed.list).toEqual([{ id: 'o-1', member: 9007199254740992 }]);
    expect(lists()).toBe(2);
    staleBody.resolve();
    await staleRead;
  });

  it('wakes a waiting list when a newer describe starts and finishes after waiting began while an older describe stays stalled', async () => {
    const staleBody = deferred<void>();
    const staleStarted = deferred<void>();
    const stale = new Response(
      new ReadableStream<Uint8Array>(
        {
          async pull(controller) {
            staleStarted.resolve();
            await staleBody.promise;
            controller.enqueue(
              new TextEncoder().encode(
                JSON.stringify(
                  datasetDescriptor(
                    [{ path: 'id', types: [QueryValueTypes.STRING] }],
                    'v1',
                  ),
                ),
              ),
            );
            controller.close();
          },
        },
        { highWaterMark: 0 },
      ),
      { status: 200, headers: { 'Content-Type': 'application/json' } },
    );
    const prefetch = deferred<Response>();
    const { orders, lists } = dataset(
      stale,
      prefetch.promise,
      descriptorOf('v2', false),
    );
    const staleRead = orders.describe();
    await staleStarted.promise;
    const waitingList = orders.list(ALL);
    prefetch.resolve(unserved());
    await new Promise(resolve => setImmediate(resolve));
    expect(lists()).toBe(0);
    // Start a brand-new describe AFTER waitingList is already parked.
    await orders.describe();
    const resumed = await waitingList;
    expect(resumed.list).toEqual([{ id: 'o-1', member: 9007199254740992 }]);
    expect(lists()).toBe(1);
    staleBody.resolve();
    await staleRead;
  });

  it.each([404, 405])(
    'terminates without livelocking when concurrent lists keep getting uncoded %i after a 304',
    async status => {
      const gates = [
        deferred<Response>(),
        deferred<Response>(),
        deferred<Response>(),
      ];
      const { orders, describes, lists } = dataset(
        new Response(null, { status: 304, headers: { ETag: '"v2"' } }),
        ...gates.map(gate => gate.promise),
      );
      await orders.describe('v2');
      const calls = [
        failureOf(orders.list(ALL)),
        failureOf(orders.list(ALL)),
        failureOf(orders.list(ALL)),
      ];
      for (const gate of gates) {
        gate.resolve(new Response(null, { status }));
        await new Promise(resolve => setImmediate(resolve));
      }
      const errors = await Promise.all(calls);
      for (const error of errors) {
        expect(error).toBeInstanceOf(WowProblemError);
        expect((error as WowProblemError).status).toBe(status);
      }
      // Exactly 1 initial 304 + 3 list prefetches, never an extra retry loop.
      expect(describes()).toBe(4);
      expect(lists()).toBe(0);
    },
  );

  it('still allows concurrent lists on a genuinely unserved gateway once all in-flight describes return 404', async () => {
    const first = deferred<Response>();
    const second = deferred<Response>();
    const { orders, lists } = dataset(first.promise, second.promise);
    const listA = orders.list(ALL);
    const listB = orders.list(ALL);
    first.resolve(unserved());
    await new Promise(resolve => setImmediate(resolve));
    expect(lists()).toBe(0);
    second.resolve(unserved());
    const [a, b] = await Promise.all([listA, listB]);
    expect(a.list).toEqual([{ id: 'o-1', member: 9007199254740992 }]);
    expect(b.list).toEqual([{ id: 'o-1', member: 9007199254740992 }]);
  });

  it('aborts a list waiting on an in-flight describe immediately when its own signal aborts', async () => {
    const slow = deferred<Response>();
    const prefetch = deferred<Response>();
    const { orders, lists } = dataset(slow.promise, prefetch.promise);
    const describing = orders.describe().catch(() => undefined);
    const ac = new AbortController();
    const reason = new Error('caller-stopped');
    const waiting = deferred<void>();
    const origAdd = ac.signal.addEventListener.bind(ac.signal);
    let listens = 0;
    ac.signal.addEventListener = ((
      ...args: Parameters<AbortSignal['addEventListener']>
    ) => {
      origAdd(...args);
      // 1st listener is fetcher's; 2nd is waitSettled's once prefetch 404s.
      if (++listens === 2) waiting.resolve();
    }) as AbortSignal['addEventListener'];
    const listing = failureOf(orders.list(ALL, { signal: ac.signal }));
    prefetch.resolve(unserved());
    await waiting.promise;
    ac.abort(reason);
    expect(await listing).toBe(reason);
    expect(lists()).toBe(0);
    slow.resolve(descriptorOf('v1', true));
    await describing;
  });

  it('rejects a list aborted with an uncoded 404 of another request as it reads the descriptor, though another describe read it', async () => {
    const { orders, describes, lists } = dataset(
      request => hangUntilAborted(request) as Promise<never>,
      descriptorOf('v1', true),
    );
    const foreign = new WowProblemError({
      type: 'about:blank',
      title: 'Not served',
      status: 404,
    });
    const abort = new AbortController();
    const pending = failureOf(orders.list(ALL, { signal: abort.signal }));
    await until(() => expect(describes()).toBe(1));
    await orders.describe();
    abort.abort(foreign);
    expect(await pending).toBe(foreign);
    expect(lists()).toBe(0);
  });

  it.each<[string, number, 'describe' | 'list']>([
    ['a describe', 404, 'describe'],
    ['a describe', 405, 'describe'],
    ['a list that reads the descriptor first', 404, 'list'],
  ])(
    'learns nothing from %s aborted with an uncoded %i of another request',
    async (_label, status, operation) => {
      const { orders, describes, lists } = dataset(
        request => hangUntilAborted(request) as Promise<never>,
        descriptorOf('v1', true),
      );
      const foreign = new WowProblemError({
        type: 'about:blank',
        title: 'Not served',
        status,
      });
      const abort = new AbortController();
      const options = { signal: abort.signal };
      const pending = failureOf(
        operation === 'list'
          ? orders.list(ALL, options)
          : orders.describe(undefined, options),
      );
      await until(() => expect(describes()).toBe(1));
      abort.abort(foreign);
      expect(await pending).toBe(foreign);
      expect(lists()).toBe(0);

      expect((await orders.list(ALL)).list).toEqual(EXACT);
      expect(describes()).toBe(2);
    },
  );

  it.each<[string, (0 | 1)[], number]>([
    ['after', [0, 1], 3],
    ['before', [1, 0], 4],
  ])(
    'reads what a stream resumes from by the descriptor described since, its 304 answered %s it',
    async (_label, order, describes) => {
      const held = [deferred<Response>(), deferred<Response>()];
      const answers = [descriptorOf('v2', true), notModified('v2')];
      const described: (Response | Promise<Response>)[] = [
        descriptorOf('v1', false),
        ...held.map(({ promise }) => promise),
        descriptorOf('v2', true),
      ];
      const sent = { GET: 0, POST: 0 };
      stubFetch(({ method }) => {
        const asked = sent[method as 'GET' | 'POST']++;
        if (method === 'GET') return described[asked];
        const wide = (id: string) =>
          `id:${id}\nevent:row\ndata:{"id":"${id}","member":9007199254740993}\n\n`;
        return sseResponse(asked === 0 ? wide('p1') + HELD : wide('p2') + END);
      });
      const orders = new DatasetClient(client()).dataset('shop', 'orders');
      const reader = (await orders.stream(ALL)).getReader();

      const told = [orders.describe(), orders.describe('v2')];
      for (const turn of order) {
        held[turn].resolve(answers[turn]);
        await told[turn];
      }
      // v1 did not say that `member` is an integer; v2 does.
      expect((await reader.read()).value).toEqual({
        id: 'p1',
        member: 9007199254740992,
      });
      expect((await reader.read()).value).toEqual({
        id: 'p2',
        member: '9007199254740993',
      });
      expect((await reader.read()).done).toBe(true);
      expect(sent).toEqual({ GET: describes, POST: 2 });
    },
  );

  it.each([
    FrameworkErrorCodes.QUERY_NOT_FOUND,
    FrameworkErrorCodes.AGGREGATE_NOT_FOUND,
  ])(
    'rejects a single aborted with the %s of another query, rather than answer no match',
    async code => {
      const { requests } = stubFetch(hangUntilAborted);
      const foreign = problemNaming(code, { status: 404 });
      const told: ReadFreshness[] = [];
      const abort = new AbortController();
      const pending = failureOf(
        new SnapshotQueryClient(PRODUCT, client()).single(ALL, {
          signal: abort.signal,
          onFreshness: freshness => told.push(freshness),
        }),
      );
      await until(() => expect(requests).toHaveLength(1));
      abort.abort(foreign);
      expect(await pending).toBe(foreign);
      expect(told).toEqual([]);
    },
  );

  it.each<[string, (signal: AbortSignal) => Promise<unknown>]>([
    [
      'find',
      signal => new StateClient(PRODUCT, client()).find('p1', { signal }),
    ],
    [
      'findOwn',
      signal => new OwnStateClient(PRODUCT, client()).findOwn({ signal }),
    ],
  ])(
    'rejects a %s aborted with the not-found of another read, rather than answer that there is none',
    async (_label, find) => {
      const { requests } = stubFetch(hangUntilAborted);
      const foreign = problemNaming(FrameworkErrorCodes.AGGREGATE_NOT_FOUND, {
        status: 404,
      });
      const abort = new AbortController();
      const pending = failureOf(find(abort.signal));
      await until(() => expect(requests).toHaveLength(1));
      abort.abort(foreign);
      expect(await pending).toBe(foreign);
    },
  );
});

describe('4. stream freshness deterioration visibility', () => {
  it('reports strictly worse freshness on resumed stream responses using total order current < unknown < rebuilding < behind', async () => {
    const events: string[] = [];
    let call = 0;
    stubFetch(() => {
      call += 1;
      if (call === 1) {
        return sseWithFreshness(
          'id:p1\nevent:row\ndata:{"id":"p1"}\n\n' +
            'event:end\ndata:{"reason":"hold-expired","resumable":true}\n\n',
          'current',
        );
      }
      if (call === 2) {
        return sseWithFreshness(
          'id:p2\nevent:row\ndata:{"id":"p2"}\n\n' +
            'event:end\ndata:{"reason":"hold-expired","resumable":true}\n\n',
          'rebuilding',
        );
      }
      if (call === 3) {
        return sseWithFreshness(
          'id:p3\nevent:row\ndata:{"id":"p3"}\n\n' +
            'event:end\ndata:{"reason":"hold-expired","resumable":true}\n\n',
          'behind',
        );
      }
      // Improvement back to rebuilding or current must stay silent.
      return sseWithFreshness(
        'id:p4\nevent:row\ndata:{"id":"p4"}\n\n' +
          'event:end\ndata:{"reason":"complete","resumable":false}\n\n',
        'rebuilding',
      );
    });

    const queries = new SnapshotQueryClient(PRODUCT, client());
    const stream = await queries.streamRows(ALL, {
      onFreshness: value => {
        events.push(`freshness:${value}`);
      },
    });
    // Row by row, as they come: a row noted after the last was read proves no order.
    for await (const item of stream) events.push(`row:${item.position}`);

    // Each deteriorated freshness is told strictly before the rows of its own response.
    const rowsAnd = (told: string) =>
      events.filter(entry => entry.startsWith('row:') || entry === told);
    expect(rowsAnd('freshness:current')[0]).toBe('freshness:current');
    expect(events.filter(entry => entry.startsWith('freshness:'))).toEqual([
      'freshness:current',
      'freshness:rebuilding',
      'freshness:behind',
    ]);
    expect(rowsAnd('').join()).toBe('row:p1,row:p2,row:p3,row:p4');
    expect(events.indexOf('freshness:rebuilding')).toBeLessThan(
      events.indexOf('row:p2'),
    );
    expect(events.indexOf('freshness:behind')).toBeLessThan(
      events.indexOf('row:p3'),
    );
  });

  it.each<[ReadFreshness[], ReadFreshness[]]>([
    [
      ['current', 'unknown', 'rebuilding', 'behind'],
      ['current', 'unknown', 'rebuilding', 'behind'],
    ],
    [
      ['current', 'unknown', 'behind'],
      ['current', 'unknown', 'behind'],
    ],
    [
      ['current', 'current', 'rebuilding', 'unknown', 'current'],
      ['current', 'rebuilding'],
    ],
    [['behind', 'rebuilding'], ['behind']],
    [['behind', 'behind'], ['behind']],
    [['rebuilding', 'current'], ['rebuilding']],
    [
      ['rebuilding', 'current', 'behind'],
      ['rebuilding', 'behind'],
    ],
  ])('of answers %j tells %j, each before its rows', async (sent, told) => {
    let at = 0;
    stubFetch(() => {
      const freshness = sent[at++];
      return sseWithFreshness(
        row(`p${at}`) + (at < sent.length ? HELD : END),
        freshness,
      );
    });
    const events: string[] = [];
    const stream = await new SnapshotQueryClient(PRODUCT, client()).streamRows(
      ALL,
      { onFreshness: freshness => events.push(freshness) },
    );
    for await (const { position } of stream) events.push(position!);

    expect(events.filter(event => !/^p\d$/.test(event))).toEqual(told);
    expect(events.filter(event => /^p\d$/.test(event))).toEqual(
      sent.map((_, index) => `p${index + 1}`),
    );
    for (const freshness of told) {
      expect(events.indexOf(freshness)).toBeLessThan(
        events.indexOf(`p${sent.indexOf(freshness) + 1}`),
      );
    }
  });

  const freshly = (freshness: ReadFreshness, contentType: string) => ({
    'Content-Type': contentType,
    [WowHeaders.FRESHNESS]: freshness,
  });

  it('fails the stream with what its observer throws of a resumed answer, lets that answer go and asks no more', async () => {
    const resumed = heldOpen(row('p2'), freshly('behind', 'text/event-stream'));
    const { requests } = stubFetch(() =>
      requests.length === 1
        ? sseWithFreshness(row('p1') + HELD, 'current')
        : resumed.response,
    );
    const thrown = new Error('Too old to show.');
    const { read, failure } = await drain(
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(ALL, {
        resume: { maxAttempts: 5, backoffMs: 0 },
        onFreshness: freshness => {
          if (freshness === 'behind') throw thrown;
        },
      }),
    );
    expect(read.map(item => item.position)).toEqual(['p1']);
    expect(failure).toBe(thrown);
    await until(() => expect(resumed.cancelled()).toBe(true));
    expect(requests).toHaveLength(2);
  });

  it('tells nothing of a resumed answer that is no event stream', async () => {
    const { requests } = stubFetch(() =>
      requests.length === 1
        ? sseWithFreshness(row('p1') + HELD, 'current')
        : new Response('[]', {
            headers: freshly('behind', 'application/json'),
          }),
    );
    const told: ReadFreshness[] = [];
    const { failure } = await drain(
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(ALL, {
        onFreshness: freshness => told.push(freshness),
      }),
    );
    expect(failure).toMatchObject({
      status: 502,
      code: FrameworkErrorCodes.QUERY_FAILED,
    });
    expect(told).toEqual(['current']);
    expect(requests).toHaveLength(2);
  });

  it('tells nothing of a resumed answer that came after the stream was cancelled', async () => {
    const resumed = heldOpen(row('p2'), freshly('behind', 'text/event-stream'));
    const held = deferred<Response>();
    const { requests } = stubFetch(() =>
      requests.length === 1
        ? sseWithFreshness(row('p1') + HELD, 'current')
        : held.promise,
    );
    const told: ReadFreshness[] = [];
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(ALL, {
        onFreshness: freshness => told.push(freshness),
      })
    ).getReader();
    await reader.read();
    await until(() => expect(requests).toHaveLength(2));
    await reader.cancel();
    held.resolve(resumed.response);
    await until(() => expect(resumed.cancelled()).toBe(true));
    expect(told).toEqual(['current']);
  });
});

describe('5. mixed, empty, missing, and repeated SSE positions', () => {
  it('never lets an unpositioned row inherit the previous event id and refuses to resume after an unpositioned row', async () => {
    const { requests } = stubFetch(() =>
      sseResponse(
        'id:p1\nevent:row\ndata:{"id":"r1"}\n\n' +
          'event:row\ndata:{"id":"r2"}\n\n',
      ),
    );
    const queries = new SnapshotQueryClient(PRODUCT, client());
    const stream = await queries.streamRows({ ...ALL, limit: 3 });
    const received: Array<{ row: unknown; position?: string }> = [];
    const failure = await (async () => {
      for await (const item of stream) received.push(item);
    })().catch((error: unknown) => error);

    expect(received).toEqual([
      { row: { id: 'r1' }, position: 'p1' },
      { row: { id: 'r2' } },
    ]);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect((failure as WowProblemError).code).toBe(
      FrameworkErrorCodes.PEER_UNAVAILABLE,
    );
    // Must NOT reconnect with stale Last-Event-ID: p1 and duplicate r2.
    expect(requests).toHaveLength(1);
  });

  it('clears resumability when a row carries an empty id: field', async () => {
    const { requests } = stubFetch(() =>
      sseResponse(
        'id:p1\nevent:row\ndata:{"id":"r1"}\n\n' +
          'id:\nevent:row\ndata:{"id":"r2"}\n\n',
      ),
    );
    const queries = new SnapshotQueryClient(PRODUCT, client());
    const stream = await queries.streamRows(ALL);
    const received: Array<{ row: unknown; position?: string }> = [];
    const failure = await (async () => {
      for await (const item of stream) received.push(item);
    })().catch((error: unknown) => error);

    expect(received).toEqual([
      { row: { id: 'r1' }, position: 'p1' },
      { row: { id: 'r2' } },
    ]);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(requests).toHaveLength(1);
  });

  it('fails immediately with non-retryable 502 wow.query.failed when a stream repeats a position', async () => {
    const { requests } = stubFetch(() =>
      sseResponse(
        'id:p1\nevent:row\ndata:{"id":"r1"}\n\n' +
          'id:p1\nevent:row\ndata:{"id":"r2"}\n\n' +
          'event:end\ndata:{"reason":"complete","resumable":false}\n\n',
      ),
    );
    const queries = new SnapshotQueryClient(PRODUCT, client());
    const stream = await queries.streamRows(ALL);
    const received: Array<{ row: unknown; position?: string }> = [];
    const failure = await (async () => {
      for await (const item of stream) received.push(item);
    })().catch((error: unknown) => error);

    expect(received).toEqual([{ row: { id: 'r1' }, position: 'p1' }]);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      status: 502,
      code: FrameworkErrorCodes.QUERY_FAILED,
      retry: 'none',
    });
    expect(requests).toHaveLength(1);
  });

  /** `text`, sent `size` bytes at a time. */
  function chunked(text: string, size: number): Response {
    const bytes = new TextEncoder().encode(text);
    let at = 0;
    return new Response(
      new ReadableStream<Uint8Array>({
        pull(controller) {
          if (at >= bytes.length) controller.close();
          else controller.enqueue(bytes.slice(at, (at += size)));
        },
      }),
      { headers: { 'Content-Type': 'text/event-stream' } },
    );
  }

  // In turn, so that no CR is followed by a LF that ends a line of its own.
  const MIXED = ['\r\n', '\n', '\r'];
  const LINE_ENDS: [string, (at: number) => string][] = [
    ['LF', () => '\n'],
    ['CR', () => '\r'],
    ['CRLF', () => '\r\n'],
    ['mixed', at => MIXED[at % MIXED.length]],
  ];

  describe.each(LINE_ENDS)('with %s line ends', (_label, lineEnd) => {
    it.each<[number, string, string]>([
      [1, 'no byte order mark', ''],
      [1, 'a byte order mark', '\uFEFF'],
      [7, 'a byte order mark', '\uFEFF'],
      [65_536, 'no byte order mark', ''],
      [65_536, 'a byte order mark', '\uFEFF'],
    ])(
      'gives each row the position of its own event alone, read by %i bytes with %s',
      async (size, _mark, mark) => {
        let line = 0;
        const text = (
          mark +
          row('p1') +
          unpositioned('after a row') +
          'id:p2\nevent:newer\ndata:{}\n\n' +
          unpositioned('after an event it does not know') +
          'id:p3\n\n' +
          unpositioned('after an event with no data') +
          ':keep-alive\n\n\n' +
          unpositioned('after a comment') +
          row('p4') +
          'id:\n' +
          unpositioned('with an empty id') +
          row('p5') +
          'id\n' +
          unpositioned('with an id of no colon') +
          'event:row\ndata:{"id":\ndata:"p6: é"}\nid:p6\n\n' +
          END
        ).replace(/\n/g, () => lineEnd(line++));
        stubFetch(() => chunked(text, size));
        const { read, failure } = await drain(
          await new SnapshotQueryClient(PRODUCT, client()).streamRows(ALL),
        );
        expect(failure).toBeUndefined();
        expect(read).toEqual([
          { row: { id: 'p1' }, position: 'p1' },
          { row: { id: 'after a row' } },
          { row: { id: 'after an event it does not know' } },
          { row: { id: 'after an event with no data' } },
          { row: { id: 'after a comment' } },
          { row: { id: 'p4' }, position: 'p4' },
          { row: { id: 'with an empty id' } },
          { row: { id: 'p5' }, position: 'p5' },
          { row: { id: 'with an id of no colon' } },
          { row: { id: 'p6: é' }, position: 'p6' },
        ]);
      },
    );
  });

  const lastEventIds = (requests: SentRequest[]) =>
    requests.map(sent => sent.headers.get(WowHeaders.LAST_EVENT_ID));

  it('resumes after the last row when it has a position, whatever came before it', async () => {
    const { requests } = stubFetch(() =>
      sseResponse(
        requests.length === 1
          ? unpositioned('r1') + row('p2')
          : row('p3') + END,
      ),
    );
    const { read, failure } = await drain(
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(
        { ...ALL, limit: 5 },
        { resume: { backoffMs: 0 } },
      ),
    );
    expect(failure).toBeUndefined();
    expect(read.map(item => item.position)).toEqual([undefined, 'p2', 'p3']);
    expect(lastEventIds(requests)).toEqual([null, 'p2']);
    expect(requests.map(sent => (sent.body as ListQuery).limit)).toEqual([
      5, 3,
    ]);
  });

  it.each<[string, string]>([
    ['the server ends it to be resumed', HELD],
    ['it is cut off', ''],
  ])(
    'never resumes past a row without a position when %s',
    async (_label, end) => {
      const { requests } = stubFetch(() =>
        sseResponse(row('p1') + unpositioned('r2') + end),
      );
      const { read, failure } = await drain(
        await new SnapshotQueryClient(PRODUCT, client()).streamRows({
          ...ALL,
          limit: 3,
        }),
      );
      expect(read.map(item => item.position)).toEqual(['p1', undefined]);
      expect(failure).toBeInstanceOf(Error);
      expect(requests).toHaveLength(1);
    },
  );

  it.each<[string, string, number | undefined, string[]]>([
    ['its first row', unpositioned('r1'), 1, []],
    ['its first row, with no limit', unpositioned('r1'), undefined, []],
    ['a later one', row('p1') + unpositioned('r2') + HELD, 3, ['p1']],
  ])(
    'fails at once a stream it was started after a position when %s has none, which it does not deliver or count',
    async (_label, text, limit, expected) => {
      const { requests } = stubFetch(() => sseResponse(text + END));
      const { read, failure } = await drain(
        await new SnapshotQueryClient(PRODUCT, client()).streamRows(
          { ...ALL, ...(limit === undefined ? {} : { limit }) },
          { resume: { lastEventId: 'opaque' } },
        ),
      );
      expect(read.map(item => item.position)).toEqual(expected);
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
      expect((failure as Error).message).not.toContain('opaque');
      expect(requests).toHaveLength(1);
    },
  );

  it('takes an empty position to start after for none', async () => {
    stubFetch(() => sseResponse(unpositioned('r1') + row('p2') + END));
    const { read, failure } = await drain(
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(ALL, {
        resume: { lastEventId: '' },
      }),
    );
    expect(failure).toBeUndefined();
    expect(read).toEqual([
      { row: { id: 'r1' } },
      { row: { id: 'p2' }, position: 'p2' },
    ]);
  });

  it.each<[string, string[], string[], StreamOptions]>([
    [
      'the last one read, on resuming',
      [row('sk-1') + row('sk-2') + HELD, row('sk-2') + END],
      ['sk-1', 'sk-2'],
      {},
    ],
    [
      'the first one read, on resuming',
      [row('sk-1') + row('sk-2') + HELD, row('sk-1') + END],
      ['sk-1', 'sk-2'],
      {},
    ],
    [
      'the one the stream was started after',
      [row('sk-1') + END],
      [],
      { resume: { lastEventId: 'sk-1' } },
    ],
    [
      'the last one read, past a row without one',
      [row('sk-1') + row('sk-2') + unpositioned('r') + row('sk-2') + END],
      ['sk-1', 'sk-2', 'r'],
      {},
    ],
  ])(
    'fails at once on a row at %s, which it does not repeat',
    async (_label, answers, expected, options) => {
      const { requests } = stubFetch(() =>
        sseResponse(answers[requests.length - 1]),
      );
      const { read, failure } = await drain(
        await new SnapshotQueryClient(PRODUCT, client()).streamRows(
          ALL,
          options,
        ),
      );
      expect(read.map(item => (item.row as { id?: string }).id)).toEqual(
        expected,
      );
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
      // A position is an opaque token of the server's: no error shows it.
      expect((failure as Error).message).not.toContain('sk-');
      expect(requests).toHaveLength(answers.length);
    },
  );

  const REPEATED = 'its position was read before.';

  it.each<[string, string[], string[], string, StreamOptions]>([
    [
      'a position between the first and the last',
      [row('p1') + row('p2') + row('p3') + HELD, row('p2') + row('p3')],
      ['p1', 'p2', 'p3'],
      REPEATED,
      {},
    ],
    [
      'the position the stream was started after',
      [row('p1') + HELD, row('p0') + END],
      ['p1'],
      REPEATED,
      { resume: { lastEventId: 'p0' } },
    ],
    [
      'a row without a position',
      [
        unpositioned('a') + row('b') + HELD,
        unpositioned('a') + row('b') + row('c') + END,
      ],
      ['a', 'b'],
      'a resumed stream row is missing its position.',
      {},
    ],
  ])(
    'fails at once a resumed stream that starts over at %s, before it repeats a row or its limit counts one twice',
    async (_label, answers, expected, reason, options) => {
      for (const limit of [6, undefined]) {
        const { requests } = stubFetch(() =>
          sseResponse(answers[requests.length - 1]),
        );
        const { read, failure } = await drain(
          await new SnapshotQueryClient(PRODUCT, client()).streamRows(
            { ...ALL, ...(limit === undefined ? {} : { limit }) },
            options,
          ),
        );
        expect(read.map(item => (item.row as { id?: string }).id)).toEqual(
          expected,
        );
        expect(failure).toBeInstanceOf(WowProblemError);
        expect(failure).toMatchObject({
          status: 502,
          code: FrameworkErrorCodes.QUERY_FAILED,
          retry: 'none',
        });
        expect((failure as Error).message).toContain(reason);
        expect(requests).toHaveLength(2);
      }
    },
  );

  describe.each<[string, { limit?: number }]>([
    ['without a limit', {}],
    ['with a limit', { limit: 20_000 }],
  ])('%s', (_limited, bounded) => {
    it.each<[string, string, string[]]>([
      ['the first one', row('p1'), []],
      ['the one it was started after', row('p0'), []],
      ['the last one', row('p10002'), []],
      [
        'the fourth one, of the last 10,000 (but not the second, which it forgot),',
        row('p2') + row('p4'),
        ['p2'],
      ],
    ])(
      'reads a stream longer than the positions it remembers, and still refuses %s again',
      async (_label, again, forgotten) => {
        const many = Array.from({ length: 10_002 }, (_, at) => `p${at + 1}`);
        const { requests } = stubFetch(() =>
          sseResponse(
            requests.length === 1 ? many.map(row).join('') + HELD : again + END,
          ),
        );
        const { read, failure } = await drain(
          await new SnapshotQueryClient(PRODUCT, client()).streamRows(
            { ...ALL, ...bounded },
            { resume: { lastEventId: 'p0' } },
          ),
        );
        expect(read).toHaveLength(many.length + forgotten.length);
        expect(read.slice(many.length).map(item => item.position)).toEqual(
          forgotten,
        );
        expect(failure).toMatchObject({ status: 502, retry: 'none' });
        expect((failure as Error).message).toContain(REPEATED);
      },
    );
  });
});

describe('6. missing or null exact in paginated answers', () => {
  it.each<[string, Record<string, unknown>, boolean]>([
    ['missing exact', { list: [], total: 42 }, false],
    ['null exact', { list: [], total: 42, exact: null }, false],
    ['explicit false', { list: [], total: 42, exact: false }, false],
    ['explicit true', { list: [], total: 42, exact: true }, true],
    [
      'null total with exact true',
      { list: [], total: null, exact: true },
      false,
    ],
  ])(
    'normalizes %s so missing/null exact is never promoted to true',
    async (_label, body, expectedExact) => {
      stubFetch(() => jsonResponse(body));
      const queries = new SnapshotQueryClient(PRODUCT, client());
      const page = await queries.paged(ALL);
      expect(page.exact).toBe(expectedExact);
      // Nothing else of the page changes.
      expect(page).toEqual({ ...body, exact: expectedExact });
    },
  );

  it.each([['yes'], [1], [[]], [{}]])(
    'refuses a page whose exact is %j, which says neither',
    async exact => {
      stubFetch(() => jsonResponse({ list: [], total: 42, exact }));
      const queries = new SnapshotQueryClient(PRODUCT, client());
      expect(await failureOf(queries.paged(ALL))).toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
    },
  );
});

describe('7. missing or null ref.id on command success', () => {
  it.each<[string, Record<string, unknown>]>([
    [
      'null ref.id',
      { ...result('succeeded'), ref: { ...result('succeeded').ref, id: null } },
    ],
    [
      'missing ref.id',
      {
        ...result('succeeded'),
        ref: {
          type: result('succeeded').ref.type,
          tenantId: result('succeeded').ref.tenantId,
        },
      },
    ],
  ])(
    'reports JSON and SSE command success with %s as wow.command.unknown preserving requestId',
    async (_label, payload) => {
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });

      // JSON wait()
      stubFetch(() => jsonResponse(payload));
      const waitErr = await commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-noid-wait',
        })
        .catch((error: unknown) => error);
      expect(waitErr).toBeInstanceOf(WowProblemError);
      expect(waitErr).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
      expect(requestIdOf(waitErr)).toBe('req-noid-wait');

      // JSON send()
      stubFetch(() => jsonResponse(payload));
      const sendErr = await commands
        .send({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-noid-send',
        })
        .catch((error: unknown) => error);
      expect(sendErr).toBeInstanceOf(WowProblemError);
      expect(requestIdOf(sendErr)).toBe('req-noid-send');

      // SSE stream()
      stubFetch(() =>
        sseResponse(
          `event:committed\ndata:${JSON.stringify(payload)}\n\n${END}`,
        ),
      );
      const sseErr = await commands
        .stream({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-noid-sse',
        })
        .then(readAll)
        .catch((error: unknown) => error);
      expect(sseErr).toBeInstanceOf(WowProblemError);
      expect(sseErr).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
      expect(requestIdOf(sseErr)).toBe('req-noid-sse');
    },
  );

  it('still accepts admission refusal with null ref.id', async () => {
    const refused = {
      ...result('rejected'),
      ref: { ...result('rejected').ref, id: null },
    };
    stubFetch(() =>
      problemResponse(400, 'wow.command.invalid', { result: refused }),
    );
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
    const failure = await commands
      .wait({
        command: 'eshop-catalog.product.CreateProduct',
        requestId: 'req-refused-null',
      })
      .catch((error: unknown) => error);
    expect(failure).not.toBeInstanceOf(WowProblemError);
    expect(requestIdOf(failure)).toBe('req-refused-null');
  });

  /** A result of `status` whose ref names the aggregate `id`, none when `undefined`. */
  function resultOf(status: string, id: unknown): Record<string, unknown> {
    const base = result(status as CommandResult['status']);
    const { type, tenantId } = base.ref;
    return {
      ...base,
      ref: { type, tenantId, ...(id === undefined ? {} : { id }) },
    };
  }

  const X = { command: 'c.a.X', aggregateId: '1' };
  const commands = () =>
    new CommandClient(client(), { manifest: TEST_MANIFEST });

  it.each([[undefined], [null], [''], ['  '], ['(none)'], [42]])(
    'takes no success whose ref.id is %j for an answer',
    async id => {
      const payload = resultOf('succeeded', id);
      stubFetch(() => jsonResponse(payload));
      expectUnknown(
        await failureOf(commands().wait({ ...X, requestId: 'no-id-1' })),
        'no-id-1',
      );
      expectUnknown(
        await failureOf(commands().send({ ...X, requestId: 'no-id-2' })),
        'no-id-2',
      );
      // Answered whole, no event stream.
      expectUnknown(
        await failureOf(
          commands()
            .stream({ ...X, requestId: 'no-id-3' })
            .then(readAll),
        ),
        'no-id-3',
      );
      stubFetch(() =>
        sseResponse(
          `event:committed\ndata:${JSON.stringify(payload)}\n\n${END}`,
        ),
      );
      expectUnknown(
        await failureOf(
          commands()
            .stream({ ...X, requestId: 'no-id-4' })
            .then(readAll),
        ),
        'no-id-4',
      );
      expect(settlesCommand(payload)).toBe(false);

      // Nor does a problem that carries it settle the command.
      stubFetch(() =>
        problemResponse(409, 'c.a.conflict', { result: payload }),
      );
      const refused = (await failureOf(
        commands().wait({ ...X, requestId: 'no-id-5' }),
      )) as WowProblemError;
      expect(refused).toBeInstanceOf(WowProblemError);
      expect(refused.result).toBeUndefined();
      expect(refused.problem.resultUnreadable).toBe(true);
      expect(requestIdOf(refused)).toBe('no-id-5');
      expect(mayHaveCommitted(refused)).toBe(true);
      expect(settlesCommand(refused)).toBe(false);
    },
  );

  // `postponed` stands for a status a newer service adds.
  it.each(
    ['rejected', 'failed', 'postponed'].flatMap(
      (status): [string, null | undefined][] => [
        [status, null],
        [status, undefined],
      ],
    ),
  )(
    'still reads a %s result whose ref.id is %j: none was chosen',
    async (status, id) => {
      const payload = resultOf(status, id);
      for (const answer of [
        () => jsonResponse(payload),
        () =>
          sseResponse(
            `event:committed\ndata:${JSON.stringify(payload)}\n\n${END}`,
          ),
      ]) {
        stubFetch(answer);
        expect(await commands().stream(X).then(readAll)).toEqual([payload]);
      }
      stubFetch(() => problemResponse(400, 'c.a.refused', { result: payload }));
      const refused = (await failureOf(commands().wait(X))) as
        WowProblemError | CommandRejectedError;
      expect(refused).toBeInstanceOf(
        status === 'rejected' ? CommandRejectedError : WowProblemError,
      );
      expect(refused.result).toEqual(payload);
      expect(refused.problem?.resultUnreadable).toBeUndefined();
    },
  );

  it('reads a success that names its aggregate', async () => {
    const payload = resultOf('succeeded', 'p1');
    stubFetch(() => jsonResponse(payload));
    await expect(commands().wait(X)).resolves.toEqual(payload);
  });
});

/** Every way a {@link CommandClient} sends a command. */
const SENDS: [
  string,
  (commands: CommandClient, request: CommandRequest) => Promise<unknown>,
][] = [
  ['wait', (commands, request) => commands.wait(request)],
  ['send', (commands, request) => commands.send(request)],
  ['stream', (commands, request) => commands.stream(request)],
];

describe('8. commands that were never sent', () => {
  const X = { command: 'c.a.X', aggregateId: '1' };
  const badGateway = () => new Response('Bad Gateway', { status: 502 });

  it.each(SENDS)(
    'tells that a %s whose Manifest read a gateway answered 502 committed nothing',
    async (_label, sending) => {
      const { requests } = stubFetch(badGateway);
      const unrouted = new CommandClient(client());
      const ids = ['unrouted-1', 'unrouted-2'];
      const failures = await Promise.all(
        ids.map(requestId => failureOf(sending(unrouted, { ...X, requestId }))),
      );
      expect(requests.map(({ url }) => new URL(url).pathname)).toEqual([
        '/wow/manifest',
      ]);
      expect(failures.map(requestIdOf)).toEqual(ids);
      for (const failure of failures) {
        expect(failure).toBeInstanceOf(WowProblemError);
        expect(failure).toMatchObject({ status: 502 });
        expect(mayHaveCommitted(failure)).toBe(false);
        expect(settlesCommand(failure)).toBe(false);
      }

      // The same answer to the command itself leaves its outcome open.
      const routed = new CommandClient(client(), { manifest: TEST_MANIFEST });
      const answered = await failureOf(sending(routed, X));
      expect(answered).toMatchObject({ status: 502 });
      expect(mayHaveCommitted(answered)).toBe(true);
    },
  );

  it.each<[string, string, Partial<Problem>]>([
    [
      'the voided request of a command',
      FrameworkErrorCodes.COMMAND_REQUEST_VOIDED,
      {},
    ],
    [
      'a failure after a command',
      FrameworkErrorCodes.COMMAND_FAILED,
      { retry: 'none', result: result('failed', 'handled') },
    ],
    [
      'the rejection of a command',
      'wow.command.rejected',
      { retry: 'none', result: result('rejected') },
    ],
  ])(
    'takes a Manifest read answered 503 with %s for no answer to its command',
    async (_label, code, extra) => {
      const { requests } = stubFetch(() => problemResponse(503, code, extra));
      for (const [, sending] of SENDS) {
        const failure = await failureOf(
          sending(new CommandClient(client()), {
            ...X,
            requestId: 'unrouted-3',
            throwOnFailed: true,
          }),
        );
        expect(failure).toBeInstanceOf(WowProblemError);
        expect(failure).toMatchObject({ status: 503, code });
        expect(failure).not.toBeInstanceOf(CommandFailedError);
        expect(failure).not.toBeInstanceOf(CommandRejectedError);
        expect(requestIdOf(failure)).toBe('unrouted-3');
        expect(mayHaveCommitted(failure)).toBe(false);
        expect(settlesCommand(failure)).toBe(false);
        expect(failedAfterCommand(failure)).toBe(false);
      }
      expect(requests.map(({ url }) => new URL(url).pathname)).toEqual(
        SENDS.map(() => '/wow/manifest'),
      );
    },
  );

  it('leaves the open outcome of another command open that a Manifest read was aborted with', async () => {
    const { requests } = stubFetch(hangUntilAborted);
    const open = problemNaming(FrameworkErrorCodes.COMMAND_UNKNOWN, {
      status: 503,
    });
    const abort = new AbortController();
    const pending = failureOf(
      new CommandClient(client()).wait({
        ...X,
        requestId: 'reading',
        signal: abort.signal,
      }),
    );
    await until(() => expect(requests).toHaveLength(1));
    abort.abort(open);
    expectOwnAbort(await pending, open, 'reading');
    expect(mayHaveCommitted(open)).toBe(true);
  });

  it('keeps the copy of a problem that kept its command from being sent one that committed nothing', async () => {
    const shared = new WowProblemError({
      type: 'about:blank',
      title: 'Bad Gateway',
      status: 502,
    });
    markUnsent(shared);
    const failing = (requestId: string) =>
      failureOf(
        withRequestId(requestId, undefined, () => Promise.reject(shared)),
      );
    expect(await failing('first')).toBe(shared);
    const copy = await failing('second');
    expect(copy).not.toBe(shared);
    expect(mayHaveCommitted(copy)).toBe(false);
    // What is no object is no answer either way.
    markUnsent('down');
    expect(mayHaveCommitted('down')).toBe(false);
  });

  it.each(SENDS)(
    'sends nothing for a %s whose body aborts it as it is written',
    async (_label, sending) => {
      const { requests } = stubFetch(() => jsonResponse(result()));
      const abort = new AbortController();
      const reason = new Error('left');
      const failure = await failureOf(
        sending(new CommandClient(client(), { manifest: TEST_MANIFEST }), {
          ...X,
          requestId: 'written-1',
          signal: abort.signal,
          body: {
            toJSON() {
              abort.abort(reason);
              return {};
            },
          },
        }),
      );
      expect(requests).toHaveLength(0);
      expectOwnAbort(failure, reason, 'written-1');
    },
  );

  it.each<[string, (typeof SENDS)[number][1], Partial<CommandRequest>]>([
    ['a send that waits for more', SENDS[1][1], { wait: WaitPlan.COMMITTED }],
    ...SENDS.map(
      ([name, sending]): [string, typeof sending, Partial<CommandRequest>] => [
        `a ${name} of no timeout`,
        sending,
        { timeout: 0 },
      ],
    ),
  ])(
    'rejects %s with a refusal that carries its request id',
    async (_label, sending, plan) => {
      const { requests } = stubFetch(() => jsonResponse(result()));
      const failure = await failureOf(
        sending(new CommandClient(client(), { manifest: TEST_MANIFEST }), {
          ...X,
          ...plan,
          requestId: 'planned-1',
        }),
      );
      expect(failure).toBeInstanceOf(WowRequestError);
      expect(requestIdOf(failure)).toBe('planned-1');
      expect(mayHaveCommitted(failure)).toBe(false);
      expect(requests).toHaveLength(0);
    },
  );

  it('redacts a refusal the body itself throws as it is written', async () => {
    const { requests } = stubFetch(() => jsonResponse(result()));
    const headers = { Authorization: 'Bearer secret-token' };
    const refusal = Object.assign(new WowRequestError('No such field.'), {
      headers,
      exchange: { request: { headers } },
    });
    const failure = await failureOf(
      new CommandClient(client(), { manifest: TEST_MANIFEST }).wait({
        ...X,
        requestId: 'written-2',
        body: {
          toJSON() {
            throw refusal;
          },
        },
      }),
    );
    expect(failure).toBeInstanceOf(WowRequestError);
    expect((failure as Error).message).toBe('No such field.');
    expect(failure).not.toHaveProperty('headers');
    expect(failure).not.toHaveProperty('exchange');
    expect(requestIdOf(failure)).toBe('written-2');
    expect(requests).toHaveLength(0);
  });
});

describe('9. bodies read or locked by another, and let go', () => {
  it.each(
    ['application/json', 'text/event-stream'].flatMap(contentType =>
      ['read', 'locked'].map((how): [string, string] => [how, contentType]),
    ),
  )(
    'leaves the outcome of a command open whose answer was %s before as %s',
    async (how, contentType) => {
      stubFetch(
        () =>
          new Response(JSON.stringify(result()), {
            headers: { 'Content-Type': contentType },
          }),
      );
      const fetcher = testFetcher();
      fetcher.interceptors.response.use({
        name: 'first-reader',
        order: 0,
        async intercept({ response }) {
          if (how === 'read') await response!.text();
          else response!.body!.getReader();
        },
      });
      const commands = new CommandClient(
        { fetcher },
        { manifest: TEST_MANIFEST },
      );
      const X = { command: 'c.a.X', aggregateId: '1' };
      const opened = commands.stream({ ...X, requestId: 'taken-1' });
      expectUnknown(
        // An event stream read before ends as one cut off does, once it is read.
        await failureOf(
          how === 'read' && contentType === 'text/event-stream'
            ? opened.then(readAll)
            : opened,
        ),
        'taken-1',
      );
      expectUnknown(
        await failureOf(commands.wait({ ...X, requestId: 'taken-2' })),
        'taken-2',
      );
    },
  );

  const queries = () => new SnapshotQueryClient(PRODUCT, client());
  const cut = () =>
    new Response(
      new ReadableStream({
        pull: controller => controller.error(new Error('reset')),
      }),
      { headers: { 'Content-Type': 'text/event-stream' } },
    );

  it.each<[string, () => Response, () => Promise<unknown>]>([
    [
      'was read whole',
      () => sseResponse(row('p1') + END),
      async () => drain(await queries().streamRows(ALL)),
    ],
    [
      'ended before its end event',
      () => sseResponse(row('p1')),
      async () => drain(await queries().streamRows(ALL, { resume: false })),
    ],
    [
      'failed',
      cut,
      async () => drain(await queries().streamRows(ALL, { resume: false })),
    ],
    [
      'was cancelled',
      () =>
        heldOpen(row('p1'), { 'Content-Type': 'text/event-stream' }).response,
      async () => {
        const reader = (await queries().streamRows(ALL)).getReader();
        await reader.read();
        await reader.cancel();
      },
    ],
    [
      'was a command stream read whole',
      () =>
        sseResponse(
          `event:committed\ndata:${JSON.stringify(result())}\n\n${END}`,
        ),
      async () =>
        new CommandClient(client(), { manifest: TEST_MANIFEST })
          .stream({ command: 'c.a.X', aggregateId: '1' })
          .then(readAll),
    ],
  ])(
    'releases the lock on the body of an event stream that %s',
    async (_label, answer, read) => {
      const response = answer();
      stubFetch(() => response);
      await read();
      await until(() => expect(response.body!.locked).toBe(false));
    },
  );

  const JSON_TYPE = { 'Content-Type': 'application/json' };
  /** A command's stream of `response`, which is no event stream. */
  const wholeStream = (response: Response) => {
    stubFetch(() => response);
    return new CommandClient(client(), { manifest: TEST_MANIFEST }).stream({
      command: 'c.a.X',
      aggregateId: '1',
      requestId: 'whole-1',
    });
  };

  it.each<[string, () => Response, unknown]>([
    ['a result', () => jsonResponse(result()), undefined],
    ['no result', () => jsonResponse({ up: true }), WowProblemError],
    [
      'no JSON',
      () => new Response('{"format":', { headers: JSON_TYPE }),
      WowProblemError,
    ],
    [
      'a body that failed',
      () =>
        new Response(
          new ReadableStream({
            pull: controller => controller.error(new Error('reset')),
          }),
          { headers: JSON_TYPE },
        ),
      WowProblemError,
    ],
  ])(
    'releases the lock on the body of a command answered whole with %s',
    async (_label, answer, failed) => {
      const response = answer();
      const { read, failure } = await drain(await wholeStream(response));
      if (failed === undefined) {
        expect(read).toEqual([result()]);
        expect(failure).toBeUndefined();
      } else {
        expect(read).toEqual([]);
        expectUnknown(failure, 'whole-1');
      }
      expect(response.body!.locked).toBe(false);
    },
  );

  it('releases the lock on the body of a command answered whole that its reader cancels', async () => {
    const held = heldOpen('{"format":', JSON_TYPE);
    const reader = (await wholeStream(held.response)).getReader();
    await reader.cancel('left');
    expect(held.cancelled()).toBe(true);
    expect(held.response.body!.locked).toBe(false);
  });

  it('cancels a command answered whole at whatever step its body is, and never on a reader it released', async () => {
    for (let steps = 0; steps < 40; steps++) {
      const response = new Response('{"format":', { headers: JSON_TYPE });
      const reader = (await wholeStream(response)).getReader();
      for (let step = 0; step < steps; step++) await Promise.resolve();
      const told = await reader.cancel('left').catch((error: unknown) => error);
      // Cancelled, or failed by then for what its body is.
      if (told !== undefined) expectUnknown(told, 'whole-1');
      expect(response.body!.locked).toBe(false);
    }
  });

  it('releases the lock on the body of a resumed answer whose freshness its observer refused', async () => {
    const headers = {
      'Content-Type': 'text/event-stream',
      [WowHeaders.FRESHNESS]: 'behind',
    };
    const resumed = heldOpen(row('p2'), headers).response;
    const first = sseWithFreshness(row('p1') + HELD, 'current');
    const { requests } = stubFetch(() =>
      requests.length === 1 ? first : resumed,
    );
    const { failure } = await drain(
      await queries().streamRows(ALL, {
        onFreshness: freshness => {
          if (freshness === 'behind') throw new Error('Too old to show.');
        },
      }),
    );
    expect((failure as Error).message).toBe('Too old to show.');
    await until(() => {
      expect(first.body!.locked).toBe(false);
      expect(resumed.body!.locked).toBe(false);
    });
  });

  it.each<[string, string]>([
    ['only end:complete', END],
    [
      'keep-alive and unknown events before end:complete',
      `: keep-alive\n\nevent:progress\ndata:{"done":1}\n\n${END}`,
    ],
  ])(
    'fails as an unknown outcome when a command stream completes with zero results (%s)',
    async (_label, wire) => {
      stubFetch(() => sseResponse(wire));
      const { read, failure } = await drain(
        await new CommandClient(client(), { manifest: TEST_MANIFEST }).stream({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'empty-stream-1',
        }),
      );
      expect(read).toEqual([]);
      expectUnknown(failure, 'empty-stream-1');
    },
  );
});
