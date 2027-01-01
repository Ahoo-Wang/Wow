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
  AggregationFunction,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeFixture(initialFail: boolean) {
  let shouldFail = initialFail;
  const backing = memorySource([
    { id: 'o1', warehouse: 'WH-1', status: 'NEW', amount: 10 },
    { id: 'o2', warehouse: 'WH-2', status: 'PAID', amount: 20 },
  ]);
  const source: typeof backing = {
    paged: (req, ctx) =>
      shouldFail
        ? Promise.reject(new Error('backend record failure'))
        : backing.paged!(req, ctx),
    cursor: (req, ctx) =>
      shouldFail
        ? Promise.reject(new Error('backend record failure'))
        : backing.cursor!(req, ctx),
    aggregate: (req, ctx) =>
      shouldFail
        ? Promise.reject(new Error('backend analysis failure'))
        : backing.aggregate!(req, ctx),
  };
  const def = ordersDefinition({
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
      ],
    },
    views: [
      { id: 'all', title: 'All', config: recordConfig({ pageSize: 10 }) },
      {
        id: 'by-wh',
        title: 'By WH',
        config: analysisConfig({
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'warehouse',
              alias: 'warehouse',
            },
          ],
          metrics: [{ type: 'count', alias: 'cnt' }],
        }),
      },
    ],
  });
  const engine = new ViewEngine({
    resources: [{ definition: def, source }],
    store: new MemoryViewStore(),
  });
  const registry = createViewToolRegistry();
  const query = createViewEngineTools({ registry }).find(
    t => t.name === 'view_query',
  )!;
  return {
    engine,
    registry,
    query,
    setFail: (next: boolean) => {
      shouldFail = next;
    },
  };
}

describe('failed record and analysis queries never carry stale rows or fabricate 0', () => {
  it('record: returns null rowCount and null paging on first-load failure', async () => {
    const { engine, registry, query } = makeFixture(true);
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), callCtx());
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-first',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const out = (await query.execute(
      { targetId: 'rec-first', refresh: true },
      callCtx(),
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(out.queryStatus).toBe('error');
    expect(out.rowCount).toBeNull();
    expect(out.paging).toBeNull();
    engine.dispose();
  });

  it('record: drops stale rows and paging on filter-change failure and refresh failure', async () => {
    const { engine, registry, query, setFail } = makeFixture(false);
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), callCtx());
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-stale',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const okOut = (await query.execute(
      { targetId: 'rec-stale' },
      callCtx(),
    )) as ToolJsonObject;
    expect(okOut.rowCount).toBe(2);
    expect(okOut.paging).not.toBeNull();

    setFail(true);
    const filterFailed = (await query.execute(
      {
        targetId: 'rec-stale',
        filter: {
          conditions: [
            { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(filterFailed.ok).toBe(true);
    expect(filterFailed.queryStatus).toBe('error');
    expect(filterFailed.rowCount).toBeNull();
    expect(filterFailed.paging).toBeNull();

    const refreshFailed = (await query.execute(
      { targetId: 'rec-stale', refresh: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(refreshFailed.ok).toBe(true);
    expect(refreshFailed.queryStatus).toBe('error');
    expect(refreshFailed.rowCount).toBeNull();
    expect(refreshFailed.paging).toBeNull();
    engine.dispose();
  });

  it('analysis: returns null rowCount and omits analysis marks on first-load failure', async () => {
    const { engine, registry, query } = makeFixture(true);
    const rt = (await engine.open(
      'system:orders:by-wh',
    )) as AnalysisViewRuntime;
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), callCtx());
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-first',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const out = (await query.execute(
      { targetId: 'ana-first', refresh: true },
      callCtx(),
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(out.queryStatus).toBe('error');
    expect(out.rowCount).toBeNull();
    expect(out.truncated).toBeUndefined();
    expect(out.atLimit).toBeUndefined();
    engine.dispose();
  });

  it('analysis: drops stale rows and analysis marks on filter-change failure and refresh failure', async () => {
    const { engine, registry, query, setFail } = makeFixture(false);
    const rt = (await engine.open(
      'system:orders:by-wh',
    )) as AnalysisViewRuntime;
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), callCtx());
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-stale',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const okOut = (await query.execute(
      { targetId: 'ana-stale' },
      callCtx(),
    )) as ToolJsonObject;
    expect(okOut.rowCount).toBe(2);
    expect(okOut.truncated).toBe(false);

    setFail(true);
    const filterFailed = (await query.execute(
      {
        targetId: 'ana-stale',
        filter: {
          conditions: [
            { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(filterFailed.ok).toBe(true);
    expect(filterFailed.queryStatus).toBe('error');
    expect(filterFailed.rowCount).toBeNull();
    expect(filterFailed.truncated).toBeUndefined();
    expect(filterFailed.atLimit).toBeUndefined();

    const refreshFailed = (await query.execute(
      { targetId: 'ana-stale', refresh: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(refreshFailed.ok).toBe(true);
    expect(refreshFailed.queryStatus).toBe('error');
    expect(refreshFailed.rowCount).toBeNull();
    expect(refreshFailed.truncated).toBeUndefined();
    expect(refreshFailed.atLimit).toBeUndefined();
    engine.dispose();
  });

  it('reads record queryStatus, rowCount, and paging from one consistent snapshot', async () => {
    const { engine, setFail, registry, query } = makeFixture(false);

    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), callCtx());
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-consistent',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    setFail(true);
    const origSnap = rt.getSnapshot.bind(rt);
    const successSnap = origSnap();
    const out = (await query.execute(
      { targetId: 'rec-consistent', refresh: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(out.queryStatus).toBe('error');
    expect(out.rowCount).toBeNull();
    expect(out.paging).toBeNull();

    // Verify final assembly does not re-read getSnapshot() after reading finalState:
    // if a refresh succeeds right after finalState is captured, queryStatus, rowCount, and paging stay consistent.
    const errorSnap = origSnap();
    const countSpy = vi.spyOn(rt, 'getSnapshot');
    await query.execute({ targetId: 'rec-consistent' }, callCtx());
    const totalReads = countSpy.mock.calls.length;
    countSpy.mockRestore();

    let reads = 0;
    const flipSpy = vi.spyOn(rt, 'getSnapshot').mockImplementation(() => {
      reads += 1;
      return reads <= totalReads ? errorSnap : successSnap;
    });
    const consistent = (await query.execute(
      { targetId: 'rec-consistent' },
      callCtx(),
    )) as ToolJsonObject;
    flipSpy.mockRestore();

    expect(reads).toBe(totalReads);
    expect(consistent.queryStatus).toBe('error');
    expect(consistent.rowCount).toBeNull();
    expect(consistent.paging).toBeNull();
    engine.dispose();
  });
});
