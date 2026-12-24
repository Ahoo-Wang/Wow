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
  createElement,
  useContext,
  useEffect,
  useId,
  useRef,
  type ReactElement,
  type ReactNode,
} from 'react';
import type {
  AnalysisViewConfig,
  FilterNode,
  RecordData,
  RecordKey,
  RecordViewConfig,
  ViewInstanceSummary,
} from '../model/index.js';
import type { RecordActions } from '../runtime/actions.js';
import type {
  AnalysisViewRuntime,
  DashboardRuntime,
  RecordViewRuntime,
  ViewEngine,
  ViewNavigation,
} from '../runtime/index.js';
import type { ViewRouter } from '../runtime/routes.js';
import type { RecordActionsController } from './useRecordActions.js';
import type { ViewListState } from './useViewList.js';

/**
 * Placement role of a mounted view surface.
 * @experimental
 */
export type SurfaceHostRole = 'workbench' | 'embed' | 'modal';

/**
 * Summary of a host-served dataset exposed through {@link SurfaceHostContextData}.
 * @experimental
 */
export interface SurfaceHostDatasetSummary {
  /** Dataset identifier. */
  readonly id: string;
  /** Human-readable dataset title. */
  readonly title: string;
  /** Optional discovery tags. */
  readonly tags?: readonly string[];
  /** Optional description. */
  readonly description?: string;
}

/**
 * The datasets a host serves, exposed through {@link SurfaceHostContextData}.
 * @experimental
 */
export interface SurfaceHostDatasetList {
  /** The datasets served. */
  readonly datasets: readonly SurfaceHostDatasetSummary[];
  /** The services that gave no listing: datasets of theirs may exist. Absent when the list is whole. */
  readonly missing?: readonly string[];
}

/**
 * Host-level context attached to a {@link ViewSurfaceHost}.
 * @experimental
 */
export interface SurfaceHostContextData {
  /** Active view engine instance. */
  readonly engine?: ViewEngine;
  /** Active view router, when the host provides one. */
  readonly router?: ViewRouter;
  /** Optional host text wording overrides. */
  readonly textWords?: Readonly<Record<string, string | undefined>>;
  /** Optional provider listing available host datasets. */
  readonly listDatasets?: () => Promise<SurfaceHostDatasetList>;
}

/**
 * Result of switching the active view inside a workbench.
 * @experimental
 */
export type SurfaceSwitchResult =
  | { readonly ok: true; readonly instanceId: string; readonly title: string }
  | {
      readonly ok: false;
      readonly blockedBy:
        'dirty' | 'unknown_write' | 'not_found' | 'unsupported';
      readonly message: string;
    };

/**
 * Bridge to a record surface's slide-over detail drawer.
 * @experimental
 */
export interface SurfaceDetailBridge {
  /** Row key currently open in the detail drawer, or `null` when closed. */
  readonly openKey: RecordKey | null;
  /** Loading state of the active detail record. */
  readonly status: 'idle' | 'loading' | 'success' | 'error';
  /** Current record data held by the detail drawer, or `null`. */
  readonly record: RecordData | null;
  /** Opens the detail drawer for `rowKey`. */
  open(
    rowKey: RecordKey,
  ): Promise<{ readonly ok: boolean; readonly message?: string }> | void;
  /** Closes the detail drawer. */
  close(): void;
}

/**
 * Bridge to a workbench's drill, follow-up, and navigation stack.
 * @experimental
 */
export interface SurfaceExploreBridge {
  /** Whether `back()` can return to a previous held view. */
  readonly canBack: boolean;
  /** Whether `toDashboard()` can return to an originating dashboard. */
  readonly canReturnToDashboard: boolean;
  /** Opens a drilled record view narrowed by `conditions`. */
  drill?(
    conditions: readonly FilterNode[],
    title: string,
    subject?: string,
  ): Promise<void> | void;
  /** Opens a follow-up view config beside the active view. */
  follow?(
    config: AnalysisViewConfig | RecordViewConfig,
    title: string,
    conditions?: readonly FilterNode[],
    subject?: string,
  ): Promise<void> | void;
  /** Returns to the previous view on the workbench navigation stack. */
  back?(): void;
  /** Returns to the originating dashboard when opened from a dashboard panel. */
  toDashboard?(): void;
  /** Navigates to a target record, view, or dashboard route. */
  navigate?(to: ViewNavigation): void;
}

