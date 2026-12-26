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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  createWowCatalogProvider,
  createWowClientTools,
} from '../../src/client.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

describe('createWowCatalogProvider & catalog_discover', () => {
  it('lists contexts, aggregates, commands (excluding internal:true), datasets, and routes', async () => {
    const { requests } = stubFetch(req => {
      if (req.url.endsWith('/wow/manifest')) {
        return jsonResponse(TEST_MANIFEST);
      }
      if (req.url.endsWith('/wow/dataset')) {
        return new Response(JSON.stringify(TEST_DATASETS), {
          status: 200,
          headers: { 'content-type': 'application/json', ETag: '"ds-v1"' },
        });
      }
      return new Response(null, { status: 404 });
    });

    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'crm.customer.CreateCustomer',
          'crm.customer.InternalReindex',
          'crm.customer.PurgeCustomer',
        ],
      },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary', 'crm:syncWebhook'],
        allowWriteMethods: false,
      },
    });

    const all = await provider.listCatalog({ scope: 'all' });
    expect(all.ok).toBe(true);
    expect(all.outputTruncated).toBe(false);

    const commands = all.commands as Array<Record<string, unknown>>;
    expect(
      commands.some(c => c.command === 'crm.customer.InternalReindex'),
    ).toBe(false);
    expect(commands.some(c => c.command === 'wow.job.InternalCleanup')).toBe(
      false,
    );
    expect(commands.find(c => c.command === 'wow.job.RunSync')).toMatchObject({
      context: 'crm',
      safetyClass: 'system',
      allowed: false,
    });
    expect(
      commands.find(c => c.command === 'crm.customer.CreateCustomer'),
    ).toMatchObject({ safetyClass: 'create', allowed: true });
    expect(
      commands.find(c => c.command === 'crm.customer.PurgeCustomer'),
    ).toMatchObject({ safetyClass: 'destructive', allowed: false });
    expect(
      commands.find(c => c.command === 'wow.lifecycle.DeleteAggregate'),
    ).toMatchObject({ safetyClass: 'system', allowed: false });

    const routes = all.routes as Array<Record<string, unknown>>;
    expect(routes.find(r => r.name === 'summary')?.allowed).toBe(true);
    expect(routes.find(r => r.name === 'syncWebhook')?.allowed).toBe(false);

    const datasets = all.datasets as Array<Record<string, unknown>>;
    expect(datasets).toHaveLength(2);
    // What a dataset is and where it belongs, and nothing about commands: a
    // dataset has none of its own.
    expect(datasets[0]).toEqual({
      service: 'crm',
      name: 'crm.orders_wide',
      context: 'crm',
      dataset: 'orders_wide',
      title: 'Orders Wide Table',
      description: 'Analytics wide table for CRM orders',
      tags: ['crm', 'finance'],
    });
    expect(requests.filter(r => r.url.endsWith('/wow/manifest'))).toHaveLength(
      1,
    );
  });

  it('supports tag, context, keyword (including tags array), limit filtering and 304 ETag caching', async () => {
    let datasetCalls = 0;
    let descCalls = 0;
    stubFetch(req => {
      if (req.url.includes('/wow/dataset?tag=finance')) {
        return jsonResponse({ datasets: [TEST_DATASETS.datasets[0]] });
      }
      if (req.url.endsWith('/wow/dataset')) {
        datasetCalls += 1;
        if (req.headers.get('if-none-match') === '"ds-v1"') {
          return new Response(null, {
            status: 304,
            headers: { ETag: '"ds-v1"' },
          });
        }
        return new Response(JSON.stringify(TEST_DATASETS), {
          status: 200,
          headers: { 'content-type': 'application/json', ETag: '"ds-v1"' },
        });
      }
      if (req.url.endsWith('/crm/customer/snapshot/query')) {
        descCalls += 1;
        if (req.headers.get('if-none-match') === '"sha256:v1"') {
          return new Response(null, {
            status: 304,
            headers: { ETag: '"sha256:v1"' },
          });
        }
        return new Response(JSON.stringify(TEST_DESCRIPTOR), {
          status: 200,
          headers: { 'content-type': 'application/json', ETag: '"sha256:v1"' },
        });
      }
      return new Response(null, { status: 404 });
    });

    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });

    // Keyword matching dataset tags array & non-matching context/keyword branches
    const byTagKeyword = await provider.listCatalog({
      scope: 'datasets',
      tag: 'finance',
      keyword: 'finance',
    });
    expect((byTagKeyword.datasets as unknown[]).length).toBe(1);

    const noMatch = await provider.listCatalog({
      service: 'crm',
      context: 'nonexistent',
      keyword: 'zzz-nothing',
    });
    expect(noMatch).toMatchObject({
      ok: true,
      contexts: [],
      aggregates: [],
      commands: [],
      datasets: [],
      routes: [],
    });

    const filteredAll = await provider.listCatalog({
      keyword: 'zzz-nothing',
    });
    expect(filteredAll).toMatchObject({
      ok: true,
      commands: [],
      routes: [],
      datasets: [],
    });

    // First untagged list populates ETag, second hits 304
    const first = await provider.listCatalog({
      scope: 'datasets',
      context: 'ops',
      limit: 5,
    });
    expect((first.datasets as unknown[]).length).toBe(1);
    const second = await provider.listCatalog({ scope: 'datasets' });
    expect((second.datasets as unknown[]).length).toBe(2);
    expect(datasetCalls).toBe(4);

    // describeModel ETag caching + unknown service + error
    const desc1 = await provider.describeModel({
      kind: 'snapshot',
      context: 'crm',
      name: 'customer',
    });
    expect(desc1.ok).toBe(true);
    const desc2 = await provider.describeModel({
      kind: 'snapshot',
      context: 'crm',
      name: 'customer',
    });
    expect(desc2.ok).toBe(true);
    expect(descCalls).toBe(2);

    expect(
      await provider.describeModel({
        service: 'missing',
        kind: 'snapshot',
        context: 'crm',
        name: 'customer',
      }),
    ).toMatchObject({ ok: false, code: 'not_found' });

    expect(
      await provider.describeModel({
        kind: 'snapshot',
        context: 'crm',
        name: 'missing',
      }),
    ).toMatchObject({ ok: false, code: 'not_found' });
  });

  it('describes command schema with resolved $defs and exactNumberFields, rejecting internal commands and handling errors', async () => {
    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });

    const desc = await provider.describeCommand({
      command: 'crm.customer.CreateCustomer',
    });
    expect(desc.ok).toBe(true);
    expect(desc.exactNumberFields).toEqual(['creditLimit', 'balance']);
    expect(desc.safetyClass).toBe('create');

    const job = await provider.describeCommand({ command: 'wow.job.RunSync' });
    expect(job.ok).toBe(true);
    expect(job.safetyClass).toBe('system');

    const internal = await provider.describeCommand({
      command: 'crm.customer.InternalReindex',
    });
    expect(internal).toMatchObject({ ok: false, code: 'not_found' });

    expect(
      await provider.describeCommand({
        service: 'nope',
        command: 'crm.customer.CreateCustomer',
      }),
    ).toMatchObject({ ok: false, code: 'not_found' });

    expect(await provider.listCatalog({ service: 'nope' })).toMatchObject({
      ok: false,
      code: 'not_found',
    });
    expect(await provider.listRoutes({ service: 'nope' })).toMatchObject({
      ok: false,
      code: 'not_found',
    });
    expect(await provider.listRoutes({ context: 'other' })).toMatchObject({
      ok: true,
      routes: [],
    });

    // Ambiguous command lookup in describeCommand
    const multiAggManifest = {
      ...TEST_MANIFEST,
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0],
          aggregates: [
            TEST_MANIFEST.contexts[0].aggregates[0],
            {
              ...TEST_MANIFEST.contexts[0].aggregates[1],
              commands: [
                {
                  name: 'wow.lifecycle.DeleteAggregate',
                  aliases: [],
                  schema: '#/$defs/Empty',
                  creation: 'none',
                  system: true,
                  routes: [{ method: 'DELETE', path: '/crm/profile/{id}' }],
                },
              ],
            },
          ],
        },
      ],
    };
    const ambigProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: multiAggManifest } },
      defaultService: 'crm',
    });
    expect(
      await ambigProvider.describeCommand({
        command: 'wow.lifecycle.DeleteAggregate',
      }),
    ).toMatchObject({ ok: false, code: 'ambiguous' });

    // describeCommand fetch failure
    stubFetch(() => new Response(null, { status: 500 }));
    const failing = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
    });
    expect(
      await failing.describeCommand({ command: 'crm.customer.CreateCustomer' }),
    ).toMatchObject({ ok: false, code: 'failed' });
  });

  it('handles manifest/dataset/actions failures, aborts, and budget truncation gracefully', async () => {
    stubFetch(req => {
      if (req.signal?.aborted) {
        throw new DOMException('Aborted', 'AbortError');
      }
      if (req.url.endsWith('/wow/manifest')) {
        return new Response(
          JSON.stringify({
            type: 'about:blank',
            title: 'Not Found',
            status: 404,
          }),
          {
            status: 404,
            headers: { 'content-type': 'application/problem+json' },
          },
        );
      }
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      return new Response(null, { status: 500 });
    });

    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
      maxOutputBytes: 250,
    });

    const res = await provider.listCatalog({ scope: 'all' });
    expect(res.ok).toBe(true);
    expect(Array.isArray(res.warnings)).toBe(true);
    expect(res.outputTruncated).toBe(true);

    const routesRes = await provider.listRoutes({});
    expect(routesRes.ok).toBe(true);
    expect(Array.isArray(routesRes.warnings)).toBe(true);

    // Pre-aborted signals across manifest, datasets, and routes
    const aborted = new AbortController();
    aborted.abort();
    expect(
      await provider.listCatalog({ scope: 'contexts', signal: aborted.signal }),
    ).toMatchObject({ ok: false, code: 'aborted' });
    expect(
      await provider.listCatalog({ scope: 'datasets', signal: aborted.signal }),
    ).toMatchObject({ ok: false, code: 'aborted' });
    expect(await provider.listRoutes({ signal: aborted.signal })).toMatchObject(
      { ok: false, code: 'aborted' },
    );

    // Dataset endpoint error when not aborted records warning
    stubFetch(() => new Response(null, { status: 500 }));
    const failDs = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const dsWarn = await failDs.listCatalog({ scope: 'datasets' });
    expect(dsWarn.ok).toBe(true);
    expect(Array.isArray(dsWarn.warnings)).toBe(true);
  });

  it('exposes standalone catalog_discover tool when includeCatalogTool is true and rejects forbidden args', async () => {
    stubFetch(req => {
      if (req.url.endsWith('/crm/customer/snapshot/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      includeCatalogTool: true,
    });
    const discover = tools.find(t => t.name === 'catalog_discover')!;
    expect(discover).toBeDefined();
    const signal = new AbortController().signal;

    expect(
      await discover.execute(
        { action: 'list', headers: { Authorization: 'evil' } },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden_argument' });

    expect(
      await discover.execute(
        {
          action: 'list',
          scope: 'contexts',
          service: 'crm',
          context: 'crm',
          keyword: 'customer',
          tag: 'crm',
          limit: 10,
        },
        { signal },
      ),
    ).toMatchObject({ ok: true, scope: 'contexts' });

    expect(
      await discover.execute({ action: 'list' }, { signal }),
    ).toMatchObject({ ok: true, scope: 'all' });

    expect(
      await discover.execute(
        {
          action: 'model_descriptor',
          model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        },
        { signal },
      ),
    ).toMatchObject({ ok: true });

    expect(
      await discover.execute(
        { action: 'command_schema', command: 'crm.customer.CreateCustomer' },
        { signal },
      ),
    ).toMatchObject({ ok: true, command: 'crm.customer.CreateCustomer' });

    expect(
      await discover.execute({ action: 'routes', context: 'crm' }, { signal }),
    ).toMatchObject({ ok: true });
    expect(
      await discover.execute(
        { action: 'list_routes', context: 'crm' },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });

    expect(
      await discover.execute({ action: 'model_descriptor' }, { signal }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await discover.execute(
        { action: 'command_schema', command: '' },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await discover.execute({ action: 'unknown' }, { signal }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });

    // Minimal manifest with omitted optional fields (no routes/commands/ownership/tags)
    const minimalManifest = {
      format: 1,
      errors: [],
      $defs: {},
      contexts: [
        {
          name: 'min',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [
            {
              name: 'item',
              ownership: 'tenant',
              state: { schema: '#/$defs/Missing' },
              snapshot: { enabled: false },
              events: [],
              queries: [],
              commands: [
                {
                  name: 'Ping',
                  aliases: [],
                  schema: 'plain-ref',
                  creation: 'none',
                  routes: [{ method: 'POST', path: '/min/item/{id}/ping' }],
                },
              ],
            },
          ],
        },
      ],
    };
    stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            {
              name: 'min.raw',
              context: 'min',
              dataset: 'raw',
              path: '/wow/dataset/min/raw/query',
            },
          ],
        });
      }
      if (req.url.endsWith('/wow/dataset/min/raw/query')) {
        return jsonResponse({
          ...TEST_DESCRIPTOR,
          model: 'dataset',
          access: undefined,
          metrics: [
            {
              name: 'totalOrders',
              metric: { type: 'count', alias: 'totalOrders' },
              title: 'Total Orders',
            },
          ],
        });
      }
      return new Response(null, { status: 404 });
    });
    const minProvider = createWowCatalogProvider({
      services: { min: { fetcher: testFetcher(), manifest: minimalManifest } },
      defaultService: 'min',
    });
    expect(await minProvider.listCatalog({ scope: 'all' })).toMatchObject({
      ok: true,
    });
    expect(await minProvider.listRoutes({})).toMatchObject({
      ok: true,
      routes: [],
    });
    expect(
      await minProvider.describeCommand({ command: 'min.item.Ping' }),
    ).toMatchObject({ ok: true, exactNumberFields: [] });
    expect(
      await minProvider.describeModel({
        kind: 'dataset',
        context: 'min',
        name: 'raw',
      }),
    ).toMatchObject({ ok: true });
    expect(
      await minProvider.describeCommand({ command: 'min.item.Missing' }),
    ).toMatchObject({ ok: false, code: 'not_found' });
  });

  it('enforces canAccess filtering across listCatalog, describeModel, describeCommand, and listRoutes', async () => {
    const { requests } = stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      if (req.url.endsWith('/crm/customer/snapshot/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      return new Response(null, { status: 404 });
    });

    const seenSubjects: Array<Record<string, unknown>> = [];
    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      canAccess: subject => {
        seenSubjects.push({ ...subject });
        if (subject.kind === 'aggregate') return subject.name === 'customer';
        if (subject.kind === 'command') {
          return subject.name === 'crm.customer.CreateCustomer';
        }
        if (subject.kind === 'dataset') return subject.name === 'audit_log';
        if (subject.kind === 'route') return subject.name === 'summary';
        return false;
      },
    });

    const listed = await provider.listCatalog({ scope: 'all' });
    expect(listed.ok).toBe(true);
    expect(listed.contexts).toEqual([
      {
        service: 'crm',
        name: 'crm',
        description: 'Customer relationship management',
        aggregateCount: 1,
        routeCount: 1,
      },
    ]);
    expect(
      (listed.aggregates as Array<Record<string, unknown>>).map(a => a.name),
    ).toEqual(['customer']);
    expect(
      (listed.commands as Array<Record<string, unknown>>).map(c => c.command),
    ).toEqual(['crm.customer.CreateCustomer']);
    expect(
      (listed.datasets as Array<Record<string, unknown>>).map(d => d.dataset),
    ).toEqual(['audit_log']);
    expect(
      (listed.routes as Array<Record<string, unknown>>).map(r => r.name),
    ).toEqual(['summary']);
    // listRoutes enforces canAccess too
    const routesRes = await provider.listRoutes({});
    expect(routesRes.ok).toBe(true);
    expect(
      (routesRes.routes as Array<Record<string, unknown>>).map(r => r.name),
    ).toEqual(['summary']);

    // describeModel denies unauthorized aggregate and dataset with zero HTTP calls
    const beforeDeniedModel = requests.length;
    expect(
      await provider.describeModel({
        kind: 'snapshot',
        context: 'crm',
        name: 'profile',
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      await provider.describeModel({
        kind: 'dataset',
        context: 'crm',
        name: 'orders_wide',
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(requests.length).toBe(beforeDeniedModel);

    // Allowed aggregate describeModel succeeds
    expect(
      await provider.describeModel({
        kind: 'snapshot',
        context: 'crm',
        name: 'customer',
      }),
    ).toMatchObject({ ok: true });

    // describeCommand denies unauthorized command and allows authorized command
    expect(
      await provider.describeCommand({
        command: 'crm.customer.UpdateCustomer',
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      await provider.describeCommand({
        command: 'crm.customer.CreateCustomer',
      }),
    ).toMatchObject({ ok: true, command: 'crm.customer.CreateCustomer' });

    // Hides entire context when canAccess denies every resource inside it
    const denyAll = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      canAccess: () => false,
    });
    expect(await denyAll.listCatalog({ scope: 'all' })).toMatchObject({
      ok: true,
      contexts: [],
      aggregates: [],
      commands: [],
      datasets: [],
      routes: [],
    });

    // Ambiguous command in describeCommand: canAccess disambiguates or denies cleanly
    const multiAggManifest = {
      ...TEST_MANIFEST,
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0],
          aggregates: [
            TEST_MANIFEST.contexts[0].aggregates[0],
            {
              ...TEST_MANIFEST.contexts[0].aggregates[1],
              commands: [
                {
                  name: 'wow.lifecycle.DeleteAggregate',
                  aliases: [],
                  schema: '#/$defs/Empty',
                  creation: 'none',
                  system: true,
                  routes: [{ method: 'DELETE', path: '/crm/profile/{id}' }],
                },
              ],
            },
          ],
        },
      ],
    };
    const singleAllowedProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: multiAggManifest } },
      defaultService: 'crm',
      canAccess: subject =>
        subject.kind === 'command' && subject.aggregate === 'customer',
    });
    expect(
      await singleAllowedProvider.describeCommand({
        command: 'wow.lifecycle.DeleteAggregate',
      }),
    ).toMatchObject({ ok: true, aggregate: 'customer' });

    const noneAllowedProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: multiAggManifest } },
      defaultService: 'crm',
      canAccess: () => false,
    });
    expect(
      await noneAllowedProvider.describeCommand({
        command: 'wow.lifecycle.DeleteAggregate',
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('skips runtime GET /wow/manifest when allowManifestFetch is false and no static manifest is injected', async () => {
    const { requests } = stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      return new Response(null, { status: 500 });
    });

    const provider = createWowCatalogProvider({
      services: {
        crm: {
          fetcher: testFetcher(),
          allowManifestFetch: false,
        },
      },
      defaultService: 'crm',
    });

    const listed = await provider.listCatalog({ scope: 'all' });
    expect(listed.ok).toBe(true);
    expect(listed.contexts).toEqual([]);
    expect(listed.aggregates).toEqual([]);
    expect(listed.commands).toEqual([]);
    expect(listed.routes).toEqual([]);
    expect((listed.datasets as unknown[]).length).toBe(2);
    expect(listed.degraded).toEqual([
      expect.objectContaining({
        service: 'crm',
        source: 'manifest',
        reason: 'manifest_fetch_disabled',
      }),
    ]);

    const routes = await provider.listRoutes({});
    expect(routes.ok).toBe(true);
    expect(routes.routes).toEqual([]);
    expect(routes.degraded).toEqual([
      expect.objectContaining({
        service: 'crm',
        source: 'routes',
        reason: 'manifest_fetch_disabled',
      }),
    ]);

    const cmd = await provider.describeCommand({
      command: 'crm.customer.CreateCustomer',
    });
    expect(cmd).toMatchObject({
      ok: false,
      code: 'disabled',
      degraded: [
        expect.objectContaining({
          service: 'crm',
          source: 'manifest',
          reason: 'manifest_fetch_disabled',
          target: 'crm.customer.CreateCustomer',
        }),
      ],
    });

    // Zero calls to /wow/manifest across all operations
    expect(requests.some(r => r.url.endsWith('/wow/manifest'))).toBe(false);
  });

  it('degrades partially on CoSec 403/404 across manifest, datasets, and describe without collapsing other services', async () => {
    stubFetch(req => {
      if (req.url.includes('/svc-a/wow/manifest')) {
        // Plain gateway 403 without application/problem+json
        return new Response('Forbidden by CoSec', { status: 403 });
      }
      if (req.url.includes('/svc-a/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      if (req.url.includes('/svc-b/wow/manifest')) {
        return jsonResponse(TEST_MANIFEST);
      }
      if (req.url.includes('/svc-b/wow/dataset')) {
        return new Response(
          JSON.stringify({
            type: 'about:blank',
            title: 'Not Found',
            status: 404,
          }),
          {
            status: 404,
            headers: { 'content-type': 'application/problem+json' },
          },
        );
      }
      if (req.url.includes('/svc-a/crm/customer/snapshot/query')) {
        return new Response('Forbidden', { status: 403 });
      }
      return new Response(null, { status: 404 });
    });

    const provider = createWowCatalogProvider({
      services: {
        svcA: { fetcher: testFetcher(), basePath: '/svc-a' },
        svcB: { fetcher: testFetcher(), basePath: '/svc-b' },
      },
    });

    const listed = await provider.listCatalog({ scope: 'all' });
    expect(listed.ok).toBe(true);
    // svcB's manifest items are still returned
    expect(
      (listed.aggregates as Array<Record<string, unknown>>).length,
    ).toBeGreaterThan(0);
    // svcA's datasets are still returned despite manifest 403
    expect((listed.datasets as Array<Record<string, unknown>>).length).toBe(2);
    expect(listed.degraded).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          service: 'svcA',
          source: 'manifest',
          reason: 'forbidden',
          status: 403,
        }),
        expect.objectContaining({
          service: 'svcB',
          source: 'datasets',
          reason: 'not_found',
          status: 404,
        }),
      ]),
    );

    // listRoutes degrades svcA (403) while returning svcB's routes
    const routesRes = await provider.listRoutes({});
    expect(routesRes.ok).toBe(true);
    expect((routesRes.routes as unknown[]).length).toBeGreaterThan(0);
    expect(routesRes.degraded).toEqual([
      expect.objectContaining({
        service: 'svcA',
        source: 'routes',
        reason: 'forbidden',
        status: 403,
      }),
    ]);

    // describeModel degrades cleanly on 403 with structured degraded metadata
    expect(
      await provider.describeModel({
        service: 'svcA',
        kind: 'snapshot',
        context: 'crm',
        name: 'customer',
      }),
    ).toMatchObject({
      ok: false,
      code: 'forbidden',
      degraded: [
        expect.objectContaining({
          service: 'svcA',
          source: 'model_descriptor',
          reason: 'forbidden',
          status: 403,
          target: 'snapshot:crm.customer',
        }),
      ],
    });

    // describeCommand degrades cleanly on 403 manifest fetch
    expect(
      await provider.describeCommand({
        service: 'svcA',
        command: 'crm.customer.CreateCustomer',
      }),
    ).toMatchObject({
      ok: false,
      code: 'forbidden',
      degraded: [
        expect.objectContaining({
          service: 'svcA',
          source: 'manifest',
          reason: 'forbidden',
          status: 403,
          target: 'crm.customer.CreateCustomer',
        }),
      ],
    });

    // Aborting while the datasets are read aborts rather than degrading
    const controller = new AbortController();
    stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        controller.abort();
        throw new DOMException('Aborted', 'AbortError');
      }
      return new Response(null, { status: 404 });
    });
    const abortProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    expect(
      await abortProvider.listCatalog({
        scope: 'datasets',
        signal: controller.signal,
      }),
    ).toMatchObject({ ok: false, code: 'aborted' });

    // Pre-aborted signal on describeModel and describeCommand returns aborted
    const preAborted = new AbortController();
    preAborted.abort();
    stubFetch(() => {
      throw new DOMException('Aborted', 'AbortError');
    });
    const abortingSvc = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
    });
    expect(
      await abortingSvc.describeModel({
        kind: 'snapshot',
        context: 'crm',
        name: 'customer',
        signal: preAborted.signal,
      }),
    ).toMatchObject({ ok: false, code: 'aborted' });
    // describeModel returns plain failed (without degraded) on non-403/404 500 error
    stubFetch(() => new Response(null, { status: 500 }));
    const errModelProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
    });
    const errModelRes = await errModelProvider.describeModel({
      kind: 'snapshot',
      context: 'crm',
      name: 'customer',
    });
    expect(errModelRes).toMatchObject({ ok: false, code: 'failed' });
    expect(errModelRes.degraded).toBeUndefined();

    // Network failure without HTTP status degrades cleanly with reason='error' and no status
    stubFetch(() => {
      throw new TypeError('network down');
    });
    const netDownProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
    });
    const netDown = await netDownProvider.listCatalog({ scope: 'contexts' });
    expect(netDown.ok).toBe(true);
    expect(netDown.degraded).toEqual([
      expect.objectContaining({
        service: 'crm',
        source: 'manifest',
        reason: 'error',
      }),
    ]);

    // Contexts with zero aggregates (commands-only, routes-only, or empty) under canAccess
    const edgeContextsManifest = {
      format: 1,
      errors: [],
      $defs: { Empty: { type: 'object', properties: {} } },
      contexts: [
        {
          name: 'emptyCtx',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [],
        },
        {
          name: 'routeOnly',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [],
          routes: [
            {
              name: 'ping',
              route: { method: 'GET' as const, path: '/routeOnly/ping' },
            },
          ],
        },
        {
          name: 'cmdOnly',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [],
          commands: [
            {
              name: 'wow.job.SharedJob',
              aliases: [],
              schema: '#/$defs/Empty',
              creation: 'none' as const,
              system: true,
              routes: [{ method: 'POST' as const, path: '/cmdOnly/job' }],
            },
          ],
        },
        {
          name: 'cmdOnly2',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [],
          commands: [
            {
              name: 'wow.job.SharedJob',
              aliases: [],
              schema: '#/$defs/Empty',
              creation: 'none' as const,
              system: true,
              routes: [{ method: 'POST' as const, path: '/cmdOnly2/job' }],
            },
          ],
        },
      ],
    };
    const edgeProvider = createWowCatalogProvider({
      services: {
        edge: { fetcher: testFetcher(), manifest: edgeContextsManifest },
      },
      defaultService: 'edge',
      canAccess: subject =>
        !(subject.kind === 'route' && subject.context === 'routeOnly'),
    });
    const edgeList = await edgeProvider.listCatalog({ scope: 'contexts' });
    expect(
      (edgeList.contexts as Array<Record<string, unknown>>).map(c => c.name),
    ).toEqual(['emptyCtx', 'cmdOnly', 'cmdOnly2']);

    // Ambiguous context-level commands report both context candidates
    expect(
      await edgeProvider.describeCommand({ command: 'wow.job.SharedJob' }),
    ).toMatchObject({ ok: false, code: 'ambiguous' });
  });

  it('filters model_descriptor fields by keyword (path, title, description, type, alias) and avoids budget truncation', async () => {
    const bigDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...Array.from({ length: 60 }, (_, idx) => ({
          path: `state.metaField${idx}`,
          types: ['string'] as const,
          kind: 'scalar' as const,
          nullable: true,
          project: true,
          filter: { operators: ['eq'] },
          sort: { paged: false, cursor: false },
          aliases: [],
          title: `Metadata ${idx}`,
          description: `Generic metadata column ${idx} with extra padding text to exercise response byte budgets cleanly`,
        })),
        {
          path: 'state.items.qty',
          types: ['integer'] as const,
          kind: 'scalar' as const,
          nullable: false,
          project: true,
          filter: { operators: ['eq', 'gt', 'between'] },
          sort: { paged: true, cursor: false },
          aliases: ['itemQuantity'],
          title: 'Line Quantity',
          description: 'Ordered unit count',
        },
        {
          path: 'state.items.skuId.brandName',
          types: ['string'] as const,
          kind: 'scalar' as const,
          nullable: true,
          project: true,
          filter: { operators: ['eq', 'in'] },
          sort: { paged: false, cursor: false },
          aliases: [],
          title: 'Brand Label',
          description: 'Product brand display name',
        },
        {
          path: 'state.orderAmount',
          types: ['number'] as const,
          kind: 'scalar' as const,
          nullable: false,
          project: true,
          filter: { operators: ['gte', 'lte'] },
          sort: { paged: true, cursor: false },
          aliases: [],
          title: 'Deal Amount',
          description: 'Total order monetary amount',
          semantic: { type: 'currency' },
        },
      ],
    };

    stubFetch(req => {
      if (req.url.endsWith('/crm/customer/snapshot/query')) {
        return jsonResponse(bigDescriptor);
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      includeCatalogTool: true,
      maxOutputBytes: 4096,
    });
    const discover = tools.find(t => t.name === 'catalog_discover')!;
    const signal = new AbortController().signal;

    // Schema description documents keyword support on model_descriptor
    const kwDesc = (
      discover.parameters.properties as Record<string, Record<string, unknown>>
    ).keyword.description as string;
    expect(kwDesc).toContain('model_descriptor');

    // Without keyword (or whitespace-only keyword): preserves original shape & warns to pass keyword on truncation
    const unfiltered = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: '   ',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(unfiltered.ok).toBe(true);
    expect(unfiltered.outputTruncated).toBe(true);
    expect(unfiltered.totalFieldCount).toBe(63);
    expect('filteredByKeyword' in unfiltered).toBe(false);
    expect('matchedFieldCount' in unfiltered).toBe(false);
    expect((unfiltered.warnings as string[])[0]).toContain('Pass keyword');

    // Keyword matching path ("ITEMS" case-insensitive) fits comfortably without truncation
    const byPath = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: ' ITEMS ',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(byPath.ok).toBe(true);
    expect(byPath.outputTruncated).toBe(false);
    expect(byPath.totalFieldCount).toBe(63);
    expect(byPath.matchedFieldCount).toBe(2);
    expect(byPath.filteredByKeyword).toBe('ITEMS');
    expect(
      (byPath.fields as Array<Record<string, unknown>>).map(f => f.path),
    ).toEqual(['state.items.qty', 'state.items.skuId.brandName']);

    // Keyword matching title, description, alias, type, or semantic.type
    const byTitle = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: 'brand label',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (byTitle.fields as Array<Record<string, unknown>>).map(f => f.path),
    ).toEqual(['state.items.skuId.brandName']);

    const byDesc = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: 'monetary',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (byDesc.fields as Array<Record<string, unknown>>).map(f => f.path),
    ).toEqual(['state.orderAmount']);

    const byType = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: 'integer',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (byType.fields as Array<Record<string, unknown>>).map(f => f.path),
    ).toEqual(['state.items.qty']);

    const byAlias = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: 'itemQuantity',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (byAlias.fields as Array<Record<string, unknown>>).map(f => f.path),
    ).toEqual(['state.items.qty']);

    const bySemantic = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: 'currency',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (bySemantic.fields as Array<Record<string, unknown>>).map(f => f.path),
    ).toEqual(['state.orderAmount']);

    // Broad keyword that still exceeds budget emits keyword-specific truncation warning
    const truncatedFiltered = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        keyword: 'metaField',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(truncatedFiltered.ok).toBe(true);
    expect(truncatedFiltered.outputTruncated).toBe(true);
    expect(truncatedFiltered.filteredByKeyword).toBe('metaField');
    expect(truncatedFiltered.matchedFieldCount).toBe(60);
    expect(truncatedFiltered.totalFieldCount).toBe(63);
    expect((truncatedFiltered.warnings as string[])[0]).toContain(
      'matching fields shown, 63 total',
    );
  });

  it('counts every found entry per section after canAccess and keyword, and warns when limit cuts a section (#10460)', async () => {
    const manyCommands = Array.from({ length: 32 }, (_, idx) => ({
      name: `Command${idx + 1}`,
      aliases: [],
      description: `Run command ${idx + 1}`,
      creation: 'none' as const,
      idProperty: 'id',
      routes: [{ method: 'POST', path: `/cmd-${idx + 1}` }],
      schema: '#/schemas/Command',
    }));
    const manifestWithMany = {
      ...TEST_MANIFEST,
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0],
          aggregates: [
            {
              ...TEST_MANIFEST.contexts[0].aggregates[0],
              commands: manyCommands,
            },
          ],
          commands: [],
        },
      ],
    };

    const provider = createWowCatalogProvider({
      services: {
        crm: { fetcher: testFetcher(), manifest: manifestWithMany },
      },
      defaultService: 'crm',
      // Hide Command32 via canAccess: 31 accessible commands remain (1 more than default limit 30).
      canAccess: subject =>
        subject.kind !== 'command' || subject.id !== 'crm.customer.Command32',
    });

    const out = await provider.listCatalog({ scope: 'commands' });
    expect(out.ok).toBe(true);
    expect((out.commands as unknown[]).length).toBe(30);
    expect(out.counts).toEqual({ commands: 31 });
    expect(out.outputTruncated).toBe(false);
    expect(
      (out.warnings as string[]).some(w => w.includes('commands: 30/31')),
    ).toBe(true);

    // Narrowing with keyword updates counts to matched entries and drops the cut warning when all fit.
    const narrowed = await provider.listCatalog({
      scope: 'commands',
      keyword: 'Command1',
      limit: 20,
    });
    expect(narrowed.counts).toEqual({ commands: 11 });
    expect((narrowed.commands as unknown[]).length).toBe(11);
    expect(narrowed.warnings).toBeUndefined();
  });
});
