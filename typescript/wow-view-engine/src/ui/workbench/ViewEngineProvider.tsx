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
  createContext,
  useContext,
  useEffect,
  useLayoutEffect,
  useMemo,
  useState,
  type ReactNode,
} from 'react';
import type { ViewEngine, ViewNavigation } from '../../runtime/index.js';
import type { AddressedDetail } from './address.js';
import { EngineContext } from '../../react/engineContext.js';
import { RolePresetContext } from '../../react/rolePresetContext.js';
import {
  MessagesProvider,
  StartingWords,
  useInheritedLocale,
  useMergedMessages,
} from '../kit/MessagesProvider.js';
import type { ViewMessages } from '../kit/messages.js';
import type { ViewBinding } from './bindings.js';
import type { EntityBinding } from './entityBindings.js';
import type { RecordCell } from '../record/RecordTable.js';
import type { ViewRolePreset } from '../../runtime/viewStoreCapabilities.js';
import {
  resolveNavigation,
  type ViewDestination,
  type ViewRouter,
} from '../../runtime/routes.js';
import {
  CharacterKeysContext,
  useCharacterKeys,
} from '../kit/characterKeys.js';

/** Custom cell renderers keyed by field path (`ViewHostProps.cellRenderers`). */
export type HostCellRenderers = Readonly<
  Record<string, (cell: RecordCell) => ReactNode>
>;

/** Height mode of workbenches under `ViewHost`: `'fill'` fills container, `'auto'` sizes to content. */
export type ViewHostHeight = 'fill' | 'auto';

/**
 * What a surface finds above it besides the engine (`EngineContext`); see
 * `ViewEngineProvider`.
 */
interface HostContext {
  /** The host's route, as it takes a resolved target. */
  navigate: ((to: ViewDestination) => void) | undefined;
  bindings: ReadonlyMap<string, ViewBinding>;
  /** Entity-level bindings (`bindEntity`), keyed by `{context}.{aggregate}`. */
  entities: ReadonlyMap<string, EntityBinding>;
  /** Per-field custom cell renderers merged from `ViewHostProps.cellRenderers`. */
  cellRenderers: HostCellRenderers;
  /** Role-based capability preset (`'viewer' | 'analyst' | 'admin'`). */
  rolePreset: ViewRolePreset | undefined;
  /** Height sizing mode (`'fill' | 'auto'`). */
  height: ViewHostHeight;
  /** The engines a provider above already checks the words of. */
  worded: ReadonlySet<ViewEngine>;
  /** The host's router (`ViewHost`'s `router`), where it gave one. */
  router: ViewRouter | undefined;
  /** `ViewHost`'s `boardsInAddress`: boards kept in the search too. */
  boardsInAddress: boolean;
  /** `ViewHost`'s `viewsInAddress`: ephemeral view filter/sort kept in the search. */
  viewsInAddress: boolean;
  /**
   * The record open in the address (`?id=`), for every bound resource's
   * record detail that holds none of its own; see `ViewHost`.
   */
  detail: AddressedDetail | undefined;
  /** Whether a `ViewHost` is above: only the outermost one paints `<html>`. */
  hosted: boolean;
}

const NO_BINDINGS: ReadonlyMap<string, ViewBinding> = new Map();
const NO_ENTITIES: ReadonlyMap<string, EntityBinding> = new Map();
const NO_CELL_RENDERERS: HostCellRenderers = {};

const Context = createContext<HostContext>({
  navigate: undefined,
  bindings: NO_BINDINGS,
  entities: NO_ENTITIES,
  cellRenderers: NO_CELL_RENDERERS,
  rolePreset: undefined,
  height: 'fill',
  worded: new Set(),
  router: undefined,
  boardsInAddress: false,
  viewsInAddress: false,
  detail: undefined,
  hosted: false,
});

