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

import { createContext, useCallback, useContext } from 'react';
import { bothAllow } from '../runtime/permissions.js';
import type { ViewEngine } from '../runtime/viewEngine.js';
import {
  permissionsForRolePreset,
  type ViewRolePreset,
} from '../runtime/viewStoreCapabilities.js';
import type { ViewPermissions } from '../store/ViewStore.js';

/**
 * The `ViewHostProps.rolePreset` in force for this subtree; `undefined`
 * outside a `ViewHost` or when no preset is set.
 *
 * Kept per host subtree rather than on `ViewEngine`'s shared
 * `PermissionGuard`, so two hosts over one engine (`viewer` and `admin`) each
 * narrow only their own controls (#10471).
 */
export const RolePresetContext = createContext<ViewRolePreset | undefined>(
  undefined,
);

/**
 * Permissions for `definitionId` on `engine`, bounded by `rolePreset` when set.
 */
export function boundedPermissions(
  engine: ViewEngine,
  definitionId: string,
  rolePreset: ViewRolePreset | undefined,
): ViewPermissions {
  const store = engine.permissions(definitionId);
  return rolePreset === undefined
    ? store
    : bothAllow(store, permissionsForRolePreset(rolePreset));
}

/**
 * Reads `engine.permissions(definitionId)` narrowed by the enclosing
 * `ViewHost`'s `rolePreset`. Changes identity when `engine` or `rolePreset`
 * changes so callers that memoize permissions re-ask without reloading views.
 */
export function useBoundedPermissions(
  engine: ViewEngine,
): (definitionId: string) => ViewPermissions {
  const rolePreset = useContext(RolePresetContext);
  return useCallback(
    (definitionId: string) =>
      boundedPermissions(engine, definitionId, rolePreset),
    [engine, rolePreset],
  );
}
