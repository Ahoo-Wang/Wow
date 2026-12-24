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

import { describe, expect, it } from 'vitest';
import { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormToolHandle,
} from '../../src/view/index.js';
import {
  contentUrlProblem,
  contentUrlRuleOf,
} from '../../src/view/contentUrls.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(overrides?: {
  aborted?: boolean;
  callId?: string;
  turnId?: string;
  confirmedAt?: number;
}): ToolCallContext {
  const controller = new AbortController();
  if (overrides?.aborted) controller.abort();
  return {
    signal: controller.signal,
    ...(overrides?.callId ? { callId: overrides.callId } : {}),
    ...(overrides?.turnId ? { turnId: overrides.turnId } : {}),
    ...(overrides?.confirmedAt !== undefined
      ? { confirmedAt: overrides.confirmedAt }
      : {}),
  };
}

describe('tools behavioral security coverage for URL guards, sensitivity, quiet wait, and redaction', () => {
  it('rejects unsafe URLs on dashboard image, links, and markdown content panels while allowing safe URLs', async () => {
    const rule = contentUrlRuleOf([
      'https://example.com',
      'http://localhost:8080',
    ]);
    for (const ok of [
      'https://example.com/a.png',
      'http://localhost:8080/docs',
      '/orders/123',
      './guide.md',
      '../parent',
      '#section-1',
    ]) {
      expect(contentUrlProblem(ok, rule)).toBeNull();
    }
    for (const bad of [
      'javascript:alert(1)',
      'java\tscript:alert(1)',
      'vbscript:msgbox(1)',
      'data:text/html,<script>alert(1)</script>',
      'data:image/svg+xml,<svg onload=alert(1)>',
      '//evil.example/x.png',
      '/\\evil.example/x.png',
      '\\/evil.example/x.png',
      '\\\\evil.example/x.png',
      '\\evil',
      '',
    ]) {
      expect(contentUrlProblem(bad, rule)).not.toBeNull();
    }

    const engine = new ViewEngine({
      resources: [
        { definition: ordersDefinition(), source: memorySource([]) },
        {
          definition: {
            id: 'dash-xss',
            title: 'XSS Guard Board',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const boardRt = await engine.open('system:dash-xss:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-xss',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
      editable: true,
    });
    const dashCtrl = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowedContentOrigins: ['https://example.com'],
    }).find(t => t.name === 'dashboard_control')!;

    // Image panel: reject javascript:, data:text/html, data:image/svg+xml in src & href
    for (const badUrl of [
      'javascript:alert(1)',
      'vbscript:msgbox(1)',
      'data:text/html,<script>alert(1)</script>',
      'data:image/svg+xml,<svg onload=alert(1)>',
    ]) {
      expect(
        (
          (await dashCtrl.execute(
            {
              targetId: 'dash-xss',
              action: 'add_panel',
              panelSpec: { kind: 'image', src: badUrl, alt: 'Bad' },
            },
            callCtx(),
          )) as ToolJsonObject
        ).code,
      ).toBe('invalid_arguments');

      expect(
        (
          (await dashCtrl.execute(
            {
              targetId: 'dash-xss',
              action: 'add_panel',
              panelSpec: {
                kind: 'image',
                src: 'https://example.com/ok.png',
                href: badUrl,
              },
            },
            callCtx(),
          )) as ToolJsonObject
        ).code,
      ).toBe('invalid_arguments');

      // Links panel
      expect(
        (
          (await dashCtrl.execute(
            {
              targetId: 'dash-xss',
              action: 'add_panel',
              panelSpec: {
                kind: 'links',
                title: 'Links',
                items: [{ label: 'Bad', href: badUrl }],
              },
            },
            callCtx(),
          )) as ToolJsonObject
        ).code,
      ).toBe('invalid_arguments');

      // Markdown panel link (a space written %20, so it stays a link)
      expect(
        (
          (await dashCtrl.execute(
            {
              targetId: 'dash-xss',
              action: 'add_panel',
              panelSpec: {
                kind: 'markdown',
                content: `[Click](${badUrl.replace(/ /g, '%20')})`,
              },
            },
            callCtx(),
          )) as ToolJsonObject
        ).code,
      ).toBe('invalid_arguments');
    }

    // Raw HTML in markdown is never drawn as an element, so its href is no
    // link; a reference definition's destination is checked like any link.
    expect(
      (await dashCtrl.execute(
        {
          targetId: 'dash-xss',
          action: 'add_panel',
          panelSpec: {
            kind: 'markdown',
            content: '<a href="javascript:alert(1)">x</a>',
          },
        },
        callCtx(),
      )) as ToolJsonObject,
    ).toMatchObject({ ok: true });
    expect(
      (
        (await dashCtrl.execute(
          {
            targetId: 'dash-xss',
            action: 'add_panel',
            panelSpec: {
              kind: 'markdown',
              content: '[x][r]\n\n[r]: javascript:alert(1)',
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // Safe panels succeed, and update_panel still enforces URL validation
    const safeImg = (await dashCtrl.execute(
      {
        targetId: 'dash-xss',
        action: 'add_panel',
        panelSpec: {
          kind: 'image',
          src: 'https://example.com/ok.png',
          alt: 'OK',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(safeImg.ok).toBe(true);
    const safeLinks = (await dashCtrl.execute(
      {
        targetId: 'dash-xss',
        action: 'add_panel',
        panelSpec: {
          kind: 'links',
          title: 'Docs',
          items: [{ label: 'Home', href: '/docs#intro' }],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(safeLinks.ok).toBe(true);
    const safeMd = (await dashCtrl.execute(
      {
        targetId: 'dash-xss',
        action: 'add_panel',
        panelSpec: {
          kind: 'markdown',
          content: 'See [guide](https://example.com/guide) or [top](#top).',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(safeMd.ok).toBe(true);

    // update_panel rejects unsafe URL injection into existing panel
    expect(
      (
        (await dashCtrl.execute(
          {
            targetId: 'dash-xss',
            action: 'update_panel',
            panelId: safeMd.panelId as string,
            panelSpec: { content: '![x](data:image/svg+xml,<svg/>)' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // add_panel & update_panel reject unsafe click.url (javascript: and scheme-relative /\)
    expect(
      (
        (await dashCtrl.execute(
          {
            targetId: 'dash-xss',
            action: 'add_panel',
            panelSpec: {
              kind: 'image',
              src: 'https://example.com/ok.png',
              click: { kind: 'url', url: 'javascript:alert(1)' },
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await dashCtrl.execute(
          {
            targetId: 'dash-xss',
            action: 'update_panel',
            panelId: safeImg.panelId as string,
            panelSpec: { click: { kind: 'url', url: '/\\evil.example/x' } },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    const safeView = (await dashCtrl.execute(
      {
        targetId: 'dash-xss',
        action: 'add_panel',
        panelSpec: {
          kind: 'view',
          instanceId: 'system:orders:all',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(safeView.ok).toBe(true);
    expect(
      (
        (await dashCtrl.execute(
          {
            targetId: 'dash-xss',
            action: 'update_panel',
            panelId: safeView.panelId as string,
            panelSpec: {
              click: { kind: 'url', url: 'https://example.com/item' },
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    engine.dispose();
  });

  it('prioritizes explicit FormFieldDescriptor.sensitive=true on neutrally named fields across inspect, prefill, and submit', async () => {
    const registry = createViewToolRegistry();
    const values: Record<string, unknown> = {
      title: 'Greeting',
      templateBody: 'Bearer sk-live-super-secret',
    };
    const handle: FormToolHandle = {
      formId: 'f-sensitive',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'f-sensitive',
        sessionId: 's-sens',
        title: 'Template Config',
        mode: 'edit',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'title',
            label: 'Title',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
          {
            // Neutrally named field (matches NO secret regex), explicitly flagged sensitive: true
            path: 'templateBody',
            label: 'Template Body',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
            sensitive: true,
          },
        ],
        values: { ...values },
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: patch => {
        const applied = Object.entries(patch.values).map(([path, value]) => {
          values[path] = value;
          return { path, value };
        });
        return {
          applied,
          skipped: [],
          rejected: [],
          valid: true,
          dirtyFields: applied.map(item => item.path),
          fieldErrors: {},
          formErrors: [],
        };
      },
      submit: () => Promise.resolve({ ok: true }),
    };
    registry.registerForm(handle);

    const tools = createViewEngineTools({
      registry,
      profile: 'operator',
      submitPolicy: { enabled: true, allowedFormIds: ['f-sensitive'] },
    });
    const inspectF = tools.find(t => t.name === 'form_inspect')!;
    const prefillF = tools.find(t => t.name === 'form_prefill')!;
    const submitF = tools.find(t => t.name === 'form_submit')!;

    // 1. form_inspect redacts templateBody even though its name has no secret keywords
    const inspected = (await inspectF.execute(
      { formId: 'f-sensitive' },
      callCtx(),
    )) as ToolJsonObject;
    const fields = inspected.fields as {
      path: string;
      value: unknown;
      sensitive: boolean;
      redacted: boolean;
      hasValue: boolean;
    }[];
    const tpl = fields.find(f => f.path === 'templateBody')!;
    expect(tpl.sensitive).toBe(true);
    expect(tpl.redacted).toBe(true);
    expect(tpl.value).toBeNull();
    expect(tpl.hasValue).toBe(true);
    expect(fields.find(f => f.path === 'title')?.value).toBe('Greeting');

    // 2. form_prefill rejects templateBody with reason='sensitive' while applying non-sensitive fields
    const prefilled = (await prefillF.execute(
      {
        formId: 'f-sensitive',
        values: { title: 'Updated', templateBody: 'injected' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(prefilled.ok).toBe(true);
    expect(prefilled.rejected as { path: string; reason: string }[]).toEqual([
      expect.objectContaining({ path: 'templateBody', reason: 'sensitive' }),
    ]);
    expect(values.templateBody).toBe('Bearer sk-live-super-secret');
    expect(values.title).toBe('Updated');

    // 3. form_submit blocks precheck & execute, and omits templateBody from confirmation lines
    const pre = await submitF.precheck!({ formId: 'f-sensitive' });
    expect(pre).toEqual(expect.objectContaining({ allowed: false }));
    const prompt = await submitF.confirmation!(
      { formId: 'f-sensitive' },
      callCtx({ callId: 'c-sens' }),
    );
    expect(prompt.lines.some(l => l.label === 'Template Body')).toBe(false);
    const subRes = (await submitF.execute(
      { formId: 'f-sensitive' },
      callCtx({ callId: 'c-sens', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(subRes.code).toBe('forbidden');
  });

  it('waits for async result change in quiet mode instead of resolving immediately on synchronous requestId bump', async () => {
    const prevResult = {
      data: {
        kind: 'record' as const,
        view: { rows: [] as { key: string; data: { id: string } }[] },
      },
    };
    const nextResult = {
      data: {
        kind: 'record' as const,
        view: { rows: [{ key: '1', data: { id: '1' } }] },
      },
    };
    let snap = {
      query: { status: 'success' as const, requestId: 1 },
      result: prevResult,
    };
    const listeners = new Set<() => void>();
    const fakeRuntime = {
      getSnapshot: () => snap,
      subscribe: (fn: () => void) => {
        listeners.add(fn);
        return () => listeners.delete(fn);
      },
    };
    const emit = () => {
      for (const fn of listeners) fn();
    };

    const settledPromise = waitForRuntimeQueryOutcome(
      fakeRuntime as never,
      () => {
        // Mirrors ViewRuntime.execute({ quiet: true }): bumps requestId synchronously
        // while keeping status='success' and prevResult until async fetch completes.
        snap = {
          query: { status: 'success', requestId: 2 },
          result: prevResult,
        };
        emit();
        setTimeout(() => {
          snap = {
            query: { status: 'success', requestId: 2 },
            result: nextResult,
          };
          emit();
        }, 20);
      },
      { quiet: true, signal: callCtx().signal, timeoutMs: 2_000 },
    );

    const settled = await settledPromise;
    expect(settled.state.result).toBe(nextResult);
  });

  it('fails closed with stale_confirmation on missing, expired, or pre-prompt confirmedAt across all 3 write tools', async () => {
    let clock = 10_000;
    const store = new MemoryViewStore({
      permissions: () => ({
        createPersonal: true,
        createShared: false,
        editSystem: false,
        setDefault: true,
        reorder: true,
        instance: () => ({
          save: true,
          rename: true,
          delete: true,
          changeAudience: true,
        }),
      }),
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
      ],
      store,
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    const declared = actions([
      { id: 'ping', label: 'Ping', run: () => Promise.resolve() },
    ]);
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-failclosed',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: declared,
    });
    const formHandle: FormToolHandle = {
      formId: 'f-fc',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'f-fc',
        sessionId: 's-fc',
        title: 'Fail Closed Form',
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
            path: 'note',
            label: 'Note',
            type: 'string',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
          },
        ],
        values: { note: 'ok' },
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
      submit: () => Promise.resolve({ ok: true }),
    };
    registry.registerForm(formHandle);

    const tools = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      viewManagePolicy: { enabled: true },
      submitPolicy: { enabled: true, allowedFormIds: ['f-fc'] },
      actionPolicy: { enabled: true, allowedActions: ['ping'] },
    });
    const query = tools.find(t => t.name === 'view_query')!;
    const manage = tools.find(t => t.name === 'view_manage')!;
    const submit = tools.find(t => t.name === 'form_submit')!;
    const runAction = tools.find(t => t.name === 'view_run_action')!;
    await query.execute(
      { targetId: 'rec-failclosed', refresh: true },
      callCtx(),
    );

    // 1. Missing snapshot fails closed on all 3 tools
    expect(
      (
        (await submit.execute(
          { formId: 'f-fc' },
          callCtx({ callId: 'no-snap', confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');
    expect(
      (
        (await runAction.execute(
          { actionId: 'ping', place: 'row', rowKeys: ['o1'] },
          callCtx({ callId: 'no-snap', confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');
    expect(
      (
        (await manage.execute(
          { action: 'save_as', title: 'X', audience: 'personal' },
          callCtx({ callId: 'no-snap', confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');

    // 2. confirmedAt < shownAt fails closed on all 3 tools
    await submit.confirmation!(
      { formId: 'f-fc' },
      callCtx({ callId: 'pre-t' }),
    );
    expect(
      (
        (await submit.execute(
          { formId: 'f-fc' },
          callCtx({ callId: 'pre-t', confirmedAt: clock - 1 }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');
    await runAction.confirmation!(
      { actionId: 'ping', place: 'row', rowKeys: ['o1'] },
      callCtx({ callId: 'pre-t' }),
    );
    expect(
      (
        (await runAction.execute(
          { actionId: 'ping', place: 'row', rowKeys: ['o1'] },
          callCtx({ callId: 'pre-t', confirmedAt: clock - 1 }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');
    await manage.confirmation!(
      { action: 'save_as', title: 'X', audience: 'personal' },
      callCtx({ callId: 'pre-t' }),
    );
    expect(
      (
        (await manage.execute(
          { action: 'save_as', title: 'X', audience: 'personal' },
          callCtx({ callId: 'pre-t', confirmedAt: clock - 1 }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');

    // 3. Expired snapshot (> 10 min TTL) fails closed on all 3 tools
    await submit.confirmation!(
      { formId: 'f-fc' },
      callCtx({ callId: 'exp-t' }),
    );
    await runAction.confirmation!(
      { actionId: 'ping', place: 'row', rowKeys: ['o1'] },
      callCtx({ callId: 'exp-t' }),
    );
    await manage.confirmation!(
      { action: 'save_as', title: 'X', audience: 'personal' },
      callCtx({ callId: 'exp-t' }),
    );
    clock += 11 * 60 * 1000;
    expect(
      (
        (await submit.execute(
          { formId: 'f-fc' },
          callCtx({ callId: 'exp-t', confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');
    expect(
      (
        (await runAction.execute(
          { actionId: 'ping', place: 'row', rowKeys: ['o1'] },
          callCtx({ callId: 'exp-t', confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');
    expect(
      (
        (await manage.execute(
          { action: 'save_as', title: 'X', audience: 'personal' },
          callCtx({ callId: 'exp-t', confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('stale_confirmation');

    engine.dispose();
  });

  it('redacts confidential and sensitive-named fields in view_explore(action="export_csv") preview', async () => {
    const def: DataViewDefinition = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'nationalId',
          label: 'National ID',
          kind: 'string',
          sensitivity: { level: 'confidential', comparable: false },
        },
        {
          name: 'apiToken',
          label: 'API Token',
          kind: 'string',
        },
      ],
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({
            table: {
              columns: [
                { field: 'id' },
                { field: 'nationalId' },
                { field: 'apiToken' },
              ],
            },
          }),
        },
        {
          id: 'ana',
          title: 'Ana',
          config: analysisConfig({
            groups: [
              {
                alias: 'nationalId',
                field: 'nationalId',
                type: AggregationGroupType.TERMS,
              },
            ],
          }),
        },
      ],
      analysis: {
        count: true,
        fields: [
          {
            field: 'nationalId',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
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
              amount: 100,
              nationalId: 'ID-999-SECRET',
              apiToken: 'tok-live-123',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const anaRt = await engine.open('system:orders:ana');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-csv',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-csv',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const query = tools.find(t => t.name === 'view_query')!;
    const explore = tools.find(t => t.name === 'view_explore')!;

    await query.execute({ targetId: 'rec-csv', refresh: true }, callCtx());
    const recCsv = (await explore.execute(
      { targetId: 'rec-csv', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(recCsv.ok).toBe(true);
    const recPreview = (recCsv.preview as string[]).join('\n');
    expect(recPreview).not.toContain('ID-999-SECRET');
    expect(recPreview).not.toContain('tok-live-123');
    expect(recPreview).toContain(REDACTED_VALUE);

    await query.execute({ targetId: 'ana-csv', refresh: true }, callCtx());
    const anaCsv = (await explore.execute(
      { targetId: 'ana-csv', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaCsv.ok).toBe(true);
    const anaPreview = (anaCsv.preview as string[]).join('\n');
    expect(anaPreview).not.toContain('ID-999-SECRET');
    expect(anaPreview).toContain(REDACTED_VALUE);

    engine.dispose();
  });
});
