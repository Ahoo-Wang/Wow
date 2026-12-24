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
  ToolConfirmDecision,
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import { createViewRunActionTool } from '../../src/view/runAction.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import type {
  FormPrefillPatch,
  FormSnapshot,
  FormSubmitPolicy,
  FormSubmitResult,
  FormToolHandle,
  ViewActionPolicy,
} from '../../src/view/types.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function asDecision(decision: ToolConfirmDecision): {
  readonly allowed: boolean;
  readonly reason?: string;
} {
  return typeof decision === 'boolean' ? { allowed: decision } : decision;
}

describe('prefillForm, submitForm, and runAction coverage', () => {
  function buildFormHandle(
    overrides: Partial<FormSnapshot> = {},
    extra: Partial<FormToolHandle> = {},
  ): FormToolHandle {
    const snap: FormSnapshot = {
      formId: 'f-1',
      sessionId: 'sess-1',
      title: 'Create Order',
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
      formErrors: [],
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
      ...overrides,
    };
    return {
      formId: snap.formId,
      isOpen: () => true,
      snapshot: () => snap,
      prefill: vi.fn(async (patch: FormPrefillPatch) => ({
        applied: Object.entries(patch.values).map(([path, value]) => ({
          path,
          value,
        })),
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: Object.keys(patch.values),
        fieldErrors: {},
        formErrors: [],
      })),
      validate: vi.fn(async () => []),
      submit: vi.fn(async (): Promise<FormSubmitResult> => ({
        ok: true,
        aggregateId: 'ord-1',
        message: 'Created',
        data: { id: 'ord-1' },
      })),
      ...extra,
    };
  }

  it('covers prefillForm multi_enum validation, empty/missing values, formId not_found, submitting conflict, and labels forwarding', async () => {
    const registry = createViewToolRegistry();
    const prefillTool = createViewEngineTools({ registry }).find(
      t => t.name === 'form_prefill',
    )!;

    // Empty or missing values -> invalid_arguments
    expect(
      ((await prefillTool.execute({ values: {} }, callCtx())) as ToolJsonObject)
        .code,
    ).toBe('invalid_arguments');
    expect(
      ((await prefillTool.execute({}, callCtx())) as ToolJsonObject).code,
    ).toBe('invalid_arguments');

    // formId not found -> specific message
    const missingId = (await prefillTool.execute(
      { formId: 'ghost-form', values: { a: 1 } },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingId.code).toBe('not_found');
    expect(String(missingId.message)).toContain('ghost-form');

    // submitting: true -> conflict
    const unregSub = registry.registerForm(
      buildFormHandle({ formId: 'f-sub', submitting: true }),
    );
    const conflict = (await prefillTool.execute(
      { formId: 'f-sub', values: { note: 'x' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(conflict.code).toBe('conflict');
    unregSub();

    // multi_enum (non-array, invalid/disabled option, valid array), enum with empty options, and labels forwarding
    const prefillFn = vi.fn(
      async (patch: { values: Record<string, ToolJsonObject[string]> }) => ({
        applied: Object.entries(patch.values).map(([path, value]) => ({
          path,
          value,
        })),
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: Object.keys(patch.values),
        fieldErrors: {},
        formErrors: [],
      }),
    );
    const handle = buildFormHandle(
      {
        formId: 'f-opts',
        fields: [
          {
            path: 'tags',
            label: 'Tags',
            type: 'multi_enum',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
            options: [
              { value: 'a', label: 'A' },
              { value: 'b', label: 'B', disabled: true },
            ],
          },
          {
            path: 'freeEnum',
            label: 'Free Enum',
            type: 'enum',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
            options: [],
          },
        ],
      },
      { prefill: prefillFn },
    );
    const unregOpts = registry.registerForm(handle);

    // multi_enum with non-array -> invalid_option
    const nonArr = (await prefillTool.execute(
      { formId: 'f-opts', values: { tags: 'a' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(nonArr.ok).toBe(true);
    expect((nonArr.rejected as ToolJsonObject[])[0].reason).toBe(
      'invalid_option',
    );

    // multi_enum with disabled option 'b' -> invalid_option
    const disabledOpt = (await prefillTool.execute(
      { formId: 'f-opts', values: { tags: ['a', 'b'] } },
      callCtx(),
    )) as ToolJsonObject;
    expect((disabledOpt.rejected as ToolJsonObject[])[0].reason).toBe(
      'invalid_option',
    );

    // valid multi_enum + enum with empty options + labels forwarded
    const validPrefill = (await prefillTool.execute(
      {
        formId: 'f-opts',
        values: { tags: ['a'], freeEnum: 'anything' },
        labels: { tags: ['A'] },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(validPrefill.ok).toBe(true);
    expect(prefillFn).toHaveBeenCalledWith(
      {
        values: { tags: ['a'], freeEnum: 'anything' },
        labels: { tags: ['A'] },
      },
      expect.objectContaining({ overwriteDirty: false, validate: true }),
    );
    unregOpts();
  });

  it('covers submitForm all gate failures, policy.canSubmit variants, confirmation line formatting/capping, disabled policy, and success/error result fields', async () => {
    const registry = createViewToolRegistry();
    let clock = 1000;
    const basePolicy: FormSubmitPolicy = {
      enabled: true,
      allowedCommands: ['sales.CreateOrder'],
      allowedFormIds: ['f-1'],
    };

    // 1. Policy disabled -> precheck & execute both reject
    const disabledTool = createFormSubmitTool({
      registry,
      policy: { enabled: false },
      now: () => clock,
    });
    expect(
      asDecision(await disabledTool.precheck!({}, callCtx())).allowed,
    ).toBe(false);
    expect(
      (
        (await disabledTool.execute(
          {},
          callCtx({ confirmedAt: 1000 }),
        )) as ToolJsonObject
      ).code,
    ).toBe('forbidden');

    // 2. No open form -> precheck(with formId), confirmation(no formId), execute(no formId)
    const submitTool = createFormSubmitTool({
      registry,
      policy: basePolicy,
      now: () => clock,
    });
    expect(
      asDecision(await submitTool.precheck!({ formId: 'missing' }, callCtx()))
        .reason,
    ).toContain('missing');
    const noFormPrompt = (await submitTool.confirmation!(
      {},
      callCtx(),
    )) as ToolConfirmationPrompt;
    expect(noFormPrompt.tone).toBe('danger');
    const noFormExec = (await submitTool.execute(
      {},
      callCtx({ confirmedAt: 1000 }),
    )) as ToolJsonObject;
    expect(noFormExec.code).toBe('not_found');

    // 3. Evaluate all submit gates via precheck
    // 3a. closes between resolveForm and evaluateSubmitGates
    let openCount = 0;
    const closingHandle = buildFormHandle(
      { formId: 'f-close' },
      {
        isOpen: () => {
          openCount += 1;
          return openCount <= 2; // true during resolveForm (openEntries + found), false in evaluateSubmitGates
        },
      },
    );
    let unreg = registry.registerForm(closingHandle);
    expect(
      asDecision(await submitTool.precheck!({ formId: 'f-close' }, callCtx()))
        .reason,
    ).toContain('no longer open');
    unreg();

    // 3b. not whitelisted
    unreg = registry.registerForm(
      buildFormHandle({ formId: 'f-unlisted', commandName: 'other.Cmd' }),
    );
    expect(
      asDecision(
        await submitTool.precheck!({ formId: 'f-unlisted' }, callCtx()),
      ).reason,
    ).toContain('not whitelisted');
    unreg();

    // 3c. readOnly, submitting, requiresManualHandling, submitBlockedReason
    for (const [override, substr] of [
      [{ readOnly: true }, 'read-only'],
      [{ submitting: true }, 'already submitting'],
      [{ requiresManualHandling: true }, 'manual operator handling'],
      [{ submitBlockedReason: 'Locked by workflow' }, 'Locked by workflow'],
    ] as const) {
      unreg = registry.registerForm(buildFormHandle(override));
      const pc = asDecision(
        await submitTool.precheck!({ formId: 'f-1' }, callCtx()),
      );
      expect(pc.allowed).toBe(false);
      expect(pc.reason).toContain(substr);
      unreg();
    }

    // 3d. validation failure sources: formErrors, fieldErrors, fallback message
    for (const [override, expected] of [
      [{ valid: true, formErrors: ['Top error'] }, 'Top error'],
      [{ valid: true, fieldErrors: { note: 'Bad note' } }, 'Bad note'],
      [{ valid: false }, 'Form validation failed.'],
    ] as const) {
      unreg = registry.registerForm(buildFormHandle(override));
      const pc = asDecision(
        await submitTool.precheck!({ formId: 'f-1' }, callCtx()),
      );
      expect(pc.allowed).toBe(false);
      expect(pc.reason).toBe(expected);
      unreg();
    }

    // 3e. policy.canSubmit returning false, { allowed: false, reason }, { allowed: false } (no reason), and { allowed: true }
    unreg = registry.registerForm(buildFormHandle());
    for (const [decision, expected] of [
      [false, 'denied by policy'],
      [{ allowed: false, reason: 'Custom denial' }, 'Custom denial'],
      [{ allowed: false }, 'denied by policy'],
    ] as const) {
      const gatedTool = createFormSubmitTool({
        registry,
        policy: { ...basePolicy, canSubmit: () => decision },
        now: () => clock,
      });
      const pc = asDecision(
        await gatedTool.precheck!({ formId: 'f-1' }, callCtx()),
      );
      expect(pc.allowed).toBe(false);
      expect(pc.reason).toContain(expected);
    }
    unreg();

    // 4. Confirmation line formatting: snap.fingerprint, null/object/circular values, > 30 fields cap, undefined non-dirty skip, no callId fallbackKey
    const circular: Record<string, unknown> = {};
    circular.self = circular;
    const manyFields = [
      {
        path: 'nullVal',
        label: 'NullVal',
        type: 'string' as const,
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
      {
        path: 'objVal',
        label: 'ObjVal',
        type: 'string' as const,
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
      {
        path: 'circVal',
        label: 'CircVal',
        type: 'string' as const,
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
      {
        path: 'skippedUndef',
        label: 'Skipped',
        type: 'string' as const,
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
      ...Array.from({ length: 32 }, (_, idx) => ({
        path: `extra_${idx}`,
        label: `Extra ${idx}`,
        type: 'string' as const,
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      })),
    ];
    const manyValues: Record<string, unknown> = {
      nullVal: null,
      objVal: { nested: 1 },
      circVal: circular,
    };
    for (let i = 0; i < 32; i += 1) manyValues[`extra_${i}`] = `v${i}`;

    const fullHandle = buildFormHandle({
      fingerprint: 'explicit-fp-1',
      fields: manyFields,
      dirtyFields: ['nullVal'],
      values: manyValues as FormSnapshot['values'],
    });
    unreg = registry.registerForm(fullHandle);

    const allowedTool = createFormSubmitTool({
      registry,
      policy: { ...basePolicy, canSubmit: () => ({ allowed: true }) },
      now: () => clock,
    });
    // Call confirmation WITHOUT callId -> keyed by what the submission sends.
    // Every sent value is shown, as canonical JSON: no line cap.
    const prompt = (await allowedTool.confirmation!(
      { formId: 'f-1' },
      callCtx(),
    )) as ToolConfirmationPrompt;
    expect(prompt.lines.length).toBe(3 + 3 + 32);
    expect(prompt.lines.some(l => l.value === 'null')).toBe(true);
    expect(prompt.lines.some(l => l.value === '{"nested":1}')).toBe(true);
    expect(prompt.lines.some(l => l.value === '"v31"')).toBe(true);

    clock += 10;
    const execOk = (await allowedTool.execute(
      { formId: 'f-1' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(execOk.ok).toBe(true);
    expect(execOk.aggregateId).toBe('ord-1');
    expect(execOk.message).toBe('Created');
    expect(execOk.data).toEqual({ id: 'ord-1' });

    // Submit error returning formErrors
    vi.mocked(fullHandle.submit!).mockResolvedValueOnce({
      ok: false,
      code: 'validation_failed',
      message: 'Bad form',
      formErrors: ['Server form error'],
    });
    allowedTool.confirmation!({ formId: 'f-1' }, callCtx({ callId: 'c2' }));
    clock += 10;
    const execErr = (await allowedTool.execute(
      { formId: 'f-1' },
      callCtx({ callId: 'c2', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(execErr.ok).toBe(false);
    expect(execErr.formErrors).toEqual(['Server form error']);
    unreg();
  });

  it('covers runAction precheck allowed, disabled policy, >5 rows preview, moveToLane/opened_form/completed with actionProvider, missing runner, mid-loop abort, Error/string throws, and partial failure', async () => {
    // A host move runs to a lane of its field: status's options are its lanes.
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(field =>
        field.name === 'status'
          ? {
              ...field,
              options: [
                { value: 'NEW', label: 'New' },
                { value: 'PAID', label: 'Paid' },
              ],
            }
          : field,
      ),
    });
    const rows = Array.from({ length: 7 }, (_, i) => ({
      id: `r${i + 1}`,
      warehouse: 'WH-1',
      status: 'NEW',
      amount: 10,
    }));
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(rows) }],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    // The rows an action runs on are the rows loaded on screen.
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), {
      signal: new AbortController().signal,
    });

    const registry = createViewToolRegistry();
    let clock = 2000;

    // 1. Policy disabled -> execute returns forbidden
    const disabledRun = createViewRunActionTool({
      registry,
      policy: { enabled: false, allowedActions: [] },
      now: () => clock,
    });
    expect(
      (
        (await disabledRun.execute(
          { actionId: 'act' },
          callCtx({ confirmedAt: clock }),
        )) as ToolJsonObject
      ).code,
    ).toBe('forbidden');

    const policy: ViewActionPolicy = {
      enabled: true,
      allowedActions: ['act-provider', 'act-no-runner', 'act-declared'],
      maxBulkCount: 10,
    };
    const runTool = createViewRunActionTool({
      registry,
      policy,
      now: () => clock,
    });

    // 2. actionProvider with >5 rows preview, moveToLane, opened_form with message, completed with failed & no message
    const runActionSpy = vi
      .fn()
      .mockResolvedValueOnce({
        ok: true,
        kind: 'opened_form',
        formId: 'dlg-1',
        title: 'Dialog',
        message: 'Opened dialog',
      })
      .mockResolvedValueOnce({
        ok: true,
        kind: 'completed',
        succeededKeys: ['r1'],
        failed: [{ key: 'r2', reason: 'locked' }],
      });
    const unregProv = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-prov',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      actionProvider: {
        listBulkActions: () => [
          {
            id: 'act-provider',
            label: 'Provider Act',
            place: 'bulk',
            tone: 'default',
            available: true,
            disabledReason: null,
            asksFirst: true,
            hasForm: false,
            movesField: 'status',
          },
        ],
        listRowActions: () => [
          {
            id: 'act-provider',
            label: 'Provider Act',
            place: 'row',
            tone: 'default',
            available: true,
            disabledReason: null,
            asksFirst: true,
            hasForm: false,
            movesField: 'status',
          },
        ],
        runAction: runActionSpy,
      },
    });

    const sixKeys = ['r1', 'r2', 'r3', 'r4', 'r5', 'r6'];
    // precheck allowed === true
    expect(
      asDecision(
        await runTool.precheck!(
          {
            targetId: 'rec-prov',
            actionId: 'act-provider',
            place: 'bulk',
            rowKeys: sixKeys,
            moveToLane: 'PAID',
          },
          callCtx(),
        ),
      ).allowed,
    ).toBe(true);

    // confirmation with > 5 rows preview
    const prompt6 = (await runTool.confirmation!(
      {
        targetId: 'rec-prov',
        actionId: 'act-provider',
        place: 'bulk',
        rowKeys: sixKeys,
        moveToLane: 'PAID',
      },
      callCtx({ callId: 'c-prov-1' }),
    )) as ToolConfirmationPrompt;
    // Every key, never a preview.
    expect(prompt6.lines).toContainEqual({
      label: 'Rows',
      value: '6 (r1, r2, r3, r4, r5, r6)',
    });

    clock += 10;
    const openedFormRes = (await runTool.execute(
      {
        targetId: 'rec-prov',
        actionId: 'act-provider',
        place: 'bulk',
        rowKeys: sixKeys,
        moveToLane: 'PAID',
      },
      callCtx({ callId: 'c-prov-1', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(openedFormRes.ok).toBe(true);
    expect(openedFormRes.kind).toBe('opened_form');
    expect(openedFormRes.message).toBe('Opened dialog');

    // Second run: completed with failed & no message
    runTool.confirmation!(
      {
        targetId: 'rec-prov',
        actionId: 'act-provider',
        place: 'row',
        rowKeys: ['r1'],
      },
      callCtx({ callId: 'c-prov-2' }),
    );
    clock += 10;
    const completedRes = (await runTool.execute(
      {
        targetId: 'rec-prov',
        actionId: 'act-provider',
        place: 'row',
        rowKeys: ['r1'],
      },
      callCtx({ callId: 'c-prov-2', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(completedRes.ok).toBe(true);
    expect(completedRes.failed).toEqual([{ key: 'r2', reason: 'locked' }]);
    unregProv();

    // 3. Action listed by actionProvider WITHOUT runAction AND no declaredAction -> unsupported runner
    const unregNoRunner = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-norun',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      actionProvider: {
        listRowActions: () => [
          {
            id: 'act-no-runner',
            label: 'No Runner',
            place: 'row',
            tone: 'default',
            available: true,
            disabledReason: null,
            asksFirst: true,
            hasForm: false,
          },
        ],
      },
    });
    runTool.confirmation!(
      {
        targetId: 'rec-norun',
        actionId: 'act-no-runner',
        place: 'row',
        rowKeys: ['r1'],
      },
      callCtx({ callId: 'c-nr' }),
    );
    clock += 10;
    const noRunnerRes = (await runTool.execute(
      {
        targetId: 'rec-norun',
        actionId: 'act-no-runner',
        place: 'row',
        rowKeys: ['r1'],
      },
      callCtx({ callId: 'c-nr', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(noRunnerRes.ok).toBe(false);
    expect(noRunnerRes.code).toBe('unsupported');
    unregNoRunner();

    // 4. Declared action: partial failure (Error + non-Error string throw) AND mid-loop abort
    const abortCtrl = new AbortController();
    let mode: 'partial' | 'abort' = 'partial';
    const unregDecl = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-decl',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: [
        {
          id: 'act-declared',
          label: 'Declared Act',
          on: ['bulk'],
          run: async row => {
            if (mode === 'abort') {
              abortCtrl.abort();
              return;
            }
            if (row.key === 'r2') throw new Error('err-r2');
            if (row.key === 'r3') throw 'raw-r3';
          },
        },
      ],
    });

    runTool.confirmation!(
      {
        targetId: 'rec-decl',
        actionId: 'act-declared',
        place: 'bulk',
        rowKeys: ['r1', 'r2', 'r3'],
      },
      callCtx({ callId: 'c-part' }),
    );
    clock += 10;
    const partialRes = (await runTool.execute(
      {
        targetId: 'rec-decl',
        actionId: 'act-declared',
        place: 'bulk',
        rowKeys: ['r1', 'r2', 'r3'],
      },
      callCtx({ callId: 'c-part', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(partialRes.ok).toBe(true);
    expect(partialRes.succeededKeys).toEqual(['r1']);
    expect(partialRes.failed).toEqual([
      { key: 'r2', reason: 'err-r2' },
      { key: 'r3', reason: 'raw-r3' },
    ]);

    // Mid-loop abort after r1 runs
    mode = 'abort';
    runTool.confirmation!(
      {
        targetId: 'rec-decl',
        actionId: 'act-declared',
        place: 'bulk',
        rowKeys: ['r1', 'r2'],
      },
      callCtx({ callId: 'c-ab' }),
    );
    clock += 10;
    const abortedMid = (await runTool.execute(
      {
        targetId: 'rec-decl',
        actionId: 'act-declared',
        place: 'bulk',
        rowKeys: ['r1', 'r2'],
      },
      { signal: abortCtrl.signal, callId: 'c-ab', confirmedAt: clock },
    )) as ToolJsonObject;
    expect(abortedMid.ok).toBe(false);
    expect(abortedMid.code).toBe('aborted');
    expect(abortedMid.succeededKeys).toEqual(['r1']);

    unregDecl();
    engine.dispose();
  });
});
