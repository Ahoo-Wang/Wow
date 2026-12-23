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
 * The digits a model passes as text reach the service as the number they
 * spell, read from the Manifest alone, and a number that may have lost some
 * is refused before the user is asked (#10462).
 */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createWowClientTools,
  type WowServiceEndpoint,
} from '../../src/client.js';
import { BASE_URL, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

/** The cases the generator's marks are held to as well. */
const SHARED = JSON.parse(
  readFileSync(
    join(
      import.meta.dirname,
      '../../../wow-client/fixtures/exact-number-cases.json',
    ),
    'utf8',
  ),
) as {
  $defs: { Pay: { properties: object }; Node: object };
  cases: { name: string; value: ToolJsonObject; json: string }[];
};

const DECIMAL = { type: 'number', format: 'decimal' };
const INT64 = { type: 'integer', format: 'int64' };
const TEXT = { type: 'string' };
const kindOf = (kind: string, no: object) => ({
  type: 'object',
  properties: { kind: { const: kind }, no },
  required: ['kind', 'no'],
});

const [context] = TEST_MANIFEST.contexts;
const [customer] = context.aggregates;
const MANIFEST = {
  ...TEST_MANIFEST,
  contexts: [
    {
      ...context,
      aggregates: [
        {
          ...customer,
          commands: [
            {
              name: 'Pay',
              aliases: [],
              schema: '#/$defs/Pay',
              creation: 'none',
              routes: [{ method: 'POST', path: '/crm/customer/{id}/pay' }],
            },
            {
              name: 'Count',
              aliases: [],
              schema: '#/$defs/Count',
              creation: 'none',
              idProperty: 'no',
              routes: [{ method: 'POST', path: '/crm/customer/count' }],
            },
          ],
        },
      ],
      routes: [
        {
          name: 'settle',
          route: { method: 'POST', path: '/crm/settle/{no}' },
          parameters: [
            { name: 'no', in: 'path', schema: TEXT, required: true },
            { name: 'after', in: 'query', schema: INT64, required: false },
          ],
          request: { $ref: '#/$defs/Pay' },
          response: { type: 'array', items: { $ref: '#/$defs/Pay' } },
        },
      ],
    },
  ],
  $defs: {
    ...SHARED.$defs,
    Pay: {
      type: 'object',
      properties: {
        ...SHARED.$defs.Pay.properties,
        // One name, a number in the one and a text in the other.
        refs: {
          type: 'array',
          items: { oneOf: [kindOf('card', INT64), kindOf('named', TEXT)] },
        },
        either: { ...DECIMAL, type: ['string', 'number'] },
        total: { ...DECIMAL, readOnly: true },
        meta: { type: 'object' },
      },
    },
    Count: { type: 'object', properties: { no: INT64 } },
  },
} as unknown as Manifest;

const WIDE = '9007199254740993';

type Tool = 'wow_command_execute' | 'wow_service_route';

/** The tools over a service that answers by `respond`: a call asked for as a runner asks, checked, shown, sent. */
function serve(
  respond: () => Response | Promise<Response>,
  host: Partial<WowServiceEndpoint> = {},
) {
  const { requests } = stubFetch(respond);
  const tools = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: MANIFEST, ...host } },
    commandPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.Pay', 'crm.customer.Count'],
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:settle'],
      allowWriteMethods: true,
    },
  });
  const ask = async (name: Tool, args: ToolJsonObject) => {
    const tool = tools.find(each => each.name === name)!;
    const ctx = { callId: 'c', signal: new AbortController().signal };
    const precheck = (await tool.precheck!(args)) as {
      allowed: boolean;
      reason?: string;
    };
    await tool.confirmation!(args, ctx);
    const output = (await tool.execute(args, {
      ...ctx,
      confirmedAt: Date.now() + 1,
    })) as ToolJsonObject;
    return { precheck, output, request: requests[0] };
  };
  return { ask, requests };
}

const answered = (json: string) => () =>
  new Response(json, { headers: { 'Content-Type': 'application/json' } });

const payArgs = (body: ToolJsonObject) => ({
  command: 'crm.customer.Pay',
  aggregateId: 'a',
  body,
});
const settleArgs = (
  body: ToolJsonObject,
  no: string | number = '1',
  after?: string | number,
) => ({
  context: 'crm',
  route: 'settle',
  pathParams: { no },
  ...(after === undefined ? {} : { query: { after } }),
  body,
});

const pay = (body: ToolJsonObject, host?: Partial<WowServiceEndpoint>) =>
  serve(answered('{}'), host).ask('wow_command_execute', payArgs(body));
const settle = (body: ToolJsonObject, host?: Partial<WowServiceEndpoint>) =>
  serve(answered('[]'), host).ask('wow_service_route', settleArgs(body));

afterEach(() => vi.unstubAllGlobals());

const roundedAt = (path: string) =>
  `Field "${path}" takes an exact number: pass its digits as a string, such as "19.90", since a JSON number may have lost some already.`;

