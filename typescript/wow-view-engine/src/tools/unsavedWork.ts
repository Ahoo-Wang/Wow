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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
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
