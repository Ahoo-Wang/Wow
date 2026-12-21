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
import { SortDirection } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  text,
  type ChartData,
  type FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  waitFailureError,
  waitForRuntimeQueryOutcome,
} from '../../src/view/wait.js';
import type {
  FormFieldDescriptor,
  FormToolHandle,
  RecordSurfaceBinding,
} from '../../src/view/types.js';
import {
  applyOutputBudget,
  jsonByteLength,
  utf8ByteLength,
} from '../../src/core/budget.js';
import { extractChartInsights } from '../../src/view/insights.js';
import {
  hasFormValue,
  isSensitiveFieldDefinition,
  isSensitiveFormField,
  isSensitiveKeyName,
  REDACTED_VALUE,
  redactObjectFields,
  redactRecordCells,
} from '../../src/view/redact.js';
import {
  ConfirmationSnapshotStore,
  stableFingerprint,
} from '../../src/core/snapshots.js';
import {
  buildTextResolver,
  normalizeSortDirection,
  resolveJsonText,
  resolveText,
  toToolJson,
  truncateText,
} from '../../src/view/text.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

function makeRecordBinding(
  engine: ViewEngine,
  targetId: string,
  role: 'modal' | 'workbench' | 'embed',
): RecordSurfaceBinding {
  const runtime = engine.create('orders', {
    title: targetId,
    config: recordConfig(),
    audience: 'personal',
  });
  if (runtime.kind !== 'record') throw new Error('expected record runtime');
  return {
    kind: 'record',
    targetId,
    surfaceRole: role,
    engine,
    runtime,
  };
}

function makeFormHandle(formId: string, open = true): FormToolHandle {
  return {
    formId,
    isOpen: () => open,
    snapshot: () => ({
      formId,
      sessionId: `sess-${formId}`,
      title: `Form ${formId}`,
      mode: 'create',
      risk: 'safe',
      readOnly: false,
      submitting: false,
      dirty: false,
      dirtyFields: [],
      valid: true,
      submitBlockedReason: null,
      fields: [],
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
}

describe('ViewToolRegistry', () => {
  it('resolves by role priority (modal > workbench > embed), explicit focus, and flags ties as ambiguous', () => {
    let clock = 1_000;
    const registry = createViewToolRegistry({ now: () => (clock += 10) });
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source: memorySource([]) }],
      store: new MemoryViewStore(),
    });

    expect(registry.resolveSurface()).toEqual({ status: 'empty' });
    expect(registry.resolveForm()).toEqual({ status: 'empty' });

    const embed1 = makeRecordBinding(engine, 'embed-1', 'embed');
    const embed2 = makeRecordBinding(engine, 'embed-2', 'embed');
    const wb1 = makeRecordBinding(engine, 'wb-1', 'workbench');
    const modal1 = makeRecordBinding(engine, 'modal-1', 'modal');

    const unEmbed1 = registry.registerSurface(embed1);
    const unEmbed2 = registry.registerSurface(embed2);

    // Two embeds with neither explicitly focused -> ambiguous
    const amb = registry.resolveSurface();
    expect(amb.status).toBe('ambiguous');
    if (amb.status === 'ambiguous') {
      expect(amb.candidates.map(c => c.targetId)).toEqual([
        'embed-1',
        'embed-2',
      ]);
    }

    // Focus breaks tie
    registry.focusSurface('embed-1');
    const focused = registry.resolveSurface();
    expect(focused.status).toBe('ok');
    if (focused.status === 'ok') expect(focused.entry.targetId).toBe('embed-1');

    // Workbench outranks embed even if embed was focused
    const unWb1 = registry.registerSurface(wb1);
    const wbRes = registry.resolveSurface();
    expect(wbRes.status === 'ok' && wbRes.entry.targetId).toBe('wb-1');

    // Modal outranks workbench
    const unModal = registry.registerSurface(modal1);
    const modalRes = registry.resolveSurface();
    expect(modalRes.status === 'ok' && modalRes.entry.targetId).toBe('modal-1');

    // Kind mismatch & not_found
    const mismatch = registry.resolveSurface('modal-1', ['dashboard']);
    expect(mismatch.status).toBe('kind_mismatch');
    const missing = registry.resolveSurface('nope');
    expect(missing.status).toBe('not_found');

    // StrictMode token-guarded unregister: re-registering with same ID protects against stale cleanup
    const staleCleanup = registry.registerSurface(wb1);
    const liveCleanup = registry.registerSurface({ ...wb1, title: 'Updated' });
    staleCleanup();
    expect(registry.resolveSurface('wb-1').status).toBe('ok');

    // updateSurface keeps focus timestamp intact
    registry.updateSurface({ ...wb1, title: 'Updated Again' });
    expect(registry.getSnapshot().surfaces.length).toBe(4);

    // Form LIFO stack and focusForm
    const unF1 = registry.registerForm(makeFormHandle('f1'));
    const unF2 = registry.registerForm(makeFormHandle('f2'));
    const top1 = registry.resolveForm();
    expect(top1.status === 'ok' && top1.entry.formId).toBe('f2');
    registry.focusForm('f1');
    const top2 = registry.resolveForm();
    expect(top2.status === 'ok' && top2.entry.formId).toBe('f1');
    registry.updateForm(makeFormHandle('f1', true));
    expect(registry.resolveForm('missing').status).toBe('not_found');

    // Closed form is skipped
    const unClosed = registry.registerForm(makeFormHandle('closed', false));
    expect(registry.resolveForm('closed').status).toBe('not_found');

    // Host context & subscribe & dispose
    const listener = vi.fn();
    const unsub = registry.subscribe(listener);
    registry.setHostContext({ engine });
    expect(registry.getHostContext().engine).toBe(engine);
    expect(listener).toHaveBeenCalledTimes(1);

    unF1();
    unF2();
    unClosed();
    unModal();
    liveCleanup();
    unWb1();
    unEmbed1();
    unEmbed2();
    unsub();
    registry.dispose();
    expect(registry.getSnapshot().surfaces).toHaveLength(0);
    expect(registry.getSnapshot().forms).toHaveLength(0);
    engine.dispose();
  });
});

