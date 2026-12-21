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
import {
  AggregationDateUnit,
  AggregationFunction,
  AggregationGroupType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import { WindowFunctions } from '../../src/view/wire.js';
import type {
  AnalysisViewConfig,
  DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { buildNextFilter } from '../../src/view/queryRecord.js';
import {
  ConfirmationSnapshotStore,
  stableFingerprint,
} from '../../src/core/snapshots.js';
import {
  normalizeSortDirection,
  toToolJson,
  truncateText,
} from '../../src/view/text.js';
import { waitForRuntimeQuery } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function makeOrdersWithExtras(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
      },
    ],
    analysis: {
      count: true,
      having: true,
      windows: [WindowFunctions.RUNNING],
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY],
          functions: [],
        },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
      ],
    },
    views: [
      { id: 'all', title: 'All', config: recordConfig() },
      { id: 'by-wh', title: 'By WH', config: analysisConfig() },
    ],
  });
}

describe('queryView, queryRecord, and queryAnalysis coverage', () => {
  it('covers queryView presetId outcomes (not_found, refused) and removeUnavailable', async () => {
    const def = makeOrdersWithExtras();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'WH-1', status: 'NEW', amount: 10 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const switchView = vi
      .fn()
      .mockResolvedValueOnce({
        ok: false,
        blockedBy: 'not_found',
        message: 'Preset missing.',
      })
      .mockResolvedValueOnce({
        ok: false,
        blockedBy: 'forbidden',
        message: 'Cannot switch.',
      });

    const registry = createViewToolRegistry();
    const unreg = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-qv',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      switchView,
    });
    const query = createViewEngineTools({ registry }).find(
      t => t.name === 'view_query',
    )!;

    const notFound = (await query.execute(
      { targetId: 'rec-qv', presetId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(notFound.ok).toBe(false);
    expect(notFound.code).toBe('not_found');

    const refused = (await query.execute(
      { targetId: 'rec-qv', presetId: 'denied' },
      callCtx(),
    )) as ToolJsonObject;
    expect(refused.ok).toBe(false);
    expect(refused.code).toBe('refused');

    const removeUnavailSpy = vi.spyOn(rt, 'removeUnavailable');
    const remRes = (await query.execute(
      { targetId: 'rec-qv', removeUnavailable: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(remRes.ok).toBe(true);
    expect(removeUnavailSpy).toHaveBeenCalledTimes(1);

    unreg();
    engine.dispose();
  });

  it('covers queryRecord buildNextFilter, columns, summaries, selection remove, cursor paging, detail errors, and queryError', async () => {
    // buildNextFilter direct edge cases
    const mergedSameOp = buildNextFilter(
      {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperator.EQ, value: 'NEW' },
        ],
      },
      false,
      {
        mode: 'merge',
        op: 'and',
        conditions: [{ field: 'warehouse', operator: 'eq' }], // value omitted -> null
      },
    );
    expect(mergedSameOp.children).toHaveLength(2);
    expect((mergedSameOp.children[1] as { value: unknown }).value).toBeNull();

    const nonArrayConds = buildNextFilter({ op: 'and', children: [] }, false, {
      op: 'and',
      conditions: 'bad',
    });
    expect(nonArrayConds.children).toEqual([]);

    const def = makeOrdersWithExtras();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'WH-1', status: 'NEW', amount: 10 },
            { id: 'o2', warehouse: 'WH-2', status: 'PAID', amount: 20 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });

    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const registry = createViewToolRegistry();
    const unregNoDetail = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-no-detail',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const query = createViewEngineTools({ registry }).find(
      t => t.name === 'view_query',
    )!;

    // 0. Malformed sort entry -> invalid_arguments with hint
    const badSortRes = (await query.execute(
      {
        targetId: 'rec-no-detail',
        sort: ['invalid-sort-item' as unknown as ToolJsonObject],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badSortRes.ok).toBe(false);
    expect(badSortRes.code).toBe('invalid_arguments');
    expect(String(badSortRes.hint)).toContain('direction');

    // 1. Columns patching: non-string entries, unknown fields, new valid field ('createdAt' not yet in columns), duplicate order
    const colRes = (await query.execute(
      {
        targetId: 'rec-no-detail',
        sort: [{ field: 'amount', direction: SortDirection.ASC }],
        record: {
          columns: {
            show: [123 as unknown as string, 'unknownField', 'createdAt'],
            hide: [123 as unknown as string, 'unknownField', 'status'],
            pin: [123 as unknown as string, 'unknownField', 'id'],
            unpin: [123 as unknown as string, 'unknownField', 'id'],
            order: [
              123 as unknown as string,
              'id',
              'id',
              'unknownField',
              'warehouse',
            ],
          },
          summaries: [
            'bad-summary' as unknown as ToolJsonObject,
            { field: 'amount', function: 'sum' },
            { field: 'amount', function: 123 as unknown as string },
          ],
          selection: { mode: 'replace', keys: ['o1', 'o2', 99] },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(colRes.ok).toBe(true);
    expect(colRes.selectionCount).toBe(2);

    // 2. Selection remove (keeping o1) + summaries removal (clears all summaries -> deletes copy.summaries)
    const remSelRes = (await query.execute(
      {
        targetId: 'rec-no-detail',
        record: {
          selection: { mode: 'remove', keys: ['o2', 99] },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(remSelRes.ok).toBe(true);
    expect(remSelRes.selectionCount).toBe(1);

    const remSumRes = (await query.execute(
      {
        targetId: 'rec-no-detail',
        record: {
          summaries: [{ field: 'amount', function: null }],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(remSumRes.ok).toBe(true);

    const unknownSelMode = (await query.execute(
      {
        targetId: 'rec-no-detail',
        record: {
          selection: { mode: 'noop', keys: 'not-array' as unknown as string[] },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownSelMode.ok).toBe(false);
    expect(unknownSelMode.code).toBe('invalid_arguments');
    expect(String(unknownSelMode.hint)).toContain('replace');

    // Clear with non-array keys falls back to empty keys cleanly
    const clearNonArrayKeys = (await query.execute(
      {
        targetId: 'rec-no-detail',
        record: {
          selection: {
            mode: 'clear',
            keys: 'not-array' as unknown as string[],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(clearNonArrayKeys.ok).toBe(true);
    expect(clearNonArrayKeys.selectionCount).toBe(0);

    // 3. Cursor paging (string cursor and null cursor)
    const pageSpy = vi.spyOn(rt, 'page').mockImplementation(() => {});
    await query.execute(
      { targetId: 'rec-no-detail', record: { page: { cursor: 'next-1' } } },
      callCtx(),
    );
    expect(pageSpy).toHaveBeenCalledWith({ cursor: 'next-1' });
    await query.execute(
      { targetId: 'rec-no-detail', record: { page: { cursor: null } } },
      callCtx(),
    );
    expect(pageSpy).toHaveBeenCalledWith({ cursor: null });
    pageSpy.mockRestore();

    // 4. detail action without binding.detail -> unsupported
    const noDetailRes = (await query.execute(
      { targetId: 'rec-no-detail', record: { detail: { action: 'close' } } },
      callCtx(),
    )) as ToolJsonObject;
    expect(noDetailRes.ok).toBe(false);
    expect(noDetailRes.code).toBe('unsupported');

    unregNoDetail();

    // 5. detail.open failing without message -> default fallback message, plus unknown detail action
    const unregWithDetail = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-with-detail',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      detail: {
        openKey: null,
        status: 'idle',
        record: null,
        open: async () => ({ ok: false }),
        close: () => {},
      },
    });
    const failOpen = (await query.execute(
      {
        targetId: 'rec-with-detail',
        record: { detail: { action: 'open', rowKey: 'o1' } },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(failOpen.ok).toBe(false);
    expect(failOpen.message).toBe('Failed to open record detail.');

    const invalidDetailAction = (await query.execute(
      { targetId: 'rec-with-detail', record: { detail: { action: 'other' } } },
      callCtx(),
    )) as ToolJsonObject;
    expect(invalidDetailAction.ok).toBe(false);
    expect(invalidDetailAction.code).toBe('invalid_arguments');
    expect(String(invalidDetailAction.hint)).toContain('open');

    // 6. validation_failed when def.record?.layouts is undefined -> ['table'] fallback
    const defSpy = vi
      .spyOn(rt, 'definition', 'get')
      .mockReturnValue({ ...def, record: undefined });
    const badPageSize = (await query.execute(
      { targetId: 'rec-with-detail', record: { page: { size: 999999 } } },
      callCtx(),
    )) as ToolJsonObject;
    expect(badPageSize.ok).toBe(false);
    expect(badPageSize.code).toBe('validation_failed');
    defSpy.mockRestore();

    // 7. finalState with result: null and query.error -> rowCount: 0, queryError
    const baseSnap = rt.getSnapshot();
    const snapSpy = vi.spyOn(rt, 'getSnapshot').mockReturnValue({
      ...baseSnap,
      result: null,
      query: {
        ...baseSnap.query,
        status: 'error',
        error: { code: 'ERR_REC', message: 'boom' } as never,
      },
    });
    const errOut = (await query.execute(
      { targetId: 'rec-with-detail' },
      callCtx(),
    )) as ToolJsonObject;
    expect(errOut.ok).toBe(true);
    expect(errOut.rowCount).toBe(0);
    expect(errOut.queryError).toBe('ERR_REC');
    snapSpy.mockRestore();

    unregWithDetail();
    engine.dispose();
  });

  it('covers queryAnalysis elements, having object, top with direction & missing within/metric, sort skip, movingWindow derived lines, null scope, and queryError', async () => {
    const def = makeOrdersWithExtras();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'WH-1',
              status: 'NEW',
              amount: 10,
              createdAt: '2026-01-01T00:00:00Z',
              items: [{ sku: 'S1' }],
            },
            {
              id: 'o2',
              warehouse: 'WH-2',
              status: 'PAID',
              amount: 20,
              createdAt: '2026-01-02T00:00:00Z',
              items: [{ sku: 'S2' }],
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });

    const dateAnaConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      groups: [
        {
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: 'orders' }],
          derived: [{ kind: 'moving-average', metric: 'orders', window: 2 }],
        },
      },
    };
    const anaRt = engine.create('orders', {
      title: 'Date Analysis',
      audience: 'personal',
      config: dateAnaConfig,
    }) as AnalysisViewRuntime;

    const registry = createViewToolRegistry();
    const unreg = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-q',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
    });

    const query = createViewEngineTools({ registry }).find(
      t => t.name === 'view_query',
    )!;

    // 1a. Presentation-only edit while snap.result === null triggers snap.result === null apply branch (L326)
    const initChartRes = (await query.execute(
      {
        targetId: 'ana-q',
        analysis: { layout: 'chart' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(initChartRes.ok).toBe(true);

    // 1b. Chart-only movingAverage change (questionChanged === false) triggers needsServerDataForChart (L316, L321, L326)
    const chartOnlyRes = (await query.execute(
      {
        targetId: 'ana-q',
        analysis: {
          chart: {
            options: {
              derived: [
                { kind: 'moving-average', metric: 'orders', window: 3 },
              ],
            },
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(chartOnlyRes.ok).toBe(true);

    // Unknown prototype-key chart type ('constructor') must never write options under Object.toString() (#10105)
    await query.execute(
      {
        targetId: 'ana-q',
        analysis: {
          chart: {
            type: 'constructor',
            options: { x: 'day' },
          },
        },
      },
      callCtx(),
    );
    expect(
      Object.keys(
        anaRt.getSnapshot().draft.chart as unknown as Record<string, unknown>,
      ).some(key => key.includes('function Object')),
    ).toBe(false);

    // 1c. Malformed sort rejected with hint; valid sort + top with omitted direction works
    const badAnaSort = (await query.execute(
      {
        targetId: 'ana-q',
        sort: ['bad' as unknown as ToolJsonObject],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badAnaSort.ok).toBe(false);
    expect(badAnaSort.code).toBe('invalid_arguments');
    expect(String(badAnaSort.hint)).toContain('direction');

    const res1 = (await query.execute(
      {
        targetId: 'ana-q',
        sort: [{ field: 'orders', direction: SortDirection.DESC }],
        analysis: {
          top: { within: 'day', metric: 'orders', count: 5 },
          chart: { type: 'bar', options: { stacked: true } },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(res1.ok === true || res1.code === 'validation_failed').toBe(true);

    // 1d. mergeChartSpec when chart has no family options object yet (L68)
    const barePieRt = engine.create('orders', {
      title: 'Bare Pie',
      audience: 'personal',
      config: {
        ...analysisConfig(),
        chart: { type: 'pie' },
      },
    }) as AnalysisViewRuntime;
    const unregBare = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-bare',
      surfaceRole: 'modal',
      engine,
      runtime: barePieRt,
    });
    const bareOptRes = (await query.execute(
      {
        targetId: 'ana-bare',
        analysis: { chart: { options: { donut: true } } },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(bareOptRes.ok).toBe(true);
    unregBare();
    engine.close(barePieRt);

    // 2. Patch elements, having object, top with direction & non-string within/metric, and chart options on family without existingFamily
    const res2 = (await query.execute(
      {
        targetId: 'ana-q',
        analysis: {
          elements: [{ path: 'items' }],
          groups: [
            {
              field: 'items.sku',
              type: AggregationGroupType.TERMS,
              alias: 'sku',
            },
          ],
          having: { op: 'gt', left: { ref: 'orders' }, right: { literal: 0 } },
          top: {
            within: 123 as unknown as string,
            metric: 456 as unknown as string,
            count: 5,
            direction: 'desc',
          },
          chart: { type: 'pie', options: { donut: true } },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    // Validation fails because top.within/metric are empty strings, which also covers validation_failed!
    expect(res2.ok).toBe(false);
    expect(res2.code).toBe('validation_failed');

    // 3. Patch top as non-object primitive (no-op branch) + valid elements without top
    const res3 = (await query.execute(
      {
        targetId: 'ana-q',
        analysis: {
          elements: [{ path: 'items' }],
          groups: [
            {
              field: 'items.sku',
              type: AggregationGroupType.TERMS,
              alias: 'sku',
            },
          ],
          top: 'ignored' as unknown as null,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(res3.ok).toBe(true);

    // 4. Null cap (def.analysis === undefined) + finalState query.error and result: null
    const baseSnap = anaRt.getSnapshot();
    const defSpy = vi
      .spyOn(anaRt, 'definition', 'get')
      .mockReturnValue({ ...def, analysis: undefined });
    const snapSpy = vi.spyOn(anaRt, 'getSnapshot').mockReturnValue({
      ...baseSnap,
      result: null,
      query: {
        ...baseSnap.query,
        status: 'error',
        error: { code: 'ERR_ANA', message: 'boom' } as never,
      },
    });
    const resErr = (await query.execute(
      { targetId: 'ana-q' },
      callCtx(),
    )) as ToolJsonObject;
    expect(resErr.ok).toBe(true);
    expect(resErr.rowCount).toBe(0);
    expect(resErr.queryError).toBe('ERR_ANA');
    snapSpy.mockRestore();
    defSpy.mockRestore();

    unreg();
    engine.close(anaRt);
    engine.dispose();
  });

  it('covers snapshots, text, and wait helper edge branches', async () => {
    // snapshots.ts: aborted signal set, negative maxEntries break, take expiring between prune & return, undefined key in stableFingerprint
    const abortedCtrl = new AbortController();
    abortedCtrl.abort();
    const snapStore = new ConfirmationSnapshotStore<string>({ maxEntries: -1 });
    snapStore.put('k1', 'v1', abortedCtrl.signal);
    expect(snapStore.size).toBe(0);
    snapStore.put('k2', 'v2');
    expect(snapStore.size).toBe(0);

    let calls = 0;
    const expiryStore2 = new ConfirmationSnapshotStore<string>({
      ttlMs: 10,
      now: () => {
        calls += 1;
        if (calls === 1) return 100;
        if (calls === 2) return 100;
        if (calls === 3) return 110;
        return 120;
      },
    });
    expiryStore2.put('k3', 'v3');
    expect(expiryStore2.take('k3')).toBeUndefined();

    expect(stableFingerprint({ b: 2, a: 1, skip: undefined })).toBe(
      '{"a":1,"b":2}',
    );

    // text.ts: non-string sort direction, depth > 24, invalid Date, truncateText maxChars <= 1
    expect(normalizeSortDirection(42)).toBeNull();
    let deep: Record<string, unknown> = { leaf: true };
    for (let i = 0; i < 26; i += 1) deep = { child: deep };
    expect(JSON.stringify(toToolJson(deep))).toContain('[depth_limit]');
    expect(toToolJson(new Date('not-a-date'))).toBeNull();
    expect(truncateText('hello', 1)).toBe('h');

    // wait.ts: non-quiet no-op trigger microtask, quiet no-op trigger microtask, immediate sync finish inside subscribe
    const fakeState = {
      query: { status: 'idle', requestId: 1 },
      result: null,
    } as never;
    const fakeRt = {
      getSnapshot: () => fakeState,
      subscribe: () => () => {},
    };
    const noopRes = await waitForRuntimeQuery(fakeRt, () => {}, {
      signal: new AbortController().signal,
      quiet: false,
      timeoutMs: 500,
    });
    expect(noopRes).toBe(fakeState);

    const noopQuiet = await waitForRuntimeQuery(fakeRt, () => {}, {
      signal: new AbortController().signal,
      quiet: true,
      timeoutMs: 500,
    });
    expect(noopQuiet).toBe(fakeState);

    const errState = {
      query: { status: 'error', requestId: 2 },
      result: null,
    } as never;
    const syncErrRt = {
      getSnapshot: () => errState,
      subscribe: (cb: () => void) => {
        cb();
        return () => {};
      },
    };
    const syncErrRes = await waitForRuntimeQuery(syncErrRt, () => {}, {
      signal: new AbortController().signal,
      timeoutMs: 500,
    });
    expect(syncErrRes).toBe(errState);
  });
});
