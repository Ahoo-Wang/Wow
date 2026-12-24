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
  type DataViewConfig,
} from '@ahoo-wang/wow-view-engine';
import type {
  OptionSource,
  RecordViewRuntime,
  ViewRuntimeState,
  ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { createViewToolRegistry } from '../../src/view/index.js';
import { lookupFromDashboardFilter } from '../../src/view/lookupDashboard.js';
import { createFieldLookupValuesTool } from '../../src/view/lookupValues.js';
import type {
  FormSnapshot,
  FormSubmitResult,
  FormToolHandle,
} from '../../src/view/types.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function makeFormHandle(
  overrides: Partial<FormSnapshot> = {},
  extra: Partial<FormToolHandle> = {},
): FormToolHandle {
  const snap: FormSnapshot = {
    formId: 'order-form',
    sessionId: 'sess-1',
    title: 'Order Form',
    commandName: 'sales.CreateOrder',
    aggregateId: 'ord-1',
    mode: 'create',
    risk: 'confirm',
    readOnly: false,
    submitting: false,
    dirty: false,
    dirtyFields: [],
    valid: true,
    submitBlockedReason: null,
    fields: [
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
    values: { note: 'hello' },
    fieldErrors: {},
    formErrors: [],
    ...overrides,
  };
  return {
    formId: snap.formId,
    isOpen: () => true,
    snapshot: () => snap,
    validate: vi.fn(async () => []),
    prefill: vi.fn(() => ({
      applied: [],
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: [],
      fieldErrors: {},
      formErrors: [],
    })),
    submit: vi.fn(async (): Promise<FormSubmitResult> => ({
      ok: true,
      commandId: 'cmd-1',
      aggregateId: 'ord-1',
      message: 'Created',
      data: { id: 'ord-1' },
    })),
    ...extra,
  };
}

describe('#9661: waitForRuntimeQueryOutcome error recovery', () => {
  it('ignores stale error notification before execute() starts and resolves with the recovered result', async () => {
    const listeners = new Set<() => void>();
    const notify = () => listeners.forEach(fn => fn());
    let snap = {
      query: { status: 'error' as const, requestId: 1, error: 'transient' },
      result: null as { rows: number } | null,
    };
    const fakeRuntime = {
      getSnapshot: () => snap as unknown as ViewRuntimeState<DataViewConfig>,
      subscribe: (listener: () => void) => {
        listeners.add(listener);
        return () => listeners.delete(listener);
      },
    };

    const settled = waitForRuntimeQueryOutcome(
      fakeRuntime,
      () => {
        // Mimics ViewRuntime.apply(): synchronous setState({ applied: next }) while status is still stale 'error'
        snap = { ...snap };
        notify();
        // Then execute() increments requestId and transitions to 'loading'
        snap = {
          query: { status: 'loading' as never, requestId: 2, error: '' },
          result: null,
        };
        notify();
        queueMicrotask(() => {
          snap = {
            query: { status: 'success' as never, requestId: 2, error: '' },
            result: { rows: 3 },
          };
          notify();
        });
      },
      { signal: new AbortController().signal },
    );

    const finalSnap = (await settled).state as unknown as typeof snap;
    expect(finalSnap.query.status).toBe('success');
    expect(finalSnap.query.requestId).toBe(2);
    expect(finalSnap.result).toEqual({ rows: 3 });
  });

  it('resolves when recovery produces a new error and guards quiet mode against stale errors', async () => {
    const listeners = new Set<() => void>();
    const notify = () => listeners.forEach(fn => fn());
    let snap = {
      query: { status: 'error', requestId: 10 },
      result: null as { v: number } | null,
    };
    const fakeRuntime = {
      getSnapshot: () => snap as unknown as ViewRuntimeState<DataViewConfig>,
      subscribe: (listener: () => void) => {
        listeners.add(listener);
        return () => listeners.delete(listener);
      },
    };

    // Quiet mode ignores stale error (same requestId, no sawLoading) and resolves on new error (requestId=11)
    const quietWait = waitForRuntimeQueryOutcome(
      fakeRuntime,
      () => {
        snap = { query: { status: 'error', requestId: 10 }, result: null };
        notify();
        queueMicrotask(() => {
          snap = { query: { status: 'error', requestId: 11 }, result: null };
          notify();
        });
      },
      { signal: new AbortController().signal, quiet: true },
    );
    const quietFinal = (await quietWait).state as unknown as typeof snap;
    expect(quietFinal.query.status).toBe('error');
    expect(quietFinal.query.requestId).toBe(11);

    // Synchronous new error during quiet trigger (no listener fire) settles via immediatelyAfter check
    snap = { query: { status: 'error', requestId: 20 }, result: null };
    const quietSyncNewErr = (
      await waitForRuntimeQueryOutcome(
        fakeRuntime,
        () => {
          snap = { query: { status: 'error', requestId: 21 }, result: null };
        },
        { signal: new AbortController().signal, quiet: true },
      )
    ).state;
    expect(quietSyncNewErr.query.requestId).toBe(21);
  });

  it('recovers end-to-end on a real RecordViewRuntime after a transient source error', async () => {
    const baseSource = memorySource([
      { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
      { id: '2', warehouse: 'US', status: 'NEW', amount: 200 },
    ]);
    let shouldFail = true;
    const flakySource: ViewSource = {
      ...baseSource,
      paged: (query, opts) => {
        if (shouldFail) {
          return Promise.reject(new Error('transient backend error'));
        }
        return baseSource.paged(query, opts);
      },
    };

    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source: flakySource }],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;

    // First query fails -> query.status === 'error'
    const failedSnap = (
      await waitForRuntimeQueryOutcome(rt, () => rt.apply(), {
        signal: new AbortController().signal,
      })
    ).state;
    expect(failedSnap.query.status).toBe('error');

    // Second query succeeds -> waitForRuntimeQueryOutcome must NOT settle early on the stale error
    shouldFail = false;
    const recoveredSnap = (
      await waitForRuntimeQueryOutcome(rt, () => rt.apply(), {
        signal: new AbortController().signal,
      })
    ).state;
    expect(recoveredSnap.query.status).toBe('success');
    expect(recoveredSnap.result?.data.kind).toBe('record');
    if (recoveredSnap.result?.data.kind === 'record') {
      expect(recoveredSnap.result.data.view.rows.length).toBe(2);
    }

    engine.dispose();
  });
});