describe('budget, redact, text, and snapshots helpers', () => {
  it('enforces UTF-8 byte budget with progressive shrink steps and array fallback', () => {
    expect(utf8ByteLength('你好')).toBe(6);
    expect(jsonByteLength({ a: 1 })).toBeGreaterThan(0);

    const bigRows = Array.from({ length: 40 }, (_, i) => ({
      id: `row-${i}`,
      desc: 'x'.repeat(200),
    }));
    const payload = {
      ok: true,
      rows: { items: bigRows },
      extra: 'y'.repeat(1000),
      outputTruncated: false,
    };
    const shrunk = applyOutputBudget(payload, 900, [
      obj => {
        const copy: Record<string, unknown> = { ...obj };
        delete copy.extra;
        return copy as typeof obj;
      },
    ]);
    expect(shrunk.outputTruncated).toBe(true);
    expect(jsonByteLength(shrunk)).toBeLessThanOrEqual(900);

    // Already within budget stays unchanged
    const small = applyOutputBudget({ ok: true, outputTruncated: false }, 4096);
    expect(small.outputTruncated).toBe(false);
  });

  it('redacts sensitive fields by FieldDefinition.sensitivity, key names, and form types', () => {
    const piiField: FieldDefinition = {
      name: 'phone',
      label: 'Phone',
      kind: 'string',
      sensitivity: { level: 'pii', comparable: false },
    };
    const maskedField: FieldDefinition = {
      name: 'ssn',
      label: 'SSN',
      kind: 'string',
      sensitivity: { level: 'public', mask: 'last4', comparable: false },
    };
    const publicField: FieldDefinition = {
      name: 'city',
      label: 'City',
      kind: 'string',
      sensitivity: { level: 'public', comparable: true },
    };
    expect(isSensitiveFieldDefinition(piiField)).toBe(true);
    expect(isSensitiveFieldDefinition(maskedField)).toBe(true);
    expect(isSensitiveFieldDefinition(publicField)).toBe(false);
    expect(isSensitiveKeyName('apiKey')).toBe(true);
    expect(isSensitiveKeyName('access_token')).toBe(true);
    expect(isSensitiveKeyName('orderId')).toBe(false);

    const fieldsByName = new Map<string, FieldDefinition>([
      ['phone', piiField],
      ['city', publicField],
    ]);
    const redacted = redactRecordCells(
      { phone: '13800138000', city: 'Shanghai', passwordHash: 'abc' },
      fieldsByName,
    );
    expect(redacted.phone).toBe(REDACTED_VALUE);
    expect(redacted.passwordHash).toBe(REDACTED_VALUE);
    expect(redacted.city).toBe('Shanghai');

    const nested = redactObjectFields(
      { profile: { secretToken: 'xyz', ok: 1 }, city: 'Beijing' },
      fieldsByName,
    );
    expect((nested.profile as Record<string, unknown>).secretToken).toBe(
      REDACTED_VALUE,
    );

    const secretFormField: FormFieldDescriptor = {
      path: 'pwd',
      label: 'Password',
      type: 'secret',
      required: true,
      visible: true,
      readOnly: false,
      disabled: false,
    };
    expect(isSensitiveFormField(secretFormField)).toBe(true);
    expect(hasFormValue(0)).toBe(true);
    expect(hasFormValue(false)).toBe(true);
    expect(hasFormValue('')).toBe(false);
    expect(hasFormValue('  ')).toBe(false);
    expect(hasFormValue([])).toBe(false);
    expect(hasFormValue([1])).toBe(true);
    expect(hasFormValue(null)).toBe(false);
  });

  it('resolves marked Text tokens, normalizes sort direction, and converts JSON safely', () => {
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore(),
      text: key => (key === 'orders.title' ? 'Orders (Engine)' : undefined),
    });
    const resolver = buildTextResolver(
      { 'custom.key': 'Custom Label' },
      { 'host.key': 'Host Label' },
      engine,
    );
    expect(resolveText(text('custom.key'), resolver)).toBe('Custom Label');
    expect(resolveText(text('host.key'), resolver)).toBe('Host Label');
    expect(resolveText(text('orders.title'), resolver)).toBe('Orders (Engine)');
    expect(
      resolveJsonText(
        { title: text('custom.key'), list: [text('host.key')] },
        resolver,
      ),
    ).toEqual({ title: 'Custom Label', list: ['Host Label'] });

    expect(normalizeSortDirection('ASC')).toBe(SortDirection.ASC);
    expect(normalizeSortDirection('desc')).toBe(SortDirection.DESC);
    expect(normalizeSortDirection('sideways')).toBeNull();

    expect(truncateText('abcdef', 4)).toBe('abc…');
    expect(truncateText('abc', 4)).toBe('abc');
    const d = new Date('2026-01-01T00:00:00.000Z');
    expect(toToolJson({ d, n: Number.NaN, b: 10n, s: Symbol('x') })).toEqual({
      d: '2026-01-01T00:00:00.000Z',
      n: null,
      b: '10',
      s: 'Symbol(x)',
    });
    engine.dispose();
  });

  it('evicts ConfirmationSnapshotStore entries by LRU, TTL, and AbortSignal', () => {
    let now = 1_000;
    const store = new ConfirmationSnapshotStore<{ v: number }>({
      maxEntries: 2,
      ttlMs: 100,
      now: () => now,
    });
    const ac = new AbortController();
    store.put('k1', { v: 1 }, ac.signal);
    store.put('k2', { v: 2 });
    store.put('k3', { v: 3 });
    expect(store.size).toBe(2);
    expect(store.take('k1')).toBeUndefined();
    expect(store.take('k2')).toEqual({ v: 2 });

    const ac2 = new AbortController();
    store.put('k4', { v: 4 }, ac2.signal);
    ac2.abort();
    expect(store.take('k4')).toBeUndefined();

    now += 200;
    expect(store.take('k3')).toBeUndefined();
    expect(stableFingerprint({ b: 1, a: 2 })).toBe(
      stableFingerprint({ a: 2, b: 1 }),
    );
  });
});

