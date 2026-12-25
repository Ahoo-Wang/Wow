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
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import { SentWrites } from '../../src/client/sentWrites.js';
import { DEFAULT_SNAPSHOT_TTL_MS } from '../../src/core/snapshots.js';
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

const cut = () => Promise.reject(new TypeError('cut'));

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

/** A route that writes to a path and a query. */
const PUSH = {
  name: 'push',
  route: { method: 'POST', path: '/crm/push/{day}' },
  parameters: [
    { name: 'day', in: 'path', schema: { type: 'string' }, required: true },
    { name: 'to', in: 'query', schema: { type: 'string' }, required: false },
  ],
};
const DELETE = 'wow.lifecycle.DeleteAggregate';
const [context] = TEST_MANIFEST.contexts;
/** The aggregates of `contextName`, each with the lifecycle command every one takes under one name. */
const aggregatesOf = (contextName: string) =>
  context.aggregates.map(aggregate => ({
    ...aggregate,
    commands: [
      ...aggregate.commands.filter(({ name }) => name !== DELETE),
      {
        name: DELETE,
        aliases: [],
        schema: '#/$defs/Empty',
        creation: 'none',
        system: true,
        routes: [
          { method: 'DELETE', path: `/${contextName}/${aggregate.name}/{id}` },
        ],
      },
    ],
  }));
const MANIFEST = {
  ...TEST_MANIFEST,
  contexts: [
    {
      ...context,
      aggregates: aggregatesOf('crm'),
      routes: [...context.routes!, PUSH, { ...PUSH, name: 'pull' }],
    },
    // Another context with aggregates of the same names.
    {
      ...context,
      name: 'sales',
      routes: [],
      aggregates: aggregatesOf('sales'),
    },
  ],
} as Manifest;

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
  correlationId: 'cmd-1',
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
function serve(
  options: { canExecute?: () => Promise<boolean>; now?: () => number } = {},
) {
  /** The request ids whose write was applied. */
  const applied: string[] = [];
  const sent: string[] = [];
  let answer: Answer | undefined;
  /** Whether the request reaches the service at all. */
  let applies = true;
  let stop = () => {};
  /** Whether the user has confirmed the call. */
  let executing = false;
  stubFetch(request => {
    const requestId = requestIdOf(request);
    sent.push(requestId);
    const duplicate = applied.includes(requestId);
    if (!duplicate && applies) applied.push(requestId);
    if (answer) return answer(request, stop);
    return jsonResponse(
      request.url.includes('/update')
        ? { ...resultOf(requestId), status: 'succeeded', duplicate }
        : { done: true },
    );
  });
  const tools = createWowClientTools({
    services: {
      crm: { fetcher: testFetcher(), manifest: MANIFEST },
      other: { fetcher: testFetcher(), manifest: MANIFEST },
    },
    defaultService: 'crm',
    ...(options.now === undefined ? {} : { now: options.now }),
    commandPolicy: {
      enabled: true,
      allowedCommands: [
        'crm.customer.UpdateCustomer',
        'crm.customer.PatchByBodyId',
        DELETE,
      ],
      allowDestructive: true,
      ...(options.canExecute === undefined
        ? {}
        : { canExecute: options.canExecute }),
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:syncWebhook', 'crm:summary', 'crm:push', 'crm:pull'],
      allowWriteMethods: true,
    },
  });
  let calls = 0;
  const ask = async (
    { tool: name, args }: Call,
    how: { answer?: Answer; conversationId?: string; applies?: boolean } = {},
  ) => {
    const tool = tools.find(found => found.name === name)!;
    const controller = new AbortController();
    stop = () => controller.abort();
    answer = how.answer;
    applies = how.applies !== false;
    const ctx = {
      callId: `call-${(calls += 1)}`,
      signal: controller.signal,
      ...(how.conversationId === undefined
        ? {}
        : { conversationId: how.conversationId }),
    };
    executing = false;
    await tool.confirmation!(args, ctx);
    executing = true;
    return (await tool.execute(args, {
      ...ctx,
      confirmedAt: (options.now?.() ?? Date.now()) + 1,
    })) as ToolJsonObject;
  };
  /** Stops the call between its confirmation and its sending. */
  const stopUnsent = () => {
    if (executing) stop();
    return Promise.resolve(true);
  };
  return { applied, sent, ask, stopUnsent };
}

