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
 * What `CommandClient` answers: a result that succeeded, a rejection, any other
 * problem, a retry hint, and the results it streams hop by hop.
 */

import { afterEach, describe, expect, expectTypeOf, it, vi } from 'vitest';
import {
  CommandClient,
  CommandRejectedError,
  type CommandResult,
  type ErrorInfo,
  formatWaitPlan,
  FrameworkErrorCodes,
  type RefusedResult,
  requestIdOf,
  type Violation,
  WaitPlan,
  WowProblemError,
} from '../src/index.js';
import { rememberRequestId } from '../src/problem.js';
import { describeInvalidResultShape, isResultShaped } from '../src/streams.js';
import {
  jsonResponse,
  readAll,
  sseResponse,
  stubFetch,
} from './fixtures/fetchStub';
import { TEST_MANIFEST } from './fixtures/manifest';
import { client, problemResponse, result } from './fixtures/clients';

/** The event a command's stream ends with once whole, after its last result. */
const END = 'event:end\ndata:{"reason":"complete"}\n\n';

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('CommandClient', () => {
  it.each<[string, RefusedResult, string]>([
    [
      'failed result',
      result('failed'),
      'A rejection has a rejected result, not failed.',
    ],
    [
      'succeeded result',
      result('succeeded'),
      'A rejection has a rejected result, not succeeded.',
    ],
    [
      'rejected result with null error',
      { ...result('rejected'), error: null },
      'A rejected result has an error.',
    ],
    [
      'rejected result with undefined error',
      { ...result('rejected'), error: undefined },
      'A rejected result has an error.',
    ],
  ])(
    'refuses a %s when constructing CommandRejectedError',
    (_label, input, expectedMessage) => {
      expect(() => new CommandRejectedError(input)).toThrow(TypeError);
      expect(() => new CommandRejectedError(input)).toThrow(expectedMessage);
    },
  );

  it.each<[string, ErrorInfo, readonly Violation[], string]>([
    [
      'error with violations',
      {
        code: 'wow.command.invalid',
        message: 'Invalid.',
        violations: [{ path: 'name', code: 'not-blank', message: 'blank' }],
      },
      [{ path: 'name', code: 'not-blank', message: 'blank' }],
      'eshop-catalog.product/p1 rejected the command: wow.command.invalid Invalid.',
    ],
    [
      'error without violations',
      { code: 'eshop-catalog.product.blank-name', message: 'blank' },
      [],
      'eshop-catalog.product/p1 rejected the command: eshop-catalog.product.blank-name blank',
    ],
    [
      'error with blank code and message',
      { code: '', message: '' },
      [],
      'eshop-catalog.product/p1 rejected the command.',
    ],
  ])(
    'exposes error, code, violations and message on CommandRejectedError (%s)',
    (_label, errorInfo, expectedViolations, expectedMessage) => {
      const rejected = new CommandRejectedError({
        ...result('rejected'),
        error: errorInfo,
      });
      expectTypeOf<CommandRejectedError['error']>().toEqualTypeOf<ErrorInfo>();
      expectTypeOf<CommandRejectedError['violations']>().toEqualTypeOf<
        readonly Violation[]
      >();
      expect(rejected.error).toEqual(errorInfo);
      expect(rejected.code).toBe(errorInfo.code);
      expect(rejected.violations).toEqual(expectedViolations);
      expect(rejected.message).toBe(expectedMessage);
      expect(rejected.requestId).toBe('r1');
      expect(rejected.problem).toBeUndefined();
    },
  );

  it.each<[string, null | undefined]>([
    ['null error', null],
    ['undefined error', undefined],
  ])(
    'keeps WowProblemError or raises wow.command.unknown when a wire rejected result has %s',
    async (_label, missingError) => {
      const broken = { ...result('rejected'), error: missingError };
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });

      // Non-2xx problem with a malformed rejected result stays a WowProblemError.
      stubFetch(() =>
        problemResponse(400, 'wow.command.invalid', { result: broken }),
      );
      const fromProblem = await commands
        .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-prob' })
        .catch((e: unknown) => e);
      expect(fromProblem).toBeInstanceOf(WowProblemError);
      expect(fromProblem).not.toBeInstanceOf(CommandRejectedError);
      expect((fromProblem as WowProblemError).code).toBe('wow.command.invalid');
      expect(requestIdOf(fromProblem)).toBe('req-prob');

      // 2xx JSON body with a malformed rejected result becomes wow.command.unknown.
      stubFetch(() => jsonResponse(broken));
      const fromBody = await commands
        .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-body' })
        .catch((e: unknown) => e);
      expect(fromBody).toBeInstanceOf(WowProblemError);
      expect(fromBody).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        status: 503,
        retry: 'same-request',
      });
      expect(requestIdOf(fromBody)).toBe('req-body');
    },
  );

  it('never throws uncaught TypeError when a problem or 2xx rejected/failed result lacks a valid ref', async () => {
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });

    // Non-2xx problem with rejected result missing ref drops result and stays WowProblemError.
    stubFetch(() =>
      problemResponse(422, 'shop.full', {
        result: {
          status: 'rejected',
          error: { code: 'shop.full', message: 'Full' },
        },
      }),
    );
    const fromProblem = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-noref' })
      .catch((e: unknown) => e);
    expect(fromProblem).toBeInstanceOf(WowProblemError);
    expect(fromProblem).not.toBeInstanceOf(CommandRejectedError);
    expect((fromProblem as WowProblemError).result).toBeUndefined();

    // Even a hand-constructed WowProblemError from a fetcher interceptor stays WowProblemError.
    const rawProblem = new WowProblemError({
      type: 'urn:wow:error:shop.full',
      title: 'Full',
      status: 422,
      code: 'shop.full',
      retry: 'none',
      result: {
        status: 'rejected',
        error: { code: 'shop.full', message: 'Full' },
      } as unknown as RefusedResult,
    });
    const customFetcher = client().fetcher;
    vi.spyOn(customFetcher, 'fetch').mockRejectedValueOnce(rawProblem);
    const fromInterceptor = await new CommandClient(
      { fetcher: customFetcher },
      { manifest: TEST_MANIFEST },
    )
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'req-int' })
      .catch((e: unknown) => e);
    expect(fromInterceptor).toBe(rawProblem);

    // 2xx body with empty ref object on rejected/failed turns into wow.command.unknown instead of TypeError.
    for (const status of ['rejected', 'failed'] as const) {
      stubFetch(() => jsonResponse({ ...result(status), ref: {} }));
      const fromBody = await commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-2xx-badref',
          throwOnFailed: true,
        })
        .catch((e: unknown) => e);
      expect(fromBody).toBeInstanceOf(WowProblemError);
      expect(fromBody).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
    }
  });

  it('remembers the request id of the first send an error failed, and none for what is not an object', () => {
    const error = new Error('down');
    rememberRequestId(error, 'first');
    rememberRequestId(error, 'second');
    expect(requestIdOf(error)).toBe('first');
    rememberRequestId('down', 'r');
    expect(requestIdOf('down')).toBeUndefined();
  });

  it('rejects a rejected result with a CommandRejectedError, its problem when one came', async () => {
    const violations: readonly Violation[] = [
      { path: 'name', code: 'not-blank', message: 'blank' },
    ];
    const rejectedError: ErrorInfo = {
      code: 'eshop-catalog.product.blank-name',
      message: 'blank',
      violations,
    };
    stubFetch(() =>
      problemResponse(422, 'eshop-catalog.product.blank-name', {
        result: { ...result('rejected'), error: rejectedError },
        violations,
      }),
    );
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
    const error = await commands
      .wait({ command: 'eshop-catalog.product.CreateProduct', requestId: 'r1' })
      .catch((e: unknown) => e);
    expect(error).toBeInstanceOf(CommandRejectedError);
    const rejected = error as CommandRejectedError;
    expect(rejected.code).toBe('eshop-catalog.product.blank-name');
    expect(rejected.error).toEqual(rejectedError);
    expect(rejected.violations).toEqual(violations);
    expect(rejected.result.status).toBe('rejected');
    expect(rejected.requestId).toBe('r1');
    expect(rejected.problem?.status).toBe(422);
    expect(rejected.problem?.violations).toHaveLength(1);
    expect(rejected.cause).toBeInstanceOf(WowProblemError);
    expect(rejected.message).toBe(
      'eshop-catalog.product/p1 rejected the command: eshop-catalog.product.blank-name blank',
    );

    // A waited result the aggregate rejected, answered 200, and with send.
    stubFetch(() => jsonResponse(result('rejected')));
    const answered = await commands
      .wait({ command: 'c.a.X', aggregateId: '1' })
      .catch((e: unknown) => e);
    expect(answered).toBeInstanceOf(CommandRejectedError);
    expect((answered as CommandRejectedError).problem).toBeUndefined();
    await expect(
      commands.send({ command: 'c.a.X', aggregateId: '1' }),
    ).rejects.toThrow(CommandRejectedError);
  });

  it('rejects an admission refusal that decided no aggregate id as a rejection, with no id', async () => {
    const refused = {
      ...result('rejected'),
      ref: { ...result('rejected').ref, id: null },
    };
    stubFetch(() =>
      problemResponse(400, 'wow.command.invalid', { result: refused }),
    );
    const error = await new CommandClient(client(), { manifest: TEST_MANIFEST })
      .wait({ command: 'eshop-catalog.product.CreateProduct' })
      .catch((e: unknown) => e);
    expect(error).toBeInstanceOf(CommandRejectedError);
    expect((error as CommandRejectedError).result.ref.id).toBeNull();
    expect((error as CommandRejectedError).message).toContain(
      'eshop-catalog.product/(no id) rejected',
    );
  });

  it('rejects anything else with a WowProblemError: no result, a failed one, a status it does not know', async () => {
    const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
    stubFetch(() => problemResponse(401, 'wow.auth.unauthenticated'));
    await expect(commands.wait({ command: 'c.a.X' })).rejects.toMatchObject({
      name: 'WowProblemError',
      code: FrameworkErrorCodes.AUTH_UNAUTHENTICATED,
    });
    stubFetch(() =>
      problemResponse(500, 'wow.command.failed', { result: result('failed') }),
    );
    const failed = await commands
      .wait({ command: 'c.a.X' })
      .catch((e: unknown) => e);
    expect(failed).toBeInstanceOf(WowProblemError);
    expect((failed as WowProblemError).result?.status).toBe('failed');
    stubFetch(() => jsonResponse(result('paused-by-a-newer-service')));
    const newer = await commands
      .wait({ command: 'c.a.X', requestId: 'r1' })
      .catch((e: unknown) => e);
    expect(newer).toBeInstanceOf(WowProblemError);
    // It may have committed: said to have failed, it would be sent as a new one (#10379).
    expect(newer).toMatchObject({
      status: 503,
      code: FrameworkErrorCodes.COMMAND_UNKNOWN,
      retry: 'same-request',
      result: { status: 'paused-by-a-newer-service' },
    });
    expect(requestIdOf(newer)).toBe('r1');
  });

  it('types what send and wait answer as a result that succeeded, and a rejection as one that may name no id', () => {
    const answers = (commands: CommandClient) => ({
      waited: commands.wait({ command: 'c.a.X' }),
      sent: commands.send({ command: 'c.a.X' }),
    });
    expectTypeOf(answers)
      .returns.toHaveProperty('waited')
      .toEqualTypeOf<Promise<CommandResult>>();
    expectTypeOf(answers)
      .returns.toHaveProperty('sent')
      .toEqualTypeOf<Promise<CommandResult>>();
    expectTypeOf<CommandResult['ref']['id']>().toEqualTypeOf<string>();
    expectTypeOf<RefusedResult['ref']['id']>().toEqualTypeOf<string | null>();
    expectTypeOf<
      CommandRejectedError['result']
    >().toEqualTypeOf<RefusedResult>();
    expectTypeOf<WowProblemError['result']>().toEqualTypeOf<
      RefusedResult | undefined
    >();
  });

  it('carries the retry hint of a 503 and its Retry-After', async () => {
    stubFetch(() =>
      problemResponse(
        503,
        'wow.storage.unavailable',
        {},
        { 'Retry-After': '1' },
      ),
    );
    const error = (await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    })
      .wait({ command: 'c.a.X' })
      .catch((e: unknown) => e)) as WowProblemError;
    expect(error.retry).toBe('same-request');
    expect(error.retryAfterMs).toBe(1000);
    expect(error.isFramework).toBe(true);
  });

  // The Manifest gives `results` no schema (#10330): a number JavaScript's
  // `number` does not hold comes as its digits, at any depth, else as a number.
  describe('the numbers of its results', () => {
    const sent =
      '{"id":9007199254740993,"near":9007199254740991,"cost":4.50,"rate":1.0E-7,' +
      '"total":123456789012345678.9012,"lines":[{"id":-9007199254740993,"n":2},9007199254740993]}';
    const read = {
      id: '9007199254740993',
      near: 9007199254740991,
      cost: 4.5,
      rate: 1e-7,
      total: '123456789012345678.9012',
      lines: [{ id: '-9007199254740993', n: 2 }, '9007199254740993'],
    };
    const wire = (status: CommandResult['status'] = 'succeeded') =>
      JSON.stringify(result(status)).replace(
        '"results":{}',
        `"results":${sent}`,
      );
    const json = (body: string, status = 200) =>
      new Response(body, {
        status,
        headers: { 'Content-Type': 'application/json' },
      });
    const sending = { command: 'c.a.X', aggregateId: '1' };
    const commands = () =>
      new CommandClient(client(), { manifest: TEST_MANIFEST });

    it.each<[string, () => Response, () => Promise<unknown>]>([
      [
        'a waited result',
        () => json(wire()),
        async () => (await commands().wait(sending)).results,
      ],
      [
        'a sent one',
        () => json(wire()),
        async () => (await commands().send(sending)).results,
      ],
      [
        'a streamed one',
        () => sseResponse(`event:committed\ndata:${wire()}\n\n${END}`),
        async () =>
          (await readAll(await commands().stream(sending)))[0].results,
      ],
      [
        'one an intermediary sent whole',
        () => json(wire()),
        async () =>
          (await readAll(await commands().stream(sending)))[0].results,
      ],
      [
        "a failed one, in the service's problem",
        () =>
          json(
            `{"status":504,"code":"wow.wait.timeout","result":${wire('failed')}}`,
            504,
          ),
        () =>
          commands()
            .wait(sending)
            .then(
              () => undefined,
              (error: WowProblemError) => error.result?.results,
            ),
      ],
    ])('are read in %s', async (_, answer, results) => {
      stubFetch(answer);
      expect(await results()).toEqual(read);
    });
  });

  it('streams one result per hop', async () => {
    const { requests } = stubFetch(() =>
      sseResponse(
        `id:0\nevent:accepted\ndata:${JSON.stringify(result('succeeded', 'accepted'))}\n\n` +
          `id:1\nevent:committed\ndata:${JSON.stringify(result('rejected'))}\n\n` +
          END,
      ),
    );
    const stream = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    }).stream({
      command: 'c.a.X',
      aggregateId: '1',
    });
    const results = await readAll(stream);
    expect(results.map(r => [r.hop.stage, r.status])).toEqual([
      ['accepted', 'succeeded'],
      ['committed', 'rejected'],
    ]);
    expect(requests[0].headers.get('Accept')).toBe('text/event-stream');
  });

  it('reads a chain that ended before its plan, and an older server that says nothing of it', async () => {
    const ended: CommandResult = {
      ...result('succeeded', 'handled'),
      hop: {
        stage: 'handled',
        context: 'eshop-payment',
        subscription: 'OrderPaymentSaga.onPaymentSucceeded',
      },
      chainEnded: true,
      pending: [{ stage: 'committed', context: 'eshop-ordering' }],
    };
    stubFetch(() =>
      sseResponse(
        `id:0\nevent:committed\ndata:${JSON.stringify(result())}\n\n` +
          `id:1\nevent:handled\ndata:${JSON.stringify(ended)}\n\n` +
          END,
      ),
    );
    const results = await readAll(
      await new CommandClient(client(), { manifest: TEST_MANIFEST }).stream({
        command: 'c.a.X',
        aggregateId: '1',
      }),
    );
    expect(results.map(r => r.chainEnded ?? false)).toEqual([false, true]);
    expect(results[1].status).toBe('succeeded');
    expect(results[1].pending).toEqual([
      { stage: 'committed', context: 'eshop-ordering' },
    ]);
    expect(formatWaitPlan(WaitPlan.of(...results[1].pending!))).toBe(
      'committed(eshop-ordering)',
    );

    stubFetch(() => jsonResponse(ended));
    const answered = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    }).wait({
      command: 'c.a.X',
      aggregateId: '1',
    });
    expect(answered.chainEnded).toBe(true);
    expect(answered.pending).toHaveLength(1);
  });

  it.each<[string, unknown]>([
    ['gateway envelope with succeeded status', { status: 'succeeded' }],
    ['gateway envelope with unknown status', { status: 'ok', data: {} }],
    ['gateway envelope with rejected status', { status: 'rejected' }],
    ['null JSON body', null],
  ])(
    'rejects a 2xx %s that is not shaped like a CommandResult as wow.command.unknown',
    async (_label, payload) => {
      stubFetch(() => jsonResponse(payload));
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
      const failure = await commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-non-result',
        })
        .catch((error: unknown) => error);
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        status: 503,
        retry: 'same-request',
      });
      expect(requestIdOf(failure)).toBe('req-non-result');
    },
  );

  describe('invalid result shape diagnostics', () => {
    const PREFIX =
      "The command's answer is no result: whether it committed is unknown.";

    async function rejectWith(payload: unknown): Promise<WowProblemError> {
      stubFetch(() => jsonResponse(payload));
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
      const failure = await commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'req-bad-shape',
        })
        .catch((error: unknown) => error);
      expect(failure).toBeInstanceOf(WowProblemError);
      const problem = failure as WowProblemError;
      expect(problem).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        status: 503,
        retry: 'same-request',
      });
      expect(requestIdOf(problem)).toBe('req-bad-shape');
      expect(problem.problem.detail).toMatch(
        new RegExp(`^${PREFIX.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')} `),
      );
      expect(problem.problem.detail).toContain(
        'commandResultOf from @ahoo-wang/wow-client/testing',
      );
      return problem;
    }

    it('names a single missing required field', async () => {
      const missingOne: Record<string, unknown> = { ...result() };
      delete missingOne.commandId;
      const failure = await rejectWith(missingOne);
      expect(failure.problem.detail).toContain(
        'Missing required field: commandId.',
      );
      expect(failure.message).toContain('Missing required field: commandId.');
    });

    it('names multiple missing required fields without echoing extra payload keys or values', async () => {
      const secret = 'sk-live-secret-token-98765';
      const failure = await rejectWith({
        status: 'succeeded',
        secretHeaderKey: secret,
      });
      expect(failure.problem.detail).toContain(
        'Missing required fields: commandId, requestId, correlationId, ref, hop, function, signalTime.',
      );
      expect(failure.message).not.toContain(secret);
      expect(failure.message).not.toContain('secretHeaderKey');
    });

    it('names wrong-type fields without echoing their values', async () => {
      const secretHop = 'Bearer-top-secret-hop-token';
      const single = await rejectWith({ ...result(), hop: secretHop });
      expect(single.problem.detail).toContain(
        'Wrong-type field: hop (expected object, got string).',
      );
      expect(single.message).not.toContain(secretHop);

      const secretTime = 'secret-signal-time-value';
      const secretElement = 'secret-array-entry';
      const multiple = await rejectWith({
        ...result(),
        status: 424242,
        ref: [secretElement],
        hop: secretHop,
        function: null,
        signalTime: secretTime,
      });
      expect(multiple.problem.detail).toContain(
        'Wrong-type fields: status (expected string, got number), ref (expected object, got array), hop (expected object, got string), function (expected object, got null), signalTime (expected number, got string).',
      );
      for (const leaked of ['424242', secretElement, secretHop, secretTime]) {
        expect(multiple.message).not.toContain(leaked);
        expect(multiple.problem.detail).not.toContain(leaked);
      }
    });

    it('reports both missing and wrong-type fields together without leaking values', async () => {
      const secret = 'secret-combined-payload';
      const failure = await rejectWith({
        status: 777,
        hop: secret,
      });
      expect(failure.problem.detail).toContain(
        'Missing required fields: commandId, requestId, correlationId, ref, function, signalTime; wrong-type fields: status (expected string, got number), hop (expected object, got string).',
      );
      expect(failure.message).not.toContain(secret);
      expect(failure.message).not.toContain('777');
    });

    it.each<[string, unknown, string, string | undefined]>([
      ['null', null, 'null', undefined],
      ['array', ['secret-array-value'], 'array', 'secret-array-value'],
      [
        'string',
        'Bearer-secret-jwt-token',
        'string',
        'Bearer-secret-jwt-token',
      ],
      ['number', 987654321, 'number', '987654321'],
      ['boolean', true, 'boolean', 'true'],
    ])(
      'reports non-object %s cleanly without leaking its value',
      async (_label, payload, expectedKind, secretText) => {
        const failure = await rejectWith(payload);
        expect(failure.problem.detail).toContain(
          `Expected a JSON object, got ${expectedKind}.`,
        );
        if (secretText !== undefined) {
          expect(failure.message).not.toContain(secretText);
          expect(failure.problem.detail).not.toContain(secretText);
        }
      },
    );

    it('keeps isResultShaped consistent with describeInvalidResultShape, including own undefined properties', () => {
      expect(isResultShaped(result())).toBe(true);
      expect(describeInvalidResultShape(result())).toBeUndefined();

      const withUndefined = { ...result(), commandId: undefined };
      expect(isResultShaped(withUndefined)).toBe(false);
      expect(describeInvalidResultShape(withUndefined)).toContain(
        'Missing required field: commandId.',
      );
    });

    it('rejects an unsupported CommandResult format on wait, send, whole stream and SSE stream with wow.command.unknown (M3)', async () => {
      const format2 = { ...result(), format: 2 };
      expect(isResultShaped(format2)).toBe(false);
      expect(describeInvalidResultShape(format2)).toContain(
        'Unsupported result format (expected 1).',
      );
      expect(
        describeInvalidResultShape({ ...result(), format: '2' }),
      ).toContain('format (expected number, got string)');

      // wait() with format 2 -> wow.command.unknown, retry: same-request, keeping requestId
      const waitFailure = await rejectWith(format2);
      expect(waitFailure.code).toBe(FrameworkErrorCodes.COMMAND_UNKNOWN);
      expect(waitFailure.retry).toBe('same-request');

      // send() with format 2
      stubFetch(() => jsonResponse(format2));
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
      const sendFailure = await commands
        .send({
          command: 'c.a.X',
          aggregateId: '1',
          requestId: 'r-send-f2',
        })
        .then(
          () => {
            throw new Error('expected send() to reject');
          },
          (error: unknown) => error as WowProblemError,
        );
      expect(sendFailure).toBeInstanceOf(WowProblemError);
      expect(sendFailure.code).toBe(FrameworkErrorCodes.COMMAND_UNKNOWN);
      expect(sendFailure.retry).toBe('same-request');
      expect(requestIdOf(sendFailure)).toBe('r-send-f2');

      // stream() receiving non-SSE whole JSON with format 2
      stubFetch(() => jsonResponse(format2));
      const wholeStream = await commands.stream({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'r-whole-f2',
      });
      await expect(readAll(wholeStream)).rejects.toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
        requestId: 'r-whole-f2',
      });

      // stream() receiving SSE event with format 2
      stubFetch(() =>
        sseResponse(
          `event:committed\ndata:${JSON.stringify(format2)}\n\n${END}`,
        ),
      );
      const sseStream = await commands.stream({
        command: 'c.a.X',
        aggregateId: '1',
        requestId: 'r-sse-f2',
      });
      await expect(readAll(sseStream)).rejects.toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
        requestId: 'r-sse-f2',
      });
    });
  });
});
