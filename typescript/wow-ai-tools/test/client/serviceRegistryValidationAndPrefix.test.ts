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
import type { Manifest } from '@ahoo-wang/wow-client';
import {
  createWowCatalogProvider,
  createWowClientTools,
} from '../../src/client.js';
import {
  normalizeModelName,
  ServiceRegistry,
} from '../../src/client/serviceRegistry.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

const RICH_MANIFEST: Manifest = {
  ...TEST_MANIFEST,
  contexts: [
    ...TEST_MANIFEST.contexts,
    {
      name: 'sales',
      description: 'Sales bounded context',
      subscriptions: [],
      published: [],
      errors: [],
      aggregates: [
        {
          name: 'trade_order',
          description: 'Trade order aggregate',
          state: { schema: '#/$defs/Empty' },
          snapshot: { enabled: true },
          events: [],
          queries: [],
          commands: [],
        },
        {
          name: 'opportunity',
          description: 'Sales opportunity',
          state: { schema: '#/$defs/Empty' },
          snapshot: { enabled: true },
          events: [],
          queries: [],
          commands: [],
        },
        {
          name: 'lead',
          description: 'Sales lead',
          state: { schema: '#/$defs/Empty' },
          snapshot: { enabled: true },
          events: [],
          queries: [],
          commands: [],
        },
        {
          name: 'box',
          description: 'Shipping box',
          state: { schema: '#/$defs/Empty' },
          snapshot: { enabled: true },
          events: [],
          queries: [],
          commands: [],
        },
        {
          name: 'bot',
          description: 'Sales bot',
          state: { schema: '#/$defs/Empty' },
          snapshot: { enabled: true },
          events: [],
          queries: [],
          commands: [],
        },
      ],
    },
  ],
};

