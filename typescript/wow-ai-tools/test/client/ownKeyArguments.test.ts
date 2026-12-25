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
 * A key from outside the code (a tool argument, a service's answer) is
 * matched and copied only as an own key: across the client tools, as a table.
 */

import { describe, expect, it } from 'vitest';
import { createWowCatalogProvider } from '../../src/client.js';
import { ServiceRoutes } from '@ahoo-wang/wow-client/routes';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';
import { signal, problem, serve, toolsOf, result } from './toolServer.js';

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

  it('refuses a route parameter the route does not declare, including on a parameterless route', async () => {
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
    const parameterlessExtras: readonly ToolJsonObject[] = [
      { query: { any: 'a' } },
      { pathParams: { any: 'a' } },
      { query: { constructor: 'c' } },
    ];
    for (const extra of parameterlessExtras) {
      expect(
        await tools.route.precheck!(
          { context: 'crm', route: 'syncWebhook', ...extra },
          { signal },
        ),
        JSON.stringify(extra),
      ).toMatchObject({ allowed: false });
    }
    expect(
      await tools.route.precheck!(
        { context: 'crm', route: 'syncWebhook', body: { target: 'a' } },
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
