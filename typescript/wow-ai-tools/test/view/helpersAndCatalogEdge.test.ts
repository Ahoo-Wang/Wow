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
import type {
  ToolCallContext,
  ToolJsonObject,
  WowCatalogProvider,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type DataViewDefinition,
  type RecordData,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormToolHandle,
  type WorkbenchActionProvider,
} from '../../src/view/index.js';
import { applyOutputBudget, utf8ByteLength } from '../../src/core/budget.js';
import { extractChartInsights } from '../../src/view/insights.js';
import {
  resolveSurfaceOrError,
  waitForRuntimeQueryOutcome,
} from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

describe('budget, wait, registry, and insights edge cases', () => {
  it('handles UTF-8 surrogate pairs, shrink steps, and array/rows fallback in applyOutputBudget', () => {
    // 1-byte, 2-byte, 3-byte, and 4-byte UTF-8 characters + lone high surrogate
    expect(utf8ByteLength('A\u00E9\u4E2D\uD83D\uDE00')).toBe(1 + 2 + 3 + 4);
    expect(utf8ByteLength('\uD800x')).toBe(4);

    // Top-level array + nested .rows fallback
    const bigRows = Array.from({ length: 40 }, (_, i) => ({
      id: `row-${i}`,
      text: 'x'.repeat(60),
    }));
    const shrunkRows = applyOutputBudget(
      {
        ok: true,
        result: { rows: bigRows, rowCount: 40 },
        outputTruncated: false,
      },
      600,
      [() => null],
    );
    expect(shrunkRows.outputTruncated).toBe(true);
    expect(
      ((shrunkRows.result as ToolJsonObject).rows as unknown[]).length,
    ).toBeLessThan(40);
    // The count is of the rows there were, not of those the limit left.
    expect(shrunkRows.result).toMatchObject({ rowCount: 40, truncated: true });

    const bigList = Array.from(
      { length: 40 },
      (_, i) => `item-${i}-${'z'.repeat(40)}`,
    );
    const shrunkList = applyOutputBudget(
      { ok: true, tags: bigList, outputTruncated: false },
      550,
    );
    expect(shrunkList.outputTruncated).toBe(true);
    expect((shrunkList.tags as unknown[]).length).toBeLessThan(40);
  });

  it('handles waitForRuntimeQueryOutcome abort, error, timeout, quiet result change, and resolveSurfaceOrError', async () => {
    const registry = createViewToolRegistry();
    expect(resolveSurfaceOrError(registry, undefined).ok).toBe(false);

    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 10 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');

    // Subscribe + focus nonexistent
    const onSub = vi.fn();
    const unsub = registry.subscribe(onSub);
    registry.focusSurface('does-not-exist');
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-a',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    expect(onSub).toHaveBeenCalled();
    unsub();

    // Kind mismatch & not_found errors
    const wrongKind = resolveSurfaceOrError(registry, 'rec-a', ['dashboard']);
    expect(wrongKind.ok).toBe(false);
    if (!wrongKind.ok) expect(wrongKind.error.code).toBe('kind_mismatch');

    const missing = resolveSurfaceOrError(registry, 'no-such-id');
    expect(missing.ok).toBe(false);
    if (!missing.ok) expect(missing.error.code).toBe('not_found');

    // Pre-aborted wait returns immediately
    const abortedSnap = await waitForRuntimeQueryOutcome(rt, () => {}, {
      signal: callCtx(true).signal,
    });
    expect(abortedSnap.state).toBe(rt.getSnapshot());
    expect(abortedSnap.status).toBe('aborted');

    // Mid-flight abort & error & quiet result change via synthetic runtime
    let listeners: (() => void)[] = [];
    let snap: {
      query: {
        status: 'idle' | 'loading' | 'success' | 'error';
        requestId: number;
      };
      result: unknown;
    } = { query: { status: 'success', requestId: 1 }, result: { v: 1 } };
    const fakeRt = {
      getSnapshot: () => snap as never,
      subscribe: (fn: () => void) => {
        listeners.push(fn);
        return () => {
          listeners = listeners.filter(item => item !== fn);
        };
      },
    };

    const ac = new AbortController();
    const waitAbort = waitForRuntimeQueryOutcome(
      fakeRt,
      () => {
        snap = {
          query: { status: 'loading', requestId: 2 },
          result: snap.result,
        };
        listeners.forEach(fn => fn());
      },
      { signal: ac.signal },
    );
    ac.abort();
    expect((await waitAbort).status).toBe('aborted');

    // Timeout path
    const waitTimeout = waitForRuntimeQueryOutcome(
      fakeRt,
      () => {
        snap = {
          query: { status: 'loading', requestId: 3 },
          result: snap.result,
        };
        listeners.forEach(fn => fn());
      },
      { signal: new AbortController().signal, timeoutMs: 10 },
    );
    expect((await waitTimeout).status).toBe('timed_out');

    // Quiet result update (loadLane bumps requestId synchronously, then settles result)
    snap = { query: { status: 'success', requestId: 4 }, result: { v: 4 } };
    const waitQuiet = waitForRuntimeQueryOutcome(
      fakeRt,
      () => {
        snap = {
          query: { status: 'success', requestId: 5 },
          result: snap.result,
        };
        setTimeout(() => {
          snap = {
            query: { status: 'success', requestId: 5 },
            result: { v: 5 },
          };
          listeners.forEach(fn => fn());
        }, 5);
      },
      { signal: new AbortController().signal, quiet: true },
    );
    expect((await waitQuiet).state.query.requestId).toBe(5);

    // Error status settles immediately
    const waitErr = waitForRuntimeQueryOutcome(
      fakeRt,
      () => {
        snap = { query: { status: 'error', requestId: 6 }, result: null };
        listeners.forEach(fn => fn());
      },
      { signal: new AbortController().signal },
    );
    expect((await waitErr).state.query.status).toBe('error');

    engine.dispose();
  });

  it('extracts insights for remaining chart families and empty charts', () => {
    expect(
      extractChartInsights({
        type: 'treemap',
        tiles: [{ name: 'A', value: 50 }],
      } as never)?.type,
    ).toBe('treemap');

    expect(
      extractChartInsights({
        type: 'candlestick',
        candles: [{ label: 'D1', open: 10, close: 12, low: 9, high: 15 }],
      } as never)?.type,
    ).toBe('candlestick');

    expect(
      extractChartInsights({
        type: 'radar',
        metrics: ['speed'],
        profiles: [{ name: 'A', values: [80] }],
      } as never)?.type,
    ).toBe('radar');

    expect(
      extractChartInsights({
        type: 'sankey',
        nodes: [{ name: 'A' }, { name: 'B' }],
        links: [
          { source: 'A', target: 'B', value: 50 },
          { source: 'B', target: 'C', value: 80 },
        ],
      } as never)?.type,
    ).toBe('sankey');

    expect(
      extractChartInsights({
        type: 'sunburst',
        nodes: [{ name: 'Root', value: 100 }],
        depth: 2,
      } as never)?.type,
    ).toBe('sunburst');

    expect(
      extractChartInsights({
        type: 'calendar',
        days: [
          { date: '2026-01-01', value: 10 },
          { date: '2026-01-02', value: 30 },
        ],
        years: [2026],
      } as never)?.type,
    ).toBe('calendar');

    expect(
      extractChartInsights({
        type: 'themeRiver',
        streams: [{ name: 'CN', points: [] }],
      } as never)?.type,
    ).toBe('themeRiver');

    expect(
      extractChartInsights({
        type: 'map',
        regions: [
          { name: 'Beijing', value: 99 },
          { name: 'Shanghai', value: 50 },
        ],
      } as never)?.type,
    ).toBe('map');

    expect(
      extractChartInsights({
        type: 'scatter',
        points: [{ x: 1, y: 2, label: 'P1' }],
        omitted: 0,
      } as never)?.type,
    ).toBe('scatter');
  });
});

