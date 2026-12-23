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
 * A write that left and got no answer that says what came of it is told as
 * unknown, with its request id, and the same write asked for again goes out
 * under that id (#10401). The service here applies a write once per request
 * id, as Wow does, before it answers, or does not.
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import {
  hangUntilAborted,
  jsonResponse,
  type SentRequest,
  stubFetch,
  testFetcher,
} from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

type Answer = (
  request: SentRequest,
  stop: () => void,
) => Response | Promise<Response>;

const COMMAND = {
  tool: 'wow_command_execute',
  args: {
    command: 'crm.customer.UpdateCustomer',
    aggregateId: 'cust-1',
    body: { name: 'Acme' },
  },
};
const ROUTE = {
  tool: 'wow_service_route',
  args: { context: 'crm', route: 'syncWebhook', body: { target: 'x' } },
};
const READ = {
  tool: 'wow_service_route',
  args: { context: 'crm', route: 'summary', pathParams: { day: 'd' } },
};
type Call = { tool: string; args: ToolJsonObject };

const problemOf = (status: number, body: object) =>
  new Response(JSON.stringify({ status, ...body }), {
    status,
    headers: { 'Content-Type': 'application/problem+json' },
  });

const requestIdOf = (request: SentRequest) =>
  request.headers.get('Wow-Request-Id')!;

/** A command's result, but for how it ended. */
const resultOf = (requestId: string) => ({
  format: 1,
  commandId: 'cmd-1',
  requestId,
  correlationId: 'corr-1',
  ref: {
    type: { context: 'crm', name: 'customer' },
    tenantId: 't',
    id: 'cust-1',
  },
  version: 2,
  hop: { stage: 'committed' },
  function: {
    kind: 'command',
    context: 'crm',
    processor: 'customer',
    name: 'UpdateCustomer',
  },
  derived: [],
  signalTime: 1000,
  duplicate: false,
  results: {},
});

/** The service, and the tools over it: `ask` confirms a call and runs it. */
function serve(options: { canExecute?: () => Promise<boolean> } = {}) {
  /** The request ids whose write was applied. */
  const applied: string[] = [];
  const sent: string[] = [];
  let answer: Answer | undefined;
  let stop = () => {};
  stubFetch(request => {
    const requestId = requestIdOf(request);
    sent.push(requestId);
    const duplicate = applied.includes(requestId);
    if (!duplicate) applied.push(requestId);
    if (answer) return answer(request, stop);
    return jsonResponse(
      request.url.includes('/update')
        ? { ...resultOf(requestId), status: 'succeeded', duplicate }
        : { done: true },
    );
  });
  const tools = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    commandPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.UpdateCustomer'],
      ...options,
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:syncWebhook', 'crm:summary'],
      allowWriteMethods: true,
    },
  });
  let calls = 0;
  const ask = async (
    { tool: name, args }: Call,
    how: { answer?: Answer; conversationId?: string } = {},
  ) => {
    const tool = tools.find(found => found.name === name)!;
    const controller = new AbortController();
    stop = () => controller.abort();
    answer = how.answer;
    const ctx = {
      callId: `call-${(calls += 1)}`,
      signal: controller.signal,
      ...(how.conversationId === undefined
        ? {}
        : { conversationId: how.conversationId }),
    };
    await tool.confirmation!(args, ctx);
    return (await tool.execute(args, {
      ...ctx,
      confirmedAt: Date.now() + 1,
    })) as ToolJsonObject;
  };
  return { applied, sent, ask, stop: () => stop() };
}

afterEach(() => vi.unstubAllGlobals());

const NO_ANSWER: [string, Answer][] = [
  ['the connection is cut', () => Promise.reject(new TypeError('cut'))],
  [
    'the call is stopped',
    (request, stop) => {
      setTimeout(stop);
      return hangUntilAborted(request);
    },
  ],
  ...[502, 503, 504].map((status): [string, Answer] => [
    `a gateway answers a bare ${status}`,
    () => new Response('<html>Gateway</html>', { status }),
  ]),
  [
    'the answer cannot be read',
    () =>
      new Response('{"half":', {
        headers: { 'Content-Type': 'application/json' },
      }),
  ],
];

