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

import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { describe, expect, it } from 'vitest';
import {
  emptyDashboardConfig,
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewRuntime,
  type DashboardDefinition,
  type DashboardRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormSnapshot,
  type FormToolHandle,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return {
    signal: controller.signal,
    turnId: 'turn-empty-inspect',
    callId: 'call-empty-inspect',
  };
}

function makeFormHandle(formId: string, open = true): FormToolHandle {
  const snap: FormSnapshot = {
    formId,
    sessionId: `sess-${formId}`,
    title: `Form ${formId}`,
    commandName: 'createOrder',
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
        path: 'customerName',
        label: 'Customer',
        type: 'string',
        required: true,
        visible: true,
        readOnly: false,
        disabled: false,
        sensitive: false,
      },
    ],
    values: { customerName: 'Ada' },
    fieldErrors: {},
    formErrors: [],
  };
  return {
    formId,
    isOpen: () => open,
    snapshot: () => snap,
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
    submit: () => Promise.resolve({ ok: true }),
  };
}

describe('form_inspect and view_inspect empty-state probes', () => {
  it('returns ok: true empty-state observation for parameterless form_inspect({}) and preserves not_found for explicit formId', async () => {
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const formInspect = tools.find(t => t.name === 'form_inspect')!;

    expect(formInspect.description).toContain('hasOpenForm: false');

    // 1. Empty registry, parameterless probe -> ok: true empty-state observation
    const emptyRes = (await formInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyRes.ok).toBe(true);
    expect(emptyRes.hasOpenForm).toBe(false);
    expect(emptyRes.openForms).toEqual([]);
    expect(typeof emptyRes.hint).toBe('string');
    expect(String(emptyRes.hint).length).toBeGreaterThan(0);
    expect(String(emptyRes.hint)).toContain('form_prefill');
    expect(String(emptyRes.hint)).toContain('form_submit');

    // Parameterless probe with includeHidden still returns empty state
    const hiddenProbe = (await formInspect.execute(
      { includeHidden: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(hiddenProbe.ok).toBe(true);
    expect(hiddenProbe.hasOpenForm).toBe(false);
    expect(hiddenProbe.openForms).toEqual([]);

    // 2. Closed form only (no open form) -> still empty-state observation
    const unregClosed = registry.registerForm(
      makeFormHandle('closed-1', false),
    );
    const closedOnlyRes = (await formInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(closedOnlyRes.ok).toBe(true);
    expect(closedOnlyRes.hasOpenForm).toBe(false);
    expect(closedOnlyRes.openForms).toEqual([]);
    unregClosed();

    // 3. Explicit formId on empty registry -> ok: false, code: 'not_found'
    const missingRes = (await formInspect.execute(
      { formId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingRes.ok).toBe(false);
    expect(missingRes.code).toBe('not_found');
    expect(missingRes.message).toContain('missing');
    expect(missingRes.openForms).toEqual([]);

    // Explicit empty-string formId on empty registry -> ok: false, code: 'not_found'
    const emptyIdRes = (await formInspect.execute(
      { formId: '' },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyIdRes.ok).toBe(false);
    expect(emptyIdRes.code).toBe('not_found');
    expect(emptyIdRes.message).toBe('Open form "" was not found.');

    // Non-undefined non-string formId on empty registry -> ok: false, code: 'not_found'
    const badTypeIdRes = (await formInspect.execute(
      { formId: 123 as never },
      callCtx(),
    )) as ToolJsonObject;
    expect(badTypeIdRes.ok).toBe(false);
    expect(badTypeIdRes.code).toBe('not_found');

    // 4. Active form registered -> ok: true, hasOpenForm: true + existing fields intact
    const unregOpen1 = registry.registerForm(makeFormHandle('open-1', true));
    const activeRes = (await formInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(activeRes.ok).toBe(true);
    expect(activeRes.hasOpenForm).toBe(true);
    expect((activeRes.form as ToolJsonObject).formId).toBe('open-1');
    expect(activeRes.openForms).toEqual([
      expect.objectContaining({ formId: 'open-1', active: true }),
    ]);
    expect(Array.isArray(activeRes.fields)).toBe(true);
    expect(activeRes.outputTruncated).toBe(false);

    // Explicit invalid formId on non-empty registry -> ok: false, code: 'not_found' with openForms
    const missingNonEmpty = (await formInspect.execute(
      { formId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingNonEmpty.ok).toBe(false);
    expect(missingNonEmpty.code).toBe('not_found');
    expect(missingNonEmpty.openForms).toEqual([
      { formId: 'open-1', title: 'Form open-1' },
    ]);

    // 5. Multiple open forms with omitted formId -> resolves topmost open form unchanged
    const unregOpen2 = registry.registerForm(makeFormHandle('open-2', true));
    const multiRes = (await formInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(multiRes.ok).toBe(true);
    expect(multiRes.hasOpenForm).toBe(true);
    expect((multiRes.form as ToolJsonObject).formId).toBe('open-2');
    expect(multiRes.openForms).toHaveLength(2);

    unregOpen2();
    unregOpen1();
  });

  it('returns ok: true empty-state observation for parameterless view_inspect({}) and preserves not_found / ambiguous behavior', async () => {
    const def = ordersDefinition();
    const dashDef: DashboardDefinition = {
      id: 'ops-board',
      kind: 'dashboard',
      title: 'Ops Board',
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              status: 'open',
              amount: 120,
              createdAt: '2026-10-01T00:00:00Z',
            },
          ]),
        },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
    });

    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const viewInspect = tools.find(t => t.name === 'view_inspect')!;

    expect(viewInspect.description).toContain('hasActiveSurface: false');

    // 1. Empty registry, parameterless probe -> ok: true empty-state observation
    const emptyRes = (await viewInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyRes.ok).toBe(true);
    expect(emptyRes.hasActiveSurface).toBe(false);
    expect(emptyRes.availableTargetIds).toEqual([]);
    expect(typeof emptyRes.hint).toBe('string');
    expect(String(emptyRes.hint).length).toBeGreaterThan(0);
    expect(String(emptyRes.hint)).toContain('catalog_discover');
    expect(String(emptyRes.hint)).toContain('wow_query');
    expect(String(emptyRes.hint)).toContain('wow_aggregate');

    // Parameterless probe with include/rowLimit (no targetId or panelId) -> still empty state
    const emptyWithOptions = (await viewInspect.execute(
      { include: ['data'], rowLimit: 5 },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyWithOptions.ok).toBe(true);
    expect(emptyWithOptions.hasActiveSurface).toBe(false);
    expect(emptyWithOptions.availableTargetIds).toEqual([]);

    // 2. Explicit targetId / panelId on empty registry -> ok: false, code: 'not_found'
    const missingTarget = (await viewInspect.execute(
      { targetId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingTarget.ok).toBe(false);
    expect(missingTarget.code).toBe('not_found');

    const emptyTargetId = (await viewInspect.execute(
      { targetId: '' },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyTargetId.ok).toBe(false);
    expect(emptyTargetId.code).toBe('not_found');

    const panelOnly = (await viewInspect.execute(
      { panelId: 'p1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(panelOnly.ok).toBe(false);
    expect(panelOnly.code).toBe('not_found');

    const bothExplicit = (await viewInspect.execute(
      { targetId: 'missing', panelId: 'p1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(bothExplicit.ok).toBe(false);
    expect(bothExplicit.code).toBe('not_found');

    // 3. Active record surface -> ok: true, hasActiveSurface: true + existing fields intact
    const recRt = engine.create(def.id, {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    }) as RecordViewRuntime;
    const unregRec = registry.registerSurface({
      kind: 'record',
      targetId: 'orders-rec',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    const recRes = (await viewInspect.execute({}, callCtx())) as ToolJsonObject;
    expect(recRes.ok).toBe(true);
    expect(recRes.hasActiveSurface).toBe(true);
    expect(recRes.kind).toBe('record');
    expect((recRes.target as ToolJsonObject).targetId).toBe('orders-rec');
    expect(Array.isArray(recRes.targets)).toBe(true);

    // Explicit invalid targetId on non-empty registry -> ok: false, code: 'not_found'
    const missingNonEmpty = (await viewInspect.execute(
      { targetId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingNonEmpty.ok).toBe(false);
    expect(missingNonEmpty.code).toBe('not_found');
    expect(missingNonEmpty.availableTargetIds).toEqual(['orders-rec']);

    // 4. Ambiguous multi-surface (two top-tier workbench surfaces, no explicit focus) -> ambiguous
    const anaRt = engine.create(def.id, {
      title: 'Orders Analysis',
      audience: 'personal',
      config: analysisConfig(),
    }) as AnalysisViewRuntime;
    const unregAna = registry.registerSurface({
      kind: 'analysis',
      targetId: 'orders-ana',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
    });
    const ambiguousRes = (await viewInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(ambiguousRes.ok).toBe(false);
    expect(ambiguousRes.code).toBe('ambiguous');
    expect(ambiguousRes.availableTargetIds).toEqual([
      'orders-rec',
      'orders-ana',
    ]);

    // Explicit targetId resolves analysis surface with hasActiveSurface: true
    const anaRes = (await viewInspect.execute(
      { targetId: 'orders-ana' },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaRes.ok).toBe(true);
    expect(anaRes.hasActiveSurface).toBe(true);
    expect(anaRes.kind).toBe('analysis');

    // 5. Dashboard surface also returns hasActiveSurface: true
    const dashRt = engine.create(dashDef.id, {
      title: 'Ops Board',
      audience: 'personal',
      config: emptyDashboardConfig(),
    }) as DashboardRuntime;
    const unregDash = registry.registerSurface({
      kind: 'dashboard',
      targetId: 'ops-dash',
      surfaceRole: 'modal',
      engine,
      runtime: dashRt,
    });
    const dashRes = (await viewInspect.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRes.ok).toBe(true);
    expect(dashRes.hasActiveSurface).toBe(true);
    expect(dashRes.kind).toBe('dashboard');

    unregDash();
    unregAna();
    unregRec();
    engine.dispose();
  });
});