afterEach(() => vi.unstubAllGlobals());

const NO_ANSWER: [string, Answer][] = [
  ['the connection is cut', cut],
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
    "a handler that threw is answered with the service's own 500, without a code",
    () => problemOf(500, { type: 'about:blank', retry: 'none' }),
  ],
  ...[{}, { status: 502 }].map((own): [string, Answer] => [
    `a gateway answers a 502 of its own with a null result and ${JSON.stringify(own)}`,
    () =>
      new Response(
        JSON.stringify({ ...own, code: 'SYSTEM_ERROR', result: null }),
        { status: 502 },
      ),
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
      const [said] = again.warnings as string[];
      expect(said).toContain(
        call === COMMAND
          ? 'had been applied already, and this call applied nothing further'
          : 'is up to the route',
      );
      expect(said).toContain('the same call from now on is a new write');
      expect(service.applied).toEqual([requestId]);

      // Decided now: asked for once more, it is a write of its own.
      const next = await service.ask(call);
      expect(next.requestId).not.toBe(requestId);
      expect(service.applied).toHaveLength(2);
    },
  );

  it('says when it had not been applied, and that a like one is still open', async () => {
    const service = serve();
    await Promise.all([
      service.ask(call, { answer: cut, applies: false }),
      service.ask(call, { answer: cut, applies: false }),
    ]);

    const [first] = (await service.ask(call)).warnings as string[];
    const [second] = (await service.ask(call)).warnings as string[];

    if (call === COMMAND)
      expect(first).toContain('had not been applied, and this call applied it');
    expect(first).toContain('1 more like it got no answer');
    expect(second).toContain('the same call from now on is a new write');
    expect(service.sent.slice(2)).toEqual(service.sent.slice(0, 2));
    expect(service.applied).toHaveLength(2);
  });
});

it.each([
  ['status', { status: 'deferred' }],
  ['stage', { status: 'rejected', hop: { stage: 'sealed' } }],
])(
  'a command is of unknown outcome when a newer service answers a %s these tools do not know',
  async (_what, ended) => {
    const service = serve();
    const error = { code: 'crm.later', message: 'Said' };
    const later = await service.ask(COMMAND, {
      answer: request =>
        problemOf(500, {
          code: 'crm.later',
          detail: 'Said',
          retry: 'none',
          result: { ...resultOf(requestIdOf(request)), error, ...ended },
        }),
    });
    expect(later).toMatchObject({
      code: 'outcome_unknown',
      message: expect.stringContaining('Said'),
      requestId: service.applied[0],
    });
    expect(later.message).not.toContain('no answer');
    expect((await service.ask(COMMAND)).requestId).toBe(service.applied[0]);
  },
);

describe('the same write', () => {
  const COUNTED = {
    tool: 'wow_command_execute',
    args: { ...COMMAND.args, expectedVersion: 4 },
  };
  const DELETED = {
    tool: 'wow_command_execute',
    args: {
      command: DELETE,
      aggregateId: 'a',
      targetAggregate: { context: 'crm', name: 'customer' },
    },
  };
  const PUSHED = {
    tool: 'wow_service_route',
    args: {
      context: 'crm',
      route: 'push',
      pathParams: { day: 'd1' },
      query: { to: 'a' },
      body: { target: 'x' },
    },
  };

  it.each<[string, Call, ToolJsonObject]>([
    ['command', COUNTED, { command: 'crm.customer.PatchByBodyId' }],
    ['aggregate id', COUNTED, { aggregateId: 'cust-2' }],
    ['expected version', COUNTED, { expectedVersion: 5 }],
    ['body', COUNTED, { body: { name: 'Other', customerId: 'cust-1' } }],
    ['service', COUNTED, { service: 'other' }],
    [
      'aggregate',
      DELETED,
      { targetAggregate: { context: 'crm', name: 'profile' } },
    ],
    [
      'context',
      DELETED,
      { targetAggregate: { context: 'sales', name: 'customer' } },
    ],
    ['route', PUSHED, { route: 'pull' }],
    ['path', PUSHED, { pathParams: { day: 'd2' } }],
    ['query', PUSHED, { query: { to: 'b' } }],
    ['body', PUSHED, { body: { target: 'y' } }],
    ['service', PUSHED, { service: 'other' }],
  ])(
    'is another one by its %s (%#)',
    async (_part, { tool, args }, changed) => {
      const service = serve();
      // What the first has in common with the second but for the part.
      const base =
        changed.command === undefined
          ? args
          : { ...args, body: { name: 'Acme', customerId: 'cust-1' } };
      await service.ask({ tool, args: base }, { answer: cut });

      await service.ask({ tool, args: { ...base, ...changed } });
      await service.ask({ tool, args: base });

      expect(service.sent).toHaveLength(3);
      expect(service.sent[1]).not.toBe(service.sent[0]);
      expect(service.sent[2]).toBe(service.sent[0]);
    },
  );

  it.each([COMMAND, ROUTE])(
    'is another one in another conversation (%#)',
    async call => {
      const service = serve();
      await service.ask(call, { answer: cut, conversationId: 'a' });
      await service.ask(call, { conversationId: 'b' });
      await service.ask(call, { conversationId: 'a' });
      expect(service.sent[1]).not.toBe(service.sent[0]);
      expect(service.sent[2]).toBe(service.sent[0]);
    },
  );
});

