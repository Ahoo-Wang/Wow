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
 * A way off a board or a view resolved to the host's address
 * (host-integration.md 4): the route a host bound to the definition it
 * leads to, the path and what the page there is handed. Headless — the
 * bindings that hold the routes are React's (`/ui`'s `bind`).
 */

import type {
  AnalysisSort,
  DashboardFilters,
  FilterTree,
  RecordSort,
} from '../model/index.js';
import type {
  DashboardTarget,
  SavedViewTarget,
  UnsavedViewTarget,
  ViewHandOver,
  ViewNavigation,
} from './navigation.js';

/** A way off a board or a view that leads to one of the host's resources. */
export type RoutedTarget =
  SavedViewTarget | UnsavedViewTarget | DashboardTarget;

/**
 * Ephemeral query state kept in the address (`?views=`) or history entry
 * (`ViewRouteState.views`) for one data view: its active filter and sort
 * where they differ from the saved view.
 */
export interface ViewEphemeralState {
  filter?: FilterTree;
  sort?: readonly (RecordSort | AnalysisSort)[];
}

/** What the page a route opens is handed with it, as history state. */
export interface ViewRouteState {
  /** A view to open as it came (`DataWorkbench`'s `handOver`). */
  handOver?: ViewHandOver;
  /** A board's filters (`DashboardWorkbench`'s `defaultFilters`). */
  filters?: DashboardFilters;
  /** The tab a board opens on (`defaultTab`); absent, where it was last read. */
  tab?: string | null;
  /**
   * What each board on the page left its filters and tab at, by the board
   * (`/ui`'s `ViewHost` writes it as the reader changes them): several
   * boards on one page each find their own again. A board that wrote
   * nothing here yet reads `filters` and `tab` above.
   */
  boards?: Record<string, { filters?: DashboardFilters; tab?: string | null }>;
  /**
   * Ephemeral filter and sort state of data views kept by the address, keyed
   * by view instance id (`/ui`'s `ViewHost` writes it when `viewsInAddress` or
   * `DataWorkbench`'s `stateInAddress` is on): serves as the fallback when
   * serialized state exceeds the URL length ceiling so a reload in the same
   * tab still restores it.
   */
  views?: Record<string, ViewEphemeralState>;
}

/**
 * A way off a board or a view, resolved through its definition's `route`:
 * the host's path, and what the page there is handed.
 */
export interface ViewRoute {
  kind: 'route';
  path: string;
  state: ViewRouteState;
  /** What was asked for, for a host that wants more of it. */
  target: RoutedTarget;
}

/**
 * What the host's `navigate` is handed: a route, where the target's
 * definition has one; otherwise the target as it came — a URL, or a
 * definition the host bound no route for.
 */
export type ViewDestination = ViewRoute | ViewNavigation;

/**
 * Where a view or a board of a definition lives in the host's address.
 * `target` is the way off it was asked for; it is absent where the engine
 * asks for a link rather than a way off — a resource's or a system view's
 * place in the host's navigation (`useViewNavigation`).
 * @experimental
 */
export type ViewRouteOf = (
  instanceId: string | null,
  target?: RoutedTarget,
) => string;

/**
 * Where the host's router is (host-integration.md 4.2): what the engine
 * reads the open view (`?view=`), the open record (`?id=`) and what a page
 * was handed (`ViewRouteState`, the history entry's state) from.
 */
export interface ViewLocation {
  /** The path, without its search: `/orders`. */
  pathname: string;
  /** The search, with its `?`, or empty. */
  search: string;
  /** The fragment, with its `#`, or empty/absent. */
  hash?: string;
  /** The state of the history entry, as the router keeps it. */
  state: unknown;
}

/**
 * The router port (host-integration.md 4.2): the host's router as the
 * engine reads and moves it — the one bridge to it, whichever library it
 * is. `/react-router`'s `useReactRouter` is one; a host on another router
 * writes these three members over it.
 *
 * The contract is the object's identity: **a new `ViewRouter` object
 * whenever `location` changes, and the same object while it does not.**
 * `ViewHost` hands it down through context, and everything that reads the
 * address — the open view, the open record, a board's filters and tab —
 * re-reads it when, and only when, the object is new. A router mutated in
 * place is never seen to move; one rebuilt on every render reads the
 * address anew on every render. Build it with `useMemo` over the
 * location's parts, as `useReactRouter` does. `go` and `href` are read at
 * the moment they are called, so they may be new functions each time.
 */
export interface ViewRouter {
  /** Where the router is now: a new object, in a new router, as it moves. */
  readonly location: ViewLocation;
  /**
   * Goes to `path` — the host's path, its search included — handing the
   * page there `state` as the history entry's; `replace` replaces the
   * entry rather than adding one.
   */
  go(path: string, options?: { state?: unknown; replace?: boolean }): void;
  /**
   * The href a link to `path` — the host's path, its search and hash
   * included, as `go` takes it — wears in the document (including any
   * router `basename` or `#` hash prefix), or `null` when the router keeps
   * its address in memory alone and has no shareable document URL.
   * Relative hrefs resolve against the document's URL.
   */
  href(path: string): string | null;
}

/**
 * `to` through the route of the definition it leads to, where it has one
 * (`bind`'s `route`, looked up by `bindingOf`): what the host's `navigate`
 * is handed. Pure, and in `/testing` too, so a host's tests of its
 * bindings run the engine's own resolution.
 * @experimental
 */
export function resolveNavigation(
  to: ViewNavigation,
  bindingOf: (definitionId: string) => { route?: ViewRouteOf } | undefined,
): ViewDestination {
  if (to.kind === 'url') return to;
  const route = bindingOf(to.definitionId)?.route;
  if (!route) return to;
  if (to.kind === 'dashboard')
    return {
      kind: 'route',
      path: route(to.instanceId, to),
      state: {
        filters: to.filters,
        ...(to.tab !== undefined ? { tab: to.tab } : {}),
      },
      target: to,
    };
  return {
    kind: 'route',
    path: route(to.kind === 'view' ? to.instanceId : null, to),
    state: { handOver: to },
    target: to,
  };
}
