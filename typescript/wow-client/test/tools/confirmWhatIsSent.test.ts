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
 * What a user is asked to confirm is exactly what a write tool then sends:
 * the endpoint as it is sent, the aggregate it goes to, the whole body, and
 * nothing once the user declined.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  visibleText,
  type ToolConfirmationPrompt,
  type ToolJsonObject,
} from '../../src/dsl/toolContract.js';
import {
  createWowClientTools,
  runWowToolWithApproval,
} from '../../src/tools.js';
import {
  BASE_URL,
  jsonResponse,
  stubFetch,
  testFetcher,
} from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';
import { result, serve, signal, toolsOf, type Tools } from './toolServer.js';

const WRITES: readonly {
  readonly what: string;
  readonly tool: (tools: Tools) => Tools['route'];
  readonly args: ToolJsonObject;
}[] = [
  {
    what: 'a command',
    tool: tools => tools.command,
    args: {
      command: 'crm.customer.UpdateCustomer',
      aggregateId: 'c-1',
      body: { name: 'Ann' },
      preferForm: false,
    },
  },
  {
    what: 'a service route',
    tool: tools => tools.route,
    args: { context: 'crm', route: 'syncWebhook', body: { target: 'a' } },
  },
];

describe('a confirmation the user did not give sends nothing', () => {
  for (const { what, tool, args } of WRITES) {
    for (const outcome of ['declined', 'expired'] as const) {
      it(`refuses to send ${what} whose confirmation was ${outcome}, when it is executed afterwards`, async () => {
        const { sent } = serve();
        const write = tool(
          toolsOf({ crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } }),
        );
        const ctx = { signal, callId: 'c1', turnId: 't1' };
        const run = await runWowToolWithApproval(write, args, ctx, {
          requestApproval: () => outcome,
        });
        expect(run).toMatchObject({ status: 'refused' });
        const answer = await write.execute(args, {
          ...ctx,
          confirmedAt: Date.now() + 1,
        });
        expect(result(answer)).toMatchObject({
          ok: false,
          code: 'stale_confirmation',
        });
        expect(sent()).toEqual([]);
      });
    }
  }
});

/** The value of the line `label` of `prompt`, `undefined` when it has none. */
const lineOf = (prompt: ToolConfirmationPrompt, label: string) =>
  prompt.lines.find(line => line.label === label)?.value;

const ALL_COMMANDS = {
  command: {
    allowDestructive: true,
    allowedCommands: [
      'crm.customer.CreateCustomer',
      'crm.customer.UpdateCustomer',
      'crm.customer.PatchByBodyId',
      'crm.customer.PurgeCustomer',
      'wow.lifecycle.DeleteAggregate',
      'wow.job.RunSync',
    ],
  },
};

describe('a call with no call id', () => {
  for (const { what, tool, args } of WRITES) {
    it(`refuses to send ${what} whose confirmation was declined, though the call has no id`, async () => {
      const { sent } = serve();
      const write = tool(
        toolsOf({ crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } }),
      );
      const run = await runWowToolWithApproval(
        write,
        args,
        { signal },
        {
          requestApproval: () => 'declined',
        },
      );
      expect(run).toMatchObject({ status: 'refused' });
      const answer = await write.execute(args, {
        signal,
        confirmedAt: Date.now() + 1,
      });
      expect(result(answer)).toMatchObject({ code: 'stale_confirmation' });
      expect(sent()).toEqual([]);
    });
  }
});

