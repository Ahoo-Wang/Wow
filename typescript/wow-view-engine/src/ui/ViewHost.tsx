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
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useSyncExternalStore,
  type ReactNode,
} from 'react';
import type { ViewEngine } from '../runtime/index.js';
import type { ViewDestination, ViewRouter } from '../runtime/routes.js';
import type { ViewRolePreset } from '../runtime/viewStoreCapabilities.js';
import {
  useSurfaceHost,
  type ViewSurfaceHost,
  ViewSurfaceHostContext,
} from '../react/surfaceHost.js';
import {
  routerNavigate,
  useAddressedDetail,
  useLatestRouter,
} from './workbench/address.js';
import type { ViewBinding } from './workbench/bindings.js';
import type { EntityBinding } from './workbench/entityBindings.js';
import type { WowViewApp } from './workbench/viewApp.js';
import { ColorModeHost, type HostColorMode } from './colorMode.js';
import type { ViewMessages } from './kit/messages.js';
import type { ViewPreset } from './kit/presets.js';
import {
  useHosted,
  ViewEngineProvider,
  type HostCellRenderers,
  type ViewHostHeight,
} from './workbench/ViewEngineProvider.js';

/** Where `ViewHost` reads its theme tokens from (`'host' | 'preset' | 'auto'`). */
export type ViewTokenSource = 'host' | 'preset' | 'auto';

export interface ViewHostProps {
  /**
   * One-stop L2 view application produced by `createWowViewApp`: supplies
   * `engine`, `bindings`, and `entities` automatically; explicit props override.
   */
  app?: WowViewApp;
  /**
   * The application's engine, built once (host-integration.md 4) — the
   * data port: its `resources` and its `store`. An inner host without one
   * uses `app.engine` or the outer host's.
   */
  engine?: ViewEngine;
  /**
   * The language port: the language values show in, the outer host's when
   * left out. A change of it redraws what is open and rebuilds nothing.
   */
  locale?: string;
  /**
   * The language port's words, merged over those in force — the engine's
   * own and the definitions' keys (`text(key)`) alike — so switching them
   * redraws every open view in them without reopening, re-querying or
   * dirtying anything (3.1).
   */
  messages?: ViewMessages;
  /**
   * The router port (4.2): the host's router — `useReactRouter()` from
   * `/react-router`, or three members over another.
   */
  router?: ViewRouter;
  /** Whether a board's filters and tab are kept in the address's search (`?boards=`). */
  boardsInAddress?: boolean;
  /** Whether a data view's ephemeral query state is synced into the address's search (`?views=`). */
  viewsInAddress?: boolean;
  /** Whether the surface's single-character shortcuts (`/` / `J` / `K`) act. */
  characterKeys?: boolean;
  /** Every way off a board or a view, in the host's own hands instead of the router's. */
  navigate?(to: ViewDestination): void;
  /**
   * Each resource's behaviour in this host (`bind`) — its route, its
   * reading and the commands on its records; an inner host's wins by id.
   */
  bindings?: readonly ViewBinding[];
  /**
   * Entity-level bindings (`bindEntity('context.aggregate', ...)`): their
   * chips are drawn in the record views of every data workbench under this
   * host.
   */
  entities?: readonly EntityBinding[];
  /**
   * Custom table/card cell renderers keyed by field name across definitions,
   * applied on every record surface under this host (workbench, dashboard
   * record panel, and embed) and composed cleanly with entity chips and
   * per-workbench `record.renderCell`. An object entry `{ render, text? }`
   * also supplies the plain-text reading for CSV exports.
   */
  cellRenderers?: HostCellRenderers;
  /**
   * Role-based upper bound on `ViewPermissions` for controls rendered under
   * this host (`'viewer' | 'analyst' | 'admin'`), distinct from theme `preset`:
   * - `'viewer'`: hides all write and view-management controls (Save, Save as,
   *   New view/dashboard, Rename, Delete, Change audience, Reorder, Set default,
   *   Edit dashboard, panel copy/promote, system view edits, and dataset wording,
   *   even when `features.manage` is `true`) while keeping reading, filtering,
   *   and export.
   * - `'analyst'`: withholds editing stored system views and dataset wording,
   *   leaving everything else as the view store allows.
   * - `'admin'`: narrows nothing (never grants permissions the store withholds).
   *
   * This binds only the controls drawn under this host, not what host code or
   * an AI tool writes through the engine directly.
   */
  rolePreset?: ViewRolePreset;
  /**
   * Layout height strategy for workbenches under this host: `'fill'` (default)
   * fills the container height; `'auto'` sizes naturally to content.
   */
  height?: ViewHostHeight;
  /**
   * Where the engine's colours come from (4.1):
   * - `'host'`: read host variables through `shadcn-bridge.css` (no preset painted).
   * - `'preset'`: apply `preset` on `<html>`.
   * - `'auto'`: automatically detect host shadcn CSS variables on `:root` and
   *   use `'host'` when present, otherwise fall back to `preset`.
   */
  tokenSource?: ViewTokenSource;
  /**
   * A theme preset from `themes/<name>.css` or `themes.css`, painted on `<html>`.
   */
  preset?: ViewPreset;
  /** The host's brand colour over the preset (`--fve-brand`, on `<html>`). */
  brand?: string;
  /** Light or dark mode painted on `<html>` (`'system' | 'light' | 'dark' | 'host'`). */
  colorMode?: HostColorMode;
  /** `localStorage` key remembering the reader's chosen color mode. */
  rememberColorMode?: string;
  /**
   * Optional surface host observer cascading to nested workbenches, embeds,
   * dashboards, and action dialogs (used by host extensions such as
   * `@ahoo-wang/wow-ai-tools`).
   * @experimental
   */
  surfaceHost?: ViewSurfaceHost;
  children: ReactNode;
}