describe('normalizeModelName and dataset/route double-prefix normalization', () => {
  it('strips a redundant context prefix without altering unprefixed or cross-context names', () => {
    expect(normalizeModelName('crm', 'crm.sales_pipeline_funnel')).toBe(
      'sales_pipeline_funnel',
    );
    expect(normalizeModelName('crm', 'crm.customer_order_performance')).toBe(
      'customer_order_performance',
    );
    expect(normalizeModelName('crm', 'sales_pipeline_funnel')).toBe(
      'sales_pipeline_funnel',
    );
    expect(normalizeModelName('crm', 'ops.audit_log')).toBe('ops.audit_log');
    expect(normalizeModelName('crm', 'crm.')).toBe('crm.');
    expect(normalizeModelName('', 'crm.orders')).toBe('crm.orders');
  });

  it('routes dataset queries with redundant context prefix cleanly without double-prefixing', async () => {
    const { requests } = stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse({
          datasets: [
            ...TEST_DATASETS.datasets,
            {
              name: 'crm.sales_pipeline_funnel',
              context: 'crm',
              dataset: 'sales_pipeline_funnel',
              title: 'Sales Pipeline Funnel',
              path: '/wow/dataset/crm/sales_pipeline_funnel/query',
            },
          ],
        });
      }
      if (
        req.method === 'GET' &&
        req.url.endsWith('/wow/dataset/crm/sales_pipeline_funnel/query')
      ) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (
        req.method === 'POST' &&
        req.url.endsWith('/wow/dataset/crm/sales_pipeline_funnel/query')
      ) {
        return jsonResponse({ list: [{ id: 'f1' }], limited: false });
      }
      if (
        req.method === 'GET' &&
        req.url.endsWith('/bff/crm/wow/dataset/crm/orders_wide/query')
      ) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (
        req.method === 'POST' &&
        req.url.endsWith('/bff/crm/wow/dataset/crm/orders_wide/query')
      ) {
        return jsonResponse({ list: [{ id: 'o1' }], limited: false });
      }
      return new Response(null, { status: 404 });
    });

    const seenSubjects: Array<{ name: string; id?: string }> = [];
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      includeCatalogTool: true,
      canAccess: subject => {
        if (subject.kind === 'dataset') {
          seenSubjects.push({ name: subject.name, id: subject.id });
        }
        return true;
      },
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const catalog = tools.find(t => t.name === 'catalog_discover')!;
    const signal = new AbortController().signal;

    // 1. Cold dataset query with redundant `crm.` prefix routes cleanly
    const coldRes = (await query.execute(
      {
        target: {
          kind: 'dataset',
          context: 'crm',
          name: 'crm.sales_pipeline_funnel',
        },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(coldRes.ok).toBe(true);
    expect(
      requests.some(r =>
        r.url.includes('/wow/dataset/crm/sales_pipeline_funnel/query'),
      ),
    ).toBe(true);
    expect(
      requests.some(r => r.url.includes('/crm/crm.sales_pipeline_funnel/')),
    ).toBe(false);
    expect(seenSubjects[0]).toEqual({
      name: 'sales_pipeline_funnel',
      id: 'crm.sales_pipeline_funnel',
    });

    // 2. After listing datasets, redundant prefix still matches federated BFF DatasetEntry
    await catalog.execute({ action: 'list', scope: 'datasets' }, { signal });
    const bffRes = (await query.execute(
      {
        target: { kind: 'dataset', context: 'crm', name: 'crm.orders_wide' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(bffRes.ok).toBe(true);
    expect(
      requests.some(r =>
        r.url.includes('/bff/crm/wow/dataset/crm/orders_wide/query'),
      ),
    ).toBe(true);
  });

  it('normalizes redundant context: or context. prefix in wow_service_route', async () => {
    stubFetch(req => {
      if (req.url.includes('/crm/summaries/2026-01-01')) {
        return jsonResponse({ total: 42 });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary'],
      },
    });
    const routeTool = tools.find(t => t.name === 'wow_service_route')!;
    const signal = new AbortController().signal;

    expect(
      await routeTool.precheck!(
        {
          context: 'crm',
          route: 'crm:summary',
          pathParams: { day: '2026-01-01' },
        },
        { signal },
      ),
    ).toEqual({ allowed: true });

    expect(
      await routeTool.precheck!(
        {
          context: 'crm',
          route: 'crm.summary',
          pathParams: { day: '2026-01-01' },
        },
        { signal },
      ),
    ).toEqual({ allowed: true });
  });
});

describe('ServiceRegistry local manifest & dataset validation (#9660)', () => {
  it('blocks blind 404 HTTP probes for unknown manifest aggregates and suggests close matches', async () => {
    const { requests } = stubFetch(() => new Response(null, { status: 404 }));

    const tools = createWowClientTools({
      services: { app: { fetcher: testFetcher(), manifest: RICH_MANIFEST } },
      defaultService: 'app',
      includeCatalogTool: true,
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const catalog = tools.find(t => t.name === 'catalog_discover')!;
    const signal = new AbortController().signal;

    // 1. Kebab-case -> snake_case suggestion
    const kebab = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'sales', name: 'trade-order' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(kebab).toMatchObject({
      ok: false,
      code: 'not_found',
    });
    expect(String(kebab.message)).toContain('Did you mean "trade_order"?');
    expect(kebab.hints).toEqual(
      expect.arrayContaining([
        expect.stringContaining('Did you mean "trade_order"?'),
      ]),
    );

    // 2. Plurals (-ies, -es, -s)
    const opp = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'sales', name: 'opportunities' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(String(opp.message)).toContain('Did you mean "opportunity"?');

    const boxes = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'sales', name: 'boxes' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(String(boxes.message)).toContain('Did you mean "box"');

    const leads = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'sales', name: 'leads' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(String(leads.message)).toContain('Did you mean "lead"?');

    // 3. Edit distance typo (custmer -> customer) & substring match (ord -> trade_order)
    const typo = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'custmer' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(String(typo.message)).toContain('Did you mean "customer"?');

    const sub = (await query.execute(
      {
        target: { kind: 'events', context: 'sales', name: 'order' },
        mode: 'events',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(String(sub.message)).toContain('Did you mean "trade_order"?');

    // 4. Cross-context suggestion (sales.customer -> crm.customer) and tied-score sorting
    const cross = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'sales', name: 'customer' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(String(cross.message)).toContain('Did you mean "crm.customer"?');

    const tied = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'sales', name: 'boz' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(tied.code).toBe('not_found');
    expect(String(tied.message)).toContain('"bot"');
    expect(String(tied.message)).toContain('"box"');

    // 5. Unknown context with unrelated model lists cross-service available targets
    const unknownCtx = (await query.execute(
      {
        target: {
          kind: 'snapshot',
          context: 'unknown_ctx',
          name: 'zzzz_nothing',
        },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(unknownCtx.code).toBe('not_found');
    expect(unknownCtx.hints).toEqual(
      expect.arrayContaining([
        expect.stringContaining('Available aggregates in service "app"'),
      ]),
    );

    // 6. catalog_discover(model_descriptor) degrades cleanly with status 404 and hints
    const descErr = (await catalog.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'sales', name: 'trade-order' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(descErr).toMatchObject({
      ok: false,
      code: 'not_found',
      degraded: [
        expect.objectContaining({
          reason: 'not_found',
          status: 404,
          source: 'model_descriptor',
        }),
      ],
    });

    // ZERO HTTP requests were ever fired!
    expect(requests).toHaveLength(0);
  });

  it('validates cached datasets locally with hints and handles empty manifest & peekDescriptor normalization', async () => {
    const { requests } = stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      if (
        req.method === 'GET' &&
        req.url.endsWith('/crm/customer/snapshot/query')
      ) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      return new Response(null, { status: 404 });
    });

    const registry = new ServiceRegistry(
      { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      'crm',
    );
    const customer = await registry.findModel(
      'crm',
      'snapshot',
      'crm',
      'crm.customer',
    );
    await registry.describe('crm', customer);
    expect(
      registry.peekDescriptor('crm', 'snapshot', 'crm', 'customer'),
    ).toBeDefined();
    expect(
      registry.peekDescriptor('crm', 'snapshot', 'crm', 'crm.customer'),
    ).toBeDefined();

    // Populate dataset cache, then probe an unknown dataset: the cached list is read again once, nothing else is sent
    await registry.listDatasets('crm');
    const callsAfterList = requests.length;

    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    await provider.listCatalog({ scope: 'datasets' });
    const callsBeforeProbe = requests.length;

    const missingDs = await provider.describeModel({
      kind: 'dataset',
      context: 'crm',
      name: 'order-wide',
    });
    expect(missingDs).toMatchObject({
      ok: false,
      code: 'not_found',
    });
    expect(String(missingDs.message)).toContain('Did you mean "orders_wide"?');
    expect(
      requests
        .slice(callsBeforeProbe)
        .map(request => `${request.method} ${request.url}`),
    ).toEqual(['GET http://localhost:8080/wow/dataset']);
    expect(callsAfterList).toBeGreaterThan(0);

    // Empty manifest (zero aggregates) produces clean not_found with no hints
    const emptyManifest: Manifest = { ...TEST_MANIFEST, contexts: [] };
    const emptyProvider = createWowCatalogProvider({
      services: { empty: { fetcher: testFetcher(), manifest: emptyManifest } },
      defaultService: 'empty',
    });
    const emptyRes = await emptyProvider.describeModel({
      kind: 'snapshot',
      context: 'crm',
      name: 'customer',
    });
    expect(emptyRes).toMatchObject({ ok: false, code: 'not_found' });
    expect(emptyRes.hints).toBeUndefined();
  });
});
