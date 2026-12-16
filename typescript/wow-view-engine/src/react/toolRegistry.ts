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

import { createContext, useContext, useEffect, useRef, useState } from 'react';
import type {
  AnalysisSurfaceBinding,
  DashboardSurfaceBinding,
  FormToolHandle,
  RecordSurfaceBinding,
  SurfaceToolBinding,
  ViewToolRegistry,
} from '../tools/types.js';
import type { RecordActionsController } from './useRecordActions.js';
import {
  createPendingActionHandle,
  type PendingSubmitWaiter,
} from './pendingActionForm.js';

/** Context cascading an active {@link ViewToolRegistry} from `ViewHost` to nested surfaces. */
export const ToolRegistryContext = createContext<ViewToolRegistry | null>(null);

/** Returns an explicit `own` registry if provided, otherwise the nearest {@link ToolRegistryContext} registry. */
export function useToolRegistry(
  own?: ViewToolRegistry | null,
): ViewToolRegistry | null {
  const inherited = useContext(ToolRegistryContext);
  return own ?? inherited;
}

/**
 * Registers a mounted view surface (`record`, `analysis`, or `dashboard`) into
 * the active {@link ViewToolRegistry}. StrictMode-safe and zero-cost when no
 * registry is active.
 */
export function useRegisterSurface(
  binding: SurfaceToolBinding | null,
  registry?: ViewToolRegistry | null,
): void {
  const activeRegistry = useToolRegistry(registry);
  const targetId = binding?.targetId ?? null;
  const latestRef = useRef<SurfaceToolBinding | null>(binding);

  useEffect(() => {
    latestRef.current = binding;
  }, [binding]);

  useEffect(() => {
    if (!activeRegistry || targetId === null) return;
    const current = latestRef.current;
    if (!current || current.targetId !== targetId) return;
    return activeRegistry.registerSurface(current);
  }, [activeRegistry, targetId]);

  useEffect(() => {
    if (!activeRegistry || !binding) return;
    activeRegistry.updateSurface(binding);
  }, [activeRegistry, binding]);
}

/** Registers a record or analysis workbench surface into the active {@link ViewToolRegistry}. */
export function useRegisterWorkbench(
  binding: RecordSurfaceBinding | AnalysisSurfaceBinding | null,
  registry?: ViewToolRegistry | null,
): void {
  useRegisterSurface(binding, registry);
}

/** Registers a dashboard surface into the active {@link ViewToolRegistry}. */
export function useRegisterDashboard(
  binding: DashboardSurfaceBinding | null,
  registry?: ViewToolRegistry | null,
): void {
  useRegisterSurface(binding, registry);
}

/** Registers a mounted command or action form handle into the active {@link ViewToolRegistry}. */
export function useRegisterForm(
  handle: FormToolHandle | null,
  registry?: ViewToolRegistry | null,
): void {
  const activeRegistry = useToolRegistry(registry);
  const formId = handle?.formId ?? null;
  const latestRef = useRef<FormToolHandle | null>(handle);

  useEffect(() => {
    latestRef.current = handle;
  }, [handle]);

  useEffect(() => {
    if (!activeRegistry || formId === null) return;
    const current = latestRef.current;
    if (!current || current.formId !== formId) return;
    return activeRegistry.registerForm(current);
  }, [activeRegistry, formId]);

  useEffect(() => {
    if (!activeRegistry || !handle) return;
    activeRegistry.updateForm(handle);
  }, [activeRegistry, handle]);
}

/** Options configuring {@link useRegisterPendingActionForm}. */
export interface PendingActionFormOptions {
  /** Optional explicit form ID overriding the default `action:<id>:<place>`. */
  readonly formId?: string;
  /** Optional explicit registry overriding {@link ToolRegistryContext}. */
  readonly registry?: ViewToolRegistry | null;
}

/**
 * Auto-registers an active `RecordActionsController.pending` action dialog form
 * into the {@link ViewToolRegistry}. Bridges dynamic `optionsFor` (`PendingAction.fieldOptions`),
 * `setInput` prefill, sync `void` `controller.confirm()`, `controller.stop()` on abort,
 * and `ActionInputError` (`pending.returned`) / `controller.outcome` results.
 */
