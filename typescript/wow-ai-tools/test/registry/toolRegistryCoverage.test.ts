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

import { createElement, type ReactNode } from 'react';
import { act, renderHook } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  ToolRegistryContext,
  useRegisterForm,
  useToolRegistry,
} from '../../src/registry/context.js';
import {
  useRegisterPendingActionForm,
  useRegisterSurface,
} from '../../src/registry/hooks.js';
import {
  ViewSurfaceHostContext,
  type PendingAction,
  type RecordActionsController,
  type ViewSurfaceHost,
} from '@ahoo-wang/wow-view-engine/react';
import { createViewToolRegistry } from '../../src/view/index.js';
import type {
  FormToolHandle,
  SurfaceToolBinding,
  ViewToolRegistry,
} from '../../src/view/types.js';

function makePending(overrides?: Partial<PendingAction>): PendingAction {
  return {
    action: {
      id: 'approve',
      label: 'Approve',
      form: { note: { label: 'Note', required: false } },
      run: () => Promise.resolve(),
    },
    place: 'row',
    keys: ['o1'],
    input: { note: '' },
    confirm: null,
    form: true,
    able: ['o1'],
    refused: [],
    missing: [],
    invalid: {},
    value: null,
    fieldOptions: {},
    ...overrides,
  };
}

function makeController(
  overrides?: Partial<RecordActionsController>,
): RecordActionsController {
  return {
    row: () => [],
    bulk: [],
    pending: makePending(),
    running: null,
    outcome: null,
    busy: () => false,
    start: vi.fn(),
    setInput: vi.fn(),
    confirm: vi.fn(),
    cancel: vi.fn(),
    stop: vi.fn(),
    clearOutcome: vi.fn(),
    retryOptions: vi.fn(),
    ...overrides,
  } as unknown as RecordActionsController;
}