describe('extractChartInsights', () => {
  it('extracts structured summaries across chart families', () => {
    expect(extractChartInsights(undefined)).toBeUndefined();
    const samples: ChartData[] = [
      {
        type: 'metric',
        value: 42,
        measured: 1,
        trend: [{ x: '2026-01', value: 42 }],
      },
      {
        type: 'funnel',
        stages: [
          { label: 'Visit', value: 100, share: 1 },
          { label: 'Buy', value: 25, conversion: 0.25, drop: 0.75 },
        ],
        largestDrop: 1,
      },
      { type: 'gauge', value: 80, min: 0, max: 100, target: 90, reached: 0.89 },
      {
        type: 'cartesian',
        chart: 'line',
        points: [{ x: 'Jan', values: { m: 10 } }],
        series: [{ key: 'm', label: 'Amount', metric: 'm' }],
        derived: [
          { key: 'd', kind: 'trend', metric: 'm', values: [1, 2, null] },
        ],
      },
      {
        type: 'pie',
        slices: [
          { category: 'CN', value: 60 },
          { category: 'US', value: 40 },
        ],
      },
      {
        type: 'waterfall',
        steps: [{ x: 'A', value: 10, start: 0, end: 10 }],
        total: 10,
      },
      {
        type: 'boxplot',
        boxes: [{ group: 'G', low: 1, q1: 2, median: 3, q3: 4, high: 5 }],
        omitted: 0,
        approximate: false,
      },
      { type: 'heatmap', xs: ['A'], ys: ['B'], cells: [[12]] },
      { type: 'scatter', points: [{ category: 'P', x: 1, y: 2 }] },
      {
        type: 'treemap',
        tiles: [{ group: 'T', value: 5 }],
        nested: false,
        omitted: 0,
      },
      {
        type: 'candlestick',
        candles: [
          {
            x: 'D1',
            open: 1,
            close: 2,
            low: 0.5,
            high: 2.5,
            direction: 'rise',
          },
        ],
        omitted: 0,
      },
      {
        type: 'radar',
        metrics: ['m1'],
        profiles: [{ group: 'A', values: [10] }],
        omitted: 0,
      },
      {
        type: 'parallel',
        metrics: ['m1'],
        profiles: [{ group: 'A', values: [10] }],
        omitted: 0,
      },
      {
        type: 'sankey',
        nodes: [
          { group: 'A', level: 0, value: 5 },
          { group: 'B', level: 1, value: 5 },
        ],
        links: [{ from: 0, to: 1, value: 5 }],
        omitted: 0,
      },
      {
        type: 'sunburst',
        nodes: [{ group: 'A', value: 5, path: { a: 'A' } }],
        depth: 1,
        omitted: 0,
      },
      {
        type: 'tree',
        nodes: [{ group: 'A', value: 5, path: { a: 'A' } }],
        depth: 1,
        omitted: 0,
      },
      {
        type: 'calendar',
        days: [{ at: '2026-01-01', date: '2026-01-01', value: 7 }],
        years: [2026],
        low: 7,
        high: 7,
      },
      {
        type: 'themeRiver',
        times: ['2026-01'],
        streams: [{ key: 'S', value: 'S' }],
        values: [[3]],
        uncertain: 0,
      },
      {
        type: 'map',
        regions: [{ group: 'CN', value: 99 }],
        low: 99,
        high: 99,
        omitted: 0,
      },
    ];
    for (const chart of samples) {
      const insight = extractChartInsights(chart);
      expect(insight?.type).toBe(chart.type);
    }
  });
});

