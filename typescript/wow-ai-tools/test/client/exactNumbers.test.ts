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
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createWowClientTools,
  type WowServiceEndpoint,
} from '../../src/client.js';
import { BASE_URL, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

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
            { name: 'no', in: 'path', schema: INT64, required: true },
          ],
          request: { $ref: '#/$defs/Pay' },
          response: { type: 'array', items: { $ref: '#/$defs/Pay' } },
        },
      ],
    },
  ],
  $defs: {
    Pay: {
      type: 'object',
      properties: {
        amount: DECIMAL,
        code: TEXT,
        count: { type: ['integer', 'null'], format: 'int64' },
        lines: {
          type: 'array',
          items: {
            oneOf: [kindOf('card', INT64), kindOf('named', TEXT)],
          },
        },
        rates: {
          type: 'object',
          properties: { name: TEXT },
          additionalProperties: DECIMAL,
        },
        tree: { $ref: '#/$defs/Node' },
        pages: { type: 'integer', format: 'int32' },
        meta: { type: 'object' },
      },
    },
    Node: {
      type: 'object',
      properties: {
        weight: INT64,
        children: { type: 'array', items: { $ref: '#/$defs/Node' } },
      },
    },
    Count: { type: 'object', properties: { no: INT64 } },
  },
} as unknown as Manifest;

const WIDE = '9007199254740993';

/** A command or a route asked for as a runner asks: checked, shown, sent. */
async function ask(
  tool: 'wow_command_execute' | 'wow_service_route',
  args: ToolJsonObject,
  host: Partial<WowServiceEndpoint> = {},
  answer = '{}',
) {
  const { requests } = stubFetch(
    () =>
      new Response(answer, { headers: { 'Content-Type': 'application/json' } }),
  );
  const asked = createWowClientTools({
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
  }).find(({ name }) => name === tool)!;
  const ctx = { callId: 'c', signal: new AbortController().signal };
  const precheck = (await asked.precheck!(args)) as {
    allowed: boolean;
    reason?: string;
  };
  await asked.confirmation!(args, ctx);
  const output = (await asked.execute(args, {
    ...ctx,
    confirmedAt: Date.now() + 1,
  })) as ToolJsonObject;
  return { precheck, output, request: requests[0] };
}

const pay = (body: ToolJsonObject, host?: Partial<WowServiceEndpoint>) =>
  ask(
    'wow_command_execute',
    { command: 'crm.customer.Pay', aggregateId: 'a', body },
    host,
  );
const settle = (
  body: ToolJsonObject,
  host?: Partial<WowServiceEndpoint>,
  answer?: string,
  no: string | number = '1',
) =>
  ask(
    'wow_service_route',
    { context: 'crm', route: 'settle', pathParams: { no }, body },
    host,
    answer,
  );

afterEach(() => vi.unstubAllGlobals());

describe.each([
  ['a command', pay],
  ['a route', settle],
])('the body of %s', (_what, send) => {
  it.each<[string, ToolJsonObject, string]>([
    ['a decimal', { amount: '19.90' }, '{"amount":19.90}'],
    ['a wide integer, or null', { count: WIDE }, `{"count":${WIDE}}`],
    ['a text of digits', { code: WIDE }, `{"code":"${WIDE}"}`],
    ['a whole number a double holds', { amount: 19 }, '{"amount":19}'],
    ['a number of 32 bits', { pages: 7 }, '{"pages":7}'],
    [
      'the alternatives of a union, each by its own',
      {
        lines: [
          { kind: 'card', no: WIDE },
          { kind: 'named', no: WIDE },
        ],
      },
      `{"lines":[{"kind":"card","no":${WIDE}},{"kind":"named","no":"${WIDE}"}]}`,
    ],
    [
      'the values of a map, not what is declared beside them',
      { rates: { name: '7', EUR: '1.10' } },
      '{"rates":{"name":"7","EUR":1.10}}',
    ],
    [
      'a recursive type',
      { tree: { weight: '1', children: [{ weight: WIDE }] } },
      `{"tree":{"weight":1,"children":[{"weight":${WIDE}}]}}`,
    ],
  ])('sends %s as the Manifest says it', async (_kind, body, sent) => {
    const { precheck, request } = await send(body);

    expect(precheck).toEqual({ allowed: true });
    expect(request?.text).toBe(sent);
  });

  it.each<[string, ToolJsonObject]>([
    ['amount', { amount: 19.5 }],
    ['count', { count: Number(WIDE) }],
    ['lines[0].no', { lines: [{ kind: 'card', no: Number(WIDE) }] }],
  ])(
    'is refused before the user is asked when %s is a number that may be rounded',
    async (path, body) => {
      const { precheck, output, request } = await send(body);

      expect(precheck).toMatchObject({
        allowed: false,
        reason: expect.stringContaining(
          `Field "${path}" takes an exact number: pass its digits as a string`,
        ),
      });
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
      { amount: '1.50', meta: { size: WIDE } },
      host({ meta: { size: true } }),
    );
    expect(beside.request?.text).toBe(
      `{"amount":1.50,"meta":{"size":${WIDE}}}`,
    );

    const against = await send({ code: '17' }, host({ code: true }));
    expect(against.precheck.reason).toBe(
      'The host marks "code" as a number, and the Manifest says it is a string.',
    );
    expect(against.request).toBeUndefined();

    const none = await send({ meta: 'x' }, host({ meta: true }));
    expect(none.precheck.allowed).toBe(false);
  });
});

it('sends the id a command names in its body as the number it is', async () => {
  const { request } = await ask('wow_command_execute', {
    command: 'crm.customer.Count',
    aggregateId: WIDE,
  });
  expect(request?.text).toBe(`{"no":${WIDE}}`);
});

it('refuses digits JSON does not write', async () => {
  const { precheck } = await pay({ amount: '007' });
  expect(precheck.allowed).toBe(false);
});

describe('a route', () => {
  it('gives the wide numbers of its answer as their digits', async () => {
    const answer = `[{"amount":0.10,"code":"7","pages":7,"count":null,"lines":[{"kind":"card","no":${WIDE}}],"rates":{"name":"n","EUR":1.10},"tree":{"weight":1,"children":[{"weight":${WIDE}}]}}]`;
    const { output } = await settle({}, {}, answer);
    expect(output.data).toEqual([
      {
        amount: '0.10',
        code: '7',
        pages: 7,
        count: null,
        lines: [{ kind: 'card', no: WIDE }],
        rates: { name: 'n', EUR: '1.10' },
        tree: { weight: '1', children: [{ weight: WIDE }] },
      },
    ]);
  });

  it('refuses a wide number of its path that may be rounded, and takes its digits', async () => {
    const rounded = await settle({}, {}, '[]', Number(WIDE));
    expect(rounded.precheck.reason).toContain('"pathParams.no"');
    expect(rounded.request).toBeUndefined();

    const { request } = await settle({}, {}, '[]', WIDE);
    expect(request?.url).toBe(`${BASE_URL}/crm/settle/${WIDE}`);
  });
});
