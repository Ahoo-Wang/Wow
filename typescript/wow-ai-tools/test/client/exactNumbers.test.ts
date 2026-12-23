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
/** As the Manifest writes what may be null. */
const nullable = (key: string) => ({
  anyOf: [{ type: 'null' }, { $ref: `#/$defs/${key}` }],
});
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
            { name: 'raw', in: 'query', schema: {}, required: false },
          ],
          request: { $ref: '#/$defs/Pay' },
          response: { type: 'array', items: { $ref: '#/$defs/Pay' } },
        },
        {
          name: 'ship',
          route: { method: 'POST', path: '/crm/ship' },
          request: nullable('Address'),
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
        address: nullable('Address'),
        textFirst: { anyOf: [TEXT, INT64] },
        // The first alternative asks for what is computed beside it.
        due: {
          type: 'object',
          properties: { total: { ...DECIMAL, readOnly: true } },
          anyOf: [
            { type: 'object', required: ['total'], properties: { no: INT64 } },
            { type: 'object', properties: { no: TEXT } },
          ],
        },
        // As a schema written by hand may say it.
        bare: { type: 'integer' },
        bareOrText: { type: ['string', 'integer'] },
        bareFirst: { anyOf: [{ type: 'integer' }, TEXT] },
        bareOrAny: { type: ['string', 'number', 'integer'] },
        // An unsigned number of 64 bits, its bound as the tools read it.
        share: {
          type: 'integer',
          format: 'bigint',
          minimum: 0,
          maximum: '18446744073709551615',
        },
        either: { ...DECIMAL, type: ['string', 'number'] },
        total: { ...DECIMAL, readOnly: true },
        meta: { type: 'object' },
        closed: {
          type: 'object',
          properties: { no: INT64 },
          additionalProperties: false,
        },
      },
    },
    Address: {
      type: 'object',
      properties: { no: INT64, price: DECIMAL, street: TEXT },
      required: ['no', 'street'],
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
      allowedRoutes: ['crm:settle', 'crm:ship'],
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

const roundedAt = (path: string, example = '19.90', what = 'an exact number') =>
  `Field "${path}" takes ${what}: pass its digits as a string, such as "${example}", since a JSON number may have lost some already.`;
/** Of a place where digits are the text they are, which no advice may hide. */
const textAt = (path: string, what: string) =>
  `Field "${path}" takes ${what}, and a JSON number this wide may have lost digits already. Its digits as a string are sent as a text, not as a number: only marks of the host (bodyNumbers, routeNumbers) send them as one.`;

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
    [
      'the alternative that asks for what the service computes beside it',
      { due: { no: WIDE } },
      `{"due":{"no":${WIDE}}}`,
    ],
    [
      'digits as text where the alternatives have a text first',
      { textFirst: WIDE },
      `{"textFirst":"${WIDE}"}`,
    ],
    [
      'the digits of an integer without a format',
      { bare: WIDE },
      `{"bare":${WIDE}}`,
    ],
    ['a small integer without a format', { bare: 7 }, '{"bare":7}'],
    [
      'digits as text where a text may stand beside such an integer',
      { bareOrText: '42' },
      '{"bareOrText":"42"}',
    ],
    [
      'digits as text where the schema says nothing',
      { meta: { size: WIDE } },
      `{"meta":{"size":"${WIDE}"}}`,
    ],
    [
      'digits as text where a text is the second alternative to one',
      { bareFirst: '42' },
      '{"bareFirst":"42"}',
    ],
    [
      'a fraction where any number and a text may stand',
      { bareOrAny: 1.5 },
      '{"bareOrAny":1.5}',
    ],
    [
      'the largest number its bound allows',
      { share: '18446744073709551615' },
      '{"share":18446744073709551615}',
    ],
    [
      'a wide number where the service computes, as it is',
      { total: Number(WIDE) },
      `{"total":${Number(WIDE)}}`,
    ],
    ['digits where a text may stand too', { either: '17' }, '{"either":17}'],
    ['a text where digits may stand too', { either: 'x' }, '{"either":"x"}'],
    ['what the service computes, as it is', { total: 19.5 }, '{"total":19.5}'],
  ])('sends %s as the Manifest says it', async (_kind, body, sent) => {
    const { precheck, request } = await send(body);

    expect(precheck).toEqual({ allowed: true });
    expect(request?.text).toBe(sent);
  });

  it.each<[string, ToolJsonObject, string?]>([
    ['amount', { amount: 19.5 }],
    ['count', { count: Number(WIDE) }, '42'],
    ['bare', { bare: Number(WIDE) }, '42'],
    ['either', { either: Number(WIDE) }],
    ['lines[0].no', { lines: [{ kind: 'card', no: Number(WIDE) }] }, '42'],
    ['pair[1].no', { pair: ['card', { no: Number(WIDE) }] }, '42'],
  ])(
    'is refused before the user is asked when %s is a number that may be rounded',
    async (path, body, example) => {
      const { precheck, output, request } = await send(body);

      expect(precheck).toEqual({
        allowed: false,
        reason: roundedAt(path, example),
      });
      expect(output).toMatchObject({ ok: false, code: 'validation_failed' });
      expect(request).toBeUndefined();
    },
  );

  it.each<[string, ToolJsonObject, string]>([
    ['bareOrText', { bareOrText: Number(WIDE) }, 'a text or a whole number'],
    ['bareFirst', { bareFirst: Number(WIDE) }, 'a text or a whole number'],
    ['meta.size', { meta: { size: Number(WIDE) } }, 'any value'],
  ])(
    'is refused when %s is a number that may be rounded, and told that its digits go out as a text',
    async (path, body, what) => {
      const { precheck, request } = await send(body);
      expect(precheck.reason).toBe(textAt(path, what));
      expect(request).toBeUndefined();
    },
  );

  it.each<[string, ToolJsonObject, RegExp]>([
    [
      'count',
      { count: 1.5 },
      /^Field "count" has invalid type; expected integer( \| null)?\.$/,
    ],
    [
      'bareOrText',
      { bareOrText: 1.5 },
      /^Field "bareOrText" has invalid type; expected string \| integer\.$/,
    ],
    // A command says first that it is neither of the two.
    [
      'bareFirst',
      { bareFirst: 1.5 },
      /Field "bareFirst" has invalid type; expected integer\.$/,
    ],
  ])(
    'says of a fraction of the integer %s that it is of the wrong type, and no more',
    async (_path, body, why) => {
      const { precheck, request } = await send(body);
      expect(precheck.reason).toMatch(why);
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

    const either = await send({ textFirst: '17' }, host({ textFirst: true }));
    expect(either.request?.text).toBe('{"textFirst":17}');

    const none = await send({ meta: 'x' }, host({ meta: true }));
    expect(none.precheck.allowed).toBe(false);

    const rounded = await send(
      {
        amount: 19.5,
        meta: { size: Number(WIDE), rate: 1.5 },
        bareOrText: Number(WIDE),
      },
      host({
        amount: true,
        meta: { size: true, rate: true },
        bareOrText: true,
      }),
    );
    // Where the host marks them, the digits do go out as a number.
    expect(rounded.precheck.reason).toBe(
      `${roundedAt('amount')} ${roundedAt('meta.size', '42')} ${roundedAt('bareOrText', '42')} ${roundedAt('meta.rate')}`,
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

it('refuses an id that is no number where the body takes it as one', async () => {
  const { precheck, request } = await serve(answered('{}')).ask(
    'wow_command_execute',
    { command: 'crm.customer.Count', aggregateId: '007' },
  );
  expect(precheck.reason).toBe(
    'Field "no" has invalid type; expected integer.',
  );
  expect(request).toBeUndefined();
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

it.each<[string, string]>([
  ['-5', 'must be >= 0'],
  ['28446744073709551615', 'must be <= 18446744073709551615'],
])('holds the digits %s to the bounds of the number', async (share, why) => {
  const { precheck } = await pay({ share });
  expect(precheck.reason).toBe(`Field "share" ${why}.`);
});

it('says of a wide number under a name the schema does not have that the name is unknown, and no more', async () => {
  const { precheck } = await pay({ closed: { on: Number(WIDE) } });
  expect(precheck.reason).toBe(
    'Unknown property "closed.on" is not allowed. Allowed properties: no.',
  );
});

it('names an integer without a format among the numbers to pass as text, where no text may stand', async () => {
  const tools = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: MANIFEST } },
    includeCatalogTool: true,
    commandPolicy: { enabled: true, allowedCommands: ['crm.customer.Pay'] },
    routePolicy: { enabled: true, allowedRoutes: ['crm:settle'] },
  });
  const tool = (name: string) => tools.find(each => each.name === name)!;
  const { exactNumberFields } = (await tool('catalog_discover').execute(
    { action: 'command_schema', command: 'crm.customer.Pay' },
    { signal: new AbortController().signal },
  )) as { exactNumberFields: string[] };
  expect(exactNumberFields).toEqual(
    expect.arrayContaining(['amount', 'textFirst', 'bare', 'share', 'either']),
  );
  expect(exactNumberFields).not.toContain('bareOrText');
  expect(exactNumberFields).not.toContain('bareFirst');

  const { output } = await pay({ bare: Number(WIDE) });
  expect(output.hints).toEqual([
    expect.stringContaining(
      'or an integer without a format where no text may stand too',
    ),
  ]);
  const body = (name: Tool) =>
    (
      tool(name).parameters.properties as Record<
        string,
        { description: string }
      >
    ).body.description;
  for (const name of ['wow_command_execute', 'wow_service_route'] as const)
    expect(body(name)).toContain(
      'or integer without a format where no text may stand too',
    );
});

it('shows the bound of a Manifest it reads with every digit', async () => {
  const text = JSON.stringify({
    ...MANIFEST,
    $defs: { ...MANIFEST.$defs, Count: { type: 'object', bound: '#' } },
  }).replace(
    '"bound":"#"',
    '"properties":{"no":{"type":"integer","format":"bigint","maximum":18446744073709551615}}',
  );
  stubFetch(answered(text));
  const discover = createWowClientTools({
    services: { crm: { fetcher: testFetcher() } },
    includeCatalogTool: true,
    commandPolicy: { enabled: true, allowedCommands: ['crm.customer.Count'] },
  }).find(({ name }) => name === 'catalog_discover')!;
  const shown = await discover.execute(
    { action: 'command_schema', command: 'crm.customer.Count' },
    { signal: new AbortController().signal },
  );
  expect(JSON.stringify(shown)).toContain('"maximum":"18446744073709551615"');
});

describe('a route', () => {
  /** The street is missing, which is the service's to say: a route's body is not checked. */
  it.each<[string, (address: ToolJsonObject) => ToolJsonObject, string]>([
    ['a member', address => settleArgs({ address }), 'address.'],
    [
      'its request',
      address => ({ context: 'crm', route: 'ship', body: address }),
      '',
    ],
  ])(
    'reads the numbers of %s that may be null, whatever else is wrong with it',
    async (_what, argsOf, at) => {
      const digits = await serve(answered('[]')).ask(
        'wow_service_route',
        argsOf({ no: WIDE, price: '1.5' }),
      );
      expect(digits.request?.text).toContain(`{"no":${WIDE},"price":1.5}`);

      const rounded = await serve(answered('[]')).ask(
        'wow_service_route',
        argsOf({ no: Number(WIDE), price: 1.5 }),
      );
      expect(rounded.precheck.reason).toBe(
        `${roundedAt(`${at}no`, '42')} ${roundedAt(`${at}price`)}`,
      );
      expect(rounded.request).toBeUndefined();
    },
  );

  it.each(SHARED.cases.map(({ name, value, json }) => [name, value, json]))(
    'gives %s of its answer as its digits',
    async (_name, value, json) => {
      const { ask } = serve(answered(`[${json as string}]`));
      const { output } = await ask('wow_service_route', settleArgs({}));
      expect(output.data).toEqual([value]);
    },
  );

  it('gives a wide number of its answer that the Manifest does not name as its digits', async () => {
    const { ask } = serve(
      answered(
        `[{"bare":${WIDE},"meta":{"size":${WIDE},"pages":7}},{"bare":7}]`,
      ),
    );
    const { output } = await ask('wow_service_route', settleArgs({}));
    expect(output.data).toEqual([
      { bare: WIDE, meta: { size: WIDE, pages: 7 } },
      { bare: 7 },
    ]);
  });

  it.each<[string, (string | number)[], string]>([
    [
      'pathParams.no',
      [Number(WIDE)],
      'takes text: pass its digits as a string, such as "42"',
    ],
    [
      'query.after',
      ['1', Number(WIDE)],
      'takes an exact number: pass its digits as a string, such as "42"',
    ],
    ['query.after', ['1', 1.5], 'has invalid type; expected integer.'],
  ])(
    'refuses a number of %s that may be rounded (%j)',
    async (path, [no, after], what) => {
      const { ask } = serve(answered('[]'));
      const { precheck, request } = await ask(
        'wow_service_route',
        settleArgs({}, no, after),
      );
      expect(precheck.reason).toContain(`Field "${path}" ${what}`);
      expect(request).toBeUndefined();
    },
  );

  it('refuses a wide number of a parameter no schema describes', async () => {
    const { ask } = serve(answered('[]'));
    const { precheck } = await ask('wow_service_route', {
      ...settleArgs({}),
      query: { raw: Number(WIDE) },
    });
    expect(precheck.reason).toBe(roundedAt('query.raw', '42', 'any value'));
  });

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