describe('catalog_discover, field_lookup_values, and view_inspect edge cases', () => {
  it('covers catalog error paths, dashboard definitions, missing provider, and provider failures', async () => {
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition({
            fields: [
              ...ordersDefinition().fields,
              {
                name: 'tags',
                label: 'Tags',
                kind: 'array',
                elements: [{ name: 'code', label: 'Code', kind: 'string' }],
              },
            ],
            fieldGroups: [
              { id: 'core', label: 'Core', fields: ['id', 'amount'] },
            ],
          }),
          source: memorySource([]),
        },
        {
          definition: {
            id: 'dash-1',
            title: 'Exec Dash',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({
      engine,
      listDatasets: () =>
        Promise.resolve({
          datasets: [
            {
              id: 'orders',
              context: 'sales',
              dataset: 'orders',
              title: 'Orders',
              tags: ['finance'],
            },
            {
              id: 'users',
              context: 'iam',
              dataset: 'users',
              title: 'Users',
              tags: ['auth'],
            },
          ],
        }),
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const catalog = tools.find(t => t.name === 'catalog_discover')!;

    // Aborted
    expect(
      (
        (await catalog.execute(
          { scope: 'all' },
          callCtx(true),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');

    // Describe dashboard definition & missing definition
    const dashDesc = (await catalog.execute(
      { action: 'view_schema', definitionId: 'dash-1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashDesc.ok).toBe(true);

    const missingDef = (await catalog.execute(
      { action: 'view_schema', definitionId: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingDef.code).toBe('not_found');

    // Datasets filtered by keyword and tag
    const filteredDs = (await catalog.execute(
      { action: 'list', scope: 'datasets', keyword: 'finance', tag: 'finance' },
      callCtx(),
    )) as ToolJsonObject;
    expect((filteredDs.datasets as unknown[]).length).toBe(1);

    // Without catalogProvider -> unsupported for commands/routes/models
    expect(
      (
        (await catalog.execute(
          { action: 'command_schema', command: 'create' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await catalog.execute(
          { action: 'model_descriptor', context: 'sales', aggregate: 'orders' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await catalog.execute(
          { action: 'routes' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // With throwing catalogProvider
    const badProvider: WowCatalogProvider = {
      listCatalog: () => Promise.reject(new Error('network down')),
      describeCommand: () => Promise.reject(new Error('cmd down')),
      describeModel: () => Promise.reject(new Error('model down')),
      listRoutes: () => Promise.reject(new Error('routes down')),
    };
    const toolsWithBad = createViewEngineTools({
      registry,
      profile: 'readonly',
      catalogProvider: badProvider,
    });
    const badCat = toolsWithBad.find(t => t.name === 'catalog_discover')!;
    expect(
      (
        (await badCat.execute(
          { action: 'list', scope: 'commands' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('failed');
    expect(
      (
        (await badCat.execute(
          { action: 'command_schema', command: 'create' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('failed');
    expect(
      (
        (await badCat.execute(
          {
            action: 'model_descriptor',
            model: { kind: 'snapshot', context: 'sales', name: 'orders' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('failed');
    expect(
      (
        (await badCat.execute(
          { action: 'routes' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('failed');

    // No engine registered
    const emptyReg = createViewToolRegistry();
    const emptyTools = createViewEngineTools({
      registry: emptyReg,
      profile: 'readonly',
    });
    expect(
      (
        (await emptyTools
          .find(t => t.name === 'catalog_discover')!
          .execute(
            { action: 'view_schema', definitionId: 'orders' },
            callCtx(),
          )) as ToolJsonObject
      ).code,
    ).toBe('not_found');

    engine.dispose();
  });

  it('covers field_lookup_values across dashboard remote/candidates, forms, enum, and errors', async () => {
    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields.map(f =>
          f.name === 'status'
            ? {
                ...f,
                kind: 'enum' as const,
                options: [
                  { value: 'NEW', label: 'New' },
                  { value: 'PAID', label: 'Paid' },
                ],
              }
            : f,
        ),
        {
          name: 'customerId',
          label: 'Customer',
          kind: 'reference',
          remote: 'customers',
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'CN',
              status: 'NEW',
              amount: 10,
              customerId: 'c1',
            },
          ]),
        },
        {
          definition: {
            id: 'dash-l',
            title: 'Dash',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'customers') {
          return {
            search: () =>
              Promise.resolve({
                items: [{ value: 'c1', label: 'Acme' }],
                nextCursor: 'p2',
              }),
            resolve: ids =>
              Promise.resolve(
                ids.map(id => ({ value: id, label: `Name-${String(id)}` })),
              ),
          };
        }
        throw new Error(`Unknown option source: ${key}`);
      },
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const boardRt = await engine.open('system:dash-l:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const idFilter = boardRt.addFilter({ label: 'Customer', type: 'id' })!;
    const p1 = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Orders',
    })!;
    for (let i = 0; i < 20 && !boardRt.panelRuntime(p1); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }
    boardRt.bindPanel(idFilter, p1, 'customerId');
    const textFilter = boardRt.addFilter({ label: 'Warehouse', type: 'text' })!;
    boardRt.bindPanel(textFilter, p1, 'warehouse');
    const unboundFilter = boardRt.addFilter({
      label: 'Unbound',
      type: 'number',
    })!;

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-l',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-l',
      surfaceRole: 'embed',
      engine,
      runtime: boardRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const lookup = tools.find(t => t.name === 'field_lookup_values')!;

    // Aborted & missing field
    expect(
      (
        (await lookup.execute(
          { field: 'status' },
          callCtx(true),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(((await lookup.execute({}, callCtx())) as ToolJsonObject).code).toBe(
      'invalid_arguments',
    );

    // Static enum lookup & missing field on record
    const enumRes = (await lookup.execute(
      {
        targetId: 'rec-l',
        field: 'status',
        mode: 'remote_options',
        query: 'pa',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(enumRes.ok).toBe(true);
    expect((enumRes.items as unknown[]).length).toBe(1);
    const enumResolve = (await lookup.execute(
      { targetId: 'rec-l', field: 'status', mode: 'resolve_ids', ids: ['NEW'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(enumResolve.ok).toBe(true);
    expect(
      (
        (await lookup.execute(
          { targetId: 'rec-l', field: 'missing' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');

    // resolve_ids with empty ids
    expect(
      (
        (await lookup.execute(
          {
            targetId: 'rec-l',
            field: 'customerId',
            mode: 'resolve_ids',
            ids: [],
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // Dashboard filter: missing filter, remote optionSource, value_candidates, and unsupported
    expect(
      (
        (await lookup.execute(
          { targetId: 'dash-l', field: 'nope' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    const dashRemote = (await lookup.execute(
      { targetId: 'dash-l', field: idFilter, query: 'ac', cursor: '0' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRemote.ok).toBe(true);
    expect(dashRemote.mode).toBe('remote_options');
    const dashCand = (await lookup.execute(
      { targetId: 'dash-l', field: textFilter, query: '' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashCand.ok).toBe(true);
    expect(
      (
        (await lookup.execute(
          { targetId: 'dash-l', field: unboundFilter },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Form lookup: no open form, then open form without searchOptions, then with static options
    expect(
      (
        (await lookup.execute(
          { source: 'form', field: 'owner' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    const staticForm: FormToolHandle = {
      formId: 'f-static',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'f-static',
        sessionId: 's1',
        title: 'Static',
        mode: 'action',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'priority',
            label: 'Priority',
            type: 'enum',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
            options: [
              { value: 'HIGH', label: 'High' },
              { value: 'LOW', label: 'Low' },
            ],
          },
          {
            path: 'note',
            label: 'Note',
            type: 'string',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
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
    };
    registry.registerForm(staticForm);
    const formOpt = (await lookup.execute(
      { source: 'form', field: 'priority', query: 'hi' },
      callCtx(),
    )) as ToolJsonObject;
    expect(formOpt.ok).toBe(true);
    expect((formOpt.items as unknown[]).length).toBe(1);
    expect(
      (
        (await lookup.execute(
          { source: 'form', field: 'note' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await lookup.execute(
          { source: 'form', field: 'missing' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');

    engine.dispose();
  });

  it('covers view_inspect budget shrink steps, actionProvider, cursor paging, card/kanban, and dashboard panel errors', async () => {
    const def: DataViewDefinition = ordersDefinition({
      fields: [
        ...ordersDefinition().fields.map(f =>
          f.name === 'status'
            ? {
                ...f,
                kind: 'enum' as const,
                options: [
                  { value: 'NEW', label: 'New' },
                  { value: 'PAID', label: 'Paid' },
                ],
              }
            : f,
        ),
        { name: 'secretToken', label: 'Secret', kind: 'string' },
      ],
      record: {
        rowKey: 'id',
        paging: 'cursor',
        layouts: ['table', 'card', 'kanban'],
      },
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({
            table: {
              columns: [
                { field: 'id' },
                { field: 'warehouse' },
                { field: 'status' },
                { field: 'amount' },
                { field: 'secretToken' },
              ],
            },
          }),
        },
        {
          id: 'ana',
          title: 'Ana',
          config: analysisConfig({ layout: 'chart' }),
        },
      ],
    });
    const manyRows: RecordData[] = Array.from({ length: 20 }, (_, i) => ({
      id: `o-${i}`,
      warehouse: `WH-${i}-${'X'.repeat(40)}`,
      status: i % 2 === 0 ? 'NEW' : 'PAID',
      amount: (i + 1) * 10,
      secretToken: `tok-${i}`,
    }));
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource(manyRows) },
        {
          definition: {
            id: 'dash-i',
            title: 'Dash',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const anaRt = await engine.open('system:orders:ana');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');
    const boardRt = await engine.open('system:dash-i:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const mdPanel = boardRt.addPanel({
      kind: 'markdown',
      title: 'Notes',
      content: '# Hello',
    })!;

    const actionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [
        {
          id: 'exportAll',
          label: 'Export All',
          place: 'global',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
      listBulkActions: () => [
        {
          id: 'bulkApprove',
          label: 'Bulk Approve',
          place: 'bulk',
          tone: 'default',
          available: false,
          disabledReason: 'Select rows',
          asksFirst: false,
          hasForm: false,
        },
      ],
      listRowActions: (_row, key) => [
        {
          id: 'approve',
          label: 'Approve',
          place: 'row',
          tone: 'default',
          available: key === 'o-0',
          disabledReason: key === 'o-0' ? null : 'Locked',
          asksFirst: false,
          hasForm: true,
        },
      ],
    };

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-big',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
      actionProvider,
      detail: {
        openKey: 'o-0',
        status: 'success',
        record: { id: 'o-0', secretToken: 'tok-0', nested: { apiKey: 'k1' } },
        open: () => {},
        close: () => {},
      },
      pageContext: () => ({ path: '/orders', label: 'Orders Page' }),
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-big',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-i',
      surfaceRole: 'embed',
      engine,
      runtime: boardRt,
    });

    // Tight byte budget forces INSPECT_SHRINK_STEPS to run for both record and analysis!
    const tools = createViewEngineTools({
      registry,
      profile: 'readonly',
      maxOutputBytes: 1200,
    });
    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const query = tools.find(t => t.name === 'view_query')!;

    await query.execute({ targetId: 'rec-big', refresh: true }, callCtx());
    await query.execute({ targetId: 'ana-big', refresh: true }, callCtx());

    // Aborted
    expect(
      ((await inspect.execute({}, callCtx(true))) as ToolJsonObject).code,
    ).toBe('aborted');

    // Record shrunk under tight budget + actionProvider + detail redaction + cursor paging
    const recOut = (await inspect.execute(
      { targetId: 'rec-big', actionRowKeys: ['o-0', 'o-1'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(recOut.ok).toBe(true);
    expect(recOut.outputTruncated).toBe(true);

    // Analysis shrunk under tight budget
    const anaOut = (await inspect.execute(
      { targetId: 'ana-big' },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaOut.ok).toBe(true);
    expect(anaOut.outputTruncated).toBe(true);

    // Dashboard panelId errors: missing panelId & non-view (markdown) panel
    const normalTools = createViewEngineTools({
      registry,
      profile: 'readonly',
    });
    const normalInspect = normalTools.find(t => t.name === 'view_inspect')!;
    const badPanel = (await normalInspect.execute(
      { targetId: 'dash-i', panelId: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect((badPanel.panelDetail as ToolJsonObject).code).toBe('not_found');
    const mdDetail = (await normalInspect.execute(
      { targetId: 'dash-i', panelId: mdPanel },
      callCtx(),
    )) as ToolJsonObject;
    expect((mdDetail.panelDetail as ToolJsonObject).code).toBe('unsupported');

    // Kanban inspection
    await query.execute(
      {
        targetId: 'rec-big',
        record: { layout: 'kanban', kanban: { laneField: 'status' } },
      },
      callCtx(),
    );
    const kanbanOut = (await normalInspect.execute(
      { targetId: 'rec-big' },
      callCtx(),
    )) as ToolJsonObject;
    expect(kanbanOut.layout).toBe('kanban');
    expect((kanbanOut.query as ToolJsonObject).kanban).toBeDefined();

    // Declared actions at detail/bulk
    const declared = actions([
      { id: 'd1', label: 'D1', run: () => Promise.resolve() },
    ]);
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-decl',
      surfaceRole: 'modal',
      engine,
      runtime: recRt,
      declaredActions: declared,
    });
    const declOut = (await normalInspect.execute(
      { targetId: 'rec-decl', include: ['actions', 'views'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(declOut.ok).toBe(true);

    engine.dispose();
  });
});
