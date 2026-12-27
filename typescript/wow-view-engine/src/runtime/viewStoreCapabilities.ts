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
  ViewStoreError,
  type ViewScope,
} from '../model/index.js';
import type {
  InstancePermissions,
  ReadOptions,
  ViewPermissions,
  ViewStore,
} from '../store/ViewStore.js';
import { sourceFailure } from './failure/sourceReason.js';

/**
 * Minimal HTTP response contract read by headless capability/catalog helpers (DOM-lib-free).
 * @experimental
 */
export interface HttpResponseLike {
  readonly ok: boolean;
  readonly status: number;
  json(): Promise<unknown>;
}

/**
 * Minimal HTTP fetcher contract matching `@ahoo-wang/fetcher`'s `Fetcher` without DOM types.
 * @experimental
 */
export interface HttpFetcherLike {
  fetch(
    url: string,
    init?: {
      readonly method?: string;
      readonly headers?: Record<string, string>;
      readonly signal?: AbortSignal;
    },
  ): Promise<HttpResponseLike>;
}

/** Role-based permission preset accepted by `ViewHostProps.rolePreset`. */
export type ViewRolePreset = 'viewer' | 'analyst' | 'admin';

/** Wire contract for per-audience write capabilities (`GET /view-store/capabilities`). */
export interface ViewStoreCapabilitiesSnapshot {
  readonly available: boolean;
  readonly audiences: {
    readonly personal: {
      readonly create: boolean;
      readonly save: boolean;
      readonly rename: boolean;
      readonly delete: boolean;
    };
    readonly shared: {
      readonly create: boolean;
      readonly save: boolean;
      readonly rename: boolean;
      readonly delete: boolean;
    };
    readonly system: {
      readonly edit: boolean;
    };
  };
  readonly changeAudience: boolean;
  readonly preferences: {
    readonly reorder: boolean;
    readonly setDefault: boolean;
  };
  readonly datasetWording: {
    readonly edit: boolean;
  };
  readonly limits: {
    readonly maxPageSize: number | null;
    readonly maxViewConfigBytes: number;
  };
}

/** A remote `ViewStore` (such as `WowViewStore`) capable of reporting server capabilities. */
export interface CapabilityAwareViewStore extends ViewStore {
  capabilities?(options?: ReadOptions): Promise<ViewStoreCapabilitiesSnapshot>;
}

