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

import type { RecordActionsController } from '@ahoo-wang/wow-view-engine/react';
import type {
  CreateViewToolRegistryOptions,
  FormRegistrationEntry,
  FormToolHandle,
  RegistryResolveResult,
  SurfaceKind,
  SurfaceRegistrationEntry,
  SurfaceResolveResult,
  SurfaceRole,
  SurfaceToolBinding,
  ToolHostContext,
  ViewToolRegistry,
} from '../view/types.js';
import {
  createPendingActionHandle,
  settlePendingSubmitWaiter,
  type PendingSubmitWaiter,
} from './pendingActionForm.js';

const ROLE_WEIGHT: Record<SurfaceRole, number> = {
  modal: 3,
  workbench: 2,
  embed: 1,
};

interface InternalSurfaceEntry extends SurfaceRegistrationEntry {
  readonly token: symbol;
}

interface InternalFormEntry extends FormRegistrationEntry {
  readonly token: symbol;
}

function toPublicSurface(
  entry: InternalSurfaceEntry,
): SurfaceRegistrationEntry {
  return {
    targetId: entry.targetId,
    binding: entry.binding,
    registeredAt: entry.registeredAt,
    activatedAt: entry.activatedAt,
    explicitlyFocused: entry.explicitlyFocused,
  };
}

function toPublicForm(entry: InternalFormEntry): FormRegistrationEntry {
  return {
    formId: entry.formId,
    handle: entry.handle,
    registeredAt: entry.registeredAt,
    activatedAt: entry.activatedAt,
  };
}

/**
 * Creates a headless {@link ViewToolRegistry} that tracks mounted view
 * surfaces (`record`, `analysis`, `dashboard`) and open forms with
 * React StrictMode-safe token-guarded unregistration.
 */