describe.each([
  ['a command', pay],
  ['a route', settle],
])('the body of %s', (_what, send) => {
  it.each<[string, ToolJsonObject, string]>([
    ...SHARED.cases.map(
      ({ name, value, json }): [string, ToolJsonObject, string] => [
        name,
        value,
        json,
      ],
    ),
    ['a whole number a double holds', { amount: 19 }, '{"amount":19}'],
    [
      'one name of two alternatives, by the alternative it stands in',
      {
        refs: [
          { kind: 'card', no: WIDE },
          { kind: 'named', no: WIDE },
        ],
      },
      `{"refs":[{"kind":"card","no":${WIDE}},{"kind":"named","no":"${WIDE}"}]}`,
    ],
    ['digits where a text may stand too', { either: '17' }, '{"either":17}'],
    ['a text where digits may stand too', { either: 'x' }, '{"either":"x"}'],
    ['what the service computes, as it is', { total: 19.5 }, '{"total":19.5}'],
  ])('sends %s as the Manifest says it', async (_kind, body, sent) => {
    const { precheck, request } = await send(body);

    expect(precheck).toEqual({ allowed: true });
    expect(request?.text).toBe(sent);
  });

  it.each<[string, ToolJsonObject]>([
    ['amount', { amount: 19.5 }],
    ['count', { count: Number(WIDE) }],
    ['either', { either: Number(WIDE) }],
    ['lines[0].no', { lines: [{ kind: 'card', no: Number(WIDE) }] }],
    ['pair[1].no', { pair: ['card', { no: Number(WIDE) }] }],
  ])(
    'is refused before the user is asked when %s is a number that may be rounded',
    async (path, body) => {
      const { precheck, output, request } = await send(body);

      expect(precheck).toEqual({ allowed: false, reason: roundedAt(path) });
      expect(output).toMatchObject({ ok: false, code: 'validation_failed' });
      expect(request).toBeUndefined();
    },
  );

  it("takes the host's own marks beside the Manifest's, but not against it", async () => {
    const host = (marks: object) =>
      ({
        bodyNumbers: { 'crm.customer.Pay': marks },
        routeNumbers: { 'crm.settle': { request: marks } },
      }) as Partial<WowServiceEndpoint>;

    const beside = await send(
      { amount: '1.50', meta: { size: WIDE, pages: 7 } },
      host({ meta: { size: true, pages: true } }),
    );
    expect(beside.request?.text).toBe(
      `{"amount":1.50,"meta":{"size":${WIDE},"pages":7}}`,
    );

    const against = await send({ code: '17' }, host({ code: true }));
    expect(against.precheck.reason).toBe(
      'The host marks "code" as a number, and the Manifest says it is a string.',
    );
    expect(against.request).toBeUndefined();

    const none = await send({ meta: 'x' }, host({ meta: true }));
    expect(none.precheck.allowed).toBe(false);

    const rounded = await send(
      { amount: 19.5, meta: { size: Number(WIDE) } },
      host({ amount: true, meta: { size: true } }),
    );
    expect(rounded.precheck.reason).toBe(
      `${roundedAt('amount')} ${roundedAt('meta.size')}`,
    );
  });
});

it('sends the id a command names in its body as the number it is', async () => {
  const { request } = await serve(answered('{}')).ask('wow_command_execute', {
    command: 'crm.customer.Count',
    aggregateId: WIDE,
  });
  expect(request?.text).toBe(`{"no":${WIDE}}`);
});

it.each<ToolJsonObject>([
  { amount: '007' },
  { count: '1.0' },
  { count: '1e2' },
])(
  'does not take the text %j for a number: a command is refused, a route sends it as it is',
  async body => {
    expect((await pay(body)).precheck.allowed).toBe(false);
    expect((await settle(body)).request?.text).toBe(JSON.stringify(body));
  },
);

it.each<[string, Tool, ToolJsonObject, ToolJsonObject]>([
  [
    'command',
    'wow_command_execute',
    payArgs({ amount: '5', code: 'x' }),
    payArgs({ code: 'x', amount: 5 }),
  ],
  [
    'route',
    'wow_service_route',
    settleArgs({ amount: '5' }, '7', '8'),
    settleArgs({ amount: 5 }, 7, 8),
  ],
])(
  'sends a lost %s again under its request id when its digits are given as a number',
  async (_what, tool, first, again) => {
    const { ask, requests } = serve(() => Promise.reject(new TypeError('cut')));
    await ask(tool, first);
    await ask(tool, again);

    const [lost, repeated] = requests.map(({ headers }) =>
      headers.get('Wow-Request-Id'),
    );
    expect(lost).toBeTruthy();
    expect(repeated).toBe(lost);
  },
);

describe('a route', () => {
  it.each(SHARED.cases.map(({ name, value, json }) => [name, value, json]))(
    'gives %s of its answer as its digits',
    async (_name, value, json) => {
      const { ask } = serve(answered(`[${json as string}]`));
      const { output } = await ask('wow_service_route', settleArgs({}));
      expect(output.data).toEqual([value]);
    },
  );

  it.each<[string, (string | number)[], string]>([
    ['pathParams.no', [Number(WIDE)], 'text'],
    ['query.after', ['1', Number(WIDE)], 'an exact number'],
    ['query.after', ['1', 1.5], 'an exact number'],
  ])(
    'refuses a number of %s that may be rounded (%j)',
    async (path, [no, after], what) => {
      const { ask } = serve(answered('[]'));
      const { precheck, request } = await ask(
        'wow_service_route',
        settleArgs({}, no, after),
      );
      expect(precheck.reason).toContain(`Field "${path}" takes ${what}: pass`);
      expect(request).toBeUndefined();
    },
  );

  it.each<[(string | number)[], string]>([
    [[WIDE, WIDE], `${WIDE}?after=${WIDE}`],
    [[7, 8], '7?after=8'],
    [[1.5], '1.5'],
  ])('takes %j in its path and query', async ([no, after], target) => {
    const { ask } = serve(answered('[]'));
    const { request } = await ask(
      'wow_service_route',
      settleArgs({}, no, after),
    );
    expect(request?.url).toBe(`${BASE_URL}/crm/settle/${target}`);
  });
});
