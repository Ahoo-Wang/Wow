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

import type { CallerMark } from '../core/confirmedTool.js';
import type { SurfaceKind, ViewToolRegistry } from './types.js';
import { resolveSurfaceOrError } from './wait.js';

/**
 * Whose data `engine` reads now: the engine itself and its `callerEpoch`. Two
 * engines both start at epoch `0`, so the epoch alone names no caller. `null`
 * without an engine; `undefined` for one that does not tell its epoch.
 */
export function callerMarkOf(
  engine: { readonly callerEpoch?: unknown } | null | undefined,
): CallerMark | null | undefined {
  if (engine === null || engine === undefined) return null;
  const epoch = engine.callerEpoch;
  return typeof epoch === 'number' ? { source: engine, epoch } : undefined;
}

/**
 * Whose data the surface `targetId` names, or the active one, shows now;
 * `undefined` where there is no such surface.
 */
export function surfaceCallerOf(
  registry: ViewToolRegistry,
  targetId: unknown,
  kinds?: readonly SurfaceKind[],
): CallerMark | null | undefined {
  const resolved = resolveSurfaceOrError(
    registry,
    typeof targetId === 'string' ? targetId : undefined,
    kinds,
  );
  return resolved.ok ? callerMarkOf(resolved.entry.binding.engine) : undefined;
}
