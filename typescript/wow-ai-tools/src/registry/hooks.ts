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

import { useEffect, useId } from 'react';
import {
  useRegisterMountedSurface,
  type RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import { useToolRegistry } from './context.js';
import type { SurfaceToolBinding, ViewToolRegistry } from '../view/types.js';

export {
  ToolRegistryContext,
  ToolRegistryProvider,
  ToolSurfaceScope,
  useRegisterForm,
  useScopedToolRegistry,
  useToolRegistry,
  type ToolRegistryProviderProps,
  type ToolSurfaceScopeProps,
} from './context.js';
export {
  type RecordDetailBridgeHandle,
  type RecordDetailReport,
  type RecordDetailStatus,
  type ReportRecordDetail,
  type SurfaceCapabilitiesOverlay,
  useAttachSurfaceCapabilities,
  useRecordDetailBridge,
  useReportRecordDetail,
} from './detailBridge.js';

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
  // Without an active tool registry, pass `null` as the binding too so the
  // engine's hook does not fall back to an inherited non-registry surface host.
  useRegisterMountedSurface(activeRegistry ? binding : null, activeRegistry);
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
 * `fillInput` prefill (never over a field the reader edited), sync `void` `controller.confirm()`, `controller.stop()` on abort,
 * and `ActionInputError` (`pending.returned`) / `controller.outcome` results.
 */
export function useRegisterPendingActionForm(
  controller: RecordActionsController | null,
  options?: PendingActionFormOptions,
): void {
  const activeRegistry = useToolRegistry(options?.registry);
  const controllerId = useId();
  const formId = options?.formId;

  useEffect(() => {
    if (!activeRegistry?.syncActionController) return;
    activeRegistry.syncActionController(controllerId, controller, formId);
  }, [activeRegistry, controllerId, controller, formId]);

  useEffect(() => {
    if (!activeRegistry?.syncActionController) return;
    return () => {
      activeRegistry.syncActionController?.(controllerId, null);
    };
  }, [activeRegistry, controllerId]);
}