interface ViewEngineProviderProps {
  /**
   * The application's engine, built once (host-integration.md 4); an inner
   * provider without one uses the outer one's. The engine's definitions
   * are said where they are shown, in the wording in force there (`useSay`),
   * so a provider nested in another language says them in its words as it
   * says the engine's own messages. The words of the outermost provider
   * that names the engine are the ones checked for keys they lack
   * (`ViewEngine.setText`).
   */
  engine?: ViewEngine;
  /**
   * The language values are shown in; the outer provider's when left out.
   * A change of it redraws what is open and rebuilds nothing.
   */
  locale?: string;
  /**
   * Wording, merged over what is already in force — the engine's own and
   * the definitions' keys (`text(key)`) alike: every label a definition
   * carries is said in these words where it is shown, so switching them
   * redraws every open view in them without reopening, re-querying or
   * dirtying anything (3.1).
   */
  messages?: ViewMessages;
  /**
   * The host's route: every way off a board or a view — 在工作台中打开, a
   * follow-up on a group, a panel's destination, the way back to a board —
   * reaches it through the route of the definition it leads to
   * (`ViewBindingOptions.route`) as a `ViewRoute`; a URL, and a definition
   * with no route, reach it as they came.
   */
  navigate?(to: ViewDestination): void;
  /**
   * Each definition's behaviour in this host (`bind`); an inner one wins by
   * id.
   */
  bindings?: readonly ViewBinding[];
  /** Entity-level bindings (`bindEntity`); an inner one wins by `entityKey`. */
  entities?: readonly EntityBinding[];
  /** Custom cell renderers keyed by field name; inner overrides outer. */
  cellRenderers?: HostCellRenderers;
  /** Role-based capability preset (`'viewer' | 'analyst' | 'admin'`). */
  rolePreset?: ViewRolePreset;
  /** Height sizing mode (`'fill' | 'auto'`). */
  height?: ViewHostHeight;
  /** The host's router; the outer provider's when left out. */
  router?: ViewRouter;
  /** Boards kept in the search too; the outer provider's when left out. */
  boardsInAddress?: boolean;
  /** Data views' ephemeral filter and sort kept in the search; the outer provider's when left out. */
  viewsInAddress?: boolean;
  /** Whether 「/」, J and K act; the outer provider's when left out. */
  characterKeys?: boolean;
  /** The record open in the address, by definition; the outer provider's when left out. */
  detail?: AddressedDetail;
  /** Set by `ViewHost`: what is under it has a host above. */
  hosted?: boolean;
  children: ReactNode;
}

/**
 * The engine, its words and its bindings, for every surface under it
 * (host-integration.md 4) — `ViewHost`'s inside, not an entry of its own
 * (4.2): one engine for the application, so a surface
 * takes only what differs where it stands — `<DataWorkbench
 * definitionId={ORDERS} />`. Providers nest, the inner one over the outer
 * one; a surface's own `engine`, `messages`, `locale` or `onNavigate` still
 * wins, so a page with two engines is as easy to write as before.
 *
 * The definitions keep their keys, and every surface under it says them in
 * the wording in force where it shows them (`useSay`): a change of
 * `messages` or `locale` redraws what is open in the new words — the same
 * runtimes, no query run again. The provider that names an engine checks
 * its words for the keys they lack (`ViewEngine.setText`).
 */
export function ViewEngineProvider({
  engine: own,
  locale,
  messages,
  navigate,
  bindings,
  entities,
  cellRenderers,
  rolePreset,
  height,
  router,
  boardsInAddress,
  viewsInAddress,
  characterKeys,
  detail,
  hosted,
  children,
}: ViewEngineProviderProps) {
  const outer = useContext(Context);
  const outerKeys = useCharacterKeys();
  const outerEngine = useContext(EngineContext);
  const engine = own ?? outerEngine;
  const wording = useMergedMessages(messages, locale);
  const inherited = useInheritedLocale();
  // The words checked are the outermost provider's that names the engine
  // (`setText` is the engine's, not a subtree's), whatever order React runs
  // their effects in.
  useCheckedWords(
    own && !outer.worded.has(own) ? own : undefined,
    wording,
    locale ?? inherited ?? '',
  );

  useCheckedBindings(engine, bindings);

  const bound = useMemo(() => {
    if (!bindings?.length) return outer.bindings;
    const next = new Map(outer.bindings);
    for (const binding of bindings) next.set(binding.definitionId, binding);
    return next;
  }, [outer.bindings, bindings]);

  const boundEntities = useMemo(() => {
    if (!entities?.length) return outer.entities;
    const next = new Map(outer.entities);
    for (const entity of entities) next.set(entity.entityKey, entity);
    return next;
  }, [outer.entities, entities]);

  const mergedRenderers = useMemo<HostCellRenderers>(() => {
    if (!cellRenderers) return outer.cellRenderers;
    return { ...outer.cellRenderers, ...cellRenderers };
  }, [outer.cellRenderers, cellRenderers]);

  const effectiveRolePreset = rolePreset ?? outer.rolePreset;

  const value = useMemo<HostContext>(
    () => ({
      navigate: navigate ?? outer.navigate,
      bindings: bound,
      entities: boundEntities,
      cellRenderers: mergedRenderers,
      rolePreset: effectiveRolePreset,
      height: height ?? outer.height,
      worded:
        own && !outer.worded.has(own)
          ? new Set([...outer.worded, own])
          : outer.worded,
      router: router ?? outer.router,
      boardsInAddress: boardsInAddress ?? outer.boardsInAddress,
      viewsInAddress: viewsInAddress ?? outer.viewsInAddress,
      detail: detail ?? outer.detail,
      hosted: hosted ?? outer.hosted,
    }),
    [
      own,
      navigate,
      outer.navigate,
      bound,
      boundEntities,
      mergedRenderers,
      effectiveRolePreset,
      height,
      outer.height,
      outer.worded,
      router,
      outer.router,
      boardsInAddress,
      outer.boardsInAddress,
      viewsInAddress,
      outer.viewsInAddress,
      detail,
      outer.detail,
      hosted,
      outer.hosted,
    ],
  );
  return (
    <EngineContext.Provider value={engine}>
      <RolePresetContext.Provider value={effectiveRolePreset}>
        <Context.Provider value={value}>
          <CharacterKeysContext.Provider value={characterKeys ?? outerKeys}>
            <StartingWords engine={engine}>
              <MessagesProvider messages={messages} locale={locale}>
                {children}
              </MessagesProvider>
            </StartingWords>
          </CharacterKeysContext.Provider>
        </Context.Provider>
      </RolePresetContext.Provider>
    </EngineContext.Provider>
  );
}

