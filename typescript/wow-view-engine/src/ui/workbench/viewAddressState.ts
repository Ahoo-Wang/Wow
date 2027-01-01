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

import { createContext, useContext } from 'react';
import { isPlainObject } from '../../filter/index.js';
import {
  sameJson,
  type AnalysisSort,
  type DataViewConfig,
  type FilterTree,
  type RecordSort,
} from '../../model/index.js';
import type { ViewRuntime } from '../../runtime/index.js';
import type {
  ViewEphemeralState,
  ViewLocation,
  ViewRouteState,
} from '../../runtime/routes.js';

/** The search parameter holding ephemeral filter and sort state per view. */
export const VIEWS_PARAM = 'views';

export type KeptViews = Record<string, ViewEphemeralState>;

const FORBIDDEN_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

export function isSafeKey(key: string): boolean {
  return key.length > 0 && !FORBIDDEN_KEYS.has(key);
}

/** Filters an untrusted object into a safe map of view ephemeral states. */
export function readViewsRecord(raw: unknown): KeptViews {
  if (!isPlainObject(raw)) return {};
  const out: KeptViews = {};
  for (const [key, value] of Object.entries(raw)) {
    if (!isSafeKey(key) || !isPlainObject(value)) continue;
    const entry: ViewEphemeralState = {};
    if ('filter' in value && isPlainObject(value.filter))
      entry.filter = value.filter as unknown as FilterTree;
    if ('sort' in value && Array.isArray(value.sort))
      entry.sort = value.sort as readonly (RecordSort | AnalysisSort)[];
    if (entry.filter !== undefined || entry.sort !== undefined)
      out[key] = entry;
  }
  return out;
}

/** Reads `ViewRouteState` defensively off a location's history state. */
export function routeStateOf(location: ViewLocation): ViewRouteState {
  const { state } = location;
  return state && typeof state === 'object' ? state : {};
}

/**
 * Reads the `?views=` search parameter defensively, also reporting whether
 * the raw parameter was malformed or structurally unusable.
 */
export function parseAddressViews(search: string): {
  views: KeptViews;
  malformed: boolean;
} {
  const text = new URLSearchParams(search).get(VIEWS_PARAM);
  if (text === null || text === '') return { views: {}, malformed: false };
  try {
    const parsed: unknown = JSON.parse(text);
    if (!isPlainObject(parsed)) return { views: {}, malformed: true };
    const views = readViewsRecord(parsed);
    const malformed = Object.entries(parsed).some(
      ([key, value]) =>
        !isSafeKey(key) ||
        !isPlainObject(value) ||
        ('filter' in value && !isPlainObject(value.filter)) ||
        ('sort' in value && !Array.isArray(value.sort)),
    );
    return { views, malformed };
  } catch {
    return { views: {}, malformed: true };
  }
}

/**
 * Reads the `?views=` search parameter defensively. Malformed JSON, wrong
 * shapes or prototype-pollution keys are ignored and yield `{}`.
 */
export function readAddressViews(search: string): KeptViews {
  return parseAddressViews(search).views;
}

/**
 * Reads the held ephemeral state for `viewKey`: `?views=` wins (a shared or
 * bookmarked link), falling back to `history.state.views` (which keeps states
 * that exceeded the URL length ceiling for same-tab reloads).
 */
export function readHeldViewState(
  location: ViewLocation,
  viewKey: string,
): ViewEphemeralState | null {
  if (!isSafeKey(viewKey)) return null;
  const fromSearch = readAddressViews(location.search)[viewKey];
  if (fromSearch) return fromSearch;
  const fromState = readViewsRecord(routeStateOf(location).views)[viewKey];
  return fromState ?? null;
}

/**
 * Whether `location` holds ephemeral view state in `history.state.views` that
 * was omitted from `?views=` (e.g. because the serialized filters exceeded the
 * URL length ceiling), meaning a shared copy of the URL would drop those
 * filters for another tab.
 */
export function hasOmittedAddressState(
  location: ViewLocation,
  viewKey?: string | null,
): boolean {
  const inState = readViewsRecord(routeStateOf(location).views);
  const inSearch = readAddressViews(location.search);
  if (viewKey) return viewKey in inState && !(viewKey in inSearch);
  return Object.keys(inState).some(key => !(key in inSearch));
}

/** What URL state sync knows about filters that could not travel in `?views=`. */
export interface AddressSyncStatus {
  /** Active filters/sort exceeded URL limits and were omitted from `?views=`. */
  readonly omittedFromAddress: boolean;
  /** An incoming `?views=` parameter held malformed or unusable filters/sort. */
  readonly droppedAddressInput: boolean;
  /** A filter/sort sync to the router address has not yet committed to `router.location`. */
  readonly pendingAddressSync: boolean;
  /** Query string expected in the copied URL when address sync is active; `null` when off. */
  readonly expectedSearch: string | null;
}

export const CLEAN_ADDRESS_SYNC: AddressSyncStatus = {
  omittedFromAddress: false,
  droppedAddressInput: false,
  pendingAddressSync: false,
  expectedSearch: null,
};

export const AddressSyncContext =
  createContext<AddressSyncStatus>(CLEAN_ADDRESS_SYNC);

export function useAddressSyncStatus(): AddressSyncStatus {
  return useContext(AddressSyncContext);
}

/**
 * What the address holds, put back in force by Back or Forward (#9949): only
 * its members change what is in force, and an edit still pending in the
 * draft — of those members too — stays pending, as the reader left it. The
 * draft is set to what is in force with the address's members, applied, and
 * the pending members written back over it.
 */
export function restoreInForce(
  runtime: ViewRuntime<DataViewConfig>,
  restored: Partial<DataViewConfig>,
): void {
  const { draft, applied } = runtime.getSnapshot();
  const members = new Set([...Object.keys(draft), ...Object.keys(applied)]);
  const pending: Record<string, unknown> = {};
  const inForce: Record<string, unknown> = {};
  for (const key of members) {
    const now = (draft as unknown as Record<string, unknown>)[key];
    const was = (applied as unknown as Record<string, unknown>)[key];
    if (sameJson(now, was)) continue;
    pending[key] = now;
    inForce[key] = was;
  }
  runtime.edit({ ...inForce, ...restored });
  runtime.apply();
  if (Object.keys(pending).length > 0) runtime.edit(pending);
}