const NO_AUDIENCE = Object.freeze({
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

const UNAVAILABLE_CAPABILITIES: ViewStoreCapabilitiesSnapshot = Object.freeze({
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
 * Maps a {@link ViewStoreCapabilitiesSnapshot} 1:1 onto {@link ViewPermissions},
 * matching `@ahoo-wang/wow-view-store`'s `toViewPermissions` contract.
 * @experimental
 */
export function viewPermissionsFromCapabilities(
  capabilities: ViewStoreCapabilitiesSnapshot,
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

/**
 * Properties on a fetcher or transport error that can carry request headers
 * (`Authorization`, `Cookie`, `Proxy-Authorization`, `CoSec-Identity`),
 * interceptor attributes, or request/response config.
 */
const REQUEST_KEYS = [
  'exchange',
  'request',
  'response',
  'headers',
  'attributes',
  'fetcher',
  'config',
  'options',
] as const;

/**
 * Whether `error`, or any error beneath it in `cause` or `errors`, holds the
 * request or transport context it failed for: request headers and attributes
 * carry the caller's credentials.
 */
function holdsRequest(error: unknown): boolean {
  const seen = new Set<unknown>();
  const stack: unknown[] = [error];
  while (stack.length > 0) {
    const at = stack.pop();
    if (typeof at !== 'object' || at === null || seen.has(at)) continue;
    seen.add(at);
    if (
      at instanceof Map ||
      (typeof Headers !== 'undefined' && at instanceof Headers)
    ) {
      return true;
    }
    for (const key of REQUEST_KEYS) {
      if (key in at) return true;
    }
    const record = at as { cause?: unknown; errors?: unknown };
    if (record.cause !== undefined) stack.push(record.cause);
    if (Array.isArray(record.errors)) {
      for (const item of record.errors) stack.push(item);
    }
  }
  return false;
}

/**
 * Why the capabilities are not known: nothing says whether a store is there.
 * What is thrown reaches the host's logs and error reporters, so a `cause`
 * that holds the request is left out; `why` has the server's own words.
 */
function unread(
  why: string,
  isRefused = false,
  cause?: unknown,
): ViewStoreError {
  return new ViewStoreError(
    isRefused ? 'FORBIDDEN' : 'UNAVAILABLE',
    `The view store's capabilities could not be read: ${why}.`,
    cause === undefined || holdsRequest(cause) ? {} : { cause },
  );
}

/**
 * Probes `GET ${basePath ?? ''}/view-store/capabilities` with `fetcher`,
 * returning `{ available: false, ... }` cleanly on `404` or `501` so hosts can
 * fall back to local or ephemeral storage. Any other failure, and an answer
 * that is no capabilities, says nothing about whether the store is there: it
 * is thrown, as a {@link ViewStoreError}, so nobody falls back over a server
 * that was busy or refused the caller.
 * @experimental
 */
export async function probeRemoteViewStoreCapabilities(
  fetcher: HttpFetcherLike,
  basePath: string | undefined,
  options: ReadOptions = {},
): Promise<ViewStoreCapabilitiesSnapshot> {
  const prefix = (basePath ?? '').replace(/\/+$/, '');
  const url = `${prefix}/view-store/capabilities`;
  let response: HttpResponseLike;
  try {
    response = await fetcher.fetch(url, {
      method: 'GET',
      headers: { Accept: 'application/json' },
      ...(options.signal === undefined ? {} : { signal: options.signal }),
    });
  } catch (error) {
    const failure = await sourceFailure(error);
    if (failure.status === 404 || failure.status === 501) {
      return UNAVAILABLE_CAPABILITIES;
    }
    options.signal?.throwIfAborted();
    throw unread(
      failure.reason,
      failure.status === 401 || failure.status === 403,
      error,
    );
  }
  if (response.status === 404 || response.status === 501) {
    return UNAVAILABLE_CAPABILITIES;
  }
  if (!response.ok) {
    throw unread(
      `HTTP ${response.status}`,
      response.status === 401 || response.status === 403,
    );
  }
  let body: unknown;
  try {
    body = await response.json();
  } catch (error) {
    throw unread('the answer is not JSON', false, error);
  }
  if (saysOnlyUnavailable(body)) return UNAVAILABLE_CAPABILITIES;
  let parsed: ViewStoreCapabilitiesSnapshot;
  try {
    parsed = parseCapabilities(body);
  } catch (error) {
    throw unread(
      error instanceof Error ? error.message : 'the answer is no capabilities',
      false,
      error,
    );
  }
  return parsed.available ? parsed : UNAVAILABLE_CAPABILITIES;
}

/** Whether `body` is `{ available: false }` and nothing else: no store, said short. */
function saysOnlyUnavailable(body: unknown): boolean {
  return (
    typeof body === 'object' &&
    body !== null &&
    !Array.isArray(body) &&
    Object.keys(body).length === 1 &&
    (body as { available?: unknown }).available === false
  );
}

/**
 * Reads the answer of `GET /view-store/capabilities` strictly: every
 * permission is a boolean and every limit a non-negative integer, an unbounded
 * `maxPageSize` being `null` or left out. Anything else throws a
 * `SyntaxError` that names the member, so no permission is guessed from a
 * corrupt answer. A member it does not know is left out.
 * @experimental
 */
export function parseCapabilities(raw: unknown): ViewStoreCapabilitiesSnapshot {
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

function expectAudience(
  value: unknown,
  name: string,
): ViewStoreCapabilitiesSnapshot['audiences']['personal'] {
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

/**
 * Maps a high-level {@link ViewRolePreset} (`'viewer' | 'analyst' | 'admin'`)
 * onto its {@link ViewPermissions} upper bound.
 */
export function permissionsForRolePreset(
  rolePreset: ViewRolePreset,
): ViewPermissions {
  if (rolePreset === 'viewer') return READ_ONLY_PERMISSIONS;
  if (rolePreset === 'analyst') {
    return {
      createPersonal: true,
      createShared: true,
      reorder: true,
      setDefault: true,
      editSystem: false,
      editDatasetWording: false,
      instance: id =>
        isSystemInstanceId(id)
          ? READ_ONLY_INSTANCE
          : { save: true, rename: true, delete: true, changeAudience: true },
    };
  }
  return {
    createPersonal: true,
    createShared: true,
    reorder: true,
    setDefault: true,
    editSystem: true,
    editDatasetWording: true,
    instance: id =>
      isSystemInstanceId(id)
        ? READ_ONLY_INSTANCE
        : { save: true, rename: true, delete: true, changeAudience: true },
  };
}
