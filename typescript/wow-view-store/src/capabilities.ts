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

import type { Fetcher } from '@ahoo-wang/fetcher';
import { readProblem, WowProblemError } from '@ahoo-wang/wow-client';
import {
  isSystemInstanceId,
  type InstancePermissions,
  type ReadOptions,
  type ViewPermissions,
  type ViewScope,
} from '@ahoo-wang/wow-view-engine';
import { failureOf, guard } from './errors.js';

/** CRUD write capabilities for one view audience (`personal` or `shared`). */
export interface AudienceCapabilities {
  readonly create: boolean;
  readonly save: boolean;
  readonly rename: boolean;
  readonly delete: boolean;
}

/** Edit capability for stored system views. */
export interface SystemAudienceCapabilities {
  readonly edit: boolean;
}

/** Per-audience write capabilities returned by `GET /view-store/capabilities`. */
export interface ViewStoreAudienceCapabilities {
  readonly personal: AudienceCapabilities;
  readonly shared: AudienceCapabilities;
  readonly system: SystemAudienceCapabilities;
}

/** Preference write capabilities returned by `GET /view-store/capabilities`. */
export interface ViewStorePreferenceCapabilities {
  readonly reorder: boolean;
  readonly setDefault: boolean;
}

/** Dataset wording write capabilities returned by `GET /view-store/capabilities`. */
export interface ViewStoreDatasetWordingCapabilities {
  readonly edit: boolean;
}

/** Service limits returned by `GET /view-store/capabilities`. */
export interface ViewStoreCapabilityLimits {
  /** Maximum cursor page size (`wow.query.budgets.http.max-page-size`), or `null` when unbounded. */
  readonly maxPageSize: number | null;
  /** Maximum serialized view configuration size in UTF-8 bytes. */
  readonly maxViewConfigBytes: number;
}

/**
 * Authoritative capability snapshot returned by `GET /view-store/capabilities`,
 * mapping 1:1 to {@link ViewPermissions} alongside configured service limits.
 */
export interface ViewStoreCapabilities {
  readonly available: boolean;
  readonly audiences: ViewStoreAudienceCapabilities;
  readonly changeAudience: boolean;
  readonly preferences: ViewStorePreferenceCapabilities;
  readonly datasetWording: ViewStoreDatasetWordingCapabilities;
  readonly limits: ViewStoreCapabilityLimits;
}

const NO_AUDIENCE: AudienceCapabilities = Object.freeze({
  create: false,
  save: false,
  rename: false,
  delete: false,
});

const READ_ONLY_INSTANCE: InstancePermissions = Object.freeze({
  save: false,
  rename: false,
  delete: false,
  changeAudience: false,
});

const READ_ONLY_PERMISSIONS: ViewPermissions = Object.freeze({
  createPersonal: false,
  createShared: false,
  reorder: false,
  setDefault: false,
  editSystem: false,
  editDatasetWording: false,
  instance: () => READ_ONLY_INSTANCE,
});

/**
 * Fallback returned by {@link WowViewStore.capabilities} when the server
 * responds `404` or `501` (view-store not deployed or capabilities endpoint
 * absent), signalling hosts to fall back cleanly to local storage.
 */
export const UNAVAILABLE_VIEW_STORE_CAPABILITIES: ViewStoreCapabilities =
  Object.freeze({
    available: false,
    audiences: Object.freeze({
      personal: NO_AUDIENCE,
      shared: NO_AUDIENCE,
      system: Object.freeze({ edit: false }),
    }),
    changeAudience: false,
    preferences: Object.freeze({ reorder: false, setDefault: false }),
    datasetWording: Object.freeze({ edit: false }),
    limits: Object.freeze({ maxPageSize: null, maxViewConfigBytes: 0 }),
  });

/**
 * Maps a {@link ViewStoreCapabilities} snapshot 1:1 to the view engine's
 * {@link ViewPermissions}.
 *
 * When `capabilities.available` is `false`, every permission is `false`.
 * When `resolveScope` is supplied, `instance(id)` evaluates the exact audience
 * (`'personal'`, `'shared'`, or `'system'`) of `id`; code-declared system views
 * (`system:*`) are always read-only.
 */