function makeFormHandle(formId: string, title = 'Form'): FormToolHandle {
  return {
    formId,
    isOpen: () => true,
    snapshot: () => ({
      formId,
      sessionId: 's1',
      title,
      mode: 'action',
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

function withRegistry(registry: ViewToolRegistry | null) {
  return function Wrapper({ children }: { children: ReactNode }) {
    return createElement(
      ToolRegistryContext.Provider,
      { value: registry },
      children,
    );
  };
}

describe('useToolRegistry, useRegisterSurface, and useRegisterForm guards', () => {
  it('returns explicit registry over context and handles null handle/registry safely', () => {
    const ctxRegistry = createViewToolRegistry();
    const ownRegistry = createViewToolRegistry();

    const { result } = renderHook(() => useToolRegistry(ownRegistry), {
      wrapper: withRegistry(ctxRegistry),
    });
    expect(result.current).toBe(ownRegistry);

    // Null binding / null handle / null registry should be safe no-ops
    const { rerender: rerenderForm } = renderHook(
      ({
        handle,
        reg,
      }: {
        handle: FormToolHandle | null;
        reg: ViewToolRegistry | null;
      }) => useRegisterForm(handle, reg),
      {
        initialProps: {
          handle: null as FormToolHandle | null,
          reg: null as ViewToolRegistry | null,
        },
      },
    );
    expect(ownRegistry.getSnapshot().forms).toHaveLength(0);

    // Register a form, update its snapshot, then clear back to null
    const h1 = makeFormHandle('f-1', 'First');
    rerenderForm({ handle: h1, reg: ownRegistry });
    expect(ownRegistry.resolveForm('f-1').status).toBe('ok');

    const h1Updated = makeFormHandle('f-1', 'Updated');
    rerenderForm({ handle: h1Updated, reg: ownRegistry });
    const updated = ownRegistry.resolveForm('f-1');
    expect(updated.status).toBe('ok');
    if (updated.status === 'ok') {
      expect(updated.entry.handle.snapshot().title).toBe('Updated');
    }

    rerenderForm({ handle: null, reg: ownRegistry });
    expect(ownRegistry.getSnapshot().forms).toHaveLength(0);

    // useRegisterSurface with null binding & no registry is a no-op
    const { unmount } = renderHook(() =>
      useRegisterSurface(null as SurfaceToolBinding | null, null),
    );
    unmount();

    // Without an active tool registry, useRegisterSurface does not fall back to
    // a plain ViewSurfaceHost inherited from ViewSurfaceHostContext (#10564).
    const plainHost: ViewSurfaceHost = {
      setHostContext: vi.fn(),
      registerSurface: vi.fn(() => () => {}),
      updateSurface: vi.fn(),
    };
    const fakeBinding = {
      kind: 'record',
      targetId: 'orphan',
      surfaceRole: 'workbench',
    } as unknown as SurfaceToolBinding;
    const { unmount: unmountOrphan } = renderHook(
      () => useRegisterSurface(fakeBinding),
      {
        wrapper: ({ children }: { children: ReactNode }) =>
          createElement(
            ViewSurfaceHostContext.Provider,
            { value: plainHost },
            children,
          ),
      },
    );
    expect(plainHost.registerSurface).not.toHaveBeenCalled();
    expect(plainHost.updateSurface).not.toHaveBeenCalled();
    unmountOrphan();
  });
});

describe('useRegisterPendingActionForm submit lifecycle branches', () => {
  it('supports custom formId option, null controller, and returned formErrors / fallback refusal message', async () => {
    const registry = createViewToolRegistry();
    const pending1 = makePending();
    const ctrl1 = makeController({ pending: pending1 });

    const { rerender } = renderHook(
      ({ ctrl }: { ctrl: RecordActionsController | null }) =>
        useRegisterPendingActionForm(ctrl, {
          formId: 'custom:approve',
          registry,
        }),
      { initialProps: { ctrl: null as RecordActionsController | null } },
    );
    expect(registry.getSnapshot().forms).toHaveLength(0);

    rerender({ ctrl: ctrl1 });
    const resolved = registry.resolveForm('custom:approve');
    expect(resolved.status).toBe('ok');
    if (resolved.status !== 'ok') return;
    const handle = resolved.entry.handle;

    // 1) returned with top-level reason -> populates formErrors and uses reason as message
    let p1!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      p1 = handle.submit!({ signal: new AbortController().signal });
    });
    const returnedWithReason = makePending({
      returned: { reason: 'Budget exceeded' },
      invalid: { note: 'Too high' },
    });
    rerender({ ctrl: makeController({ pending: returnedWithReason }) });
    expect(await p1).toEqual({
      ok: false,
      code: 'validation_failed',
      message: 'Budget exceeded',
      fieldErrors: { note: 'Too high' },
      formErrors: ['Budget exceeded'],
    });

    // 2) returned with null reason and empty invalid -> falls back to 'Action input was refused.'
    let p2!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      p2 = handle.submit!({ signal: new AbortController().signal });
    });
    const returnedEmpty = makePending({
      returned: { reason: null },
      invalid: {},
    });
    rerender({ ctrl: makeController({ pending: returnedEmpty }) });
    expect(await p2).toEqual({
      ok: false,
      code: 'validation_failed',
      message: 'Action input was refused.',
      fieldErrors: {},
    });
  });

  it('resolves outcome skipped-only as aborted, partly done and then stopped as aborted, and failed/refused/unknown/fallback reasons', async () => {
    const registry = createViewToolRegistry();
    const action = makePending().action;

    const { rerender } = renderHook(
      ({ ctrl }: { ctrl: RecordActionsController }) =>
        useRegisterPendingActionForm(ctrl, { registry }),
      { initialProps: { ctrl: makeController() } },
    );
    const resolved = registry.resolveForm('action:approve:row');
    expect(resolved.status).toBe('ok');
    if (resolved.status !== 'ok') return;
    const handle = resolved.entry.handle;

    // 1) skipped > 0 && succeeded === 0 -> aborted
    let pSkipped!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pSkipped = handle.submit!({ signal: new AbortController().signal });
    });
    rerender({
      ctrl: makeController({
        outcome: {
          action,
          succeeded: [],
          failed: [],
          refused: [],
          unknown: [],
          skipped: ['o1'],
        } as unknown as RecordActionsController['outcome'],
      }),
    });
    expect(await pSkipped).toEqual({
      ok: false,
      code: 'aborted',
      message:
        'Action run was stopped: done for 0 record(s), not started for 1.',
      data: { doneCount: 0, doneKeys: [], notStarted: ['o1'] },
    });

    // 2) skipped > 0 && succeeded > 0 -> aborted, with what was done
    let pPartial!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pPartial = handle.submit!({ signal: new AbortController().signal });
    });
    rerender({
      ctrl: makeController({
        outcome: {
          action,
          succeeded: ['o1'],
          failed: [],
          refused: [],
          unknown: [],
          skipped: ['o2'],
        } as unknown as RecordActionsController['outcome'],
      }),
    });
    expect(await pPartial).toEqual({
      ok: false,
      code: 'aborted',
      message:
        'Action run was stopped: done for 1 record(s), not started for 1.',
      data: { doneCount: 1, doneKeys: ['o1'], notStarted: ['o2'] },
    });

    // 3) failed[0].reason
    let pFailed!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pFailed = handle.submit!({ signal: new AbortController().signal });
    });
    rerender({
      ctrl: makeController({
        outcome: {
          action,
          succeeded: [],
          failed: [{ key: 'o1', reason: 'Network timeout' }],
          refused: [],
          unknown: [],
          skipped: [],
        } as unknown as RecordActionsController['outcome'],
      }),
    });
    expect(await pFailed).toEqual({
      ok: false,
      code: 'failed',
      message: 'Network timeout',
      data: {
        doneCount: 0,
        doneKeys: [],
        failed: [{ key: 'o1', reason: 'Network timeout' }],
      },
    });

    // 4) refused[0].reason
    let pRefused!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pRefused = handle.submit!({ signal: new AbortController().signal });
    });
    rerender({
      ctrl: makeController({
        outcome: {
          action,
          succeeded: [],
          failed: [],
          refused: [{ key: 'o1', reason: 'Forbidden state' }],
          unknown: [],
          skipped: [],
        } as unknown as RecordActionsController['outcome'],
      }),
    });
    expect(await pRefused).toEqual({
      ok: false,
      code: 'failed',
      message: 'Forbidden state',
      data: {
        doneCount: 0,
        doneKeys: [],
        refused: [{ key: 'o1', reason: 'Forbidden state' }],
      },
    });

    // 5) unknown[0].reason
    let pUnknown!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pUnknown = handle.submit!({ signal: new AbortController().signal });
    });
    rerender({
      ctrl: makeController({
        outcome: {
          action,
          succeeded: [],
          failed: [],
          refused: [],
          unknown: [{ key: 'o1', reason: 'Status indeterminate' }],
          skipped: [],
        } as unknown as RecordActionsController['outcome'],
      }),
    });
    expect(await pUnknown).toEqual({
      ok: false,
      code: 'outcome_unknown',
      message: 'Status indeterminate',
      data: {
        doneCount: 0,
        doneKeys: [],
        unknown: [{ key: 'o1', reason: 'Status indeterminate' }],
      },
    });

    // 6) failure without reason -> fallback message
    let pFallback!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pFallback = handle.submit!({ signal: new AbortController().signal });
    });
    rerender({
      ctrl: makeController({
        outcome: {
          action,
          succeeded: [],
          failed: [{ key: 'o1' }],
          refused: [],
          unknown: [],
          skipped: [],
        } as unknown as RecordActionsController['outcome'],
      }),
    });
    expect(await pFallback).toEqual({
      ok: false,
      code: 'failed',
      message: 'Action execution failed.',
      data: {
        doneCount: 0,
        doneKeys: [],
        failed: [{ key: 'o1', reason: undefined }],
      },
    });
  });

  it('resolves rejected when the dialog closes before it runs, and an unknown outcome when it stops running without one or unmounts', async () => {
    const registry = createViewToolRegistry();
    const initialCtrl = makeController();

    const { rerender, unmount } = renderHook(
      ({ ctrl }: { ctrl: RecordActionsController }) =>
        useRegisterPendingActionForm(ctrl, { registry }),
      { initialProps: { ctrl: initialCtrl } },
    );

    const getHandle = () => {
      const r = registry.resolveForm('action:approve:row');
      if (r.status !== 'ok') throw new Error('expected open form');
      return r.entry.handle;
    };

    // 1) Dialog closed (!hasOpenForm) while waiter is pending -> rejected
    let pClosed!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pClosed = getHandle().submit!({ signal: new AbortController().signal });
    });
    rerender({ ctrl: makeController({ pending: null }) });
    expect(await pClosed).toEqual({
      ok: false,
      code: 'rejected',
      message: 'Action dialog closed before completing.',
    });

    // Reopen dialog -> new sessionId
    rerender({ ctrl: makeController({ pending: makePending() }) });
    const handle2 = getHandle();
    expect(handle2.snapshot().sessionId).toBe('action-session-2');

    // 2) Re-rendering pending while waiter is active (before running starts) must keep waiter pending;
    //    then running non-null -> null without outcome or returned -> sawRunning triggers an unknown outcome
    let pSawRunning!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pSawRunning = handle2.submit!({ signal: new AbortController().signal });
    });
    // Re-render with a fresh pending reference while still open and not yet running -> waiter stays open
    rerender({
      ctrl: makeController({
        pending: makePending({ input: { note: 'still editing' } }),
        running: null,
      }),
    });
    rerender({
      ctrl: makeController({
        running: {
          action: makePending().action,
          total: 1,
          done: 0,
          succeeded: 0,
          failed: 0,
          refused: 0,
          unknown: 0,
        } as unknown as RecordActionsController['running'],
      }),
    });
    rerender({ ctrl: makeController({ running: null }) });
    expect(await pSawRunning).toEqual({
      ok: false,
      code: 'outcome_unknown',
      message:
        'The run ended without an outcome after the submission was sent: whether it took is unknown.',
    });

    // 3) Unmount while a submit waiter is pending -> outcome unknown
    let pUnmount!: ReturnType<NonNullable<FormToolHandle['submit']>>;
    act(() => {
      pUnmount = handle2.submit!({ signal: new AbortController().signal });
    });
    unmount();
    expect(await pUnmount).toEqual({
      ok: false,
      code: 'outcome_unknown',
      message:
        'The form was closed after the submission was sent: whether it took is unknown.',
    });
  });

  it('safely no-ops on mount, update, and unmount when no ViewToolRegistry is provided', () => {
    const { rerender, unmount } = renderHook(
      ({ ctrl }: { ctrl: RecordActionsController | null }) =>
        useRegisterPendingActionForm(ctrl, { registry: null }),
      {
        initialProps: {
          ctrl: makeController() as RecordActionsController | null,
        },
      },
    );
    rerender({ ctrl: null });
    expect(() => unmount()).not.toThrow();
  });
});
