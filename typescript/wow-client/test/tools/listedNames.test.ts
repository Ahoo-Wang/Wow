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
 * A name a tool argument gives reaches a request only as a name the host
 * configured or the service lists, and a key from outside the code (a tool
 * argument, a service's answer) is matched and copied only as an own key:
 * across the client tools, as a table.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject, WowTool } from '../../src/dsl/toolContract.js';
import type { Manifest } from '../../src/manifestTypes.js';
import { ServiceRoutes } from '../../src/routes.js';
import {
  createWowCatalogProvider,
  createWowClientTools,
  type WowServiceEndpoint,
} from '../../src/tools.js';
import { ServiceRegistry } from '../../src/tools/serviceRegistry.js';
import {
  BASE_URL,
  jsonResponse,
  type SentRequest,
  stubFetch,
  testFetcher,
} from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

const signal = new AbortController().signal;

const problem = (status: number, code?: string): Response =>
  new Response(
    JSON.stringify({ status, title: 'Refused', ...(code ? { code } : {}) }),
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );

/** A service answering as Wow does, and what was sent to it. */
function serve(
  answers: {
    readonly manifest?: 'listed' | 'forbidden';
    readonly datasets?: 'listed' | 'unavailable';
    readonly rows?: string;
    readonly describe?: Response;
    readonly trace?: string;
  } = {},
) {
  const { requests } = stubFetch(request => {
    const path = request.url.replace(BASE_URL, '').split('?')[0]!;
    if (path === '/wow/manifest') {
      return answers.manifest === 'forbidden'
        ? problem(403)
        : jsonResponse(TEST_MANIFEST);
    }
    if (path === '/wow/dataset') {
      return answers.datasets === 'unavailable'
        ? problem(503)
        : jsonResponse(TEST_DATASETS);
    }
    if (path.endsWith('/state/trace') && answers.trace !== undefined) {
      return new Response(answers.trace, {
        headers: { 'Content-Type': 'application/json' },
      });
    }
    if (path.endsWith('/query') && request.method === 'GET') {
      return answers.describe?.clone() ?? jsonResponse(TEST_DESCRIPTOR);
    }
    if (path.endsWith('/query') && request.method === 'POST') {
      return new Response(answers.rows ?? '{"list":[],"limited":false}', {
        headers: { 'Content-Type': 'application/json' },
      });
    }
    return problem(404);
  });
  return {
    requests,
    sent: () =>
      requests.map(
        (request: SentRequest) =>
          `${request.method} ${request.url.replace(BASE_URL, '').split('?')[0]}`,
      ),
  };
}

function toolsOf(services: Readonly<Record<string, WowServiceEndpoint>>) {
  const tools = createWowClientTools({
    services,
    includeCatalogTool: true,
    commandPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.CreateCustomer'],
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:summary', 'crm:syncWebhook', 'crm:probe'],
      allowWriteMethods: true,
    },
  });
  const named = (name: string): WowTool =>
    tools.find(tool => tool.name === name)!;
  return {
    query: named('wow_query'),
    aggregate: named('wow_aggregate'),
    catalog: named('catalog_discover'),
    command: named('wow_command_execute'),
    route: named('wow_service_route'),
  };
}

type Tools = ReturnType<typeof toolsOf>;
type Target = { readonly kind: string; context: string; name: string };

const QUERY_MODES = ['single', 'list', 'paged', 'count', 'cursor'];
const AGGREGATE_MODES = [...QUERY_MODES, 'events', 'state', 'own_state'];

/** Every read of a model a tool makes, by what it is; `trace` with the state modes. */
const reads = (modes: readonly string[]) => [
  ...[...modes, ...(modes.includes('state') ? ['trace'] : [])].map(mode => ({
    what: `wow_query ${mode}`,
    read: (tools: Tools, target: Target, extra: ToolJsonObject = {}) =>
      tools.query.execute(
        { ...extra, target, mode, aggregateId: '1' },
        { signal },
      ),
  })),
  {
    what: 'wow_aggregate',
    read: (tools: Tools, target: Target, extra: ToolJsonObject = {}) =>
      tools.aggregate.execute(
        { ...extra, target, metrics: [{ type: 'count', alias: 'n' }] },
        { signal },
      ),
  },
  {
    what: 'catalog_discover model_descriptor',
    read: (tools: Tools, target: Target, extra: ToolJsonObject = {}) =>
      tools.catalog.execute(
        { ...extra, action: 'model_descriptor', model: target },
        { signal },
      ),
  },
];

const AGGREGATE_READS = reads(AGGREGATE_MODES);
const DATASET_READS = reads(QUERY_MODES);