export function toViewPermissions(
  capabilities: ViewStoreCapabilities,
  resolveScope?: (id: string) => ViewScope | undefined,
): ViewPermissions {
  if (!capabilities.available) return READ_ONLY_PERMISSIONS;
  const { personal, shared, system } = capabilities.audiences;
  return {
    createPersonal: personal.create,
    createShared: shared.create,
    reorder: capabilities.preferences.reorder,
    setDefault: capabilities.preferences.setDefault,
    editSystem: system.edit,
    editDatasetWording: capabilities.datasetWording.edit,
    instance: (id: string): InstancePermissions => {
      if (isSystemInstanceId(id)) return READ_ONLY_INSTANCE;
      const scope = resolveScope?.(id);
      if (scope === 'personal') {
        return {
          save: personal.save,
          rename: personal.rename,
          delete: personal.delete,
          changeAudience: capabilities.changeAudience,
        };
      }
      if (scope === 'shared') {
        return {
          save: shared.save,
          rename: shared.rename,
          delete: shared.delete,
          changeAudience: capabilities.changeAudience,
        };
      }
      if (scope === 'system') {
        return {
          save: system.edit,
          rename: system.edit,
          delete: system.edit,
          changeAudience: false,
        };
      }
      return {
        save: personal.save || shared.save || system.edit,
        rename: personal.rename || shared.rename || system.edit,
        delete: personal.delete || shared.delete || system.edit,
        changeAudience: capabilities.changeAudience,
      };
    },
  };
}

const CAPABILITIES_PATH = '/view-store/capabilities';

/**
 * Probes `GET ${basePath}/view-store/capabilities` using `fetcher`, returning
 * {@link UNAVAILABLE_VIEW_STORE_CAPABILITIES} on `404` or `501`.
 */
export function probeCapabilities(
  fetcher: Fetcher,
  basePath: string | undefined,
  options: ReadOptions = {},
): Promise<ViewStoreCapabilities> {
  return guard(async () => {
    const url = `${basePath ?? ''}${CAPABILITIES_PATH}`;
    let response: Response;
    try {
      response = await fetcher.fetch(url, {
        method: 'GET',
        headers: { Accept: 'application/json' },
        ...(options.signal === undefined ? {} : { signal: options.signal }),
      });
    } catch (error) {
      const failure = await failureOf(error);
      if (isUnavailableStatus(failure.problem?.status)) {
        return UNAVAILABLE_VIEW_STORE_CAPABILITIES;
      }
      throw failure;
    }
    if (isUnavailableStatus(response.status)) {
      return UNAVAILABLE_VIEW_STORE_CAPABILITIES;
    }
    if (!response.ok) {
      throw await failureOf(new WowProblemError(await readProblem(response)));
    }
    return parseCapabilities(await response.json());
  });
}

function isUnavailableStatus(status: number | undefined): boolean {
  return status === 404 || status === 501;
}

function parseCapabilities(raw: unknown): ViewStoreCapabilities {
  const root = expectRecord(raw, 'capabilities');
  const audiences = expectRecord(root.audiences, 'audiences');
  const personal = expectAudience(audiences.personal, 'audiences.personal');
  const shared = expectAudience(audiences.shared, 'audiences.shared');
  const system = expectRecord(audiences.system, 'audiences.system');
  const preferences = expectRecord(root.preferences, 'preferences');
  const datasetWording = expectRecord(root.datasetWording, 'datasetWording');
  const limits = expectRecord(root.limits, 'limits');
  return {
    available: expectBool(root.available, 'available'),
    audiences: {
      personal,
      shared,
      system: { edit: expectBool(system.edit, 'audiences.system.edit') },
    },
    changeAudience: expectBool(root.changeAudience, 'changeAudience'),
    preferences: {
      reorder: expectBool(preferences.reorder, 'preferences.reorder'),
      setDefault: expectBool(preferences.setDefault, 'preferences.setDefault'),
    },
    datasetWording: {
      edit: expectBool(datasetWording.edit, 'datasetWording.edit'),
    },
    limits: {
      maxPageSize: expectNullableLimit(
        limits.maxPageSize,
        'limits.maxPageSize',
      ),
      maxViewConfigBytes: expectNonNegativeInt(
        limits.maxViewConfigBytes,
        'limits.maxViewConfigBytes',
      ),
    },
  };
}

function expectRecord(value: unknown, name: string): Record<string, unknown> {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) {
    throw new SyntaxError(`Invalid view-store ${name} payload`);
  }
  return value as Record<string, unknown>;
}

function expectAudience(value: unknown, name: string): AudienceCapabilities {
  const rec = expectRecord(value, name);
  return {
    create: expectBool(rec.create, `${name}.create`),
    save: expectBool(rec.save, `${name}.save`),
    rename: expectBool(rec.rename, `${name}.rename`),
    delete: expectBool(rec.delete, `${name}.delete`),
  };
}

function expectBool(value: unknown, name: string): boolean {
  if (typeof value !== 'boolean') {
    throw new SyntaxError(`Invalid view-store ${name}: expected boolean`);
  }
  return value;
}

function expectNonNegativeInt(value: unknown, name: string): number {
  if (typeof value !== 'number' || !Number.isInteger(value) || value < 0) {
    throw new SyntaxError(
      `Invalid view-store ${name}: expected non-negative integer`,
    );
  }
  return value;
}

function expectNullableLimit(value: unknown, name: string): number | null {
  if (value === null || value === undefined) return null;
  return expectNonNegativeInt(value, name);
}
