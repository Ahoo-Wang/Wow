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
 * A command's result stream past its response's start: what a read that
 * fails carries, and where a cancel goes (#5484).
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  requestIdOf,
  WaitPlan,
  WowHeaders,
  WowProblemError,
} from '../src/index.js';
import { isEventStream } from '../src/streams.js';
import { commandResultOf } from '../src/testing.js';
import {
  readAll,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { TEST_MANIFEST } from './fixtures/manifest';

const REF = { type: { context: 'c', name: 'a' }, tenantId: 't', id: '1' };

const client = () => ({ fetcher: testFetcher() });

/** The event a command's stream ends with once whole, after its last result. */
const END = 'event:end\ndata:{"reason":"complete"}\n\n';

afterEach(() => vi.unstubAllGlobals());

describe('a command stream', () => {
  it('fails a command stream whose body breaks as an unknown outcome that carries the request id it was sent with', async () => {
    let body!: ReadableStreamDefaultController<Uint8Array>;
    const { requests } = stubFetch(
      () =>
        new Response(
          new ReadableStream<Uint8Array>({ start: c => void (body = c) }),
          { headers: { 'Content-Type': 'text/event-stream' } },
        ),
    );
    const reader = (
      await new CommandClient(client(), { manifest: TEST_MANIFEST }).stream({
        command: 'c.a.X',
        aggregateId: '1',
      })
    ).getReader();
    body.enqueue(
      new TextEncoder().encode(
        `event:committed\ndata:${JSON.stringify(commandResultOf(REF))}\n\n`,
      ),
    );
    await expect(reader.read()).resolves.toMatchObject({
      done: false,
      value: { hop: { stage: 'committed' } },
    });
    const lost = new TypeError('Connection lost after the response began');
    body.error(lost);
    const failure = await reader.read().catch((error: unknown) => error);
    // Past the head the command was taken: whether it committed is unknown.
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      code: 'wow.command.unknown',
      retry: 'same-request',
      cause: lost,
    });
    const sent = requests[0].headers.get(WowHeaders.REQUEST_ID);
    expect(sent).toBeTypeOf('string');
    expect(requestIdOf(failure)).toBe(sent);
  });

  it('reads the results of a command stream with or without a space after the colon alike', async () => {
    const result = commandResultOf(REF);
    for (const field of ['data:', 'data: ']) {
      stubFetch(
        () =>
          new Response(
            `event:committed\n${field}${JSON.stringify(result)}\n\n${END}`,
            {
              headers: { 'Content-Type': 'text/event-stream' },
            },
          ),
      );
      const stream = await new CommandClient(client(), {
        manifest: TEST_MANIFEST,
      }).stream({ command: 'c.a.X', aggregateId: '1' });
      expect(await readAll(stream)).toMatchObject([
        { hop: { stage: 'committed' } },
      ]);
    }
  });

  it('ends a command stream on its end event, which is no result, and fails one that ends without it as unknown', async () => {
    const committed = `event:committed\ndata:${JSON.stringify(commandResultOf(REF))}\n\n`;
    // A keep-alive after `end` is not read: the stream is whole.
    stubFetch(
      () =>
        new Response(`: keep-alive\n\n${committed}${END}: keep-alive\n\n`, {
          headers: { 'Content-Type': 'text/event-stream' },
        }),
    );
    const whole = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    }).stream({ command: 'c.a.X', aggregateId: '1' });
    expect(await readAll(whole)).toMatchObject([
      { hop: { stage: 'committed' } },
    ]);
    // Closed cleanly after the commit, without `end`: the snapshot may still
    // come, or the stream was cut short; the outcome is unknown either way.
    stubFetch(
      () =>
        new Response(committed, {
          headers: { 'Content-Type': 'text/event-stream' },
        }),
    );
    const read: unknown[] = [];
    const failure = await (async () => {
      for await (const result of await new CommandClient(client(), {
        manifest: TEST_MANIFEST,
      }).stream({ command: 'c.a.X', aggregateId: '1', requestId: 's1' }))
        read.push(result);
    })().catch((error: unknown) => error);
    expect(read).toHaveLength(1);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      code: 'wow.command.unknown',
      status: 503,
      retry: 'same-request',
    });
    expect(requestIdOf(failure)).toBe('s1');
  });

  describe('whose event of a known stage holds no result (#11198)', () => {
    const committed = commandResultOf(REF);
    const without = (key: keyof typeof committed) =>
      JSON.stringify({ ...committed, [key]: undefined });

    // [what the event holds, its data, what the failure names]
    it.each<[string, string, string]>([
      ['null', 'null', 'Expected a JSON object, got null.'],
      ['a number', '1', 'Expected a JSON object, got number.'],
      ['a boolean', 'true', 'Expected a JSON object, got boolean.'],
      ['a string', '"sk-secret"', 'Expected a JSON object, got string.'],
      ['an empty array', '[]', 'Expected a JSON object, got array.'],
      [
        'a result in an array',
        JSON.stringify([committed]),
        'Expected a JSON object, got array.',
      ],
      ['an empty object', '{}', 'Missing required fields: commandId,'],
      [
        'a gateway envelope',
        '{"status":"success","data":"sk-secret"}',
        'Missing required fields: commandId,',
      ],
      [
        'a result without its command id',
        without('commandId'),
        'Missing required field: commandId.',
      ],
      [
        'a result whose hop is no object',
        JSON.stringify({ ...committed, hop: 'sk-secret' }),
        'Wrong-type field: hop (expected object, got string).',
      ],
      [
        'a result of another format',
        JSON.stringify({ ...committed, format: 2 }),
        'Unsupported result format (expected 1).',
      ],
    ])(
      'fails as an unknown outcome on %s, after the results before it, and lets the response go',
      async (_, data, named) => {
        vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
        try {
          const cancelled = vi.fn();
          stubFetch(
            () =>
              new Response(
                new ReadableStream<Uint8Array>({
                  start: body =>
                    body.enqueue(
                      new TextEncoder().encode(
                        `event:accepted\ndata:${JSON.stringify(committed)}\n\nevent:committed\ndata:${data}\n\n${END}`,
                      ),
                    ),
                  cancel: cancelled,
                }),
                { headers: { 'Content-Type': 'text/event-stream' } },
              ),
          );
          const read: unknown[] = [];
          const failure = await (async () => {
            for await (const result of await new CommandClient(client(), {
              manifest: TEST_MANIFEST,
            }).stream({ command: 'c.a.X', aggregateId: '1', requestId: 's1' }))
              read.push(result);
          })().catch((error: unknown) => error);
          expect(read).toEqual([committed]);
          expect(failure).toBeInstanceOf(WowProblemError);
          expect(failure).toMatchObject({
            code: 'wow.command.unknown',
            status: 503,
            retry: 'same-request',
          });
          expect(requestIdOf(failure)).toBe('s1');
          const { message, problem } = failure as WowProblemError;
          expect(problem.detail).toContain(named);
          expect(message).not.toContain('sk-secret');
          expect(vi.getTimerCount()).toBe(0);
          await vi.waitFor(() => expect(cancelled).toHaveBeenCalled());
        } finally {
          vi.useRealTimers();
        }
      },
    );
  });

  it('cancels the response of a command stream its reader cancels', async () => {
    let cancelled: unknown;
    stubFetch(
      () =>
        new Response(
          new ReadableStream<Uint8Array>({
            cancel: reason => void (cancelled = reason),
          }),
          { headers: { 'Content-Type': 'text/event-stream' } },
        ),
    );
    const stream = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    }).stream({ command: 'c.a.X', aggregateId: '1', requestId: 's1' });
    await stream.cancel('left the page');
    // The cancel reaches the body through the event stream's pipes.
    await vi.waitFor(() => expect(cancelled).toBe('left the page'));
  });

  it('fails a command stream that ends cleanly before its plan reaches its last hop as an unknown outcome', async () => {
    const accepted = commandResultOf(REF, {
      hop: { stage: 'accepted', context: 'c' } as never,
    });
    const { requests } = stubFetch(() =>
      sseResponse(`id:0\nevent:accepted\ndata:${JSON.stringify(accepted)}\n\n`),
    );
    const stream = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    }).stream({ command: 'c.a.X', aggregateId: '1', wait: WaitPlan.SNAPSHOT });
    const read: unknown[] = [];
    const failure = await (async () => {
      for await (const result of stream) read.push(result);
    })().catch((error: unknown) => error);
    expect(read).toHaveLength(1);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      code: 'wow.command.unknown',
      retry: 'same-request',
    });
    expect(requestIdOf(failure)).toBe(
      requests[0].headers.get(WowHeaders.REQUEST_ID),
    );
  });

  it('fails a command stream answered 200 with no event stream, a gateway sign-in page say, as an unknown outcome', async () => {
    const { requests } = stubFetch(
      () =>
        new Response('<html><body>Sign in</body></html>', {
          status: 200,
          headers: { 'Content-Type': 'text/html' },
        }),
    );
    const failure = await new CommandClient(client(), {
      manifest: TEST_MANIFEST,
    })
      .stream({ command: 'c.a.X', aggregateId: '1', wait: WaitPlan.COMMITTED })
      .then(readAll)
      .catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({ code: 'wow.command.unknown' });
    expect(requestIdOf(failure)).toBe(
      requests[0].headers.get(WowHeaders.REQUEST_ID),
    );
  });

  describe('answered 2xx with no event stream, one JSON document sent whole (#7894)', () => {
    const committed = commandResultOf(REF);
    const rejected = commandResultOf(REF, {
      status: 'rejected',
      errorCode: 'BadRequest',
    } as never);
    const newer = commandResultOf(REF, {
      status: 'some-newer-status',
    } as never);
    const events = `event:committed\ndata:${JSON.stringify(committed)}\n\n${END}`;
    /** A body with no content type: bytes set none. */
    const untyped = (text: string) => new TextEncoder().encode(text);

    /** What the caller gets: the stream's results, or the unknown outcome. */
    async function answerOf(response: Response): Promise<unknown> {
      const { requests } = stubFetch(() => response);
      const outcome = await new CommandClient(client(), {
        manifest: TEST_MANIFEST,
      })
        .stream({
          command: 'c.a.X',
          aggregateId: '1',
          wait: WaitPlan.COMMITTED,
        })
        .then(readAll)
        .catch((error: unknown) => error);
      if (outcome instanceof WowProblemError) {
        expect(outcome).toMatchObject({
          code: 'wow.command.unknown',
          retry: 'same-request',
        });
        expect(requestIdOf(outcome)).toBe(
          requests[0].headers.get(WowHeaders.REQUEST_ID),
        );
        return 'unknown';
      }
      return outcome;
    }

    // [row, content type (null: none), body, what the caller gets]
    const rows: [string, string | null, BodyInit | null, unknown][] = [
      [
        'a result on one line',
        'application/json',
        JSON.stringify(committed),
        [committed],
      ],
      [
        'a result over several lines',
        'application/json',
        JSON.stringify(committed, null, 2),
        [committed],
      ],
      [
        'a result with a charset',
        'application/json; charset=utf-8',
        JSON.stringify(committed),
        [committed],
      ],
      [
        "a rejected result, the stream's last",
        'application/json',
        JSON.stringify(rejected),
        [rejected],
      ],
      [
        'a result of a status this client does not know',
        'application/json',
        JSON.stringify(newer),
        [newer],
      ],
      [
        'a sign-in page',
        'text/html',
        '<html><body>Sign in</body></html>',
        'unknown',
      ],
      ['an empty body', 'application/json', '', 'unknown'],
      ['no body at all', 'application/json', null, 'unknown'],
      [
        'a gateway envelope with a string status',
        'application/json',
        '{"status":"success","data":{"id":"1"}}',
        'unknown',
      ],
      [
        'a result without its command id',
        'application/json',
        JSON.stringify({ ...committed, commandId: undefined }),
        'unknown',
      ],
      [
        'a result whose hop is no object',
        'application/json',
        JSON.stringify({ ...committed, hop: 'committed' }),
        'unknown',
      ],
      [
        'a result whose signal time is no number',
        'application/json',
        JSON.stringify({ ...committed, signalTime: '1' }),
        'unknown',
      ],
      [
        'a result whose status is no string',
        'application/json',
        JSON.stringify({ ...committed, status: 1 }),
        'unknown',
      ],
      [
        'a result after a byte order mark',
        'application/json',
        `\uFEFF${JSON.stringify(committed)}`,
        [committed],
      ],
      [
        'a JSON array',
        'application/json',
        JSON.stringify([committed]),
        'unknown',
      ],
      ['a JSON string', 'application/json', '"committed"', 'unknown'],
      ['a JSON null', 'application/json', 'null', 'unknown'],
      [
        'an object of another kind',
        'application/json',
        '{"type":"x","title":"y"}',
        'unknown',
      ],
      [
        'an object whose status is no string',
        'application/json',
        '{"status":1}',
        'unknown',
      ],
      [
        'an event stream, case and parameters aside',
        'Text/Event-Stream; charset=UTF-8',
        events,
        [committed],
      ],
    ];
    it.each(rows)('%s (%s)', async (_, type, body, expected) => {
      const response = new Response(body, {
        status: 200,
        headers: type === null ? {} : { 'Content-Type': type },
      });
      await expect(answerOf(response)).resolves.toEqual(expected);
    });

    it('includes structural mismatch details and fixture hint without leaking values when a non-stream 2xx JSON body is not result-shaped', async () => {
      const secret = 'sk-stream-secret-value';
      stubFetch(
        () =>
          new Response(JSON.stringify({ status: 'ok', hop: secret }), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
      );
      const failure = await new CommandClient(client(), {
        manifest: TEST_MANIFEST,
      })
        .stream({ command: 'c.a.X', aggregateId: '1', requestId: 'req-stream' })
        .then(readAll)
        .catch((error: unknown) => error);
      expect(failure).toBeInstanceOf(WowProblemError);
      const problem = failure as WowProblemError;
      expect(problem.code).toBe('wow.command.unknown');
      expect(problem.problem.detail).toContain(
        "The command's answer, no event stream, is no result: whether it committed is unknown.",
      );
      expect(problem.problem.detail).toContain(
        'Missing required fields: commandId, requestId, correlationId, ref, function, signalTime; wrong-type field: hop (expected object, got string).',
      );
      expect(problem.problem.detail).toContain(
        'commandResultOf from @ahoo-wang/wow-client/testing',
      );
      expect(problem.message).not.toContain(secret);
    });

    describe('an event stream whose content type did not reach the client (accepted worse than main)', () => {
      // main parsed its events and answered them; the head reads it whole, as
      // Kotlin's client does: its text is no JSON, so the outcome is unknown.
      it('answers one relabelled text/plain as an unknown outcome', async () => {
        const response = new Response(events, {
          status: 200,
          headers: { 'Content-Type': 'text/plain' },
        });
        await expect(answerOf(response)).resolves.toBe('unknown');
      });

      it('answers one with no content type as an unknown outcome', async () => {
        const response = new Response(untyped(events), { status: 200 });
        expect(response.headers.get('Content-Type')).toBeNull();
        await expect(answerOf(response)).resolves.toBe('unknown');
      });
    });

    it('ends the bound of a whole answer once it is read', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
      try {
        stubFetch(
          () =>
            new Response(JSON.stringify(committed), {
              status: 200,
              headers: { 'Content-Type': 'application/json' },
            }),
        );
        const results = await new CommandClient(client(), {
          manifest: TEST_MANIFEST,
        })
          .stream({ command: 'c.a.X', aggregateId: '1' })
          .then(readAll);
        expect(results).toEqual([committed]);
        expect(vi.getTimerCount()).toBe(0);
      } finally {
        vi.useRealTimers();
      }
    });

    it('cancels the body of a whole answer its reader cancels before it is read', async () => {
      let cancelled: unknown;
      const body = new ReadableStream<Uint8Array>({
        cancel: reason => void (cancelled = reason),
      });
      stubFetch(
        () =>
          new Response(body, {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
      );
      const stream = await new CommandClient(client(), {
        manifest: TEST_MANIFEST,
      }).stream({ command: 'c.a.X', aggregateId: '1' });
      await stream.cancel('left');
      await vi.waitFor(() => expect(cancelled).toBe('left'));
    });

    it('tells an event stream by its content type alone', () => {
      const of = (type?: string) =>
        isEventStream(
          new Response(
            '',
            type === undefined ? {} : { headers: { 'Content-Type': type } },
          ),
        );
      expect(of('text/event-stream')).toBe(true);
      expect(of('text/event-stream;charset=utf-8')).toBe(true);
      expect(of('TEXT/EVENT-STREAM')).toBe(true);
      expect(of('  text/event-stream ; charset=utf-8')).toBe(true);
      expect(of('text/event-stream; note="a,b"')).toBe(true);
      expect(of('text/event-stream; note="a\\",b"')).toBe(true);
      expect(of('text/event-stream+json')).toBe(false);
      expect(of('text/event-stream-v2')).toBe(false);
      expect(of('text/event-stream; charset=utf-8, application/json')).toBe(
        false,
      );
      expect(of('text/event-stream, text/event-stream')).toBe(false);
      expect(of('application/json')).toBe(false);
      expect(of('text/plain')).toBe(false);
      expect(of(undefined)).toBe(false);
    });

    it('clears the bound and rejects as wow.command.unknown when a 2xx text/event-stream has no body', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
      try {
        stubFetch(
          () =>
            new Response(null, {
              status: 204,
              headers: { 'Content-Type': 'text/event-stream' },
            }),
        );
        const failure = await new CommandClient(client(), {
          manifest: TEST_MANIFEST,
        })
          .stream({ command: 'c.a.X', aggregateId: '1', requestId: 'req-204' })
          .catch((error: unknown) => error);
        expect(failure).toBeInstanceOf(WowProblemError);
        expect(failure).toMatchObject({
          code: 'wow.command.unknown',
          status: 503,
          retry: 'same-request',
        });
        expect(requestIdOf(failure)).toBe('req-204');
        expect(vi.getTimerCount()).toBe(0);
      } finally {
        vi.useRealTimers();
      }
    });
  });
});