describe('#9661/#9663/#9664: field_lookup_values error handling, security, routing, resolve_ids, and pagination', () => {
  it('catches ViewCommandError when engine has no optionSource wired (remote_options -> unsupported, resolve_ids -> labels fallback)', async () => {
    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'vendorId',
          label: 'Vendor',
          kind: 'reference',
          remote: 'vendors',
        },
      ],
    });
    // Deliberately omit optionSource on ViewEngine so engine.optionSource() throws ViewCommandError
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
              vendorId: 'v1',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    vi.spyOn(rt.labels, 'label').mockImplementation((remote, id) =>
      remote === 'vendors' && id === 'v1'
        ? {
            status: 'resolved',
            option: { value: 'v1', label: 'Cached Vendor' },
          }
        : { status: 'unresolved' },
    );

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders-no-opt',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    const lookup = createFieldLookupValuesTool({ registry });

    const remoteRes = (await lookup.execute(
      { field: 'vendorId', mode: 'remote_options', query: 'ven' },
      callCtx(),
    )) as ToolJsonObject;
    expect(remoteRes.ok).toBe(false);
    expect(remoteRes.code).toBe('unsupported');
    expect(String(remoteRes.message)).toContain('vendors');

    const resolveRes = (await lookup.execute(
      { field: 'vendorId', mode: 'resolve_ids', ids: ['v1', 'v2'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolveRes.ok).toBe(true);
    expect(resolveRes.items).toEqual([
      { id: 'v1', label: 'Cached Vendor' },
      { id: 'v2', label: 'v2' },
    ]);

    engine.dispose();
  });

  it('rejects sensitive fields with forbidden across surface, dashboard_filter, and form lookups', async () => {
    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'phone',
          label: 'Phone',
          kind: 'string',
          sensitivity: { level: 'pii', comparable: false },
        },
        {
          name: 'apiKey',
          label: 'API Key',
          kind: 'string',
        },
      ],
    });
    const dashDef = {
      id: 'sec-board',
      title: 'Security Board',
      kind: 'dashboard' as const,
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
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
              phone: '13800001111',
              apiKey: 'sk-secret',
            },
          ]),
        },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const dashRt = await engine.open('system:sec-board:main');
    if (dashRt.kind !== 'dashboard') throw new Error('expected dashboard');

    dashRt.setBuilding(true);
    const tokenFilter = dashRt.addFilter({
      label: 'Access Token',
      type: 'text',
    })!;
    const origDashFields = dashRt.fields;
    vi.spyOn(dashRt, 'fields', 'get').mockReturnValue(
      origDashFields.map(f =>
        f.name === tokenFilter
          ? { ...f, sensitivity: { level: 'secret', comparable: false } }
          : f,
      ),
    );

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-sec',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-sec',
      surfaceRole: 'workbench',
      engine,
      runtime: dashRt,
    });
    registry.registerForm(
      makeFormHandle({
        formId: 'sec-form',
        sensitivePaths: ['customSecret'],
        fields: [
          {
            path: 'password',
            label: 'Password',
            type: 'secret',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
            options: [{ value: 'p1', label: 'P1' }],
          },
          {
            path: 'customSecret',
            label: 'Custom Secret',
            type: 'string',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
            options: [{ value: 's1', label: 'S1' }],
          },
        ],
      }),
    );

    const lookup = createFieldLookupValuesTool({ registry });

    // Surface sensitive fields (sensitivity metadata & heuristic name)
    for (const field of ['phone', 'apiKey']) {
      for (const mode of [
        'value_candidates',
        'remote_options',
        'resolve_ids',
      ]) {
        const res = (await lookup.execute(
          {
            targetId: 'rec-sec',
            field,
            mode,
            ...(mode === 'resolve_ids' ? { ids: ['x'] } : {}),
          },
          callCtx(),
        )) as ToolJsonObject;
        expect(res.ok).toBe(false);
        expect(res.code).toBe('forbidden');
      }
    }

    // Dashboard filter sensitive field
    const dashBlocked = (await lookup.execute(
      { source: 'dashboard_filter', targetId: 'dash-sec', field: tokenFilter },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashBlocked.ok).toBe(false);
    expect(dashBlocked.code).toBe('forbidden');

    // Form sensitive fields (isSensitiveFormField & form sensitivePaths)
    for (const field of ['password', 'customSecret']) {
      const formBlocked = (await lookup.execute(
        { source: 'form', formId: 'sec-form', field },
        callCtx(),
      )) as ToolJsonObject;
      expect(formBlocked.ok).toBe(false);
      expect(formBlocked.code).toBe('forbidden');
    }

    engine.dispose();
  });

  it('restricts dashboard_filter to dashboard surfaces and supports resolve_ids & modes on dashboard_filter and form', async () => {
    const pagedCustomers: OptionSource = {
      search: vi.fn(({ cursor }) => {
        if (cursor === 'srv-page-2') {
          return Promise.resolve({
            items: [
              { value: 'c5', label: 'Customer 5' },
              { value: 'c6', label: 'Customer 6' },
            ],
            nextCursor: null,
          });
        }
        return Promise.resolve({
          items: [
            { value: 'c1', label: 'Customer 1', group: 'G1', disabled: false },
            { value: 'c2', label: 'Customer 2' },
            { value: 'c3', label: 'Customer 3' },
            { value: 'c4', label: 'Customer 4' },
          ],
          nextCursor: 'srv-page-2',
        });
      }),
      resolve: vi.fn((ids: (string | number)[]) =>
        Promise.resolve(
          ids
            .filter(id => id === 'c1')
            .map(id => ({ value: id, label: text('cust.c1') })),
        ),
      ),
    };

    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'customerId',
          label: 'Customer',
          kind: 'reference',
          remote: 'customers',
        },
      ],
    });
    const dashDef = {
      id: 'ops-board',
      title: 'Ops Board',
      kind: 'dashboard' as const,
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
    };

    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
          ]),
        },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'customers') return pagedCustomers;
        throw new Error(`unknown ${key}`);
      },
      text: key => (key === 'cust.c1' ? 'Acme One' : undefined),
    });

    const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const dashRt = await engine.open('system:ops-board:main');
    if (dashRt.kind !== 'dashboard') throw new Error('expected dashboard');

    dashRt.setBuilding(true);
    const regionFilter = dashRt.addFilter({ label: 'Region', type: 'text' })!;
    const customerFilter = dashRt.addFilter({
      label: 'Customer',
      type: 'text',
    })!;
    const plainFilter = dashRt.addFilter({ label: 'Plain', type: 'text' })!;
    dashRt.setFilterOptions(regionFilter, [
      { value: 'APAC', label: 'Asia Pacific' },
      { value: 'EMEA', label: 'Europe' },
    ]);

    const origDashFields = dashRt.fields;
    vi.spyOn(dashRt, 'fields', 'get').mockReturnValue(
      origDashFields.map(f =>
        f.name === customerFilter ? { ...f, remote: 'customers' } : f,
      ),
    );
    vi.spyOn(dashRt.labels, 'label').mockImplementation((remote, id) =>
      remote === 'customers' && id === 'c-cached'
        ? {
            status: 'resolved',
            option: { value: 'c-cached', label: 'Cached C' },
          }
        : { status: 'unresolved' },
    );

    const registry = createViewToolRegistry();
    // Register record surface at HIGHER priority (modal) + dashboard at workbench
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-modal',
      surfaceRole: 'modal',
      engine,
      runtime: recRt,
    });
    const lookup = createFieldLookupValuesTool({ registry });

    // 1. source='dashboard_filter' with explicit record targetId -> kind_mismatch
    const mismatch = (await lookup.execute(
      {
        source: 'dashboard_filter',
        targetId: 'rec-modal',
        field: regionFilter,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(mismatch.ok).toBe(false);
    expect(mismatch.code).toBe('kind_mismatch');
    expect(mismatch.actualKind).toBe('record');
    expect(mismatch.expectedKinds).toEqual(['dashboard']);

    // 2. Register dashboard -> source='dashboard_filter' without targetId skips modal record & picks dashboard!
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-wb',
      surfaceRole: 'workbench',
      engine,
      runtime: dashRt,
    });

    // dashboard_filter resolve_ids: empty ids -> invalid_arguments
    const emptyIdsDash = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: regionFilter,
        mode: 'resolve_ids',
        ids: [],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyIdsDash.ok).toBe(false);
    expect(emptyIdsDash.code).toBe('invalid_arguments');

    // dashboard_filter resolve_ids: non-remote static options + fallback
    const dashStaticIds = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: regionFilter,
        mode: 'resolve_ids',
        ids: ['APAC', 'UNKNOWN'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashStaticIds.ok).toBe(true);
    expect(dashStaticIds.source).toBe('dashboard_filter');
    expect(dashStaticIds.mode).toBe('resolve_ids');
    expect(dashStaticIds.items).toEqual([
      { id: 'APAC', label: 'Asia Pacific' },
      { id: 'UNKNOWN', label: 'UNKNOWN' },
    ]);

    // dashboard_filter resolve_ids: remote optionSource.resolve + labels cache + fallback
    const dashRemoteIds = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: customerFilter,
        mode: 'resolve_ids',
        ids: ['c1', 'c-cached', 'c-missing'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRemoteIds.ok).toBe(true);
    expect(dashRemoteIds.items).toEqual([
      { id: 'c1', label: 'Acme One' },
      { id: 'c-cached', label: 'Cached C' },
      { id: 'c-missing', label: 'c-missing' },
    ]);

    // dashboard_filter explicit modes: value_candidates (with candidate source, static fallback, unsupported) & remote_options (static fallback, unsupported)
    const candSpy = vi
      .spyOn(dashRt, 'valueCandidates')
      .mockImplementation(name =>
        name === plainFilter
          ? {
              field: plainFilter,
              search: () =>
                Promise.resolve({
                  complete: true,
                  values: [{ value: 'alpha', count: 5 }],
                }),
            }
          : null,
      );
    const dashCandHit = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: plainFilter,
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashCandHit.ok).toBe(true);
    expect(dashCandHit.mode).toBe('value_candidates');
    expect(dashCandHit.values).toEqual([{ value: 'alpha', count: 5 }]);

    const dashCandStatic = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: regionFilter,
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashCandStatic.ok).toBe(true);
    expect(dashCandStatic.mode).toBe('static_options');

    const dashCandUnsupported = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: customerFilter,
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashCandUnsupported.ok).toBe(false);
    expect(dashCandUnsupported.code).toBe('unsupported');

    const dashRemoteStatic = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: regionFilter,
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRemoteStatic.ok).toBe(true);
    expect(dashRemoteStatic.mode).toBe('static_options');

    const dashRemoteUnsupported = (await lookup.execute(
      {
        source: 'dashboard_filter',
        field: plainFilter,
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRemoteUnsupported.ok).toBe(false);
    expect(dashRemoteUnsupported.code).toBe('unsupported');
    candSpy.mockRestore();

    // 3. Pagination without skipping items when optionSource.search returns 4 items and limit=2
    const seenValues: unknown[] = [];
    let cursor: string | undefined;
    for (let pageIdx = 0; pageIdx < 4; pageIdx += 1) {
      const page = (await lookup.execute(
        {
          targetId: 'rec-modal',
          field: 'customerId',
          mode: 'remote_options',
          limit: 2,
          ...(cursor ? { cursor } : {}),
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(page.ok).toBe(true);
      const items = page.items as { value: string }[];
      seenValues.push(...items.map(i => i.value));
      cursor =
        typeof page.nextCursor === 'string' ? page.nextCursor : undefined;
      if (!cursor) break;
    }
    expect(seenValues).toEqual(['c1', 'c2', 'c3', 'c4', 'c5', 'c6']);

    // Also verify server-cursor + local-offset round-trip, malformed encoded cursor, and invalid offset
    const dashPage1 = await lookupFromDashboardFilter(
      dashRt,
      engine,
      customerFilter,
      '',
      'srv-page-1',
      2,
      new AbortController().signal,
    );
    expect(dashPage1.ok).toBe(true);
    expect(typeof dashPage1.nextCursor).toBe('string');
    expect(String(dashPage1.nextCursor)).toContain('"c":"srv-page-1"');
    const dashPage2 = await lookupFromDashboardFilter(
      dashRt,
      engine,
      customerFilter,
      '',
      dashPage1.nextCursor as string,
      2,
      new AbortController().signal,
    );
    expect(dashPage2.ok).toBe(true);
    expect((dashPage2.items as { value: string }[]).map(i => i.value)).toEqual([
      'c3',
      'c4',
    ]);
    expect(dashPage2.nextCursor).toBe('srv-page-2');

    // Malformed / negative-offset encoded cursor falls back gracefully
    const badCursorPage = await lookupFromDashboardFilter(
      dashRt,
      engine,
      customerFilter,
      '',
      '__fve_page__:{not-json',
      2,
      new AbortController().signal,
    );
    expect(badCursorPage.ok).toBe(true);
    const negOffsetPage = await lookupFromDashboardFilter(
      dashRt,
      engine,
      customerFilter,
      '',
      '__fve_page__:{"o":-5}',
      2,
      new AbortController().signal,
    );
    expect(negOffsetPage.ok).toBe(true);
    expect(
      (negOffsetPage.items as { value: string }[]).map(i => i.value),
    ).toEqual(['c1', 'c2']);

    // 4. Form resolve_ids: empty ids, static options, displayValues, searchOptions match/miss, and plain fallback
    const searchOptions = vi.fn(async (_field: string, query: string) => ({
      items: query === 'u1' ? [{ value: 'u1', label: 'Alice Remote' }] : [],
      nextCursor: null,
    }));
    registry.registerForm(
      makeFormHandle(
        {
          formId: 'resolve-form',
          fields: [
            {
              path: 'assignee',
              label: 'Assignee',
              type: 'reference',
              searchable: true,
              required: false,
              visible: true,
              readOnly: false,
              disabled: false,
              options: [{ value: 'u0', label: 'Static Zero' }],
            },
            {
              path: 'plainRef',
              label: 'Plain Ref',
              type: 'string',
              required: false,
              visible: true,
              readOnly: false,
              disabled: false,
            },
          ],
          values: { assignee: 'u-disp' },
          displayValues: { assignee: 'Displayed User' },
        },
        { searchOptions },
      ),
    );

    const formEmptyIds = (await lookup.execute(
      {
        source: 'form',
        formId: 'resolve-form',
        field: 'assignee',
        mode: 'resolve_ids',
        ids: [],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(formEmptyIds.ok).toBe(false);
    expect(formEmptyIds.code).toBe('invalid_arguments');

    const formResolved = (await lookup.execute(
      {
        source: 'form',
        formId: 'resolve-form',
        field: 'assignee',
        mode: 'resolve_ids',
        ids: ['u0', 'u-disp', 'u1', 'u-miss'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(formResolved.ok).toBe(true);
    expect(formResolved.source).toBe('form');
    expect(formResolved.mode).toBe('resolve_ids');
    expect(formResolved.items).toEqual([
      { id: 'u0', label: 'Static Zero' },
      { id: 'u-disp', label: 'Displayed User' },
      { id: 'u1', label: 'Alice Remote' },
      { id: 'u-miss', label: 'u-miss' },
    ]);

    const formPlainResolved = (await lookup.execute(
      {
        source: 'form',
        formId: 'resolve-form',
        field: 'plainRef',
        mode: 'resolve_ids',
        ids: ['p1'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(formPlainResolved.ok).toBe(true);
    expect(formPlainResolved.items).toEqual([{ id: 'p1', label: 'p1' }]);

    engine.dispose();
  });
});