export function useRegisterPendingActionForm(
  controller: RecordActionsController | null,
  options?: PendingActionFormOptions,
): void {
  const activeRegistry = useToolRegistry(options?.registry);
  const pending = controller?.pending ?? null;
  const hasOpenForm = pending !== null && pending.form;
  const openSignature = hasOpenForm
    ? `${pending.action.id}:${pending.place}:${pending.keys.map(String).join(',')}`
    : null;
  const resolvedFormId = hasOpenForm
    ? (options?.formId ?? `action:${pending.action.id}:${pending.place}`)
    : null;

  const [sessionState, setSessionState] = useState<{
    readonly signature: string | null;
    readonly seq: number;
  }>({ signature: openSignature, seq: openSignature ? 1 : 0 });

  if (sessionState.signature !== openSignature) {
    setSessionState({
      signature: openSignature,
      seq: openSignature ? sessionState.seq + 1 : sessionState.seq,
    });
  }

  const sessionId = `action-session-${sessionState.seq}`;

  const controllerRef = useRef(controller);
  const dirtyRef = useRef<Set<string>>(new Set());
  const waiterRef = useRef<PendingSubmitWaiter | null>(null);
  const sessionIdRef = useRef(sessionId);

  useEffect(() => {
    controllerRef.current = controller;
  }, [controller]);

  useEffect(() => {
    sessionIdRef.current = sessionId;
    dirtyRef.current = new Set();
  }, [sessionId]);

  const running = controller?.running ?? null;
  const outcome = controller?.outcome ?? null;
  const returned = pending?.returned;

  useEffect(() => {
    const waiter = waiterRef.current;
    if (!waiter) return;
    if (running !== null) {
      waiter.sawRunning = true;
      return;
    }

    const returnedChanged =
      returned !== undefined && returned !== waiter.prevReturned;
    const outcomeChanged = outcome !== null && outcome !== waiter.prevOutcome;

    if (returnedChanged && pending) {
      waiterRef.current = null;
      waiter.cleanupAbort();
      waiter.resolve({
        ok: false,
        code: 'validation_failed',
        message:
          returned.reason ??
          Object.values(pending.invalid)[0] ??
          'Action input was refused.',
        fieldErrors: pending.invalid,
        ...(returned.reason ? { formErrors: [returned.reason] } : {}),
      });
      return;
    }

    if (outcomeChanged) {
      waiterRef.current = null;
      waiter.cleanupAbort();
      if (outcome.skipped.length > 0 && outcome.succeeded.length === 0) {
        waiter.resolve({
          ok: false,
          code: 'aborted',
          message: 'Action run was stopped.',
        });
        return;
      }
      if (
        outcome.failed.length === 0 &&
        outcome.refused.length === 0 &&
        outcome.unknown.length === 0
      ) {
        waiter.resolve({
          ok: true,
          message: `Completed for ${outcome.succeeded.length} record(s).`,
          data: {
            doneCount: outcome.succeeded.length,
            doneKeys: [...outcome.succeeded],
          },
        });
        return;
      }
      const firstFailure =
        outcome.failed[0]?.reason ??
        outcome.refused[0]?.reason ??
        outcome.unknown[0]?.reason ??
        'Action execution failed.';
      waiter.resolve({
        ok: false,
        code: 'failed',
        message: firstFailure,
      });
      return;
    }

    if (waiter.sawRunning || !hasOpenForm) {
      waiterRef.current = null;
      waiter.cleanupAbort();
      waiter.resolve({
        ok: false,
        code: 'rejected',
        message: 'Action dialog closed before completing.',
      });
    }
  }, [running, outcome, returned, hasOpenForm, pending]);

  useEffect(() => {
    return () => {
      const waiter = waiterRef.current;
      if (waiter) {
        waiterRef.current = null;
        waiter.cleanupAbort();
        waiter.resolve({
          ok: false,
          code: 'aborted',
          message: 'Action form unmounted before completing.',
        });
      }
    };
  }, []);

  useEffect(() => {
    if (!activeRegistry || !resolvedFormId || !hasOpenForm) return;
    const handle = createPendingActionHandle(resolvedFormId, {
      controllerRef,
      dirtyRef,
      waiterRef,
      sessionIdRef,
    });
    return activeRegistry.registerForm(handle);
  }, [activeRegistry, resolvedFormId, hasOpenForm]);
}