/**
 * Checks `engine`'s definitions against `wording` from the first draw on
 * (`setText`): a key it lacks is told once per language. Nothing is said
 * or redrawn by it.
 */
function useCheckedWords(
  engine: ViewEngine | undefined,
  wording: ViewMessages,
  language: string,
): void {
  const resolver = useMemo(
    () =>
      (key: string): string | undefined =>
        wording[key],
    [wording],
  );
  // Before the first draw, as the engine is given to its provider.
  useState(() => engine?.setText(resolver, language));
  useLayoutEffect(() => {
    engine?.setText(resolver, language);
  }, [engine, resolver, language]);
}

/**
 * Tells `engine` of each binding this provider is given (`checkBinding`),
 * so one naming no registered definition — a misspelt id — reaches the
 * host's `onIssue` rather than binding nothing in silence. Nothing is drawn
 * differently by it.
 */
function useCheckedBindings(
  engine: ViewEngine | undefined,
  bindings: readonly ViewBinding[] | undefined,
): void {
  useEffect(() => {
    if (!engine || !bindings) return;
    for (const binding of bindings)
      engine.checkBinding(binding.definitionId, binding.actions);
  }, [engine, bindings]);
}

/**
 * The route a surface hands its ways off: its own, else its provider's,
 * each target resolved through the route of the definition it leads to,
 * as the nearest provider binds it.
 */
export function useRoutedNavigate(
  own?: (to: ViewNavigation) => void,
): ((to: ViewNavigation) => void) | undefined {
  const { navigate, bindings } = useContext(Context);
  const routed = useMemo(
    () =>
      navigate &&
      ((to: ViewNavigation) =>
        navigate(resolveNavigation(to, id => bindings.get(id)))),
    [navigate, bindings],
  );
  return own ?? routed;
}

/**
 * What the host bound to a definition (`bind`), from the providers above.
 * Under a router, a bound resource's record detail follows the address
 * (`?id=` written with its definition, `?idOf=`; `useAddressedDetail`)
 * where its `reading` holds no open record of its own.
 */
export function useBindings(): (
  definitionId: string,
) => ViewBinding | undefined {
  const { bindings, detail } = useContext(Context);

  // Built whole, never filled in as asked: one object per binding for as
  // long as the bindings and the record open stay put.
  const addressed = useMemo(
    () =>
      detail
        ? new Map(
            [...bindings].map(([id, binding]) => [
              id,
              binding.detail?.open !== undefined
                ? binding
                : {
                    ...binding,
                    detail: {
                      ...binding.detail,
                      ...detail.of(id),
                    },
                  },
            ]),
          )
        : bindings,
    [bindings, detail],
  );
  return useMemo(() => (id: string) => addressed.get(id), [addressed]);
}

/** The record detail the address holds, from the `ViewHost` above. */
export function useAddressedRecord(): AddressedDetail | undefined {
  return useContext(Context).detail;
}

/**
 * Counts a workbench of `definitionId` as on the page while it is drawn:
 * a bare `?id=` is read only where one definition's workbench is (#9950).
 */
export function useMountedWorkbench(definitionId: string | null): void {
  const mount = useContext(Context).detail?.mount;
  useEffect(
    () => (definitionId === null ? undefined : mount?.(definitionId)),
    [mount, definitionId],
  );
}

/** The host's router, from the `ViewHost` above; `undefined` without one. */
export function useViewRouter(): ViewRouter | undefined {
  return useContext(Context).router;
}

/** Whether the `ViewHost` above keeps boards in the search too. */
export function useBoardsInAddress(): boolean {
  return useContext(Context).boardsInAddress;
}

/** Whether the `ViewHost` above keeps data views' ephemeral state in the search. */
export function useViewsInAddress(): boolean {
  return useContext(Context).viewsInAddress;
}

/** Whether a `ViewHost` is above. */
export function useHosted(): boolean {
  return useContext(Context).hosted;
}

/** Bound entities (`bindEntity`) registered on enclosing `ViewHost`s. */
export function useEntityBindings(): ReadonlyMap<string, EntityBinding> {
  return useContext(Context).entities;
}

/** Custom cell renderers registered on enclosing `ViewHost`s. */
export function useHostCellRenderers(): HostCellRenderers {
  return useContext(Context).cellRenderers;
}

/** Role preset registered on enclosing `ViewHost` (`'viewer' | 'analyst' | 'admin'`). */
export function useHostRolePreset(): ViewRolePreset | undefined {
  return useContext(Context).rolePreset;
}

/** Height mode registered on enclosing `ViewHost` (`'fill' | 'auto'`). */
export function useHostHeight(): ViewHostHeight {
  return useContext(Context).height;
}