describe.each<[string, Call]>([
  ['a command', COMMAND],
  ['a route that writes', ROUTE],
])('%s that was applied', (_what, call) => {
  it.each(NO_ANSWER)(
    'is of unknown outcome when %s, and is sent again under its request id',
    async (_how, answer) => {
      const service = serve();

      const lost = await service.ask(call, { answer });

      const [requestId] = service.applied;
      expect(lost).toMatchObject({
        ok: false,
        code: 'outcome_unknown',
        message: expect.stringMatching(/unknown/),
        requestId,
        retry: 'same-request',
        hints: [expect.stringContaining('under the same request id')],
      });

      const again = await service.ask(call);

      expect(again).toMatchObject({ ok: true, requestId });
      if (call === COMMAND) expect(again.duplicate).toBe(true);
      expect(service.applied).toEqual([requestId]);

      // Decided now: asked for once more, it is a write of its own.
      const next = await service.ask(call);
      expect(next.requestId).not.toBe(requestId);
      expect(service.applied).toHaveLength(2);
    },
  );

  it('is not mixed up with another write or another conversation', async () => {
    const service = serve();
    const answer = () => Promise.reject(new TypeError('cut'));
    const one = await service.ask(call, { answer, conversationId: 'a' });

    const other = await service.ask(
      { ...call, args: { ...call.args, body: { name: 'Other' } } },
      { conversationId: 'a' },
    );
    const elsewhere = await service.ask(call, { conversationId: 'b' });
    const again = await service.ask(call, { conversationId: 'a' });

    expect(other.requestId).not.toBe(one.requestId);
    expect(elsewhere.requestId).not.toBe(one.requestId);
    expect(again.requestId).toBe(one.requestId);
  });

  it('keeps each of two like writes that were both lost', async () => {
    const service = serve();
    const answer = () => Promise.reject(new TypeError('cut'));
    const lost = await Promise.all([
      service.ask(call, { answer }),
      service.ask(call, { answer }),
    ]);

    await service.ask(call);
    await service.ask(call);

    expect(new Set(service.applied)).toEqual(
      new Set(lost.map(({ requestId }) => requestId)),
    );
    expect(service.applied).toHaveLength(2);
  });
});

describe('a write the service did decide, or that never left', () => {
  it('is cancelled when it is stopped before it is sent', async () => {
    const service = serve({
      canExecute: () => {
        service.stop();
        return Promise.resolve(true);
      },
    });

    expect(await service.ask(COMMAND)).toMatchObject({
      ok: false,
      code: 'aborted',
    });
    expect(service.sent).toEqual([]);
  });

  it.each<[string, (requestId: string) => Response, string]>([
    [
      'rejected',
      requestId =>
        problemOf(400, {
          code: 'crm.name-taken',
          result: {
            ...resultOf(requestId),
            status: 'rejected',
            error: { code: 'crm.name-taken', message: 'Name taken' },
          },
        }),
      'rejected',
    ],
    [
      'refused',
      () => problemOf(403, { code: 'wow.command.forbidden' }),
      'forbidden',
    ],
  ])(
    'is still %s when the call is stopped as the answer comes',
    async (_what, answer, code) => {
      const service = serve();
      const answered = await service.ask(COMMAND, {
        answer: (request, stop) => {
          stop();
          return answer(requestIdOf(request));
        },
      });
      expect(answered).toMatchObject({ ok: false, code });
    },
  );

  it('goes out under its request id again when the service asks for the same request', async () => {
    const service = serve();
    const busy = await service.ask(COMMAND, {
      answer: () => problemOf(429, { code: 'wow.command.busy' }),
    });
    expect(busy).toMatchObject({ code: 'failed', retry: 'same-request' });

    await service.ask(COMMAND);

    expect(service.sent[1]).toBe(service.sent[0]);
  });

  it.each<[string, () => Response, boolean]>([
    [
      'turned away for its caller',
      () => problemOf(403, { code: 'wow.command.forbidden' }),
      true,
    ],
    [
      'one too many',
      () => problemOf(429, { code: 'wow.request.rate-limited' }),
      true,
    ],
    [
      'refused for its request id',
      () => problemOf(409, { code: 'wow.command.request-id-reused' }),
      false,
    ],
  ])(
    'after a lost answer, a second attempt %s decides nothing of the first but by its id',
    async (_what, answer, kept) => {
      const service = serve();
      await service.ask(COMMAND, {
        answer: () => Promise.reject(new TypeError('cut')),
      });
      await service.ask(COMMAND, { answer });

      await service.ask(COMMAND);

      expect(service.sent[1]).toBe(service.sent[0]);
      expect(service.sent[2] === service.sent[0]).toBe(kept);
    },
  );

  it('is unknown when its wait timed out', async () => {
    const service = serve();
    expect(
      await service.ask(COMMAND, {
        answer: () => problemOf(504, { code: 'wow.wait.timeout' }),
      }),
    ).toMatchObject({
      code: 'outcome_unknown',
      requestId: service.sent[0],
    });
  });

  it('leaves a route that reads as it was', async () => {
    const service = serve();
    expect(
      await service.ask(READ, {
        answer: () => Promise.reject(new TypeError('cut')),
      }),
    ).toMatchObject({ code: 'failed' });
  });
});
