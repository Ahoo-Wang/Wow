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

import {
  isSystemInstanceId,
  type InstancePermissions,
  type ViewPermissions,
} from '@ahoo-wang/wow-view-engine';

/**
 * The view store service's writer roles, mirroring Kotlin's `ViewStoreRoles`
 * (`platform/view-store/view-store-server/.../ViewStoreRoles.kt`):
 *
 * - `SHARED_WRITER`: writes shared views (`(shared)`), shared preferences,
 *   and the tenant's dataset wording;
 * - `SYSTEM_WRITER`: writes stored system views under `(platform)/(system)`
 *   (a platform role).
 */
export const VIEW_STORE_ROLES = {
  /** Writes shared views (`(shared)`), shared preferences, and dataset wording. */
  SHARED_WRITER: 'view-store.shared-writer',
  /** Writes stored system views under `(platform)/(system)` (platform role). */
  SYSTEM_WRITER: 'view-store.system-writer',
} as const;

/** A {@link VIEW_STORE_ROLES} value. */
export type ViewStoreRole =
  (typeof VIEW_STORE_ROLES)[keyof typeof VIEW_STORE_ROLES];

const READ_ONLY_INSTANCE_PERMISSIONS: InstancePermissions = {
  save: false,
  rename: false,
  delete: false,
  changeAudience: false,
};

const UNAUTHENTICATED_VIEW_PERMISSIONS: ViewPermissions = {
  createPersonal: false,
  createShared: false,
  reorder: false,
  setDefault: false,
  editSystem: false,
  editDatasetWording: false,
  instance: () => READ_ONLY_INSTANCE_PERMISSIONS,
};

/**
 * Builds a {@link WowViewStoreOptions.permissions} resolver from the caller's
 * current roles, aligned with the view store service's
 * {@link VIEW_STORE_ROLES}:
 *
 * - when `readRoles(definitionId)` returns `null` or `undefined`
 *   (unauthenticated): every write permission is `false`, including all
 *   instance actions;
 * - when `readRoles(definitionId)` returns an iterable of roles (authenticated,
 *   even when empty): personal views, reordering, and default view selection
 *   are allowed, while shared view writes, audience changes, and dataset
 *   wording edits require {@link VIEW_STORE_ROLES.SHARED_WRITER}, and stored
 *   system view edits require {@link VIEW_STORE_ROLES.SYSTEM_WRITER};
 * - code-declared system views (`isSystemInstanceId(id)`) are always read-only.
 *
 * `instance(id)` is answered by id alone, which does not tell a view's
 * audience: the view engine, which holds each view's audience, holds a
 * shared view's save, rename, delete and move to `createShared` (the shared
 * writer role) and a stored system view's to `editSystem` (the system writer
 * role), so the controls offered are the ones the service allows.
 *
 * The service still enforces authorization on every write; this resolver keeps
 * the UI's controls in sync with the caller's roles.
 *
 * @param readRoles - Returns the caller's current roles for `definitionId`, or
 * `null` / `undefined` when unauthenticated.
 */
export function createRoleViewPermissions(
  readRoles: (definitionId: string) => Iterable<string> | null | undefined,
): (definitionId: string) => ViewPermissions {
  return (definitionId: string): ViewPermissions => {
    const raw = readRoles(definitionId);
    if (raw == null) return UNAUTHENTICATED_VIEW_PERMISSIONS;
    let sharedWriter = false;
    let systemWriter = false;
    for (const role of raw) {
      if (role === VIEW_STORE_ROLES.SHARED_WRITER) sharedWriter = true;
      else if (role === VIEW_STORE_ROLES.SYSTEM_WRITER) systemWriter = true;
    }
    return {
      createPersonal: true,
      createShared: sharedWriter,
      reorder: true,
      setDefault: true,
      editSystem: systemWriter,
      editDatasetWording: sharedWriter,
      instance: (id: string): InstancePermissions => {
        if (isSystemInstanceId(id)) return READ_ONLY_INSTANCE_PERMISSIONS;
        return {
          save: true,
          rename: true,
          delete: true,
          changeAudience: sharedWriter,
        };
      },
    };
  };
}
