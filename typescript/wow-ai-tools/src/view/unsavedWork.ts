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

import type { ToolJsonObject } from '../core/contract.js';
import { toolError } from './text.js';
import type { SurfaceRegistrationEntry, ViewToolRegistry } from './types.js';

/**
 * What a refusal to discard the user's unsaved work tells the model: the
 * user saves or discards it in the interface. No argument of a tool
 * discards it.
 */
export const UNSAVED_WORK_HINT =
  'The user has unsaved changes here. Ask the user to save or discard them in the interface, then try again.';

/**
 * What a refusal to leave over an unsettled unknown write tells the model:
 * this is an unknown outcome (not a version conflict), so only retry or
 * abandon can settle it.
 */
export const UNKNOWN_WRITE_HINT =
  'A write on this view (or an underlying view in its drill chain) has an unknown outcome. Ask the user to retry or abandon it in the interface, or resolve it via view_manage(action: "resolve_conflict", conflictResolution: "retry" | "abandon") (passing writeId or going back first if the pending write is on an underlying view) before switching views.';

/**
 * Whether leaving a registered surface would lose the user's work: by the
 * surface's own leave rule where it gives one, else a draft that differs
 * from its saved view. An embedded surface has no save and holds none. A
 * surface that cannot be read counts as holding some.
 */
export function isSurfaceDirty(entry: SurfaceRegistrationEntry): boolean {
  const { binding } = entry;
  if (binding.surfaceRole === 'embed') return false;
  try {
    return binding.unsavedWork
      ? binding.unsavedWork()
      : binding.runtime.getSnapshot().dirty;
  } catch {
    return true;
  }
}

/**
 * Whether a registered surface holds unsaved draft edits that reverting or
 * resetting the draft would discard (ignoring unsettled writes, which a
 * draft revert does not drop).
 */
export function hasDraftEdits(entry: SurfaceRegistrationEntry): boolean {
  const { binding } = entry;
  if (binding.surfaceRole === 'embed') return false;
  try {
    if (!binding.runtime.getSnapshot().dirty) return false;
    return binding.unsavedWork ? binding.unsavedWork() : true;
  } catch {
    return true;
  }
}

/** Refuses a change that would discard a surface's unsaved draft. */
export function discardRefusal(what: string, targetId: string): ToolJsonObject {
  return toolError(
    'blocked_dirty',
    `${what} would discard its unsaved changes.`,
    { targetId, hint: UNSAVED_WORK_HINT },
  );
}

/**
 * The registered surfaces and open forms holding unsaved work: a surface
 * whose draft differs from its saved view, a form with a field the user
 * edited. A surface or form that cannot be read counts as holding some.
 */
export function unsavedWork(registry: ViewToolRegistry): {
  readonly targetIds: readonly string[];
  readonly formIds: readonly string[];
} {
  const { surfaces, forms } = registry.getSnapshot();
  const targetIds = surfaces
    .filter(isSurfaceDirty)
    .map(entry => entry.binding.targetId);
  const formIds = forms
    .filter(entry => {
      try {
        return entry.handle.isOpen() && entry.handle.snapshot().dirty;
      } catch {
        return true;
      }
    })
    .map(entry => entry.handle.formId);
  return { targetIds, formIds };
}

/**
 * Refuses leaving the page while any registered surface or open form holds
 * unsaved work; `undefined` when nothing would be lost.
 */
export function leaveRefusal(
  registry: ViewToolRegistry,
  what: string,
): ToolJsonObject | undefined {
  const { targetIds, formIds } = unsavedWork(registry);
  if (targetIds.length === 0 && formIds.length === 0) return undefined;
  return toolError(
    'blocked_dirty',
    `${what} would leave unsaved changes behind.`,
    {
      ...(targetIds.length > 0 ? { dirtyTargetIds: [...targetIds] } : {}),
      ...(formIds.length > 0 ? { dirtyFormIds: [...formIds] } : {}),
      hint: UNSAVED_WORK_HINT,
    },
  );
}