const result = (value: unknown) => value as ToolJsonObject;

describe('a service name finds only a service the host configured', () => {
  for (const service of [
    '__proto__',
    'constructor',
    'toString',
    'hasOwnProperty',
  ]) {
    it(`refuses the service "${service}" in every tool, sending nothing`, async () => {
      const { sent } = serve();
      const tools = toolsOf({
        crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
        ops: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
      });
      const target = { kind: 'snapshot', context: 'crm', name: 'customer' };
      const answers = [
        ...AGGREGATE_READS.map(({ read }) => read(tools, target, { service })),
        tools.catalog.execute({ action: 'list', service }, { signal }),
        tools.catalog.execute(
          {
            action: 'command_schema',
            service,
            command: 'crm.customer.CreateCustomer',
          },
          { signal },
        ),
        tools.catalog.execute({ action: 'routes', service }, { signal }),
      ];
      for (const answer of await Promise.all(answers)) {
        expect(result(answer), service).toMatchObject({
          ok: false,
          code: 'not_found',
        });
      }
      const command = { service, command: 'crm.customer.CreateCustomer' };
      expect(await tools.command.precheck!(command, { signal })).toMatchObject({
        allowed: false,
      });
      const route = { service, context: 'crm', route: 'summary' };
      expect(await tools.route.precheck!(route, { signal })).toMatchObject({
        allowed: false,
      });
      expect(sent()).toEqual([]);
    });
  }
});

describe('a registry lookup by service name', () => {
  it('finds only a service the host configured', () => {
    const registry = new ServiceRegistry({
      crm: { fetcher: testFetcher() },
    });
    expect(registry.endpointOf('crm').fetcher).toBeDefined();
    for (const service of ['__proto__', 'constructor', 'missing']) {
      expect(() => registry.endpointOf(service), service).toThrow(
        `No service "${service}" is configured.`,
      );
      expect(registry.canFetchManifest(service), service).toBe(false);
    }
  });
});