/** No bindings from an app, one array so the host's memo stays still. */
const NO_BINDINGS: readonly ViewBinding[] = [];

function noop() {}

/**
 * The host's one entry (host-integration.md 4.2): accepts
 * either a one-stop `app` from `createWowViewApp()` or individual ports
 * (`engine`, `router`, `theme`, `locale`, `bindings`, `entities`, `rolePreset`,
 * `cellRenderers`, `height`).
 */
export function ViewHost({
  app,
  engine: ownEngine,
  locale,
  messages,
  router: own,
  boardsInAddress,
  viewsInAddress,
  characterKeys,
  navigate,
  bindings: ownBindings,
  entities: ownEntities,
  cellRenderers,
  rolePreset,
  height,
  tokenSource,
  preset,
  brand,
  colorMode,
  rememberColorMode,
  surfaceHost,
  children,
}: ViewHostProps) {
  const outer = useHosted();
  const activeSurfaceHost = useSurfaceHost(surfaceHost);
  const detail = useAddressedDetail(own);
  const engine = ownEngine ?? app?.engine;
  // Read again whenever the app's change: a dataset found after the host
  // first drew gets its route and its detail too (#9948).
  const appBindings = useSyncExternalStore(
    useCallback(
      (listener: () => void) => app?.subscribeBindings?.(listener) ?? noop,
      [app],
    ),
    () => app?.bindings ?? NO_BINDINGS,
    () => app?.bindings ?? NO_BINDINGS,
  );
  const bindings = useMemo(() => {
    if (appBindings.length === 0) return ownBindings;
    if (!ownBindings?.length) return appBindings;
    const byId = new Map(appBindings.map(b => [b.definitionId, b]));
    for (const ownBinding of ownBindings) {
      const base = byId.get(ownBinding.definitionId);
      byId.set(
        ownBinding.definitionId,
        base ? { ...base, ...ownBinding } : ownBinding,
      );
    }
    return [...byId.values()];
  }, [appBindings, ownBindings]);
  const entities = useMemo(() => {
    const appEntities = app?.entities ?? [];
    if (appEntities.length === 0) return ownEntities;
    if (!ownEntities?.length) return appEntities;
    return [...appEntities, ...ownEntities];
  }, [app, ownEntities]);
  const latest = useLatestRouter(own);
  const hasRouter = own !== undefined;
  const routed = useMemo(
    () =>
      navigate ??
      (hasRouter ? routerNavigate(latest as () => ViewRouter) : undefined),
    [navigate, hasRouter, latest],
  );
  useHostTheme(!outer, tokenSource, preset, brand);
  useEffect(() => {
    if (!activeSurfaceHost) return;
    activeSurfaceHost.setHostContext({
      ...(engine ? { engine } : {}),
      ...(own ? { router: own } : {}),
      ...(messages ? { textWords: messages } : {}),
    });
    return () => {
      activeSurfaceHost.setHostContext({
        ...(engine ? { engine: undefined } : {}),
        ...(own ? { router: undefined } : {}),
        ...(messages ? { textWords: undefined } : {}),
      });
    };
  }, [activeSurfaceHost, engine, own, messages]);
  const content = (
    <ViewEngineProvider
      engine={engine}
      locale={locale}
      messages={messages}
      navigate={routed}
      bindings={bindings}
      entities={entities}
      cellRenderers={cellRenderers}
      {...(rolePreset === undefined ? {} : { rolePreset })}
      {...(height === undefined ? {} : { height })}
      router={own}
      {...(boardsInAddress === undefined ? {} : { boardsInAddress })}
      {...(viewsInAddress === undefined ? {} : { viewsInAddress })}
      {...(characterKeys === undefined ? {} : { characterKeys })}
      detail={detail}
      hosted
    >
      <ColorModeHost
        colorMode={colorMode}
        rememberColorMode={rememberColorMode}
        paints={!outer}
      >
        {children}
      </ColorModeHost>
    </ViewEngineProvider>
  );
  if (surfaceHost === undefined) return content;
  return (
    <ViewSurfaceHostContext.Provider value={surfaceHost && activeSurfaceHost}>
      {content}
    </ViewSurfaceHostContext.Provider>
  );
}

