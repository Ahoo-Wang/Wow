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

import { describe, expect, it, vi } from 'vitest';
import { AggregationMetricType } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowCatalogProvider,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  text,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
} from '../../src/core/budget.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import type { FormToolHandle } from '../../src/view/types.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

describe('catalog_discover and field_lookup_values', () => {
  it('discovers definitions, dashboards, datasets, views, schemas, and optional protocol catalog', async () => {
    const def = ordersDefinition({
      title: text('orders.title'),
      metrics: [
        {
          name: 'gmv',
          title: 'GMV',
          description: 'Gross merchandise value',
          metric: { type: AggregationMetricType.COUNT, alias: 'gmv' },
        },
      ],
      access: { scoped: true, maskedColumns: ['customerId'] },
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'customerId',
          label: 'Customer',
          kind: 'reference',
          remote: 'customers',
          description: 'Owning customer',
          reference: { contextName: 'crm', aggregateName: 'customer' },
          sensitivity: { level: 'pii', comparable: false },
        },
        {
          name: 'accountId',
          label: 'Account',
          kind: 'reference',
          remote: 'customers',
          description: 'Owning account',
          reference: { contextName: 'crm', aggregateName: 'account' },
        },
      ],
    });
    const dashDef = {
      id: 'exec-board',
      title: 'Executive Board',
      kind: 'dashboard' as const,
      views: [
        { id: 'overview', title: 'Overview', config: emptyDashboardConfig() },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: '1',
              warehouse: 'CN',
              status: 'PAID',
              amount: 100,
              customerId: 'c1',
            },
            {
              id: '2',
              warehouse: 'US',
              status: 'NEW',
              amount: 200,
              customerId: 'c2',
            },
          ]),
        },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: ({ query }) =>
          Promise.resolve({
            items: [
              { value: 'c1', label: 'Acme Corp' },
              { value: 'c2', label: 'Beta Ltd' },
            ].filter(item =>
              item.label.toLowerCase().includes(query.toLowerCase()),
            ),
            nextCursor: null,
          }),
        resolve: ids =>
          Promise.resolve(
            ids.map(id => ({ value: id, label: `Resolved-${String(id)}` })),
          ),
      }),
      text: key => (key === 'orders.title' ? 'Localized Orders' : undefined),
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({
      engine,
      listDatasets: () =>
        Promise.resolve({
          datasets: [
            {
              id: 'analytics.sales',
              title: 'Sales',
              tags: ['revenue'],
              description: 'Daily sales',
            },
          ],
        }),
    });

    const catalogProvider: WowCatalogProvider = {
      listCatalog: vi.fn(() =>
        Promise.resolve({ ok: true, aggregates: ['order'] }),
      ),
      describeModel: vi.fn(() => Promise.resolve({ ok: true, model: 'order' })),
      describeCommand: vi.fn(() =>
        Promise.resolve({ ok: true, command: 'CreateOrder' }),
      ),
      listRoutes: vi.fn(() =>
        Promise.resolve({ ok: true, routes: ['/orders'] }),
      ),
    };

    const tools = createViewEngineTools({
      registry,
      catalogProvider,
      profile: 'readonly',
    });
    const discover = tools.find(t => t.name === 'catalog_discover')!;
    const lookup = tools.find(t => t.name === 'field_lookup_values')!;

    // 1. list all
    const listAll = (await discover.execute(
      { action: 'list', scope: 'all', definitionId: 'orders' },
      callCtx(),
    )) as ToolJsonObject;
    expect(listAll.ok).toBe(true);
    expect((listAll.definitions as unknown[]).length).toBe(2);
    expect((listAll.dashboards as unknown[]).length).toBe(1);
    expect((listAll.datasets as unknown[]).length).toBe(1);
    expect((listAll.views as unknown[]).length).toBeGreaterThanOrEqual(1);
    expect(listAll.protocol).toEqual({ ok: true, aggregates: ['order'] });

    // 2. list datasets filtered by tag + keyword
    const listDs = (await discover.execute(
      { action: 'list', scope: 'datasets', tag: 'revenue', keyword: 'sale' },
      callCtx(),
    )) as ToolJsonObject;
    expect((listDs.datasets as unknown[]).length).toBe(1);
    expect(listDs).not.toHaveProperty('warnings');

    // 3. view_schema (data + dashboard)
    const dataSchema = (await discover.execute(
      { action: 'view_schema', definitionId: 'orders' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dataSchema.ok).toBe(true);
    expect(dataSchema.title).toBe('Localized Orders');
    expect((dataSchema.metrics as unknown[]).length).toBe(1);
    expect(dataSchema.access).toEqual({
      scoped: true,
      maskedColumns: ['customerId'],
    });
    expect(
      (dataSchema.limits as Record<string, unknown>).maxExportRows,
    ).toBeTypeOf('number');

    const dashSchema = (await discover.execute(
      { action: 'view_schema', definitionId: 'exec-board' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashSchema.kind).toBe('dashboard');

    // 4. model_descriptor (with and without keyword), command_schema, routes
    const keywordDesc = (
      discover.parameters.properties as Record<string, Record<string, unknown>>
    ).keyword.description as string;
    expect(keywordDesc).toContain('model_descriptor');

    expect(
      await discover.execute(
        {
          action: 'model_descriptor',
          model: { kind: 'snapshot', context: 'crm', name: 'customer' },
        },
        callCtx(),
      ),
    ).toEqual({ ok: true, model: 'order', outputTruncated: false });
    expect(catalogProvider.describeModel).toHaveBeenLastCalledWith(
      expect.not.objectContaining({ keyword: expect.anything() }),
    );

    expect(
      await discover.execute(
        {
          action: 'model_descriptor',
          model: { kind: 'snapshot', context: 'crm', name: 'customer' },
          keyword: ' items ',
        },
        callCtx(),
      ),
    ).toEqual({ ok: true, model: 'order', outputTruncated: false });
    expect(catalogProvider.describeModel).toHaveBeenLastCalledWith(
      expect.objectContaining({
        kind: 'snapshot',
        context: 'crm',
        name: 'customer',
        keyword: 'items',
      }),
    );

    expect(
      await discover.execute(
        {
          action: 'model_descriptor',
          model: { kind: 'snapshot', context: 'crm', name: 'customer' },
          keyword: '   ',
        },
        callCtx(),
      ),
    ).toEqual({ ok: true, model: 'order', outputTruncated: false });
    expect(catalogProvider.describeModel).toHaveBeenLastCalledWith(
      expect.not.objectContaining({ keyword: expect.anything() }),
    );
    expect(
      await discover.execute(
        { action: 'command_schema', command: 'crm.customer.Create' },
        callCtx(),
      ),
    ).toEqual({ ok: true, command: 'CreateOrder', outputTruncated: false });
    expect(
      await discover.execute({ action: 'routes', context: 'crm' }, callCtx()),
    ).toEqual({ ok: true, routes: ['/orders'], outputTruncated: false });

    // Error paths
    expect(
      (
        (await discover.execute(
          { action: 'view_schema', definitionId: 'missing' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    expect(
      (
        (await discover.execute(
          { action: 'bogus' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // Register record surface + test field_lookup_values
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders-wb',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    // sensitive field is blocked from field_lookup_values
    const sensitiveRes = (await lookup.execute(
      { field: 'customerId', query: 'acme' },
      callCtx(),
    )) as ToolJsonObject;
    expect(sensitiveRes.ok).toBe(false);
    expect(sensitiveRes.code).toBe('forbidden');

    // remote_options on non-sensitive reference field
    const remoteRes = (await lookup.execute(
      { field: 'accountId', query: 'acme' },
      callCtx(),
    )) as ToolJsonObject;
    expect(remoteRes.ok).toBe(true);
    expect(remoteRes.mode).toBe('remote_options');
    expect((remoteRes.items as unknown[]).length).toBe(1);

    // resolve_ids
    const resolvedIds = (await lookup.execute(
      { field: 'accountId', mode: 'resolve_ids', ids: ['c1', 'c2'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolvedIds.ok).toBe(true);
    expect((resolvedIds.items as { label: string }[])[0].label).toBe(
      'Resolved-c1',
    );

    // value_candidates
    const candRes = (await lookup.execute(
      { field: 'warehouse', mode: 'value_candidates', query: '' },
      callCtx(),
    )) as ToolJsonObject;
    expect(candRes.ok).toBe(true);
    expect(candRes.mode).toBe('value_candidates');
    expect((candRes.values as unknown[]).length).toBe(2);

    // Dashboard filter lookup
    const boardRt = await engine.open('system:exec-board:overview');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const filterName = boardRt.addFilter({
      label: 'Region',
      type: 'text',
    })!;
    boardRt.setFilterOptions(filterName, [
      { value: 'APAC', label: 'Asia Pacific' },
    ]);
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board-1',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
    });
    const dashFilterRes = (await lookup.execute(
      { targetId: 'board-1', field: filterName, query: 'asia' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashFilterRes.ok).toBe(true);
    expect(dashFilterRes.source).toBe('dashboard_filter');
    expect((dashFilterRes.items as unknown[]).length).toBe(1);

    // Form option search
    const formHandle: FormToolHandle = {
      formId: 'action:assign:row',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'action:assign:row',
        sessionId: 's1',
        title: 'Assign',
        mode: 'action',
        risk: 'confirm',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'ownerId',
            label: 'Owner',
            type: 'enum',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
            searchable: true,
          },
        ],
        values: {},
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
      searchOptions: (_path, q) =>
        Promise.resolve({
          items: [{ value: 'u1', label: `User matching ${q}` }],
          nextCursor: null,
        }),
    };
    registry.registerForm(formHandle);
    const formLookup = (await lookup.execute(
      { source: 'form', field: 'ownerId', query: 'alice' },
      callCtx(),
    )) as ToolJsonObject;
    expect(formLookup.ok).toBe(true);
    expect(formLookup.source).toBe('form');
    expect((formLookup.items as unknown[]).length).toBe(1);

    engine.dispose();
  });

  it('shrinks protocol lists first so catalog_discover fits the byte budget while keeping view definitions whole (#10681)', async () => {
    const definitions = Array.from({ length: 6 }, (_, i) =>
      ordersDefinition({ id: `orders-${i}`, title: `Orders ${i}` }),
    );
    const engine = new ViewEngine({
      resources: definitions.map(definition => ({
        definition,
        source: memorySource([]),
      })),
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const hugeCommands = Array.from({ length: 200 }, (_, i) => ({
      service: 'shop',
      context: 'ordering',
      aggregate: 'order',
      name: `ordering.CommandNumber${i}`,
      description: `Detailed command description payload ${'x'.repeat(100)} #${i}`,
    }));
    const catalogProvider: WowCatalogProvider = {
      listCatalog: async () => ({
        ok: true,
        commands: hugeCommands,
        outputTruncated: false,
      }),
      describeModel: async () => ({ ok: true }),
      describeCommand: async () => ({ ok: true }),
      listRoutes: async () => ({ ok: true, routes: [] }),
    };
    const discover = createViewEngineTools({
      registry,
      catalogProvider,
    }).find(t => t.name === 'catalog_discover')!;

    const out = (await discover.execute(
      { action: 'list', scope: 'all' },
      callCtx(),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(jsonByteLength(out)).toBeLessThanOrEqual(DEFAULT_MAX_OUTPUT_BYTES);
    expect(out.outputTruncated).toBe(true);
    expect((out.definitions as unknown[]).length).toBe(6);
    const protocol = out.protocol as ToolJsonObject;
    expect(protocol.outputTruncated).toBe(true);
    expect((protocol.commands as unknown[]).length).toBeLessThan(
      hugeCommands.length,
    );

    engine.dispose();
  });

  it('reports per-section counts and warns when definitions, dashboards, or datasets are cut by limit (#10460)', async () => {
    const engine = new ViewEngine({
      resources: Array.from({ length: 4 }, (_, i) => ({
        definition: ordersDefinition({
          id: `orders-${i + 1}`,
          title: `Orders ${i + 1}`,
        }),
        source: memorySource([]),
      })),
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({
      engine,
      listDatasets: async () => ({
        datasets: Array.from({ length: 3 }, (_, i) => ({
          id: `ds-${i + 1}`,
          title: `Dataset ${i + 1}`,
        })),
      }),
    });
    const discover = createViewEngineTools({ registry }).find(
      t => t.name === 'catalog_discover',
    )!;

    const out = (await discover.execute(
      { action: 'list', scope: 'all', limit: 2 },
      callCtx(),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect((out.definitions as unknown[]).length).toBe(2);
    expect((out.datasets as unknown[]).length).toBe(2);
    expect(out.counts).toEqual({ definitions: 4, dashboards: 0, datasets: 3 });
    expect(
      (out.warnings as string[]).some(
        w => w.includes('definitions: 2/4') && w.includes('datasets: 2/3'),
      ),
    ).toBe(true);

    // When byte-budget truncation shrinks lists further, pre-budget limit ratios are not emitted
    const tightDiscover = createViewEngineTools({
      registry,
      maxOutputBytes: 512,
      catalogProvider: {
        listCatalog: async () => ({
          ok: true,
          scope: 'all',
          counts: { commands: 10 },
          commands: Array.from({ length: 3 }, (_, i) => ({
            command: `crm.order.Command${i + 1}`,
            description: 'D'.repeat(120),
          })),
          warnings: [
            'Catalog listing was cut by limit (commands: 3/10). Narrow with context, keyword, tag, or pass a higher limit (up to 100).',
          ],
          outputTruncated: false,
        }),
        describeModel: async () => ({ ok: true }),
        describeCommand: async () => ({ ok: true }),
        listRoutes: async () => ({ ok: true }),
      },
    }).find(t => t.name === 'catalog_discover')!;
    const tightOut = (await tightDiscover.execute(
      { action: 'list', scope: 'all', limit: 3 },
      callCtx(),
    )) as ToolJsonObject;
    expect(tightOut.ok).toBe(true);
    expect(tightOut.outputTruncated).toBe(true);
    expect(tightOut.counts).toEqual({
      definitions: 4,
      dashboards: 0,
      datasets: 3,
    });
    expect(
      ((tightOut.warnings as string[] | undefined) ?? []).some(w =>
        w.includes('definitions: 3/4'),
      ),
    ).toBe(false);
    const tightProtocol = tightOut.protocol as ToolJsonObject;
    expect(tightProtocol.outputTruncated).toBe(true);
    expect(
      (tightProtocol.warnings as string[]).some(w =>
        w.includes('commands: 3/10'),
      ),
    ).toBe(false);
    expect((tightProtocol.warnings as string[]).join(' ')).toMatch(
      /byte budget/i,
    );

    engine.dispose();
  });
});