describe('waitForRuntimeQueryOutcome and query abort/timeout propagation (#9915)', () => {
  it('distinguishes settled, aborted, and timed_out outcomes and maps failures to toolError', async () => {
    const listeners = new Set<() => void>();
    let snap = {
      query: { requestId: 1, status: 'success' as 'success' | 'loading' },
      result: { id: 1 },
    };
    const fakeRuntime = {
      getSnapshot: () => snap as never,
      subscribe: (fn: () => void) => {
        listeners.add(fn);
        return () => listeners.delete(fn);
      },
    };

    // Pre-aborted signal returns aborted immediately without invoking trigger.
    const preAborted = new AbortController();
    preAborted.abort();
    const triggerSpy = vi.fn();
    const preOutcome = await waitForRuntimeQueryOutcome(
      fakeRuntime,
      triggerSpy,
      { signal: preAborted.signal },
    );
    expect(preOutcome.status).toBe('aborted');
    expect(triggerSpy).not.toHaveBeenCalled();
    expect(waitFailureError(preOutcome, 'Record query')).toMatchObject({
      ok: false,
      code: 'aborted',
    });

    // Mid-flight abort stops waiting and reports aborted.
    const midAbort = new AbortController();
    const midPromise = waitForRuntimeQueryOutcome(
      fakeRuntime,
      () => {
        snap = {
          query: { requestId: 2, status: 'loading' },
          result: snap.result,
        };
        listeners.forEach(fn => fn());
      },
      { signal: midAbort.signal, timeoutMs: 5_000 },
    );
    midAbort.abort();
    const midOutcome = await midPromise;
    expect(midOutcome.status).toBe('aborted');

    // Timeout returns timed_out and maps to timeout error.
    const timeoutOutcome = await waitForRuntimeQueryOutcome(
      fakeRuntime,
      () => {
        snap = {
          query: { requestId: 3, status: 'loading' },
          result: snap.result,
        };
        listeners.forEach(fn => fn());
      },
      { signal: new AbortController().signal, timeoutMs: 15 },
    );
    expect(timeoutOutcome.status).toBe('timed_out');
    expect(waitFailureError(timeoutOutcome, 'Analysis query')).toMatchObject({
      ok: false,
      code: 'timeout',
    });

    // Settled returns null failure.
    const settledOutcome = await waitForRuntimeQueryOutcome(
      fakeRuntime,
      () => {
        snap = {
          query: { requestId: 4, status: 'success' },
          result: { id: 2 },
        };
        listeners.forEach(fn => fn());
      },
      { signal: new AbortController().signal },
    );
    expect(settledOutcome.status).toBe('settled');
    expect(waitFailureError(settledOutcome, 'Record query')).toBeNull();
  });

  it('aborts view_query and open_ad_hoc instead of returning ok: true with stale rows', async () => {
    const def = ordersDefinition();
    const pendingResolvers: Array<() => void> = [];
    const slowSource = {
      ...memorySource([{ id: '1', status: 'PAID', amount: 10 }]),
      paged: () =>
        new Promise<{
          total: number;
          exact: boolean;
          list: Record<string, unknown>[];
        }>(resolve => {
          pendingResolvers.push(() =>
            resolve({
              total: 1,
              exact: true,
              list: [{ id: '1', status: 'PAID', amount: 10 }],
            }),
          );
        }),
    };
    const engine = new ViewEngine({
      resources: [{ definition: def, source: slowSource }],
      store: new MemoryViewStore(),
    });
    const rt = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    });
    if (rt.kind !== 'record') throw new Error('expected record');
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const selectSpy = vi.spyOn(rt, 'select');
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-slow',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const viewQuery = tools.find(t => t.name === 'view_query')!;
    const viewExplore = tools.find(t => t.name === 'view_explore')!;

    // Abort mid-flight on view_query: must return aborted and NOT run selection patch.
    const ac = new AbortController();
    const queryPromise = viewQuery.execute(
      {
        targetId: 'rec-slow',
        refresh: true,
        record: { selection: { mode: 'replace', keys: ['1'] } },
      },
      { signal: ac.signal },
    ) as Promise<Record<string, unknown>>;
    await Promise.resolve();
    ac.abort();
    const queryResult = await queryPromise;
    expect(queryResult).toMatchObject({ ok: false, code: 'aborted' });
    expect(selectSpy).not.toHaveBeenCalled();

    // Abort mid-flight on headless open_ad_hoc: must return aborted.
    const adHocAc = new AbortController();
    const adHocPromise = viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          showInWorkbench: false,
          config: { pageSize: 10 },
        },
      },
      { signal: adHocAc.signal },
    ) as Promise<Record<string, unknown>>;
    await Promise.resolve();
    adHocAc.abort();
    const adHocResult = await adHocPromise;
    expect(adHocResult).toMatchObject({ ok: false, code: 'aborted' });

    pendingResolvers.forEach(fn => fn());
    engine.dispose();
  });
});