/**
 * Shared fields carried by every mounted view surface reported to {@link ViewSurfaceHost}.
 * @experimental
 */
export interface MountedSurfaceBase {
  /** Stable identifier of the mounted surface instance. */
  readonly targetId: string;
  /** Host-defined placement role (`'workbench'`, `'embed'`, `'modal'`). */
  readonly surfaceRole: SurfaceHostRole;
  /** Engine backing this surface. */
  readonly engine: ViewEngine;
  /** Optional wording overrides for this surface. */
  readonly textWords?: Readonly<Record<string, string | undefined>>;
  /** Lists saved views available on this workbench. */
  readonly listViews?: () => readonly ViewInstanceSummary[];
  /**
   * How that list stands: still loading, failed, or cut at a number of views
   * (`ViewListState`). Absent, nothing is known to be missing from it.
   */
  readonly viewListState?: () => Pick<
    ViewListState,
    'status' | 'error' | 'cut'
  >;
  /** Switches this workbench to `targetInstanceId`. */
  readonly switchView?: (
    targetInstanceId: string,
    options?: { readonly forceDiscardDirty?: boolean },
  ) => Promise<SurfaceSwitchResult>;
  /** Reports whether this surface currently holds unsaved draft work. */
  readonly unsavedWork?: () => boolean;
}

/**
 * Mounted record view surface reported to {@link ViewSurfaceHost}.
 * @experimental
 */
export interface MountedRecordSurface extends MountedSurfaceBase {
  /** Discriminator for record surfaces. */
  readonly kind: 'record';
  /** Active record view runtime. */
  readonly runtime: RecordViewRuntime;
  /** Optional declared record actions for this view. */
  readonly declaredActions?: RecordActions;
  /** Optional slide-over detail drawer bridge. */
  readonly detail?: SurfaceDetailBridge;
  /** Optional drill/follow-up navigation bridge. */
  readonly explore?: SurfaceExploreBridge;
}

/**
 * Mounted analysis view surface reported to {@link ViewSurfaceHost}.
 * @experimental
 */
export interface MountedAnalysisSurface extends MountedSurfaceBase {
  /** Discriminator for analysis surfaces. */
  readonly kind: 'analysis';
  /** Active analysis view runtime. */
  readonly runtime: AnalysisViewRuntime;
  /** Optional drill/follow-up navigation bridge. */
  readonly explore?: SurfaceExploreBridge;
}

/**
 * Mounted dashboard surface reported to {@link ViewSurfaceHost}.
 * @experimental
 */
export interface MountedDashboardSurface extends MountedSurfaceBase {
  /** Discriminator for dashboard surfaces. */
  readonly kind: 'dashboard';
  /** Active dashboard runtime. */
  readonly runtime: DashboardRuntime;
  /** Whether the mounted dashboard currently permits interactive editing. */
  readonly editable?: boolean;
  /** Optional callback opening a dashboard panel inside a full workbench. */
  readonly openPanelInWorkbench?: (
    panelId: string,
  ) => Promise<boolean> | boolean;
}

/**
 * Discriminated union of all mounted view surfaces reported to {@link ViewSurfaceHost}.
 * @experimental
 */
export type MountedViewSurface =
  MountedRecordSurface | MountedAnalysisSurface | MountedDashboardSurface;

/**
 * AI-agnostic UI surface lifecycle observer port.
 *
 * Host extensions (such as `@ahoo-wang/wow-ai-tools`, command palettes, or
 * devtools inspectors) provide an implementation through
 * {@link ViewSurfaceHostContext} or `<ViewHost surfaceHost={...}>` to observe
 * mounted workbenches, embeds, dashboards, and action dialogs with zero runtime
 * cost when absent.
 * @experimental
 */