describe('a model a read names is one the service lists', () => {
  const MISSING: readonly Target[] = [
    { kind: 'snapshot', context: 'crm', name: 'missing' },
    { kind: 'snapshot', context: 'nope', name: 'customer' },
    { kind: 'events', context: 'crm', name: 'missing' },
  ];
  for (const [how, endpoint] of [
    ['an injected Manifest', { manifest: TEST_MANIFEST }],
    ['a fetched Manifest', {}],
  ] as const) {
    for (const { what, read } of AGGREGATE_READS) {
      it(`refuses ${what} of an aggregate ${how} does not list, sending only the Manifest's read`, async () => {
        const { sent } = serve();
        const tools = toolsOf({ crm: { fetcher: testFetcher(), ...endpoint } });
        for (const target of MISSING) {
          expect(
            result(await read(tools, target)),
            JSON.stringify(target),
          ).toMatchObject({ ok: false, code: 'not_found' });
        }
        expect(sent().filter(line => line !== 'GET /wow/manifest')).toEqual([]);
      });
    }
  }

  for (const { what, read } of AGGREGATE_READS) {
    it(`refuses ${what} when the Manifest cannot be read, sending nothing more`, async () => {
      const { sent } = serve({ manifest: 'forbidden' });
      const tools = toolsOf({ crm: { fetcher: testFetcher() } });
      const target = { kind: 'snapshot', context: 'crm', name: 'customer' };
      expect(result(await read(tools, target))).toMatchObject({ ok: false });
      expect(sent().filter(line => line !== 'GET /wow/manifest')).toEqual([]);
    });
  }

  for (const { what, read } of DATASET_READS) {
    it(`refuses ${what} of a dataset the dataset list does not hold, or when the list cannot be read`, async () => {
      const listed = serve();
      const tools = toolsOf({ crm: { fetcher: testFetcher() } });
      const target = { kind: 'dataset', context: 'crm', name: 'missing' };
      expect(result(await read(tools, target))).toMatchObject({
        ok: false,
        code: 'not_found',
      });
      expect(listed.sent().filter(line => line !== 'GET /wow/dataset')).toEqual(
        [],
      );

      const unavailable = serve({ datasets: 'unavailable' });
      const fresh = toolsOf({ crm: { fetcher: testFetcher() } });
      const orders = { kind: 'dataset', context: 'crm', name: 'orders_wide' };
      expect(result(await read(fresh, orders))).toMatchObject({ ok: false });
      expect(
        unavailable.sent().filter(line => line !== 'GET /wow/dataset'),
      ).toEqual([]);
    });
  }

  it('sends a read with the names the service lists: the Manifest aggregate, the dataset entry path', async () => {
    const { sent } = serve();
    const tools = toolsOf({ crm: { fetcher: testFetcher() } });
    await tools.query.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'crm.customer' },
        mode: 'state',
        aggregateId: '1',
      },
      { signal },
    );
    await tools.query.execute(
      {
        target: { kind: 'dataset', context: 'crm', name: 'crm.orders_wide' },
        mode: 'list',
      },
      { signal },
    );
    expect(sent()).toContain('GET /crm/customer/1/state');
    expect(sent()).toContain('POST /bff/crm/wow/dataset/crm/orders_wide/query');
    expect(sent().some(line => line.includes('crm.customer'))).toBe(false);
  });

  it('sends the names as given, each one encoded segment, when the host injected no Manifest and turned its fetch off', async () => {
    const { sent } = serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), allowManifestFetch: false },
    });
    await tools.query.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        mode: 'state',
        aggregateId: '1',
      },
      { signal },
    );
    expect(sent()).toContain('GET /crm/customer/1/state');
    expect(sent()).not.toContain('GET /wow/manifest');

    for (const [name, segment] of [
      ['summaries/2024#', 'summaries%2F2024%23'],
      ['a?b=1', 'a%3Fb%3D1'],
    ]) {
      const before = sent().length;
      await tools.query.execute(
        {
          target: { kind: 'snapshot', context: 'crm', name },
          mode: 'own_state',
        },
        { signal },
      );
      expect(sent().slice(before), name).toEqual([
        `GET /crm/${segment}/snapshot/query`,
        `GET /crm/${segment}/state`,
      ]);
    }
    const before = sent().length;
    const dots = await tools.query.execute(
      { target: { kind: 'snapshot', context: '..', name: '..' }, mode: 'list' },
      { signal },
    );
    expect(result(dots)).toMatchObject({ ok: false });
    expect(sent().slice(before)).toEqual([]);
  });

  it("masks each model's state by its own descriptor, whatever its names hold", async () => {
    stubFetch(request => {
      const path = request.url.replace(BASE_URL, '').split('?')[0]!;
      if (path === '/a/b%3Ac/snapshot/query') {
        return jsonResponse({
          ...TEST_DESCRIPTOR,
          fields: [],
          access: undefined,
        });
      }
      if (path === '/a%3Ab/c/snapshot/query') {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (path.endsWith('/state')) {
        return jsonResponse({
          state: { taxId: 'T-1' },
          version: 1,
          aggregateId: '1',
        });
      }
      return problem(404);
    });
    const tools = toolsOf({
      a: { fetcher: testFetcher(), allowManifestFetch: false },
    });
    const ownState = (context: string, name: string) =>
      tools.query.execute(
        { target: { kind: 'snapshot', context, name }, mode: 'own_state' },
        { signal },
      );
    expect(JSON.stringify(await ownState('a', 'b:c'))).toContain('T-1');
    expect(JSON.stringify(await ownState('a:b', 'c'))).not.toContain('T-1');
  });

  it('reads a fetched Manifest or a cached dataset list again once before refusing a model it does not hold', async () => {
    const added = {
      ...TEST_MANIFEST,
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0]!,
          aggregates: [
            ...TEST_MANIFEST.contexts[0]!.aggregates,
            { ...TEST_MANIFEST.contexts[0]!.aggregates[1]!, name: 'invoice' },
          ],
        },
      ],
    };
    const later = {
      datasets: [
        ...TEST_DATASETS.datasets,
        {
          ...TEST_DATASETS.datasets[1]!,
          name: 'crm.leads',
          context: 'crm',
          dataset: 'leads',
          path: '/wow/dataset/crm/leads/query',
        },
      ],
    };
    let grown = false;
    const { requests } = stubFetch(request => {
      const path = request.url.replace(BASE_URL, '').split('?')[0]!;
      if (path === '/wow/manifest') {
        return jsonResponse(grown ? added : TEST_MANIFEST);
      }
      if (path === '/wow/dataset') {
        return jsonResponse(grown ? later : TEST_DATASETS);
      }
      if (path.endsWith('/query')) {
        return request.method === 'GET'
          ? jsonResponse(TEST_DESCRIPTOR)
          : jsonResponse({ list: [], limited: false });
      }
      return problem(404);
    });
    const tools = toolsOf({ crm: { fetcher: testFetcher() } });
    const read = (target: Target) =>
      tools.query.execute({ target, mode: 'list' }, { signal });
    await read({ kind: 'snapshot', context: 'crm', name: 'customer' });
    await read({ kind: 'dataset', context: 'crm', name: 'orders_wide' });
    grown = true;
    requests.length = 0;
    expect(
      result(await read({ kind: 'snapshot', context: 'crm', name: 'invoice' })),
    ).toMatchObject({ ok: true });
    expect(
      result(await read({ kind: 'dataset', context: 'crm', name: 'leads' })),
    ).toMatchObject({ ok: true });
    const sentNow = requests.map(
      request =>
        `${request.method} ${request.url.replace(BASE_URL, '').split('?')[0]}`,
    );
    expect(sentNow).toContain('GET /crm/invoice/snapshot/query');
    expect(sentNow).toContain('GET /wow/dataset/crm/leads/query');
  });
});

