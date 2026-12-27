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
  type ReadOptions,
  type ViewPermissions,
  type ViewScope,
  viewPermissionsFromCapabilities,
} from '@ahoo-wang/wow-view-engine';
import { parseCapabilities } from '@ahoo-wang/wow-view-engine/spi';
import { failureOf, guard } from './errors.js';
import type { ViewStoreRoutes } from './generated/view-store/routes.js';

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
 * (`system:*`) are always read-only. The view engine's
 * `viewPermissionsFromCapabilities`, which judges each view by the audience
 * it holds.
 */
export function toViewPermissions(
  capabilities: ViewStoreCapabilities,
  resolveScope?: (id: string) => ViewScope | undefined,
): ViewPermissions {
  // One mapping, the view engine's (#9887).
  return viewPermissionsFromCapabilities(capabilities, resolveScope);
}

/**
 * Probes `GET /view-store/capabilities` through the generated service routes,
 * returning {@link UNAVAILABLE_VIEW_STORE_CAPABILITIES} on `404` or `501`.
 */
export function probeCapabilities(
  routes: ViewStoreRoutes,
  options: ReadOptions = {},
): Promise<ViewStoreCapabilities> {
  return guard(async () => {
    let raw: unknown;
    try {
      raw = await routes.capabilities(
        options.signal === undefined ? {} : { signal: options.signal },
      );
    } catch (error) {
      if (error instanceof SyntaxError) throw error;
      const failure = await failureOf(error);
      if (isUnavailableStatus(failure.problem?.status)) {
        return UNAVAILABLE_VIEW_STORE_CAPABILITIES;
      }
      throw failure;
    }
    return parseCapabilities(raw);
  });
}

function isUnavailableStatus(status: number | undefined): boolean {
  return status === 404 || status === 501;
}