export interface ViewSurfaceHost {
  /** Merges host-level context (`engine`, `router`, `textWords`, `listDatasets`). */
  setHostContext(context: SurfaceHostContextData): void;
  /** Registers a mounted surface and returns its StrictMode-safe unregister callback. */
  registerSurface(binding: MountedViewSurface): () => void;
  /** Updates the latest binding snapshot for an already-registered surface. */
  updateSurface(binding: MountedViewSurface): void;
  /**
   * Synchronizes a mounted record action dialog controller with the host
   * (`null` when unmounted).
   */
  syncActionController?(
    id: string,
    controller: RecordActionsController | null,
  ): void;
}

/**
 * Context cascading an optional {@link ViewSurfaceHost} from `ViewHost` or a host shell to nested surfaces.
 * @experimental
 */
export const ViewSurfaceHostContext =
  /* @__PURE__ */ createContext<ViewSurfaceHost | null>(null);

/** Whether an enclosing {@link SurfaceScope} is inactive. */
const InactiveSurfaceScopeContext = /* @__PURE__ */ createContext(false);

/**
 * Returns an explicit `own` host if provided, otherwise the nearest
 * {@link ViewSurfaceHostContext}; returns `null` inside an inactive
 * {@link SurfaceScope}.
 * @experimental
 */
export function useSurfaceHost(
  own?: ViewSurfaceHost | null,
): ViewSurfaceHost | null {
  const inherited = useContext(ViewSurfaceHostContext);
  return useContext(InactiveSurfaceScopeContext) ? null : (own ?? inherited);
}

/**
 * Props for {@link SurfaceScope}.
 * @experimental
 */
export interface SurfaceScopeProps {
  /** Whether surfaces and action controllers inside this subtree remain registered. */
  readonly active: boolean;
  /** Subtree whose surface registrations follow `active`. */
  readonly children?: ReactNode;
}

/**
 * Scopes {@link ViewSurfaceHostContext} so inactive KeepAlive or hidden tabs
 * unregister their mounted surfaces without unmounting React state.
 * @experimental
 */
export function SurfaceScope(props: SurfaceScopeProps): ReactElement {
  const inherited = useSurfaceHost();
  const outerInactive = useContext(InactiveSurfaceScopeContext);
  return createElement(
    ViewSurfaceHostContext.Provider,
    { value: props.active ? inherited : null },
    createElement(
      InactiveSurfaceScopeContext.Provider,
      { value: outerInactive || !props.active },
      props.children,
    ),
  );
}

/**
 * Registers a mounted view surface (`record`, `analysis`, or `dashboard`) into
 * the active {@link ViewSurfaceHost}. StrictMode-safe and zero-cost when no
 * host is active.
 * @experimental
 */
export function useRegisterMountedSurface(
  binding: MountedViewSurface | null,
  host?: ViewSurfaceHost | null,
): void {
  const activeHost = useSurfaceHost(host);
  const targetId = binding?.targetId ?? null;
  const latestRef = useRef<MountedViewSurface | null>(binding);

  useEffect(() => {
    latestRef.current = binding;
  }, [binding]);

  useEffect(() => {
    if (!activeHost || targetId === null) return;
    const current = latestRef.current;
    if (!current || current.targetId !== targetId) return;
    return activeHost.registerSurface(current);
  }, [activeHost, targetId]);

  useEffect(() => {
    if (!activeHost || !binding) return;
    activeHost.updateSurface(binding);
  }, [activeHost, binding]);
}

/**
 * Synchronizes a mounted {@link RecordActionsController} with the active
 * {@link ViewSurfaceHost} so host extensions can observe open action forms.
 * @experimental
 */
export function useRegisterMountedActionController(
  controller: RecordActionsController | null,
  host?: ViewSurfaceHost | null,
): void {
  const activeHost = useSurfaceHost(host);
  const controllerId = useId();

  useEffect(() => {
    if (!activeHost?.syncActionController) return;
    activeHost.syncActionController(controllerId, controller);
  }, [activeHost, controllerId, controller]);

  useEffect(() => {
    if (!activeHost?.syncActionController) return;
    return () => {
      activeHost.syncActionController?.(controllerId, null);
    };
  }, [activeHost, controllerId]);
}
