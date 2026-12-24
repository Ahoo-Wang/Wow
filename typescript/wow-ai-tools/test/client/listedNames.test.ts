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
 * configured or the service lists: a service, a model's context and name,
 * across the client tools, as a table.
 */

import { describe, expect, it } from 'vitest';
import { ServiceRegistry } from '../../src/client/serviceRegistry.js';
import {
  BASE_URL,
  jsonResponse,
  stubFetch,
  testFetcher,
} from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';
import {
  signal,
  problem,
  serve,
  toolsOf,
  type Target,
  AGGREGATE_READS,
  DATASET_READS,
  result,
} from './toolServer.js';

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

  for (const status of [404, 401, 403, 503]) {
    const lasting = status === 404;
    for (const { what, read } of AGGREGATE_READS) {
      it(`answers ${what} as given when the Manifest read is refused ${status}, saying so${lasting ? ', and does not read it again' : ''}`, async () => {
        const { sent } = serve({ manifest: status });
        const tools = toolsOf({ crm: { fetcher: testFetcher() } });
        const target = { kind: 'snapshot', context: 'crm', name: 'customer' };
        for (const call of [1, 2]) {
          const answer = result(await read(tools, target));
          expect(answer, `call ${call}`).toMatchObject({ ok: true });
          expect(JSON.stringify(answer.warnings)).toContain(
            `service's manifest: reading it failed with`,
          );
          expect(JSON.stringify(answer.warnings)).toContain(`HTTP ${status}`);
        }
        expect(sent().some(line => line.includes(' /crm/customer/'))).toBe(
          true,
        );
        expect(
          sent().filter(line => line === 'GET /wow/manifest'),
        ).toHaveLength(lasting ? 1 : 2);
      });
    }
    for (const { what, read } of DATASET_READS) {
      it(`answers ${what} of a dataset on its built path when the dataset list read is refused ${status}, saying so${lasting ? ', and does not read it again' : ''}`, async () => {
        const { sent } = serve({ datasets: status });
        const tools = toolsOf({ crm: { fetcher: testFetcher() } });
        const target = { kind: 'dataset', context: 'crm', name: 'orders_wide' };
        for (const call of [1, 2]) {
          const answer = result(await read(tools, target));
          expect(answer, `call ${call}`).toMatchObject({ ok: true });
          expect(JSON.stringify(answer.warnings)).toContain(
            `service's dataset list: reading it failed with`,
          );
        }
        expect(sent()).toContain('GET /wow/dataset/crm/orders_wide/query');
        expect(sent().filter(line => line === 'GET /wow/dataset')).toHaveLength(
          lasting ? 1 : 2,
        );
      });
    }
  }

  it("says a model's names went unchecked on an error answer and beside a read's own warnings", async () => {
    serve({ manifest: 403, describe: problem(404) });
    const tools = toolsOf({ crm: { fetcher: testFetcher() } });
    const target = { kind: 'snapshot', context: 'crm', name: 'missing' };
    for (const { what, read } of AGGREGATE_READS.filter(
      ({ what }) => !/state|trace/.test(what),
    )) {
      const answer = result(await read(tools, target));
      expect(answer, what).toMatchObject({ ok: false });
      expect(JSON.stringify(answer.warnings), what).toContain(
        "service's manifest: reading it failed with forbidden (HTTP 403)",
      );
    }

    serve({
      manifest: 404,
      rows: '{"list":[],"limited":true,"rows":[],"total":0,"exact":true,"count":0,"nextCursor":null}',
    });
    const limited = result(
      await toolsOf({ crm: { fetcher: testFetcher() } }).query.execute(
        {
          target: { kind: 'snapshot', context: 'crm', name: 'customer' },
          mode: 'list',
        },
        { signal },
      ),
    );
    expect(limited.warnings).toHaveLength(2);
    expect(JSON.stringify(limited.warnings)).toContain("service's manifest");
  });

  it('refuses a model a Manifest or dataset list that was read does not hold, when reading it again fails', async () => {
    let failing = false;
    const { requests } = stubFetch(request => {
      const path = request.url.replace(BASE_URL, '').split('?')[0]!;
      if (path === '/wow/manifest') {
        return failing ? problem(503) : jsonResponse(TEST_MANIFEST);
      }
      if (path === '/wow/dataset') {
        return failing ? problem(503) : jsonResponse(TEST_DATASETS);
      }
      return path.endsWith('/query') && request.method === 'GET'
        ? jsonResponse(TEST_DESCRIPTOR)
        : jsonResponse({ list: [], limited: false });
    });
    const tools = toolsOf({ crm: { fetcher: testFetcher() } });
    const read = (target: Target) =>
      tools.query.execute({ target, mode: 'list' }, { signal });
    await read({ kind: 'snapshot', context: 'crm', name: 'customer' });
    await read({ kind: 'dataset', context: 'crm', name: 'orders_wide' });
    failing = true;
    requests.length = 0;
    for (const target of [
      { kind: 'snapshot', context: 'crm', name: 'missing' },
      { kind: 'dataset', context: 'crm', name: 'missing' },
    ]) {
      expect(result(await read(target)), target.kind).toMatchObject({
        ok: false,
        code: 'not_found',
      });
    }
    expect(requests.map(request => request.url.replace(BASE_URL, ''))).toEqual([
      '/wow/manifest',
      '/wow/dataset',
    ]);
  });

  for (const { what, read } of DATASET_READS) {
    it(`refuses ${what} of a dataset the dataset list that was read does not hold`, async () => {
      const { sent } = serve();
      const tools = toolsOf({ crm: { fetcher: testFetcher() } });
      const target = { kind: 'dataset', context: 'crm', name: 'missing' };
      expect(result(await read(tools, target))).toMatchObject({
        ok: false,
        code: 'not_found',
      });
      expect(sent().filter(line => line !== 'GET /wow/dataset')).toEqual([]);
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

  it('forgetCaller() clears fetched manifests, dataset lists, descriptors, and lasting refusals while keeping injected manifests', async () => {
    let manifestStatus: number | null = 404;
    const { requests } = stubFetch(request => {
      const path = request.url.replace(BASE_URL, '').split('?')[0]!;
      if (path === '/wow/manifest') {
        return manifestStatus !== null
          ? problem(manifestStatus)
          : jsonResponse(TEST_MANIFEST);
      }
      if (path === '/wow/dataset') {
        return jsonResponse(TEST_DATASETS);
      }
      if (path.endsWith('/query') && request.method === 'GET') {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      return problem(404);
    });
    const registry = new ServiceRegistry({
      fetched: { fetcher: testFetcher() },
      injected: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });

    // 404 is cached as a lasting refusal until forgetCaller().
    const first = await registry.findModel(
      'fetched',
      'snapshot',
      'crm',
      'customer',
    );
    expect(first.unchecked?.status).toBe(404);
    await registry.findModel('fetched', 'snapshot', 'crm', 'customer');
    expect(requests.filter(r => r.url.endsWith('/wow/manifest'))).toHaveLength(
      1,
    );

    await registry.listDatasets('fetched');
    const ordersWide = await registry.findModel(
      'fetched',
      'dataset',
      'crm',
      'orders_wide',
    );
    await registry.describe('fetched', ordersWide);
    expect(
      registry.peekDescriptor('fetched', 'dataset', 'crm', 'orders_wide'),
    ).toBeDefined();

    manifestStatus = null;
    requests.length = 0;
    registry.forgetCaller();

    expect(registry.hasManifest('injected')).toBe(true);
    expect(registry.hasManifest('fetched')).toBe(false);
    expect(
      registry.peekDescriptor('fetched', 'dataset', 'crm', 'orders_wide'),
    ).toBeUndefined();

    const after = await registry.findModel(
      'fetched',
      'snapshot',
      'crm',
      'customer',
    );
    expect(after.unchecked).toBeUndefined();
    expect(registry.hasManifest('fetched')).toBe(true);
    expect(requests.filter(r => r.url.endsWith('/wow/manifest'))).toHaveLength(
      1,
    );

    // Calling forgetCaller() after a fetched Manifest is cached drops it while preserving injected Manifests.
    registry.forgetCaller();
    expect(registry.hasManifest('fetched')).toBe(false);
    expect(registry.hasManifest('injected')).toBe(true);
  });
});