/** Detects whether the host page defines shadcn theme variables on `:root`. */
function hostDefinesTokens(): boolean {
  if (typeof document === 'undefined' || typeof getComputedStyle !== 'function')
    return false;
  const style = getComputedStyle(document.documentElement);
  return (
    style.getPropertyValue('--background').trim() !== '' &&
    style.getPropertyValue('--primary').trim() !== ''
  );
}

/**
 * Names the preset and the brand on `<html>` (4.1), where this host paints:
 * `html[data-fve-preset]` and `--fve-brand`. Under `tokenSource="host"`, or
 * `tokenSource="auto"` when host shadcn variables are detected on `:root`,
 * nothing is named so `shadcn-bridge.css` applies seamlessly.
 */
function useHostTheme(
  paints: boolean,
  tokenSource: ViewTokenSource | undefined,
  preset: ViewPreset | undefined,
  brand: string | undefined,
): void {
  const skipPreset =
    tokenSource === 'host' || (tokenSource === 'auto' && hostDefinesTokens());
  const named = paints && !skipPreset ? preset : undefined;
  const branded = paints && !skipPreset ? brand : undefined;
  useLayoutEffect(() => {
    if (named === undefined) return;
    const root = document.documentElement;
    const before = root.getAttribute('data-fve-preset');
    root.setAttribute('data-fve-preset', named);
    return () => {
      if (before === null) root.removeAttribute('data-fve-preset');
      else root.setAttribute('data-fve-preset', before);
    };
  }, [named]);
  useLayoutEffect(() => {
    if (branded === undefined) return;
    const root = document.documentElement;
    const before = root.style.getPropertyValue('--fve-brand');
    root.style.setProperty('--fve-brand', branded);
    return () => {
      if (before) root.style.setProperty('--fve-brand', before);
      else root.style.removeProperty('--fve-brand');
    };
  }, [branded]);
}
