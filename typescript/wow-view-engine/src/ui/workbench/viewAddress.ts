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

/**
 * Ephemeral data-view query state in the address (`?views=`, UI-19 / #9286):
 * under a `ViewHost` with a router and `viewsInAddress` (or a workbench's
 * `stateInAddress`), a data view's active filter and sort — where they differ
 * from the saved view — are synced to the URL with `replace: true` so links
 * can be shared, bookmarked or reloaded without polluting browser history.
 *
 * Invalid or stale URL entries (unknown fields, unsupported operators,
 * non-sortable fields, malformed JSON) fall back gracefully per member to the
 * saved view; oversized states are omitted from `?views=` (removing any stale
 * shorter URL entry) while kept in history state so same-tab reload still
 * restores them.
 */

import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { validateAnalysis } from '../../analysis/index.js';
import { isSimpleTree, validateFilter } from '../../filter/index.js';
import {
  sameJson,
  type AnalysisSort,
  type AnalysisViewConfig,
  type DataViewConfig,
  type Issue,
  type RecordSort,
  type RecordViewConfig,
  type ViewConfig,
} from '../../model/index.js';
import { validateRecord } from '../../record/index.js';
import type {
  AnyViewRuntime,
  ViewRuntime,
  ViewRuntimeState,
} from '../../runtime/index.js';
import type {
  ViewEphemeralState,
  ViewLocation,
  ViewRouteState,
} from '../../runtime/routes.js';
import { useViewRouter } from './ViewEngineProvider.js';
import {
  AddressSyncContext,
  CLEAN_ADDRESS_SYNC,
  hasOmittedAddressState,
  isSafeKey,
  parseAddressViews,
  readAddressViews,
  readViewsRecord,
  routeStateOf,
  useAddressSyncStatus,
  VIEWS_PARAM,
  type AddressSyncStatus,
  type KeptViews,
} from './viewAddressState.js';

export {
  AddressSyncContext,
  hasOmittedAddressState,
  readAddressViews,
  useAddressSyncStatus,
  VIEWS_PARAM,
  type AddressSyncStatus,
};

/**
 * Maximum URL-encoded length of the `views=...` query parameter written to the
 * address, keeping shared URLs safely below browser, proxy and CDN limits.
 */
export const MAX_VIEW_STATE_PARAM_LENGTH = 2048;

/**
 * Maximum total length of the query string (`?…`) when syncing view state into
 * the address.
 */
export const MAX_VIEW_ADDRESS_SEARCH_LENGTH = 4096;

