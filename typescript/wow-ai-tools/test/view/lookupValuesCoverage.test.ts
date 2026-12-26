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
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  text,
} from '@ahoo-wang/wow-view-engine';
import type { OptionSource } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createFieldLookupValuesTool } from '../../src/view/lookupValues.js';
import type { FormToolHandle } from '../../src/view/types.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function makeOrdersWithRefs() {
  return ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      {
        name: 'customerId',
        label: 'Customer',
        kind: 'reference',
        remote: 'customers',
      },
      {
        name: 'searchOnlyRef',
        label: 'Search Only',
        kind: 'reference',
        remote: 'search-only',
      },
      {
        name: 'unwiredRef',
        label: 'Unwired Ref',
        kind: 'reference',
        remote: 'unwired',
      },
      {
        name: 'regionCode',
        label: 'Region',
        kind: 'enum',
        options: [
          { value: 'EAST', label: text('region.east') },
          { value: 'WEST', label: 'Western Hub' },
          { value: 'NORTH', label: 'Northern Hub' },
        ],
      },
    ],
  });
}

function makeFormHandle(
  fields: ReturnType<FormToolHandle['snapshot']>['fields'],
  searchOptions?: FormToolHandle['searchOptions'],
): FormToolHandle {
  return {
    formId: 'order-form',
    isOpen: () => true,
    snapshot: () => ({
      formId: 'order-form',
      sessionId: 'sess-1',
      title: 'Order Form',
      mode: 'action',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: false,
      dirtyFields: [],
      valid: true,
      submitBlockedReason: null,
      fields,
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
    ...(searchOptions ? { searchOptions } : {}),
  };
}

describe('field_lookup_values coverage', () => {
  it('routes auto source to an open form when the form owns the field and falls back to surface otherwise', async () => {
    const def = makeOrdersWithRefs();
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
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders-main',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const searchOptions = vi.fn(
      (
        _field: string,
        query: string,
        opts: { cursor?: string; limit: number; signal: AbortSignal },
      ) =>
        Promise.resolve({
          items: [
            { value: 'u1', label: `User ${query} ${opts.cursor ?? ''}`.trim() },
            { value: 'u2', label: 'Second User' },
            { value: 'u3', label: 'Third User' },
          ],
          nextCursor: 'next-2',
        }),
    );

    registry.registerForm(
      makeFormHandle(
        [
          {
            path: 'assigneeId',
            label: 'Assignee',
            type: 'enum',
            searchable: true,
            required: false,
            visible: true,
            disabled: false,
            readOnly: false,
          },
        ],
        searchOptions,
      ),
    );

    const lookup = createFieldLookupValuesTool({ registry });

    // Auto source resolves to open form when field exists on form, passing cursor and floored limit.
    // Because searchOptions returned 3 items for limit 2, nextCursor is omitted and complete is false.
    const autoForm = (await lookup.execute(
      { field: 'assigneeId', query: 'alice', cursor: 'cur-1', limit: 2.9 },
      callCtx(),
    )) as ToolJsonObject;
    expect(autoForm.ok).toBe(true);
    expect(autoForm.source).toBe('form');
    expect(autoForm.mode).toBe('remote_options');
    expect(autoForm.complete).toBe(false);
    expect('nextCursor' in autoForm).toBe(false);
    expect((autoForm.items as unknown[]).length).toBe(2);
    expect(
      (autoForm.warnings as string[]).some(w => w.includes('nextCursor')),
    ).toBe(true);
    expect(searchOptions).toHaveBeenCalledWith(
      'assigneeId',
      'alice',
      expect.objectContaining({ cursor: 'cur-1', limit: 2 }),
    );

    // When the form page fits within limit, nextCursor is preserved
    const autoFormFits = (await lookup.execute(
      { field: 'assigneeId', query: 'alice', cursor: 'cur-1', limit: 3 },
      callCtx(),
    )) as ToolJsonObject;
    expect(autoFormFits.ok).toBe(true);
    expect(autoFormFits.nextCursor).toBe('next-2');
    expect((autoFormFits.items as unknown[]).length).toBe(3);

    // Explicit formId that does not exist returns named form not_found error
    const missingForm = (await lookup.execute(
      { source: 'form', formId: 'ghost-form', field: 'assigneeId' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingForm.ok).toBe(false);
    expect(missingForm.code).toBe('not_found');
    expect(missingForm.message).toContain('ghost-form');

    // Auto source with a field NOT on the open form falls through to active surface
    const fallthrough = (await lookup.execute(
      { field: 'regionCode', mode: 'auto' },
      callCtx(),
    )) as ToolJsonObject;
    expect(fallthrough.ok).toBe(true);
    expect(fallthrough.source).toBe('surface');
    expect(fallthrough.mode).toBe('static_options');
  });

  it('handles surface resolution errors (not_found and ambiguous)', async () => {
    const registry = createViewToolRegistry();
    const lookup = createFieldLookupValuesTool({ registry });

    // No surfaces registered -> not_found
    const noSurface = (await lookup.execute(
      { field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noSurface.ok).toBe(false);
    expect(noSurface.code).toBe('not_found');
    expect(noSurface.message).toBe(
      'No active view surface is currently registered.',
    );
    expect(typeof noSurface.hint).toBe('string');

    // Two surfaces of equal priority -> ambiguous
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt1 = await engine.open('system:orders:all');
    const rt2 = await engine.open('system:orders:all');
    if (rt1.kind !== 'record' || rt2.kind !== 'record') {
      throw new Error('expected record');
    }
    registry.registerSurface({
      kind: 'record',
      targetId: 'wb-1',
      surfaceRole: 'workbench',
      engine,
      runtime: rt1,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'wb-2',
      surfaceRole: 'workbench',
      engine,
      runtime: rt2,
    });

    const ambiguous = (await lookup.execute(
      { field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(ambiguous.ok).toBe(false);
    expect(ambiguous.code).toBe('ambiguous');
    expect(ambiguous.message).toContain('targetId');
  });

  it('covers resolve_ids with non-remote, partial remote + label cache, and search-only remote option sources', async () => {
    const def = makeOrdersWithRefs();
    const customerSource: OptionSource = {
      search: ({ query, cursor }) =>
        Promise.resolve({
          items: [
            {
              value: 'c1',
              label: `Acme ${query} ${cursor ?? ''}`.trim(),
              // Untyped runtime extras must not be forwarded by remote_options (#10472)
              ...({ group: 'VIP', disabled: false } as Record<string, unknown>),
            },
          ],
          nextCursor: cursor ? null : 'page-2',
        }),
      resolve: ids =>
        Promise.resolve(
          ids
            .filter(id => id === 'c1')
            .map(id => ({ value: id, label: 'Acme Corp' })),
        ),
    };
    const searchOnlySource = {
      search: () =>
        Promise.resolve({
          items: [{ value: 's1', label: 'Search Item 1' }],
          nextCursor: null,
        }),
    } as unknown as OptionSource;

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
              searchOnlyRef: 's1',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'customers') return customerSource;
        if (key === 'search-only') return searchOnlySource;
        return undefined as unknown as OptionSource;
      },
      text: key => (key === 'region.east' ? 'Eastern Region' : undefined),
    });

    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');

    // Mock runtime.optionSource returning null so engine.optionSource fallback is exercised
    const runtimeOptionSpy = vi.spyOn(rt, 'optionSource').mockReturnValue(null);

    // Mock runtime.labels.label to simulate resolved cached labels and unresolved ids
    vi.spyOn(rt.labels, 'label').mockImplementation((remote, id) => {
      if (remote === 'customers' && id === 'c-cached') {
        return {
          status: 'resolved',
          option: { value: 'c-cached', label: 'Cached Customer' },
        };
      }
      if (remote === 'search-only' && id === 's-cached') {
        return {
          status: 'resolved',
          option: { value: 's-cached', label: 'Cached Search Label' },
        };
      }
      return { status: 'unresolved' };
    });

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders-ref',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    const lookup = createFieldLookupValuesTool({ registry });

    // 1. Non-remote field resolve_ids: hits option match, numeric id fallback, and ignores non-string/number items
    const nonRemote = (await lookup.execute(
      {
        field: 'regionCode',
        mode: 'resolve_ids',
        ids: ['EAST', 999, null as unknown as string],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(nonRemote.ok).toBe(true);
    expect(nonRemote.items).toEqual([
      { id: 'EAST', label: 'Eastern Region' },
      { id: 999, label: '999' },
    ]);

    // 2. Remote field with resolve(): covers labelMap hit, runtime.labels cache fallback, and String(id) fallback
    const remoteResolved = (await lookup.execute(
      {
        field: 'customerId',
        mode: 'resolve_ids',
        ids: ['c1', 'c-cached', 'c-unknown'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(remoteResolved.ok).toBe(true);
    expect(remoteResolved.items).toEqual([
      { id: 'c1', label: 'Acme Corp' },
      { id: 'c-cached', label: 'Cached Customer' },
      { id: 'c-unknown', label: 'c-unknown' },
    ]);
    expect(runtimeOptionSpy).toHaveBeenCalledWith('customers');

    // 3. Remote field WITHOUT optionSource.resolve: uses runtime.labels cache or String(id)
    const searchOnlyResolved = (await lookup.execute(
      {
        field: 'searchOnlyRef',
        mode: 'resolve_ids',
        ids: ['s-cached', 's-miss'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(searchOnlyResolved.ok).toBe(true);
    expect(searchOnlyResolved.items).toEqual([
      { id: 's-cached', label: 'Cached Search Label' },
      { id: 's-miss', label: 's-miss' },
    ]);

    // 4. remote_options with cursor and engine.optionSource fallback
    const pagedRemote = (await lookup.execute(
      {
        field: 'customerId',
        mode: 'remote_options',
        query: 'ac',
        cursor: 'c-next',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(pagedRemote.ok).toBe(true);
    expect(pagedRemote.mode).toBe('remote_options');
    expect(pagedRemote.nextCursor).toBeNull();
    expect(pagedRemote.items).toEqual([
      { value: 'c1', label: 'Acme ac c-next' },
    ]);

    // 5. remote_options on non-remote field WITHOUT options -> unsupported
    const noRemoteNoOpts = (await lookup.execute(
      { field: 'amount', mode: 'remote_options' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noRemoteNoOpts.ok).toBe(false);
    expect(noRemoteNoOpts.code).toBe('unsupported');
    expect(noRemoteNoOpts.message).toContain('remote optionSource');

    // 6. remote_options on remote field with NO OptionSource wired -> unsupported
    const unwired = (await lookup.execute(
      { field: 'unwiredRef', mode: 'remote_options' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unwired.ok).toBe(false);
    expect(unwired.code).toBe('unsupported');
    expect(unwired.message).toContain('No OptionSource is wired');
  });

  it('covers value_candidates fallback to static_options (empty, label match, value match) and unsupported field', async () => {
    const def = makeOrdersWithRefs();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
      text: key => (key === 'region.east' ? 'Eastern Region' : undefined),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders-static',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    const lookup = createFieldLookupValuesTool({ registry });

    // Empty query lists static options up to limit: cut at 2 of 3 -> complete: false, no nextCursor, warning
    const allStatic = (await lookup.execute(
      { field: 'regionCode', mode: 'value_candidates', limit: 2 },
      callCtx(),
    )) as ToolJsonObject;
    expect(allStatic.ok).toBe(true);
    expect(allStatic.mode).toBe('static_options');
    expect(allStatic.complete).toBe(false);
    expect('nextCursor' in allStatic).toBe(false);
    expect(
      (allStatic.warnings as string[]).some(w => w.includes('complete: false')),
    ).toBe(true);
    expect(allStatic.items).toEqual([
      { value: 'EAST', label: 'Eastern Region' },
      { value: 'WEST', label: 'Western Hub' },
    ]);

    // Query matching resolved label
    const byLabel = (await lookup.execute(
      { field: 'regionCode', mode: 'value_candidates', query: 'eastern' },
      callCtx(),
    )) as ToolJsonObject;
    expect(byLabel.items).toEqual([{ value: 'EAST', label: 'Eastern Region' }]);

    // Query matching option value when label differs
    const byValue = (await lookup.execute(
      { field: 'regionCode', mode: 'value_candidates', query: 'north' },
      callCtx(),
    )) as ToolJsonObject;
    expect(byValue.items).toEqual([{ value: 'NORTH', label: 'Northern Hub' }]);

    // Query matching only value (label doesn't contain 'west' if we test 'east' vs value)
    // Add exact value-only match via status enum where value is 'PAID' and label is 'Paid'
    const noMatch = (await lookup.execute(
      { field: 'regionCode', mode: 'value_candidates', query: 'zzzz' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noMatch.items).toEqual([]);

    // Field with neither valueCandidates nor static options (number field) -> unsupported
    const unsupported = (await lookup.execute(
      { field: 'amount', mode: 'value_candidates' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unsupported.ok).toBe(false);
    expect(unsupported.code).toBe('unsupported');
    expect(unsupported.message).toContain(
      'does not support value candidates or static options',
    );
  });

  it('resolves dashboard panelId to the panel data runtime and reports missing panels', async () => {
    const def = makeOrdersWithRefs();
    const baseDash = emptyDashboardConfig();
    const dashConfig = {
      ...baseDash,
      panels: [
        {
          id: 'p-orders',
          kind: 'view' as const,
          instanceId: 'system:orders:all',
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 6 },
        },
      ],
    };

    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
          ]),
        },
        {
          definition: {
            id: 'sales-board',
            title: 'Sales Board',
            kind: 'dashboard',
            views: [{ id: 'main', title: 'Main', config: dashConfig }],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const dashRt = await engine.open('system:sales-board:main');
    if (dashRt.kind !== 'dashboard') throw new Error('expected dashboard');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-1',
      surfaceRole: 'workbench',
      engine,
      runtime: dashRt,
    });
    const lookup = createFieldLookupValuesTool({ registry });

    // Missing panelId -> not_found
    const missingPanel = (await lookup.execute(
      { targetId: 'dash-1', panelId: 'p-missing', field: 'regionCode' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingPanel.ok).toBe(false);
    expect(missingPanel.code).toBe('not_found');
    expect(missingPanel.message).toContain('p-missing');

    // Active data panel -> runs lookupFromDataRuntime against the panel's runtime
    const panelLookup = (await lookup.execute(
      { targetId: 'dash-1', panelId: 'p-orders', field: 'regionCode' },
      callCtx(),
    )) as ToolJsonObject;
    expect(panelLookup.ok).toBe(true);
    expect(panelLookup.source).toBe('surface');
    expect(panelLookup.mode).toBe('static_options');
    expect(panelLookup.nextCursor).toBeNull();
    expect((panelLookup.items as unknown[]).length).toBe(3);
  });

  it('marks complete: false whenever a declared list, data candidates, dashboard filter, or form list is cut, and returns an error when form options are loading or failed (#10460)', async () => {
    const manyOptions = Array.from({ length: 25 }, (_, i) => ({
      value: `OPT_${i + 1}`,
      label: `Option ${i + 1}`,
    }));
    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'tag', label: 'Tag', kind: 'enum', options: manyOptions },
      ],
    });
    const rows = Array.from({ length: 10 }, (_, i) => ({
      id: `${i + 1}`,
      warehouse: `WH-${i + 1}`,
      status: 'PAID',
      amount: 100,
    }));
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource(rows) },
        {
          definition: {
            id: 'board',
            title: 'Board',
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
    const dashRt = await engine.open('system:board:main');
    if (recRt.kind !== 'record' || dashRt.kind !== 'dashboard') {
      throw new Error('expected runtimes');
    }
    dashRt.setBuilding(true);
    const panelId = dashRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Orders Panel',
    })!;
    for (let i = 0; i < 20 && !dashRt.panelRuntime(panelId); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }
    const boardTagFilter = dashRt.addFilter({
      label: 'Board Tag',
      type: 'text',
    })!;
    dashRt.bindPanel(boardTagFilter, panelId, 'tag');
    const boardWhFilter = dashRt.addFilter({
      label: 'Warehouse',
      type: 'text',
    })!;
    dashRt.bindPanel(boardWhFilter, panelId, 'warehouse');
    dashRt.setBuilding(false);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board-1',
      surfaceRole: 'embed',
      engine,
      runtime: dashRt,
    });

    // 1) Declared list > default 20 options -> complete: false, no nextCursor, warning
    const lookup = createFieldLookupValuesTool({ registry });
    const cutDeclared = (await lookup.execute(
      { targetId: 'rec-1', field: 'tag' },
      callCtx(),
    )) as ToolJsonObject;
    expect(cutDeclared.ok).toBe(true);
    expect(cutDeclared.complete).toBe(false);
    expect('nextCursor' in cutDeclared).toBe(false);
    expect((cutDeclared.items as unknown[]).length).toBe(20);
    expect((cutDeclared.warnings as string[]).length).toBeGreaterThan(0);

    // 2) Data value_candidates cut at caller limit -> complete: false even when source returned complete: true
    const cutCandidates = (await lookup.execute(
      {
        targetId: 'rec-1',
        field: 'warehouse',
        mode: 'value_candidates',
        limit: 3,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(cutCandidates.ok).toBe(true);
    expect(cutCandidates.mode).toBe('value_candidates');
    expect(cutCandidates.complete).toBe(false);
    expect((cutCandidates.values as unknown[]).length).toBe(3);
    expect((cutCandidates.warnings as string[]).length).toBeGreaterThan(0);

    // 3) Dashboard filter (declared list > 20 and value_candidates > limit)
    const cutBoardStatic = (await lookup.execute(
      {
        targetId: 'board-1',
        source: 'dashboard_filter',
        field: boardTagFilter,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(cutBoardStatic.ok).toBe(true);
    expect(cutBoardStatic.complete).toBe(false);
    expect('nextCursor' in cutBoardStatic).toBe(false);

    const cutBoardCandidates = (await lookup.execute(
      {
        targetId: 'board-1',
        source: 'dashboard_filter',
        field: boardWhFilter,
        mode: 'value_candidates',
        limit: 3,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(cutBoardCandidates.ok).toBe(true);
    expect(cutBoardCandidates.complete).toBe(false);
    expect((cutBoardCandidates.values as unknown[]).length).toBe(3);

    // 4) Form static options > limit -> complete: false, no nextCursor
    registry.registerForm(
      makeFormHandle(
        [
          {
            path: 'reason',
            label: 'Reason',
            type: 'enum',
            required: false,
            visible: true,
            disabled: false,
            readOnly: false,
            options: manyOptions,
          },
          {
            path: 'loadingOpt',
            label: 'Loading',
            type: 'enum',
            searchable: true,
            required: false,
            visible: true,
            disabled: true,
            readOnly: false,
          },
          {
            path: 'failedOpt',
            label: 'Failed',
            type: 'enum',
            searchable: true,
            required: false,
            visible: true,
            disabled: false,
            readOnly: false,
          },
        ],
        async field => {
          if (field === 'loadingOpt') {
            throw new Error('Options for "loadingOpt" are still loading.');
          }
          if (field === 'failedOpt') {
            throw new Error('Upstream directory unreachable');
          }
          return { items: [], nextCursor: null };
        },
      ),
    );

    const cutFormStatic = (await lookup.execute(
      { source: 'form', formId: 'order-form', field: 'reason', limit: 5 },
      callCtx(),
    )) as ToolJsonObject;
    expect(cutFormStatic.ok).toBe(true);
    expect(cutFormStatic.complete).toBe(false);
    expect('nextCursor' in cutFormStatic).toBe(false);
    expect((cutFormStatic.items as unknown[]).length).toBe(5);

    // 5) Form dynamic options in loading and error states return structured errors with their reason
    const loadingRes = (await lookup.execute(
      { source: 'form', formId: 'order-form', field: 'loadingOpt' },
      callCtx(),
    )) as ToolJsonObject;
    expect(loadingRes.ok).toBe(false);
    expect(loadingRes.code).toBe('failed');
    expect(loadingRes.message).toContain('still loading');

    const errorRes = (await lookup.execute(
      { source: 'form', formId: 'order-form', field: 'failedOpt' },
      callCtx(),
    )) as ToolJsonObject;
    expect(errorRes.ok).toBe(false);
    expect(errorRes.code).toBe('failed');
    expect(errorRes.message).toContain('Upstream directory unreachable');

    // resolve_ids also surfaces the loading/error reason instead of silently echoing raw IDs
    const resolveLoading = (await lookup.execute(
      {
        source: 'form',
        formId: 'order-form',
        field: 'loadingOpt',
        mode: 'resolve_ids',
        ids: ['u1'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolveLoading.ok).toBe(false);
    expect(resolveLoading.code).toBe('failed');
    expect(resolveLoading.message).toContain('still loading');

    // 6) Byte-budget truncation also flips complete to false, omits nextCursor, and warns
    const tightLookup = createFieldLookupValuesTool({
      registry,
      maxOutputBytes: 512,
    });
    const budgetCut = (await tightLookup.execute(
      {
        source: 'form',
        formId: 'order-form',
        field: 'reason',
        limit: 20,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(budgetCut.ok).toBe(true);
    expect(budgetCut.outputTruncated).toBe(true);
    expect(budgetCut.complete).toBe(false);
    expect('nextCursor' in budgetCut).toBe(false);
    expect((budgetCut.warnings as string[]).join(' ')).toMatch(/byte budget/i);

    // 7) Byte-budget truncation on remote_options from a view field also marks complete: false and drops nextCursor
    const remoteSource: OptionSource = {
      search: async () => ({
        items: Array.from({ length: 15 }, (_, i) => ({
          value: `cust-${i}`,
          label: `Customer ${i} ${'L'.repeat(40)}`,
        })),
        nextCursor: 'remote-p2',
      }),
      resolve: async () => [],
    };
    const remoteEngine = new ViewEngine({
      resources: [
        {
          definition: makeOrdersWithRefs(),
          source: memorySource([]),
        },
      ],
      optionSource: key =>
        key === 'customers'
          ? remoteSource
          : (undefined as unknown as OptionSource),
      store: new MemoryViewStore(),
    });
    const remoteReg = createViewToolRegistry();
    remoteReg.setHostContext({ engine: remoteEngine });
    const tightRemoteLookup = createFieldLookupValuesTool({
      registry: remoteReg,
      maxOutputBytes: 512,
    });
    const remoteBudgetCut = (await tightRemoteLookup.execute(
      {
        source: 'definition',
        definitionId: 'orders',
        field: 'customerId',
        mode: 'remote_options',
        limit: 15,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(remoteBudgetCut.ok).toBe(true);
    expect(remoteBudgetCut.outputTruncated).toBe(true);
    expect(remoteBudgetCut.complete).toBe(false);
    expect('nextCursor' in remoteBudgetCut).toBe(false);
    expect((remoteBudgetCut.warnings as string[]).join(' ')).toMatch(
      /byte budget/i,
    );
    remoteEngine.dispose();

    // 8) Class-based FormToolHandle reading `this` in searchOptions preserves receiver on search and resolve_ids
    class DirectoryFormHandle implements FormToolHandle {
      readonly formId = 'class-form';
      private readonly directory = [
        { value: 'u1', label: 'Alice Director' },
        { value: 'u2', label: 'Bob Manager' },
      ];
      isOpen() {
        return true;
      }
      snapshot() {
        return {
          formId: this.formId,
          sessionId: 'sess-class',
          title: 'Class Form',
          mode: 'action' as const,
          risk: 'confirm' as const,
          readOnly: false,
          submitting: false,
          dirty: false,
          dirtyFields: [],
          valid: true,
          submitBlockedReason: null,
          fields: [
            {
              path: 'assignee',
              label: 'Assignee',
              type: 'enum' as const,
              searchable: true,
              required: false,
              visible: true,
              disabled: false,
              readOnly: false,
            },
          ],
          values: {},
          fieldErrors: {},
          formErrors: [],
        };
      }
      validate() {
        return Promise.resolve([]);
      }
      prefill() {
        return {
          applied: [],
          skipped: [],
          rejected: [],
          valid: true,
          dirtyFields: [],
          fieldErrors: {},
          formErrors: [],
        };
      }
      submit() {
        return Promise.resolve({ ok: true as const });
      }
      async searchOptions(_field: string, q: string) {
        const needle = q.trim().toLowerCase();
        return {
          items: this.directory.filter(
            item =>
              needle === '' ||
              item.value.toLowerCase().includes(needle) ||
              item.label.toLowerCase().includes(needle),
          ),
          nextCursor: null,
        };
      }
    }
    registry.registerForm(new DirectoryFormHandle());
    const classSearch = (await lookup.execute(
      { source: 'form', formId: 'class-form', field: 'assignee', query: 'ali' },
      callCtx(),
    )) as ToolJsonObject;
    expect(classSearch.ok).toBe(true);
    expect(classSearch.items).toEqual([
      { value: 'u1', label: 'Alice Director' },
    ]);
    const classResolve = (await lookup.execute(
      {
        source: 'form',
        formId: 'class-form',
        field: 'assignee',
        mode: 'resolve_ids',
        ids: ['u2'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(classResolve.ok).toBe(true);
    expect(classResolve.items).toEqual([{ id: 'u2', label: 'Bob Manager' }]);

    engine.dispose();
  });
});