describe('a key from outside is matched and copied only as an own key', () => {
  const customer = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('refuses a command body key that the schema does not declare, whatever every object inherits', async () => {
    serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    for (const body of [
      { name: 'Ann', tier: 'free', toString: 'x' },
      { name: 'Ann', tier: 'free', constructor: 'x' },
      JSON.parse('{"name":"Ann","tier":"free","__proto__":{"x":1}}'),
    ]) {
      const decision = await tools.command.precheck!(
        { command: 'crm.customer.CreateCustomer', body },
        { signal },
      );
      expect(decision, Object.keys(body).join()).toMatchObject({
        allowed: false,
      });
      expect(String((decision as { reason?: string }).reason)).toContain(
        'Unknown property',
      );
    }
  });

  it('refuses a group or metric type that only every object inherits as a validation failure', async () => {
    serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    for (const type of ['constructor', 'toString', '__proto__']) {
      const grouped = await tools.aggregate.execute(
        {
          target: customer,
          groupBy: [{ type, alias: 'g' }],
          metrics: [{ type: 'count', alias: 'n' }],
        },
        { signal },
      );
      expect(result(grouped), type).toMatchObject({
        ok: false,
        code: 'validation_failed',
      });
      const measured = await tools.aggregate.execute(
        { target: customer, metrics: [{ type, alias: 'n' }] },
        { signal },
      );
      expect(result(measured), type).toMatchObject({
        ok: false,
        code: 'validation_failed',
      });
    }
  });

  it('adds no hint for a problem code that only every object inherits', async () => {
    serve({ describe: problem(400, 'constructor') });
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const answer = await tools.query.execute(
      { target: customer, mode: 'list' },
      { signal },
    );
    expect(result(answer)).toMatchObject({ ok: false });
    expect(JSON.stringify(answer)).not.toContain('native code');
  });

  it("keeps an answer's own __proto__ key as an ordinary key of what the tool returns", async () => {
    serve({
      rows: '{"list":[{"id":"1","__proto__":{"v":1}}],"limited":false}',
    });
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const answer = await tools.query.execute(
      { target: customer, mode: 'list' },
      { signal },
    );
    expect(JSON.stringify(answer)).toContain('"__proto__":{"v":1}');
  });

  it("binds a confirmation to a body's own __proto__ key", async () => {
    const { sent } = serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const args = (value: number) =>
      JSON.parse(
        `{"context":"crm","route":"syncWebhook","body":{"target":"a","__proto__":{"v":${value}}}}`,
      );
    await tools.route.confirmation!(args(1), { signal, callId: 'c1' });
    const answer = await tools.route.execute(args(2), {
      signal,
      callId: 'c1',
      confirmedAt: Date.now() + 1,
    });
    expect(result(answer)).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
    });
    expect(sent()).toEqual([]);
  });

  it('refuses a route parameter the route does not declare, and passes any to a route that declares none', async () => {
    serve();
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const extras: readonly ToolJsonObject[] = [
      { pathParams: { day: 'd', other: 'o' } },
      { pathParams: { day: 'd' }, query: { region: 'r', extra: 'e' } },
      { pathParams: { day: 'd' }, query: { constructor: 'c' } },
    ];
    for (const extra of extras) {
      expect(
        await tools.route.precheck!(
          { context: 'crm', route: 'summary', ...extra },
          { signal },
        ),
        JSON.stringify(extra),
      ).toMatchObject({ allowed: false });
    }
    expect(
      await tools.route.precheck!(
        { context: 'crm', route: 'syncWebhook', query: { any: 'a' } },
        { signal },
      ),
    ).toEqual({ allowed: true });
  });

  it("resolves a Manifest schema reference only to the Manifest's own definitions", async () => {
    serve();
    const manifest = structuredClone(TEST_MANIFEST) as Manifest & {
      contexts: { aggregates: { commands: { schema: unknown }[] }[] }[];
    };
    manifest.contexts[0]!.aggregates[0]!.commands[0]!.schema =
      '#/$defs/toString';
    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest } },
    });
    const described = await provider.describeCommand({
      command: 'crm.customer.CreateCustomer',
    });
    expect(JSON.stringify(described)).not.toContain('native code');
  });

  it("fills a service route's path variable only from the call's own path values", async () => {
    const { sent } = serve();
    const manifest = {
      ...TEST_MANIFEST,
      contexts: [
        {
          name: 'c',
          routes: [
            { name: 'x', route: { method: 'GET', path: '/c/x/{toString}' } },
          ],
        },
      ],
    } as unknown as Manifest;
    const routes = new ServiceRoutes({ fetcher: testFetcher() }, { manifest });
    await expect(routes.call('c', 'x', { path: {} })).rejects.toThrow(
      TypeError,
    );
    expect(sent()).toEqual([]);
  });
  it('holds a command body to required properties it holds as its own', async () => {
    serve();
    const manifest = structuredClone(TEST_MANIFEST) as Manifest & {
      $defs: Record<string, { required: string[] }>;
    };
    manifest.$defs.CreateCustomer!.required = ['name', 'tier', 'toString'];
    const tools = toolsOf({ crm: { fetcher: testFetcher(), manifest } });
    const decision = await tools.command.precheck!(
      {
        command: 'crm.customer.CreateCustomer',
        body: { name: 'Ann', tier: 'free' },
      },
      { signal },
    );
    expect(decision).toMatchObject({ allowed: false });
    expect(String((decision as { reason?: string }).reason)).toContain(
      'Missing required property "toString"',
    );
  });

  it('matches a problem or violation code only against hints it holds as its own', async () => {
    serve({
      describe: new Response(
        JSON.stringify({
          status: 400,
          title: 'Refused',
          violations: [{ path: 'filter', code: 'constructor', message: 'm' }],
        }),
        {
          status: 400,
          headers: { 'Content-Type': 'application/problem+json' },
        },
      ),
    });
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const violated = await tools.query.execute(
      { target: customer, mode: 'list' },
      { signal },
    );
    expect(JSON.stringify(violated)).not.toContain('native code');

    serve({ describe: problem(429, 'constructor') });
    const busy = await tools.query.execute(
      { target: customer, mode: 'list' },
      { signal },
    );
    expect(JSON.stringify(busy)).toContain('rate-limited; wait');
    expect(JSON.stringify(busy)).not.toContain('native code');
  });

  it("keeps an own __proto__ key of a trace's commits and of a Manifest schema", async () => {
    serve({
      trace:
        '{"ref":{"type":{"context":"crm","name":"customer"},"tenantId":"t","id":"1"},"commits":[{"version":1,"__proto__":{"v":1}}],"next":null}',
    });
    const manifest = JSON.parse(
      JSON.stringify(TEST_MANIFEST).replace(
        '"tier":{',
        '"__proto__":{"type":"string"},"tier":{',
      ),
    ) as Manifest;
    const tools = toolsOf({ crm: { fetcher: testFetcher(), manifest } });
    const trace = await tools.query.execute(
      { target: customer, mode: 'trace', aggregateId: '1' },
      { signal },
    );
    expect(JSON.stringify(trace)).toContain('"__proto__":{"v":1}');
    const schema = await tools.catalog.execute(
      { action: 'command_schema', command: 'crm.customer.CreateCustomer' },
      { signal },
    );
    expect(JSON.stringify(schema)).toContain('"__proto__":{"type":"string"}');
  });

  it("keeps an own __proto__ route parameter, and finds a required one only among the call's own", async () => {
    serve();
    const manifest = structuredClone(TEST_MANIFEST) as Manifest & {
      contexts: { routes: unknown[] }[];
    };
    manifest.contexts[0]!.routes.push({
      name: 'probe',
      route: { method: 'GET', path: '/crm/probe' },
      parameters: [
        { name: 'toString', in: 'query', schema: {}, required: true },
      ],
    });
    const tools = toolsOf({ crm: { fetcher: testFetcher(), manifest } });
    for (const args of [
      JSON.parse(
        '{"context":"crm","route":"summary","pathParams":{"day":"d","__proto__":"x"}}',
      ),
      JSON.parse(
        '{"context":"crm","route":"summary","pathParams":{"day":"d"},"query":{"__proto__":"x"}}',
      ),
      { context: 'crm', route: 'probe' },
    ]) {
      expect(
        await tools.route.precheck!(args, { signal }),
        JSON.stringify(args),
      ).toMatchObject({ allowed: false });
    }
  });
});