describe('a write the service did decide, or that never left', () => {
  it('is cancelled when it is stopped before it is sent', async () => {
    const service = serve({
      canExecute: () => service.stopUnsent(),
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

  const page = (status: number) => () =>
    new Response('<html>Proxy</html>', { status });
  const coded = (status: number, code: string) => () =>
    problemOf(status, { code });
  /** The service's own refusal of the command, given at `stage`. */
  const refusedAt =
    (stage: 'accepted' | 'committed', status: number, code: string): Answer =>
    request =>
      problemOf(status, {
        code,
        result: {
          ...resultOf(requestIdOf(request)),
          hop: { stage },
          status: 'rejected',
          error: { code, message: 'No' },
        },
      });

  it.each<[string, Answer]>([
    ['turned away for its caller', coded(403, 'wow.command.forbidden')],
    ['asked who it is', coded(401, 'wow.auth.unauthenticated')],
    ['one too many', coded(429, 'wow.request.rate-limited')],
    ['answered 400 by a proxy', page(400)],
    ['answered 404 by a proxy', page(404)],
    ['answered 408 by a proxy', page(408)],
    ['answered 413 by a proxy', page(413)],
    ['answered by a proxy with a code of its own', coded(400, 'BAD_REQUEST')],
    ['answered by a proxy with a dotted one', coded(400, 'Request.Invalid')],
    ['refused without a result', coded(422, 'crm.name-taken')],
    [
      'refused at admission by a validator',
      refusedAt('accepted', 400, 'wow.command.invalid'),
    ],
    [
      'refused at admission by a transformer',
      refusedAt('accepted', 422, 'crm.name-taken'),
    ],
    [
      'stopped before it is sent',
      () => {
        throw new Error('not sent');
      },
    ],
  ])(
    'leaves the lost one before it open, and says so, when it is %s',
    async (what, answer) => {
      let stops = false;
      const service = serve({
        canExecute: () =>
          stops ? service.stopUnsent() : Promise.resolve(true),
      });
      await service.ask(COMMAND, { answer: cut });
      stops = what === 'stopped before it is sent';
      const second = await service.ask(COMMAND, { answer });
      stops = false;

      const [requestId] = service.sent;
      expect(second).toMatchObject({ ok: false, requestId });
      expect(second.code).not.toBe('outcome_unknown');
      expect((second.hints as string[])[0]).toContain(
        `under the request id ${requestId}, may have been applied`,
      );

      await service.ask(COMMAND);
      expect(new Set(service.sent)).toEqual(new Set([requestId]));
      expect(service.applied).toEqual([requestId]);
    },
  );

  it.each<[string, Answer]>([
    ['rejects the command', refusedAt('committed', 400, 'crm.name-taken')],
    ['forbids it', refusedAt('committed', 403, 'wow.aggregate.forbidden')],
  ])(
    'closes the lost one before it when its aggregate %s',
    async (_how, answer) => {
      const service = serve();
      await service.ask(COMMAND, { answer: cut, applies: false });
      const decided = await service.ask(COMMAND, { answer, applies: false });
      expect(JSON.stringify(decided)).not.toContain('earlier attempt');

      await service.ask(COMMAND);

      expect(service.sent[1]).toBe(service.sent[0]);
      expect(service.sent[2]).not.toBe(service.sent[0]);
    },
  );

  it.each<[string, string, Call]>(
    (
      [
        [
          'wow.command.request-voided',
          'Nothing was applied under this request id, and nothing will be: the same call from now on is a new write.',
        ],
        [
          'wow.command.request-id-reused',
          'A command was committed under this request id already: look at the state first, for a command with wow_query(mode: "state"). The same call from now on is a new write.',
        ],
      ] as const
    ).flatMap(([code, hint]) => [
      [code, hint, COMMAND],
      [code, hint, ROUTE],
    ]),
  )(
    'is a new one after %s, which it says alone (%#)',
    async (code, hint, call) => {
      const service = serve();
      await service.ask(call, { answer: cut, applies: false });

      const spent = await service.ask(call, {
        answer:
          call === ROUTE ? coded(409, code) : refusedAt('committed', 409, code),
        applies: false,
      });
      await service.ask(call);

      expect(spent).toMatchObject({ ok: false, requestId: service.sent[0] });
      expect((spent.hints as string[])[0]).toBe(hint);
      expect(JSON.stringify(spent)).not.toMatch(/earlier attempt|fresh call/);
      expect(service.sent[1]).toBe(service.sent[0]);
      expect(service.sent[2]).not.toBe(service.sent[0]);
    },
  );

  it('keeps its place among like ones when it is left open again', async () => {
    const service = serve();
    await Promise.all([
      service.ask(COMMAND, { answer: cut, applies: false }),
      service.ask(COMMAND, { answer: cut, applies: false }),
    ]);
    const [first, second] = service.sent;

    await service.ask(COMMAND, { answer: page(404), applies: false });
    await service.ask(COMMAND);
    await service.ask(COMMAND);

    expect(service.sent.slice(2)).toEqual([first, first, second]);
  });

  it('answers with the request id it was sent with, past a saga too, and with every digit', async () => {
    const service = serve();
    const answer = JSON.stringify({
      ...resultOf('of-the-saga'),
      commandId: 'cmd-2',
      hop: { stage: 'handled', subscription: 'billing.invoice' },
      status: 'succeeded',
      results: { total: '#' },
    }).replace('"#"', '9007199254740993');
    const told = await service.ask(COMMAND, {
      answer: () =>
        new Response(answer, {
          headers: { 'Content-Type': 'application/json' },
        }),
    });
    expect(told).toMatchObject({
      ok: true,
      requestId: service.sent[0],
      results: { total: '9007199254740993' },
    });
  });

  it('is not said to be settled when the second attempt was only accepted', async () => {
    const service = serve();
    await service.ask(COMMAND, { answer: cut });

    const accepted = await service.ask(
      { ...COMMAND, args: { ...COMMAND.args, wait: 'accepted' } },
      {
        answer: request =>
          jsonResponse(
            {
              ...resultOf(requestIdOf(request)),
              hop: { stage: 'accepted' },
              status: 'succeeded',
              version: null,
            },
            202,
          ),
      },
    );
    const [said] = accepted.warnings as string[];
    expect(said).toContain('was taken and not decided yet');
    expect(said).not.toContain('this call applied it');

    const settled = await service.ask(COMMAND);
    expect(settled.requestId).toBe(service.sent[0]);
    expect((settled.warnings as string[])[0]).toContain('nothing further');
  });

  it("is not settled by what a route's handler meets the second time", async () => {
    const service = serve();
    await service.ask(ROUTE, { answer: cut });

    // Sold out, by the first attempt: the handler ran again.
    const second = await service.ask(ROUTE, {
      answer: coded(409, 'crm.sold-out'),
    });
    await service.ask(ROUTE);

    const [requestId] = service.sent;
    expect(second).toMatchObject({ ok: false, code: 'conflict', requestId });
    expect((second.hints as string[])[0]).toContain('may have been applied');
    expect(new Set(service.sent)).toEqual(new Set([requestId]));
  });

  it('is failed by a code of a context named http, which is no relayed status', async () => {
    const service = serve();
    expect(
      await service.ask(COMMAND, {
        answer: () => problemOf(500, { code: 'http.down', retry: 'none' }),
      }),
    ).toMatchObject({ code: 'failed' });
  });

  it.each<[string, object]>([
    [
      'a handler past its commit',
      { hop: { stage: 'handled', subscription: 'billing.invoice' } },
    ],
    ['a command a saga derived from it', { commandId: 'cmd-2' }],
  ])(
    'is of unknown outcome when the wait ran out at %s',
    async (_at, reached) => {
      const service = serve();
      const told = await service.ask(COMMAND, {
        answer: request =>
          problemOf(504, {
            code: 'wow.wait.timeout',
            retry: 'same-request',
            result: {
              ...resultOf(requestIdOf(request)),
              ...reached,
              status: 'failed',
              error: { code: 'wow.wait.timeout', message: 'Out of time' },
            },
          }),
      });

      expect(told).toMatchObject({
        code: 'outcome_unknown',
        requestId: service.sent[0],
        details: { status: 504, problemCode: 'wow.wait.timeout' },
        hints: [expect.stringContaining('under the same request id')],
      });
      expect((await service.ask(COMMAND)).requestId).toBe(service.sent[0]);
    },
  );

  it.each<[string, number, object]>([
    [
      'its subscription parked',
      500,
      {
        hop: { stage: 'handled', subscription: 'billing.invoice' },
        status: 'failed',
        error: { code: 'wow.subscription.parked', message: 'parked' },
      },
    ],
    [
      'a handler of its commit rejected it',
      403,
      {
        hop: { stage: 'handled', subscription: 'billing.invoice' },
        status: 'rejected',
        error: { code: 'billing.no-account', message: 'No account' },
      },
    ],
    [
      'a command a saga derived from it was rejected',
      409,
      {
        commandId: 'cmd-2',
        requestId: 'of-the-saga',
        status: 'rejected',
        error: { code: 'wow.aggregate.exists', message: 'Exists' },
      },
    ],
  ])(
    'goes out under its request id again after %s',
    async (_what, status, ended) => {
      const service = serve();
      const past: Answer = request =>
        problemOf(status, {
          code: (ended as { error: { code: string } }).error.code,
          result: { ...resultOf(requestIdOf(request)), ...ended },
        });
      const first = await service.ask(COMMAND, { answer: past });
      // Answered alike again: it says so itself, nothing of an earlier attempt.
      const second = await service.ask(COMMAND, { answer: past });

      for (const told of [first, second]) {
        expect(told).toMatchObject({
          ok: false,
          code: 'failed',
          requestId: service.sent[0],
        });
        expect(told.hints).toHaveLength(1);
      }

      const again = await service.ask(COMMAND);

      expect(service.applied).toEqual([service.sent[0]]);
      expect((again.warnings as string[])[0]).toContain('nothing further');
    },
  );

  it.each([COMMAND, ROUTE])(
    'is unknown when a gateway behind the service was the one to answer (%#)',
    async call => {
      const service = serve();
      expect(
        await service.ask(call, {
          answer: () =>
            problemOf(502, { code: 'http.502', retry: 'same-request' }),
        }),
      ).toMatchObject({
        code: 'outcome_unknown',
        message: expect.stringContaining('is unknown'),
        requestId: service.sent[0],
      });
    },
  );

  it.each([COMMAND, ROUTE])(
    'is unknown when a gateway answered a 502 with a code of its own (#10541) (%#)',
    async call => {
      const service = serve();
      expect(
        await service.ask(call, {
          answer: () =>
            new Response('{"status":502,"code":"BAD_GATEWAY"}', {
              status: 502,
            }),
        }),
      ).toMatchObject({
        code: 'outcome_unknown',
        requestId: service.sent[0],
      });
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
        answer: cut,
      }),
    ).toMatchObject({ code: 'failed' });
  });

  it('tells a non-query service route answered 503 wow.storage.unavailable as unknown, while commands and read routes stay failed (#10973)', async () => {
    const storageUnavailable: Answer = () =>
      problemOf(503, { code: 'wow.storage.unavailable' });

    const routeService = serve();
    const routeLost = await routeService.ask(ROUTE, {
      answer: storageUnavailable,
    });
    expect(routeLost).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      requestId: routeService.sent[0],
      retry: 'same-request',
      details: { status: 503, problemCode: 'wow.storage.unavailable' },
      hints: [expect.stringContaining('look at the state first')],
    });
    const routeRetry = await routeService.ask(ROUTE);
    expect(routeRetry).toMatchObject({
      ok: true,
      requestId: routeService.sent[0],
    });
    expect((routeRetry.warnings as string[])[0]).toContain(
      `under the request id ${routeService.sent[0]}`,
    );

    const commandService = serve();
    expect(
      await commandService.ask(COMMAND, { answer: storageUnavailable }),
    ).toMatchObject({
      ok: false,
      code: 'failed',
      retry: 'same-request',
    });

    const readService = serve();
    expect(
      await readService.ask(READ, { answer: storageUnavailable }),
    ).toMatchObject({
      ok: false,
      code: 'failed',
    });
  });

  it('bounds remembered unanswered writes to 16 entries and gives evicted ones a new request id (#10723)', async () => {
    const service = serve();
    const callOf = (index: number): Call => ({
      tool: 'wow_command_execute',
      args: {
        ...COMMAND.args,
        aggregateId: `cust-${index}`,
      },
    });

    const firstLost = await service.ask(callOf(0), { answer: cut });
    expect(firstLost).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      hints: [expect.stringContaining('look at the state first')],
    });
    for (let index = 1; index < 17; index += 1) {
      await service.ask(callOf(index), { answer: cut });
    }

    // Entry 0 was evicted when entry 16 arrived: a like call takes a new id.
    const evictedRetry = await service.ask(callOf(0));
    expect(evictedRetry.requestId).not.toBe(service.sent[0]);
    expect(evictedRetry.warnings).toBeUndefined();

    // Entry 1 is still within the 16 retained entries: it reuses its original id.
    const retainedRetry = await service.ask(callOf(1));
    expect(retainedRetry.requestId).toBe(service.sent[1]);
    expect((retainedRetry.warnings as string[])[0]).toContain(
      `under the request id ${service.sent[1]}`,
    );
  });

  it('expires remembered unanswered writes after 10 minutes and gives a later like call a new request id (#10723)', async () => {
    let clock = 1_000_000;
    const service = serve({ now: () => clock });

    const lostA = await service.ask(COMMAND, { answer: cut });
    expect(lostA).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      hints: [expect.stringContaining('look at the state first')],
    });
    const idA = service.sent[0];

    // Just before the 10-minute lifetime, the remembered id is still reused.
    clock += DEFAULT_SNAPSHOT_TTL_MS - 1;
    const withinLifetime = await service.ask(COMMAND);
    expect(withinLifetime.requestId).toBe(idA);

    // Past the 10-minute lifetime, the entry expires and a like call takes a new id.
    const lostB = await service.ask(COMMAND, { answer: cut });
    expect(lostB).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      hints: [expect.stringContaining('look at the state first')],
    });
    const idB = service.sent[service.sent.length - 1];
    clock += DEFAULT_SNAPSHOT_TTL_MS;
    const afterExpiry = await service.ask(COMMAND);
    expect(afterExpiry.requestId).not.toBe(idB);
    expect(afterExpiry.warnings).toBeUndefined();
  });

  it('keys open writes by a compact digest instead of holding full bodies in memory (#10723)', async () => {
    const writes = new SentWrites();
    const signal = new AbortController().signal;
    const marker = `SECRET_BODY_MARKER_${'x'.repeat(10_000)}`;
    const sentIds: string[] = [];

    await writes.send({
      kind: 'route',
      identity: { a: 1, b: { payload: marker } },
      signal,
      call: requestId => {
        sentIds.push(requestId);
        return cut();
      },
    });

    expect(writes.size).toBe(1);
    const snapshot = JSON.stringify(writes);
    expect(snapshot).not.toContain('SECRET_BODY_MARKER_');
    expect(snapshot.length).toBeLessThan(500);

    // Same payload with reversed key order matches the same digest and reuses requestId.
    await writes.send({
      kind: 'route',
      identity: { b: { payload: marker }, a: 1 },
      signal,
      call: async requestId => {
        sentIds.push(requestId);
        return { output: { ok: true, requestId }, decided: true };
      },
    });
    expect(sentIds[1]).toBe(sentIds[0]);
    expect(writes.size).toBe(0);
  });
});