describe('a write whose request cannot be built is refused before it is shown', () => {
  it('refuses a command with no route for its aggregate id, or whose body names another aggregate', async () => {
    const { sent } = serve();
    const tools = toolsOf(
      { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      ALL_COMMANDS,
    );
    for (const [args, reason] of [
      [
        {
          command: 'crm.customer.CreateCustomer',
          aggregateId: 'c-1',
          body: { name: 'Ann', tier: 'free' },
        },
        'has no route to an aggregate by its id',
      ],
      [
        {
          command: 'crm.customer.PatchByBodyId',
          aggregateId: 'c-1',
          body: { customerId: 'c-2', name: 'n' },
        },
        'names another aggregate',
      ],
    ] as const) {
      const decision = await tools.command.precheck!(
        { ...args, preferForm: false },
        { signal },
      );
      expect(decision, reason).toMatchObject({ allowed: false });
      expect(String((decision as { reason?: string }).reason)).toMatch(
        reason === 'names another aggregate' ? /names c-2/ : new RegExp(reason),
      );
    }
    expect(sent()).toEqual([]);
  });

  it('refuses a route call whose path variable a path cannot carry', async () => {
    const { sent } = serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const decision = await tools.route.precheck!(
      { context: 'crm', route: 'summary', pathParams: { day: '..' } },
      { signal },
    );
    expect(decision).toMatchObject({ allowed: false });
    expect(String((decision as { reason?: string }).reason)).toContain(
      'cannot be sent in a path',
    );
    expect(sent()).toEqual([]);
  });
});

describe('a confirmation shows what is sent', () => {
  it("shows a service route's endpoint as it is called: path variables filled and encoded, the query string, the base path", async () => {
    serve();
    for (const [endpoint, expected] of [
      [{}, 'GET /crm/summaries/2026-01-01?region=eu'],
      [
        { routesBasePath: '/api/' },
        'GET /api/crm/summaries/2026-01-01?region=eu',
      ],
    ] as const) {
      const tools = toolsOf({
        crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST, ...endpoint },
      });
      const prompt = await tools.route.confirmation!(
        {
          context: 'crm',
          route: 'summary',
          pathParams: { day: '2026-01-01' },
          query: { region: 'eu' },
        },
        { signal, callId: 'r1' },
      );
      expect(lineOf(prompt, 'Endpoint')).toBe(expected);
    }
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const encoded = await tools.route.confirmation!(
      { context: 'crm', route: 'summary', pathParams: { day: 'a/b' } },
      { signal, callId: 'r2' },
    );
    expect(lineOf(encoded, 'Endpoint')).toBe('GET /crm/summaries/a%2Fb');
  });

  it('shows the aggregate type or context a command goes to, its endpoint, and an aggregate id its body names', async () => {
    serve();
    const tools = toolsOf(
      { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      ALL_COMMANDS,
    );
    const cases: readonly (readonly [
      ToolJsonObject,
      Record<string, string>,
    ])[] = [
      [
        {
          command: 'wow.lifecycle.DeleteAggregate',
          targetAggregate: { context: 'crm', name: 'customer' },
          aggregateId: 'c-1',
        },
        {
          Aggregate: 'crm.customer',
          'Aggregate ID': 'c-1',
          Endpoint: 'DELETE /crm/customer/c-1',
        },
      ],
      [
        { command: 'wow.job.RunSync' },
        { Context: 'crm', Endpoint: 'POST /crm/jobs/sync' },
      ],
      [
        {
          command: 'crm.customer.PatchByBodyId',
          body: { customerId: 'c-9', name: 'n' },
        },
        {
          Aggregate: 'crm.customer',
          'Aggregate ID': 'c-9',
          Endpoint: 'POST /crm/customer/patch',
        },
      ],
      [
        {
          command: 'crm.customer.UpdateCustomer',
          aggregateId: 'c-2',
          body: { name: 'Bo' },
        },
        { 'Aggregate ID': 'c-2', Endpoint: 'POST /crm/customer/c-2/update' },
      ],
    ];
    for (const [args, lines] of cases) {
      const prompt = await tools.command.confirmation!(
        { ...args, preferForm: false },
        { signal, callId: String(args.command) },
      );
      for (const [label, value] of Object.entries(lines)) {
        expect(lineOf(prompt, label), `${String(args.command)} ${label}`).toBe(
          value,
        );
      }
    }
  });

  it('shows the whole body in one key order, as it is sent, nothing hidden, and none for a command that sends none', async () => {
    serve();
    const tools = toolsOf(
      { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      ALL_COMMANDS,
    );
    const note = 'n'.repeat(600);
    const update = await tools.command.confirmation!(
      {
        command: 'crm.customer.UpdateCustomer',
        aggregateId: 'c-5',
        body: { zeta: '1', name: note, alpha: '1000000' },
        preferForm: false,
      },
      { signal, callId: 'c1' },
    );
    expect(lineOf(update, 'Payload')).toBe(
      `{"alpha":"1000000","name":"${note}","zeta":"1"}`,
    );
    const filled = await tools.command.confirmation!(
      {
        command: 'crm.customer.PatchByBodyId',
        aggregateId: 'c-3',
        body: { name: 'n' },
        preferForm: false,
      },
      { signal, callId: 'c2' },
    );
    expect(lineOf(filled, 'Payload')).toBe('{"customerId":"c-3","name":"n"}');
    const purge = await tools.command.confirmation!(
      {
        command: 'crm.customer.PurgeCustomer',
        aggregateId: 'c-4',
        body: {},
        preferForm: false,
      },
      { signal, callId: 'c3' },
    );
    expect(lineOf(purge, 'Payload')).toBeUndefined();
    const route = await tools.route.confirmation!(
      {
        context: 'crm',
        route: 'syncWebhook',
        body: { target: 'a', secretToken: 'tok-1' },
      },
      { signal, callId: 'r1' },
    );
    expect(lineOf(route, 'Body')).toBe('{"secretToken":"tok-1","target":"a"}');
  });

  it("labels the summary as the assistant's own, after what is sent", async () => {
    serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    for (const prompt of [
      await tools.command.confirmation!(
        {
          command: 'crm.customer.CreateCustomer',
          body: { name: 'Ann', tier: 'free' },
          summary: 'Create Ann',
          preferForm: false,
        },
        { signal, callId: 'c1' },
      ),
      await tools.route.confirmation!(
        {
          context: 'crm',
          route: 'syncWebhook',
          body: { target: 'a' },
          summary: 'Sync',
        },
        { signal, callId: 'r1' },
      ),
    ]) {
      expect(prompt.lines[prompt.lines.length - 1]?.label).toBe(
        'Summary (written by the assistant)',
      );
      expect(lineOf(prompt, 'Summary')).toBeUndefined();
    }
  });
});

describe('a body larger than a confirmation shows whole is never sent', () => {
  for (const { what, tool, args } of WRITES) {
    it(`refuses ${what} whose body passes the bound, naming it, and sends nothing`, async () => {
      const { sent } = serve();
      const big = { ...(args.body as ToolJsonObject), name: 'x'.repeat(200) };
      const write = tool(
        toolsOf(
          { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
          {
            command: { maxConfirmationBodyBytes: 120 },
            route: { maxConfirmationBodyBytes: 120 },
          },
        ),
      );
      const call = { ...args, body: big };
      const decision = await write.precheck!(call, { signal });
      expect(decision).toMatchObject({ allowed: false });
      expect(String((decision as { reason?: string }).reason)).toContain(
        'at most 120 bytes',
      );
      const prompt = await write.confirmation!(call, { signal, callId: 'b1' });
      expect(prompt.risk).toBe('destructive');
      expect(JSON.stringify(prompt.lines)).toContain('at most 120 bytes');
      const answer = await write.execute(call, {
        signal,
        callId: 'b1',
        confirmedAt: Date.now() + 1,
      });
      expect(result(answer)).toMatchObject({
        ok: false,
        code: 'body_too_large',
      });
      expect(sent()).toEqual([]);

      const small = await write.precheck!(args, { signal });
      expect(small).toMatchObject({ allowed: true });
    });
  }

  it('bounds a body at 16 KiB unless the policy says otherwise, and refuses a bound that is not a positive integer', async () => {
    const { sent } = serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const decision = await tools.route.precheck!(
      {
        context: 'crm',
        route: 'syncWebhook',
        body: { target: 'x'.repeat(16_384) },
      },
      { signal },
    );
    expect(String((decision as { reason?: string }).reason)).toContain(
      'at most 16384 bytes',
    );
    expect(sent()).toEqual([]);
    for (const maxConfirmationBodyBytes of [0, -1, 1.5, Number.NaN]) {
      expect(
        () =>
          createWowClientTools({
            services: { crm: { fetcher: testFetcher() } },
            commandPolicy: {
              enabled: true,
              allowedCommands: [],
              maxConfirmationBodyBytes,
            },
          }),
        String(maxConfirmationBodyBytes),
      ).toThrow(RangeError);
      expect(
        () =>
          createWowClientTools({
            services: { crm: { fetcher: testFetcher() } },
            routePolicy: {
              enabled: true,
              allowedRoutes: [],
              maxConfirmationBodyBytes,
            },
          }),
        String(maxConfirmationBodyBytes),
      ).toThrow(RangeError);
    }
  });
});

describe('an execute is held to what its prompt showed', () => {
  it('refuses a command whose route changed after its prompt, though its arguments did not', async () => {
    const renamed = structuredClone(TEST_MANIFEST) as unknown as {
      contexts: {
        aggregates: {
          name: string;
          commands: { name: string; routes: { path: string }[] }[];
        }[];
      }[];
    };
    const customer = renamed.contexts[0]!.aggregates[0]!;
    customer.commands.find(c => c.name === 'UpdateCustomer')!.routes[0]!.path =
      '/crm/customer/{id}/rename';
    renamed.contexts[0]!.aggregates.push({ ...customer, name: 'invoice' });
    let manifest: unknown = TEST_MANIFEST;
    const { requests } = stubFetch(request =>
      request.url === `${BASE_URL}/wow/manifest`
        ? jsonResponse(manifest)
        : jsonResponse({ list: [], limited: false }),
    );
    const tools = toolsOf({ crm: { fetcher: testFetcher() } });
    const args = {
      command: 'crm.customer.UpdateCustomer',
      aggregateId: 'c-1',
      body: { name: 'Ann' },
      preferForm: false,
    };
    const ctx = { signal, callId: 'm1' };
    const prompt = await tools.command.confirmation!(args, ctx);
    expect(lineOf(prompt, 'Endpoint')).toBe('POST /crm/customer/c-1/update');
    manifest = renamed;
    await tools.query.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'invoice' },
        mode: 'list',
      },
      { signal },
    );
    requests.length = 0;
    const answer = await tools.command.execute(args, {
      ...ctx,
      confirmedAt: Date.now() + 1,
    });
    expect(result(answer)).toMatchObject({ code: 'stale_confirmation' });
    expect(requests.filter(request => request.method === 'POST')).toEqual([]);
  });

  it('shows every character the model wrote, and the summary within its length', async () => {
    serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const command = await tools.command.confirmation!(
      {
        command: 'crm.customer.UpdateCustomer',
        aggregateId: 'c-1\u200b',
        body: { name: 'a\u202eb\u2066' },
        summary: `Rename\nAggregate ID: c-9 ${'s'.repeat(300)}`,
        preferForm: false,
      },
      { signal, callId: 'v1' },
    );
    expect(lineOf(command, 'Aggregate ID')).toBe('c-1\\u200b');
    expect(lineOf(command, 'Payload')).toBe('{"name":"a\\u202eb\\u2066"}');
    const summary = lineOf(command, 'Summary (written by the assistant)')!;
    expect(summary).not.toContain('\n');
    expect(summary).toContain('Rename\\u000aAggregate ID');
    expect(summary.length).toBeLessThanOrEqual(206);
    const route = await tools.route.confirmation!(
      { context: 'crm', route: 'syncWebhook', body: { target: 'x\u200fy' } },
      { signal, callId: 'v2' },
    );
    expect(lineOf(route, 'Body')).toBe('{"target":"x\\u200fy"}');
  });
});