export function createViewToolRegistry(
  options: CreateViewToolRegistryOptions = {},
): ViewToolRegistry {
  let seq = 0;
  const now = options.now ?? (() => Date.now());
  const nextTick = () => {
    const timestamp = now();
    seq += 1;
    return timestamp + seq * 0.0001;
  };

  let hostContext: ToolHostContext = {};
  const surfaces = new Map<string, InternalSurfaceEntry>();
  const forms = new Map<string, InternalFormEntry>();
  const listeners = new Set<() => void>();
  interface SyncedActionController {
    signature: string | null;
    seq: number;
    formId: string | null;
    unregister: (() => void) | null;
    readonly controllerRef: { current: RecordActionsController | null };
    readonly waiterRef: { current: PendingSubmitWaiter | null };
    readonly sessionIdRef: { current: string };
  }
  const actionControllers = new Map<string, SyncedActionController>();

  let cachedSnapshot: {
    readonly surfaces: readonly SurfaceRegistrationEntry[];
    readonly forms: readonly FormRegistrationEntry[];
  } | null = null;

  const notify = () => {
    cachedSnapshot = null;
    for (const listener of [...listeners]) listener();
  };

  const registry: ViewToolRegistry = {
    setHostContext(ctx: ToolHostContext): void {
      hostContext = { ...hostContext, ...ctx };
      notify();
    },

    getHostContext(): ToolHostContext {
      return hostContext;
    },

    registerSurface(binding: SurfaceToolBinding): () => void {
      const token = Symbol(binding.targetId);
      const timestamp = nextTick();
      surfaces.set(binding.targetId, {
        token,
        targetId: binding.targetId,
        binding,
        registeredAt: timestamp,
        activatedAt: timestamp,
        explicitlyFocused: false,
      });
      notify();
      return () => {
        const current = surfaces.get(binding.targetId);
        if (current && current.token === token) {
          surfaces.delete(binding.targetId);
          notify();
        }
      };
    },

    updateSurface(binding: SurfaceToolBinding): void {
      const current = surfaces.get(binding.targetId);
      if (!current) return;
      surfaces.set(binding.targetId, {
        ...current,
        binding,
      });
      notify();
    },

    focusSurface(targetId: string): void {
      const current = surfaces.get(targetId);
      if (!current) return;
      surfaces.set(targetId, {
        ...current,
        activatedAt: nextTick(),
        explicitlyFocused: true,
      });
      notify();
    },

    registerForm(handle: FormToolHandle): () => void {
      const token = Symbol(handle.formId);
      const timestamp = nextTick();
      forms.set(handle.formId, {
        token,
        formId: handle.formId,
        handle,
        registeredAt: timestamp,
        activatedAt: timestamp,
      });
      notify();
      return () => {
        const current = forms.get(handle.formId);
        if (current && current.token === token) {
          forms.delete(handle.formId);
          notify();
        }
      };
    },

    updateForm(handle: FormToolHandle): void {
      const current = forms.get(handle.formId);
      if (!current) return;
      forms.set(handle.formId, {
        ...current,
        handle,
      });
      notify();
    },

    focusForm(formId: string): void {
      const current = forms.get(formId);
      if (!current) return;
      forms.set(formId, {
        ...current,
        activatedAt: nextTick(),
      });
      notify();
    },

    resolveSurface(
      targetId?: string,
      kinds?: readonly SurfaceKind[],
    ): SurfaceResolveResult {
      const all = [...surfaces.values()].map(toPublicSurface);
      if (targetId !== undefined) {
        const found = surfaces.get(targetId);
        if (!found) {
          return { status: 'not_found', requestedId: targetId, available: all };
        }
        const entry = toPublicSurface(found);
        if (kinds && !kinds.includes(entry.binding.kind)) {
          return {
            status: 'kind_mismatch',
            entry,
            actualKind: entry.binding.kind,
            expectedKinds: kinds,
          };
        }
        return { status: 'ok', entry };
      }

      const eligible = kinds
        ? all.filter(entry => kinds.includes(entry.binding.kind))
        : all;
      if (eligible.length === 0) return { status: 'empty' };
      if (eligible.length === 1) return { status: 'ok', entry: eligible[0] };

      const maxWeight = Math.max(
        ...eligible.map(entry => ROLE_WEIGHT[entry.binding.surfaceRole]),
      );
      const topTier = eligible.filter(
        entry => ROLE_WEIGHT[entry.binding.surfaceRole] === maxWeight,
      );
      if (topTier.length === 1) return { status: 'ok', entry: topTier[0] };

      const focused = topTier.filter(entry => entry.explicitlyFocused);
      if (focused.length === 0) {
        return { status: 'ambiguous', candidates: topTier };
      }
      focused.sort((left, right) => right.activatedAt - left.activatedAt);
      return { status: 'ok', entry: focused[0] };
    },

    resolveForm(formId?: string): RegistryResolveResult<FormRegistrationEntry> {
      const openEntries = [...forms.values()]
        .filter(entry => entry.handle.isOpen() !== false)
        .map(toPublicForm);

      if (formId !== undefined) {
        const found = forms.get(formId);
        if (!found || found.handle.isOpen() === false) {
          return {
            status: 'not_found',
            requestedId: formId,
            available: openEntries,
          };
        }
        return { status: 'ok', entry: toPublicForm(found) };
      }

      if (openEntries.length === 0) return { status: 'empty' };
      openEntries.sort((left, right) => right.activatedAt - left.activatedAt);
      return { status: 'ok', entry: openEntries[0] };
    },

    getSnapshot() {
      if (!cachedSnapshot) {
        cachedSnapshot = {
          surfaces: [...surfaces.values()].map(toPublicSurface),
          forms: [...forms.values()].map(toPublicForm),
        };
      }
      return cachedSnapshot;
    },

    subscribe(listener: () => void): () => void {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },

    syncActionController(
      id: string,
      controller: RecordActionsController | null,
    ): void {
      if (controller === null) {
        const existing = actionControllers.get(id);
        if (!existing) return;
        actionControllers.delete(id);
        existing.controllerRef.current = null;
        if (existing.unregister) {
          existing.unregister();
          existing.unregister = null;
        }
        const waiter = existing.waiterRef.current;
        if (waiter) {
          existing.waiterRef.current = null;
          waiter.cleanupAbort();
          waiter.resolve({
            ok: false,
            code: 'aborted',
            message: 'Action form unmounted before completing.',
          });
        }
        return;
      }

      let state = actionControllers.get(id);
      if (!state) {
        state = {
          signature: null,
          seq: 0,
          formId: null,
          unregister: null,
          controllerRef: { current: controller },
          waiterRef: { current: null },
          sessionIdRef: { current: 'action-session-0' },
        };
        actionControllers.set(id, state);
      }

      state.controllerRef.current = controller;
      const pending = controller.pending;
      const hasOpenForm = pending !== null && pending.form;
      const openSignature = hasOpenForm
        ? `${pending.action.id}:${pending.place}:${pending.keys.map(String).join(',')}`
        : null;
      const resolvedFormId = hasOpenForm
        ? `action:${pending.action.id}:${pending.place}`
        : null;

      if (state.signature !== openSignature) {
        state.signature = openSignature;
        if (openSignature !== null) {
          state.seq += 1;
        }
        state.sessionIdRef.current = `action-session-${state.seq}`;
      }

      settlePendingSubmitWaiter(state.waiterRef, controller, hasOpenForm);

      if (!hasOpenForm || resolvedFormId === null) {
        if (state.unregister) {
          state.unregister();
          state.unregister = null;
          state.formId = null;
        }
        return;
      }

      if (state.formId !== resolvedFormId || state.unregister === null) {
        if (state.unregister) {
          state.unregister();
          state.unregister = null;
        }
        state.formId = resolvedFormId;
        const handle = createPendingActionHandle(resolvedFormId, {
          controllerRef: state.controllerRef,
          waiterRef: state.waiterRef,
          sessionIdRef: state.sessionIdRef,
        });
        state.unregister = registry.registerForm(handle);
      }
    },

    dispose(): void {
      for (const id of [...actionControllers.keys()]) {
        registry.syncActionController?.(id, null);
      }
      surfaces.clear();
      forms.clear();
      listeners.clear();
      cachedSnapshot = null;
    },
  };

  return registry;
}