function hasBlockingError(issues: readonly Issue[]): boolean {
  return issues.some(entry => entry.severity === 'error');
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
 * Computes the minimal ephemeral diff between `applied` and `saved`: only
 * `filter` and/or `sort` when they actually differ from the saved baseline.
 * Returns `null` when both match the saved view.
 */
export function extractViewEphemeralState(
  applied: DataViewConfig,
  saved: DataViewConfig,
): ViewEphemeralState | null {
  if (applied.kind !== saved.kind) return null;
  const filterChanged = !sameJson(applied.filter, saved.filter);
  const sortChanged = !sameJson(applied.sort, saved.sort);
  if (!filterChanged && !sortChanged) return null;
  return {
    ...(filterChanged ? { filter: applied.filter } : {}),
    ...(sortChanged ? { sort: applied.sort } : {}),
  };
}

/**
 * Validates an untrusted `entry` from the URL or history state against the
 * runtime's definition, kinds and limits. `filter` and `sort` are checked
 * independently so a stale sort field never discards a valid filter, and a
 * stale filter field never discards a valid sort.
 */
export function resolveViewEphemeralPatch(
  entry: ViewEphemeralState | null,
  runtime: ViewRuntime<DataViewConfig>,
  saved: DataViewConfig,
): Partial<RecordViewConfig> | Partial<AnalysisViewConfig> | null {
  if (!entry) return null;
  const patch: Record<string, unknown> = {};

  if (entry.filter !== undefined) {
    const filterIssues = validateFilter(
      runtime.fields,
      entry.filter,
      runtime.kinds,
      { limits: runtime.limits },
    );
    if (!hasBlockingError(filterIssues)) {
      patch.filter = entry.filter;
      patch.filterMode = isSimpleTree(entry.filter)
        ? saved.filterMode
        : 'advanced';
    }
  }

  if (entry.sort !== undefined) {
    if (saved.kind === 'record') {
      const candidate: RecordViewConfig = {
        ...saved,
        sort: entry.sort as RecordSort[],
      };
      const sortIssues = validateRecord(
        runtime.definition,
        candidate,
        runtime.kinds,
        { limits: runtime.limits },
      ).filter(found => found.path[0] === 'sort');
      if (!hasBlockingError(sortIssues)) patch.sort = entry.sort;
    } else {
      const candidate: AnalysisViewConfig = {
        ...saved,
        sort: entry.sort as AnalysisSort[],
      };
      const sortIssues = validateAnalysis(
        runtime.definition,
        candidate,
        runtime.kinds,
        { limits: runtime.limits },
      ).filter(found => found.path[0] === 'sort');
      if (!hasBlockingError(sortIssues)) patch.sort = entry.sort;
    }
  }

  return Object.keys(patch).length > 0 ? patch : null;
}

export interface AddressLengthLimits {
  maxParamLength?: number;
  maxSearchLength?: number;
}

/**
 * Builds the next path and history state after updating `viewKey`'s ephemeral
 * state to `next` (`null` removes it). Preserves all other query parameters,
 * other views' entries, and unrelated history state.
 *
 * When the serialized `?views=` parameter or full search exceeds the length
 * ceiling, `viewKey` is omitted from `?views=` (so no stale shorter filter
 * lingers in the URL and JSON is never truncated) while kept in
 * `history.state.views` for same-tab reload recovery.
 */
export function writeAddressViews(
  location: ViewLocation,
  viewKey: string,
  next: ViewEphemeralState | null,
  limits: AddressLengthLimits = {},
): { path: string; search: string; state: ViewRouteState; inSearch: boolean } {
  const maxParamLength = limits.maxParamLength ?? MAX_VIEW_STATE_PARAM_LENGTH;
  const maxSearchLength =
    limits.maxSearchLength ?? MAX_VIEW_ADDRESS_SEARCH_LENGTH;

  const existingSearch = readAddressViews(location.search);
  const existingState = routeStateOf(location);
  const existingStateViews = readViewsRecord(existingState.views);

  const nextStateViews: KeptViews = { ...existingStateViews };
  if (next === null) delete nextStateViews[viewKey];
  else nextStateViews[viewKey] = next;

  const nextRouteState: ViewRouteState = { ...existingState };
  if (Object.keys(nextStateViews).length === 0) delete nextRouteState.views;
  else nextRouteState.views = nextStateViews;

  // Build search params with `viewKey` removed first; add it back only if it
  // fits within the URL length ceilings.
  const withoutKey: KeptViews = { ...existingSearch };
  delete withoutKey[viewKey];

  const candidateSearchViews: KeptViews =
    next === null ? withoutKey : { ...withoutKey, [viewKey]: next };

  const buildSearch = (views: KeptViews): string => {
    const params = new URLSearchParams(location.search);
    if (Object.keys(views).length === 0) params.delete(VIEWS_PARAM);
    else params.set(VIEWS_PARAM, JSON.stringify(views));
    const encoded = params.toString();
    return encoded ? `?${encoded}` : '';
  };

  let inSearch = next !== null;
  let search: string;
  if (next === null) {
    search = buildSearch(withoutKey);
  } else {
    const serialized = JSON.stringify(candidateSearchViews);
    const paramEncoded = new URLSearchParams([
      [VIEWS_PARAM, serialized],
    ]).toString();
    const candidateSearch = buildSearch(candidateSearchViews);
    if (
      paramEncoded.length <= maxParamLength &&
      candidateSearch.length <= maxSearchLength
    ) {
      search = candidateSearch;
    } else {
      // Exceeds URL length limit: drop this view's entry from `?views=` so we
      // never truncate JSON or leave a stale filter behind in the address.
      inSearch = false;
      search = buildSearch(withoutKey);
    }
  }

  return {
    path: `${location.pathname}${search}`,
    search,
    state: nextRouteState,
    inSearch,
  };
}

/**
 * Removes `viewKey` from `?views=` in `path` (if present), keeping every other
 * search parameter and every other view's entry intact. Used when switching a
 * workbench to a different view so the new view's URL starts clean while
 * Browser Back returns to the previous entry with its `?views=` intact.
 */
export function stripViewFromPath(
  path: string,
  viewKey: string | null,
): string {
  if (!viewKey) return path;
  const queryAt = path.indexOf('?');
  if (queryAt < 0) return path;
  const pathname = path.slice(0, queryAt);
  const search = path.slice(queryAt);
  const existing = readAddressViews(search);
  if (!(viewKey in existing)) return path;
  delete existing[viewKey];
  const params = new URLSearchParams(search);
  if (Object.keys(existing).length === 0) params.delete(VIEWS_PARAM);
  else params.set(VIEWS_PARAM, JSON.stringify(existing));
  const next = params.toString();
  return next ? `${pathname}?${next}` : pathname;
}

export interface AddressedViewStateOptions {
  /** Whether URL state sync is active for this workbench. */
  enabled: boolean;
  runtime: AnyViewRuntime | null;
  state: ViewRuntimeState<ViewConfig> | null;
  /** Whether a held unsaved view (new/drill/follow) is currently on screen. */
  held: boolean;
  /** Whether the open view was just handed over from a board or embed. */
  handedOver: boolean;
  /** Optional length limits (useful for testing). */
  limits?: AddressLengthLimits;
}

interface PendingWrite {
  targetSearch: string;
  targetStateViews: KeptViews | undefined;
  searchChanged: boolean;
  knownSearches: Set<string>;
}

/**
 * Syncs a data workbench's ephemeral query state (active `applied` filter and
 * sort where they differ from the saved baseline) to and from `ViewRouter`.
 *
 * - Restores valid URL state on open and on external navigation (Back/Forward).
 * - Writes applied changes back with `replace: true` so browser history is not
 *   polluted by every filter or sort tweak.
 * - No-op when `enabled` is false or when no `ViewRouter` is present.
 */
export function useAddressedViewState({
  enabled,
  runtime,
  state,
  held,
  handedOver,
  limits,
}: AddressedViewStateOptions): AddressSyncStatus {
  const router = useViewRouter();
  const latestRouter = useRef(router);
  useLayoutEffect(() => {
    latestRouter.current = router;
  });

  const hydrated = useRef<{
    runtime: ViewRuntime<DataViewConfig>;
    search: string;
  } | null>(null);
  const pendingWrite = useRef<PendingWrite | null>(null);
  const [status, setStatus] = useState<AddressSyncStatus>(CLEAN_ADDRESS_SYNC);

  const dataRuntime =
    runtime && runtime.kind !== 'dashboard'
      ? (runtime as ViewRuntime<DataViewConfig>)
      : null;
  const savedInstance = state?.saved ?? null;
  const savedConfig =
    savedInstance && savedInstance.config.kind !== 'dashboard'
      ? savedInstance.config
      : null;
  const appliedConfig =
    state && state.applied.kind !== 'dashboard' ? state.applied : null;
  const viewKey = savedInstance?.id ?? null;
  const search = router?.location.search ?? '';
  const locationState = router?.location.state;
  const maxParamLength = limits?.maxParamLength;
  const maxSearchLength = limits?.maxSearchLength;

  useEffect(() => {
    const activeRouter = latestRouter.current;
    if (
      !enabled ||
      !activeRouter ||
      !dataRuntime ||
      !savedConfig ||
      !appliedConfig ||
      !viewKey ||
      held
    ) {
      setStatus(current =>
        current.omittedFromAddress || current.droppedAddressInput
          ? CLEAN_ADDRESS_SYNC
          : current,
      );
      return;
    }

    const updateStatus = (next: AddressSyncStatus) =>
      setStatus(current =>
        current.omittedFromAddress === next.omittedFromAddress &&
        current.droppedAddressInput === next.droppedAddressInput
          ? current
          : next,
      );

    const location = activeRouter.location;
    const isSameRuntime = hydrated.current?.runtime === dataRuntime;
    const pending = isSameRuntime ? pendingWrite.current : null;
    if (
      pending !== null &&
      location.search === pending.targetSearch &&
      (pending.searchChanged ||
        sameJson(
          routeStateOf(location).views ?? null,
          pending.targetStateViews ?? null,
        ))
    ) {
      pendingWrite.current = null;
      hydrated.current = { runtime: dataRuntime, search: location.search };
    }
    const activePending = isSameRuntime ? pendingWrite.current : null;
    const isExternalSearchChange =
      isSameRuntime &&
      hydrated.current?.search !== location.search &&
      !(
        activePending !== null &&
        activePending.knownSearches.has(location.search)
      );

    if (!isSameRuntime || isExternalSearchChange) {
      hydrated.current = { runtime: dataRuntime, search: location.search };
      pendingWrite.current = null;
      // On initial open of a view handed over from a dashboard, let the
      // hand-over filter win rather than overwriting it with an older URL.
      if (!isSameRuntime && handedOver) {
        updateStatus(CLEAN_ADDRESS_SYNC);
        return;
      }
      updateStatus(
        hydrateFromAddress({
          location,
          viewKey,
          runtime: dataRuntime,
          savedConfig,
          appliedConfig,
          isExternalSearchChange,
        }),
      );
      return;
    }

    // Hydrated runtime whose applied config (or saved baseline) changed: sync
    // the minimal diff into the URL with `replace: true`.
    const diff = extractViewEphemeralState(appliedConfig, savedConfig);
    const currentPath = `${location.pathname}${location.search}`;
    const currentState = routeStateOf(location);
    const written = writeAddressViews(location, viewKey, diff, {
      ...(maxParamLength === undefined ? {} : { maxParamLength }),
      ...(maxSearchLength === undefined ? {} : { maxSearchLength }),
    });
    const omittedFromAddress = diff !== null && !written.inSearch;

    if (activePending !== null) {
      updateStatus({ omittedFromAddress, droppedAddressInput: false });
      if (
        written.search === activePending.targetSearch &&
        sameJson(
          written.state.views ?? null,
          activePending.targetStateViews ?? null,
        )
      )
        return;
      activePending.targetSearch = written.search;
      activePending.targetStateViews = written.state.views;
      activePending.searchChanged = written.search !== location.search;
      activePending.knownSearches.add(location.search);
      activePending.knownSearches.add(written.search);
      activeRouter.go(written.path, { state: written.state, replace: true });
      return;
    }

    const pathChanged = written.path !== currentPath;
    const viewsStateChanged = !sameJson(
      currentState.views ?? null,
      written.state.views ?? null,
    );
    if (!pathChanged && !viewsStateChanged) {
      setStatus(current =>
        current.omittedFromAddress === omittedFromAddress
          ? current
          : { ...current, omittedFromAddress },
      );
      return;
    }

    updateStatus({ omittedFromAddress, droppedAddressInput: false });
    pendingWrite.current = {
      targetSearch: written.search,
      targetStateViews: written.state.views,
      searchChanged: written.search !== location.search,
      knownSearches: new Set([location.search, written.search]),
    };
    activeRouter.go(written.path, { state: written.state, replace: true });
  }, [
    enabled,
    dataRuntime,
    savedConfig,
    appliedConfig,
    viewKey,
    held,
    handedOver,
    search,
    locationState,
    maxParamLength,
    maxSearchLength,
  ]);

  return status;
}

function hydrateFromAddress({
  location,
  viewKey,
  runtime,
  savedConfig,
  appliedConfig,
  isExternalSearchChange,
}: {
  location: ViewLocation;
  viewKey: string;
  runtime: ViewRuntime<DataViewConfig>;
  savedConfig: DataViewConfig;
  appliedConfig: DataViewConfig;
  isExternalSearchChange: boolean;
}): AddressSyncStatus {
  const parsedSearch = parseAddressViews(location.search);
  const heldEntry = readHeldViewState(location, viewKey);
  const validPatch = resolveViewEphemeralPatch(heldEntry, runtime, savedConfig);
  const droppedAddressInput =
    parsedSearch.malformed ||
    (heldEntry !== null &&
      ((heldEntry.filter !== undefined &&
        !(validPatch && 'filter' in validPatch)) ||
        (heldEntry.sort !== undefined &&
          !(validPatch && 'sort' in validPatch))));
  if (validPatch) {
    const nextFilter =
      'filter' in validPatch && validPatch.filter !== undefined
        ? validPatch.filter
        : savedConfig.filter;
    const nextFilterMode =
      'filterMode' in validPatch && validPatch.filterMode !== undefined
        ? validPatch.filterMode
        : savedConfig.filterMode;
    const nextSort =
      'sort' in validPatch && validPatch.sort !== undefined
        ? validPatch.sort
        : savedConfig.sort;
    if (
      !sameJson(appliedConfig.filter, nextFilter) ||
      !sameJson(appliedConfig.sort, nextSort)
    )
      restoreInForce(runtime, {
        filter: nextFilter,
        filterMode: nextFilterMode,
        sort: nextSort,
      } as Partial<DataViewConfig>);
  } else if (
    isExternalSearchChange &&
    (!sameJson(appliedConfig.filter, savedConfig.filter) ||
      !sameJson(appliedConfig.sort, savedConfig.sort))
  ) {
    restoreInForce(runtime, {
      filter: savedConfig.filter,
      filterMode: savedConfig.filterMode,
      sort: savedConfig.sort,
    } as Partial<DataViewConfig>);
  }
  return {
    omittedFromAddress: hasOmittedAddressState(location, viewKey),
    droppedAddressInput,
  };
}

/**
 * What the address holds, put back in force by Back or Forward (#9949): only
 * its members change what is in force, and an edit still pending in the
 * draft — of those members too — stays pending, as the reader left it. The
 * draft is set to what is in force with the address's members, applied, and
 * the pending members written back over it.
 */
function restoreInForce(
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