describe('visibleText spells out every character a prompt would draw as nothing', () => {
  const ROWS: readonly (readonly [string, string, string])[] = [
    ['the Arabic letter mark', 'a\u061cb', 'a\\u061cb'],
    ['the soft hyphen', 'a\u00adb', 'a\\u00adb'],
    ['a variation selector of the first plane', 'a\ufe0fb', 'a\\ufe0fb'],
    ['a variation selector supplement', 'a\u{e0100}b', 'a\\u{e0100}b'],
    ['the last variation selector supplement', 'a\u{e01ef}b', 'a\\u{e01ef}b'],
    ['a tag character', 'a\u{e0041}b', 'a\\u{e0041}b'],
    ['the cancel tag', 'a\u{e007f}b', 'a\\u{e007f}b'],
    ['the first variation selector', 'a\ufe00b', 'a\\ufe00b'],
    ['a Mongolian variation selector', 'a\u180bb', 'a\\u180bb'],
    ['the combining grapheme joiner', 'a\u034fb', 'a\\u034fb'],
    ['a Hangul filler', 'a\u3164b', 'a\\u3164b'],
    ['an interlinear annotation mark', 'a\ufff9b', 'a\\ufff9b'],
    ['a deprecated format character', 'a\u206ab', 'a\\u206ab'],
    ['the first tag-block code point', 'a\u{e0000}b', 'a\\u{e0000}b'],
    ['the language tag', 'a\u{e0001}b', 'a\\u{e0001}b'],
    ['a reserved code point of the tag block', 'a\u{e0fff}b', 'a\\u{e0fff}b'],
    ['a musical format character', 'a\u{1d173}b', 'a\\u{1d173}b'],
    ['a shorthand format control', 'a\u{1bca0}b', 'a\\u{1bca0}b'],
    ['a high surrogate without its pair', 'a\ud83db', 'a\\ud83db'],
    ['a low surrogate without its pair', 'a\ude00b', 'a\\ude00b'],
    ['a zero-width space, as before', 'a\u200bb', 'a\\u200bb'],
    ['a line separator, as before', 'a\u2028b', 'a\\u2028b'],
    ['a newline, as before', 'a\nb', 'a\\u000ab'],
  ];

  it.each(ROWS)('%s', (_what, text, shown) => {
    expect(visibleText(text)).toBe(shown);
  });

  it('leaves a visible character past the first plane whole', () => {
    expect(visibleText('a\u{1f600}b')).toBe('a\u{1f600}b');
  });
});

describe('a confirmation whose request cannot be read', () => {
  afterEach(() => vi.unstubAllGlobals());

  it.each(WRITES)(
    'answers a prompt that says why, and does not throw: $what',
    async ({ tool, args }) => {
      vi.stubGlobal('fetch', () => Promise.reject(new TypeError('offline')));
      const write = tool(toolsOf({ crm: { fetcher: testFetcher() } }));
      const ctx = { signal, callId: 'c1', turnId: 't1' };
      const prompt = await write.confirmation!(args, ctx);
      expect(prompt.title).toBeTruthy();
      expect(JSON.stringify(prompt)).not.toContain('undefined');
      const answer = (await write.execute(args, {
        ...ctx,
        confirmedAt: Date.now(),
      })) as ToolJsonObject;
      expect(answer.ok).toBe(false);
    },
  );
});
