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
  useId,
  useLayoutEffect,
  useMemo,
  useRef,
  type ReactNode,
} from 'react';
import type {
  AnalysisViewConfig,
  FieldOption,
  RecordViewConfig,
} from '../model/index.js';
import type {
  ViewEngine,
  ViewHandOver,
  ViewNavigation,
} from '../runtime/index.js';
import {
  type MountedAnalysisSurface,
  type MountedRecordSurface,
  type SurfaceDetailBridge,
  useRegisterMountedSurface,
  useSurfaceHost,
  useWorkbench,
  type WorkbenchController,
} from '../react/index.js';
import { StartingWords, useViewMessages } from './kit/MessagesProvider.js';
import {
  useAddressedHandOver,
  useAddressedInstance,
} from './workbench/address.js';
import { useAddressedViewState } from './workbench/viewAddress.js';
import { useEngine } from '../react/engineContext.js';
import { InReachContext, workbenchReach } from './workbench/engineInReach.js';
import { useRegisterDatasetLeave } from './workbench/datasetLeave.js';
import { surfaceViews } from './workbench/surfaceViews.js';
import {
  useBindings,
  useEntityBindings,
  useHostCellRenderers,
  useHostRolePreset,
  useRoutedNavigate,
  useViewsInAddress,
} from './workbench/ViewEngineProvider.js';
import { effectiveOptions, optionLabel } from '../runtime/reading/options.js';
import type { DisplayContext } from '../runtime/reading/display.js';
import { useSurfaceDisplay } from './kit/ViewSurface.js';
import type { EntityBinding } from './workbench/entityBindings.js';
import type { RecordCell } from './record/RecordTable.js';
import { renderHostCell } from './record/hostCellRenderers.js';
import type { ViewMessages } from './kit/messages.js';
import { featuresOf, type WorkbenchFeatures } from './kit/features.js';
import {
  WorkbenchShell,
  type WorkbenchLandmark,
} from './workbench/WorkbenchShell.js';
import type { RenderFailureHandler } from './kit/RenderBoundary.js';
import { FailureSink } from './kit/failureSink.js';
import type { ViewDensity, ViewPreset } from './kit/presets.js';
import type { ColorMode, ViewSurfaceProps } from './kit/ViewSurface.js';
import { AnalysisParts } from './workbench/AnalysisParts.js';
import {
  RecordParts,
  type RecordViewOptions,
} from './workbench/RecordParts.js';
import {
  defaultEditorFallback,
  useEditorFold,
  type DataViewKind,
  type EditorFoldTarget,
  type EditorOpenChangeDetail,
} from './workbench/useEditorFold.js';

export type {
  DataViewKind,
  EditorFoldTarget,
  EditorOpenChangeDetail,
} from './workbench/useEditorFold.js';

export interface DataWorkbenchProps {
  /** The engine; the `ViewHost`'s when left out. */
  engine?: ViewEngine;
  definitionId: string;
  /**
   * Which kinds this workbench lists and draws, in the order the "new view"
   * menu offers them. Both by default (D20): one data definition holds its
   * record views and its analysis views in one list, and the user switches
   * between them as between any two views. A host that wants a page of one
   * kind names that one (D9), which is a real narrowing — the other kind is
   * neither listed nor openable there. `viewKinds`, not `kinds`: the
   * engine's `kinds` is its field-kind registry.
   */
  viewKinds?: readonly DataViewKind[];
  /**
   * Which view is open, as `value` is on an input: leaving it out lets the
   * workbench own it from the effective default on, and passing it — a
   * string, or `null` for that default — puts a host's route in charge, every
   * later change opening what it names. It goes through the leave guard, so a
   * pushed view never takes an unsaved draft away without asking
   * (`WorkbenchOptions.instanceId`).
   */
  instanceId?: string | null;
  /**
   * Told which view is open whenever that changes, in the same vocabulary
   * `instanceId` is written in — `null` is the effective default — so a host
   * can put it straight into a route and get the same view back from the
   * link.
   */
  onInstanceChange?(id: string | null): void;
  /**
   * A view a dashboard or an embed handed the host's route, to open here as
   * it came (`ViewNavigation` of kind `view` or `unsaved`, D26 Q30): the
   * saved view with what the reader set on the board among its own
   * conditions — 「已修改」, each removable, 「还原」 takes them off — or a
   * view nobody saved (a follow-up on a group, a board's own analysis).
   * What the page holds is its scope, which nobody here takes off. Each new
   * object opens once, through the leave guard
   * (`WorkbenchOptions.handOver`).
   */
  handOver?: ViewHandOver | null;
  /**
   * The host's route, for the way back to the board a view was handed from:
   * with it, the workbench draws 「返回〈仪表盘〉」 under the title bar and
   * hands the board's own target here when it is pressed (D26 Q33). The
   * `ViewHost`'s route when left out.
   */
  onNavigate?(to: ViewNavigation): void;
  /**
   * What a new view of each kind starts from, for a host with a better first
   * view than the definition's default: `defaultRecordConfig` and
   * `defaultAnalysisConfig` when left out. The view still opens unsaved,
   * under the catalogue's "New view", and the first save asks for its name
   * and audience.
   */
  templates?: { record?: RecordViewConfig; analysis?: AnalysisViewConfig };
  /** The mode, as `ViewSurface` takes it: follows the host when left out. */
  colorMode?: ColorMode;
  /** A preset pinned on the surface and its popups (`ViewSurface`). */
  preset?: ViewPreset;
  /** How dense the tables, the view list and the panels sit (`ViewSurface`). */
  density?: ViewDensity;
  /**
   * The host's own `--fve-*` for this surface and its popups alone
   * (`ViewSurface`): beats any preset, the one pinned here included.
   */
  tokens?: ViewSurfaceProps['tokens'];
  /** Wording, merged over what is already in force: where a host translates. */
  messages?: ViewMessages;
  /**
   * The language dates and times show in; the runtime's when left out. It is
   * the same choice as `messages`, made for values rather than words.
   */
  locale?: string;
  /**
   * The whole list of options behind a `remote` key, where the host has it
   * at hand: the value editor filters it as the reader types, rather than
   * searching the source the engine's `optionSource` answers.
   */
  optionsFor?(remote: string): FieldOption[] | undefined;
  /**
   * The sidebar this workbench opens on. It is view state and nothing else —
   * never saved, never asked about by the leave guard — so a host sets where
   * it starts and the shell owns it from there. Left out, the list starts
   * folded, one press away; `true` opens the workbench with it beside the view.
   */
  defaultSidebarOpen?: boolean;
  /** Told whenever the sidebar opens or closes, for a host that mirrors it. */
  onSidebarOpenChange?(open: boolean): void;
  /**
   * The editor fold a view opens on. Left out, a saved view opens folded
   * unless its author left a condition blank (`leftBlank`), a new view opens
   * with its editor out, and one drilled into or handed over unsaved opens
   * folded; `true` or `false` overrides that default on every view opened
   * here while still letting the reader toggle it. A function answers for one
   * view at a time — `undefined` keeps the default, and an `instanceId` of
   * `null` is every view never saved, new, drilled into or handed over — and
   * is asked while rendering, so it only reads what the host already has.
   */
  defaultEditorOpen?:
    boolean | ((view: EditorFoldTarget) => boolean | undefined);
  /**
   * Controlled editor fold state. When passed, the host owns whether the
   * editor band is open and `onEditorOpenChange` is called on every toggle;
   * leave unset to let `defaultEditorOpen` and the shell manage it.
   */
  editorOpen?: boolean;
  /**
   * Told whenever the reader opens or closes the editor fold: of which view,
   * and by what — the title bar's toggle, or a button that opens the editor
   * from an empty result or an error. A fold that starts open or closed is
   * no change, nor is such a button pressed over an open editor, and neither
   * is told.
   */
  onEditorOpenChange?(open: boolean, detail: EditorOpenChangeDetail): void;
  /**
   * Optional host content rendered directly below the title bar, staying
   * mounted across view switches and loading transitions (for example,
   * preset view tabs or summary strips).
   */
  headerBelow?: ReactNode;
  /**
   * Whether this workbench offers to fill the screen. On by default, and the
   * fold itself belongs to the shell — a host only says whether the control
   * exists, because a page that is already one full-screen view of one thing
   * has nothing to gain from a second way to say so.
   */
  expandable?: boolean;
  /**
   * The landmark the work column is (Q64): `main` by default. A host whose
   * page already has its own `<main>`, with the workbench inside it, says
   * `region`, and the column is a `<section>` named by the open view — one
   * `main` on the page, and the same layout either way.
   */
  landmark?: WorkbenchLandmark;
  /**
   * Which of the workbench's own controls are on screen (D18 XI): export,
   * the layout switch, column settings, sort settings, the visualization
   * panel, the view manager. All on by default; one turned off is absent,
   * not disabled. The first four name record-view controls, `visualization`
   * the analysis view's, and `manage` applies to every kind.
   */
  features?: WorkbenchFeatures;
  /**
   * Told of a render failure one of the workbench's boundaries caught — the
   * host's action slots, the editor, the result, a panel. The part shows a
   * recoverable error state in place regardless; this is the host's copy.
   */
  onRenderFailure?: RenderFailureHandler;
  /**
   * Whether this workbench syncs ephemeral query state (active filters and
   * sorting where they differ from the saved view) to the router address
   * (`?views=`) so filtered or sorted views can be shared, bookmarked or
   * reloaded. Inherits `ViewHost`'s `viewsInAddress` when left out (`false` by
   * default); does nothing without a `ViewRouter`.
   */
  stateInAddress?: boolean;
  /**
   * What the host says about the record views: its business actions, how a
   * cell is read, whether rows can be picked, what an empty result says.
   * They are one object because none of them means anything to an analysis
   * view (D20: an analysis view has no business actions), and a workbench of
   * both kinds would otherwise wear seven props that apply to half of what
   * it draws. What the host bound to the definition (`bind`: its `actions`,
   * `slots` and `reading`) is the default of each; one given here wins.
   */
  record?: RecordViewOptions;
}

function resolveEntityChipLabel(
  value: string | number,
  column: RecordCell['column'],
  remote: string | undefined,
  display: DisplayContext,
): string | undefined {
  const options = effectiveOptions(
    { options: column.options, remote },
    display,
  );
  if (options && options.length > 0) {
    const label = optionLabel(value, options, display.say);
    if (label !== undefined) return label;
  }
  if (remote !== undefined && display.labels) {
    const read = display.labels.label(remote, value);
    if (read.status === 'resolved') return read.option.label;
  }
  return undefined;
}

function EntityChipCell({
  cell,
  remote,
  renderChip,
}: {
  cell: RecordCell;
  remote?: string;
  renderChip: NonNullable<EntityBinding['renderChip']>;
}) {
  const display = useSurfaceDisplay();
  const value = cell.value as string | number;
  const label = resolveEntityChipLabel(value, cell.column, remote, display);
  return renderChip(String(value), {
    ...(label !== undefined ? { label } : {}),
    row: { key: cell.key, data: cell.row },
    field: cell.column,
  });
}

function useBoundRecord(
  definitionId: string,
  given: RecordViewOptions | undefined,
  engine: ViewEngine,
): RecordViewOptions | undefined {
  const binding = useBindings()(definitionId);
  const entities = useEntityBindings();
  const cellRenderers = useHostCellRenderers();
  const definition = engine.definitions.get(definitionId);
  return useMemo(() => {
    const hasCellRenderers = Object.keys(cellRenderers).length > 0;
    const hasEntities = entities.size > 0;
    const hostRenderCell: ((cell: RecordCell) => ReactNode) | undefined =
      hasCellRenderers || hasEntities
        ? cell => {
            if (cellRenderers[cell.column.field]) {
              return renderHostCell(cellRenderers, cell);
            }
            if (
              hasEntities &&
              definition?.kind === 'data' &&
              (typeof cell.value === 'string' || typeof cell.value === 'number')
            ) {
              const field = definition.fields.find(
                entry => entry.name === cell.column.field,
              );
              // A masked value is no id: there is nothing to look up or link.
              // The column says so as the definition it ran on did, which
              // the source's description may have narrowed.
              if (field?.reference && !cell.column.masked) {
                const key = `${field.reference.contextName}.${field.reference.aggregateName}`;
                const entity = entities.get(key);
                if (entity?.renderChip) {
                  return (
                    <EntityChipCell
                      cell={cell}
                      remote={cell.column.remote ?? field.remote}
                      renderChip={entity.renderChip}
                    />
                  );
                }
              }
            }
            // Leave unhandled cells to the drawing surface (`RecordTable` / `RecordCard`)
            // so surface-specific formatting and card null-title fallback stay intact.
            return undefined;
          }
        : undefined;
    if (!binding && !hostRenderCell) return given;
    const { actions, slots, detail } = binding ?? {};
    const mergedRenderCell =
      given?.renderCell && hostRenderCell
        ? (cell: RecordCell) => {
            const rendered = given.renderCell!(cell);
            return rendered !== undefined ? rendered : hostRenderCell(cell);
          }
        : (given?.renderCell ?? hostRenderCell);
    return {
      ...(actions ? { actions } : {}),
      ...(slots ? { slots } : {}),
      ...(detail ? { detail } : {}),
      ...given,
      ...(mergedRenderCell ? { renderCell: mergedRenderCell } : {}),
    };
  }, [binding, given, entities, cellRenderers, definition]);
}

/** What the workbench draws when the host names no `viewKinds`. */
const DATA_KINDS: readonly DataViewKind[] = ['record', 'analysis'];

/**
 * The data workbench: one view list of record and analysis views, and the
 * editor and result of whichever is open.
 *
 * `useWorkbench` finds, opens and leaves the view, for every kind alike;
 * `WorkbenchShell` draws the frame; `RecordParts` and `AnalysisParts` are
 * what make each kind of view what it is, and each hands back its slots only
 * while a view of its kind is open — the shell never learns which kind it is
 * drawing (D18-1). Both parts stay mounted whatever is open, so the shell is
 * drawn at one place in the tree and keeps the screen's posture across a
 * switch (`workbench/parts.ts`).
 *
 * The words the engine was built with sit under the surface, where its own
 * engine names them (`useSay`).
 */
export function DataWorkbench(props: DataWorkbenchProps) {
  const engine = useEngine(props.engine);
  // The dialogs under it read their own outcomes from this engine's ledger
  // (#8104); `useEngine()` answers a host's components as it did.
  const inReach = useMemo(() => workbenchReach(engine), [engine]);
  return (
    <InReachContext.Provider value={inReach}>
      <StartingWords engine={engine}>
        <DataWorkbenchSurface {...props} />
      </StartingWords>
    </InReachContext.Provider>
  );
}

function DataWorkbenchSurface({
  engine: own,
  definitionId,
  viewKinds: kinds = DATA_KINDS,
  instanceId,
  onInstanceChange,
  handOver,
  onNavigate: route,
  templates,
  colorMode,
  preset,
  density,
  tokens,
  messages: wording,
  locale,
  optionsFor,
  defaultSidebarOpen,
  onSidebarOpenChange,
  defaultEditorOpen,
  editorOpen,
  onEditorOpenChange,
  headerBelow,
  expandable,
  landmark,
  features,
  onRenderFailure,
  stateInAddress,
  record: given,
}: DataWorkbenchProps) {
  const engine = useEngine(own);
  const onNavigate = useRoutedNavigate(route);
  const hostViewsInAddress = useViewsInAddress();
  const hostRolePreset = useHostRolePreset();
  const effectiveFeatures = useMemo<WorkbenchFeatures | undefined>(() => {
    if (hostRolePreset !== 'viewer') return features;
    return { ...features, manage: false };
  }, [hostRolePreset, features]);
  const record = useBoundRecord(definitionId, given, engine);
  const lastSavedIdRef = useRef<string | null>(null);
  const leavingViewId = useCallback(() => lastSavedIdRef.current, []);
  // Under a `ViewHost`'s router, the address's view and what the page was
  // handed, where the host passes neither (host-integration.md 4.2).
  const addressed = useAddressedInstance(
    engine,
    definitionId,
    instanceId,
    onInstanceChange,
    leavingViewId,
  );
  const handed = useAddressedHandOver(handOver);
  // The host's wording, resolved here rather than read off the provider:
  // `ViewSurface` is inside `WorkbenchShell`, so this component is above the
  // context and would otherwise name a new view in English on a translated
  // page.
  const messages = useViewMessages(wording, locale);
  const workbench = useWorkbench(engine, definitionId, {
    viewKinds: kinds,
    instanceId: addressed.instanceId,
    onInstanceChange: addressed.onInstanceChange,
    handOver: handed,
    onNavigate,
    newView: {
      title: messages.label('label.view.new-title'),
      ...(templates ? { templates } : {}),
    },
  });
  useRegisterDatasetLeave(workbench.leave.request);
  const { runtime } = workbench;
  // The one fold of the open view: the parts and the shell are both handed
  // it, so a press on either is judged against what is on screen.
  const editorFold = useEditorFold({
    controlled: editorOpen,
    hostDefault: defaultEditorOpen,
    fallback: defaultEditorFallback(
      workbench.state,
      workbench.filter.fields,
      workbench.filter.kinds,
      workbench.held,
    ),
    runtime,
    saved: workbench.state?.saved,
    onChange: onEditorOpenChange,
  });
  const moveEditorFold = (next: boolean, detail: EditorOpenChangeDetail) =>
    editorFold.set(next, detail.by);
  const savedId = workbench.state?.saved?.id ?? null;
  useLayoutEffect(() => {
    if (savedId !== null) lastSavedIdRef.current = savedId;
  }, [savedId]);
  const detailBridgeRef = useRef<SurfaceDetailBridge | null>(null);
  useDataWorkbenchSurfaceRegistration({
    engine,
    definitionId,
    workbench,
    wording,
    onNavigate,
    record,
    detailBridgeRef,
  });
  useAddressedViewState({
    enabled: stateInAddress ?? hostViewsInAddress,
    runtime,
    state: workbench.state,
    held: workbench.held !== null,
    handedOver: workbench.handedOver,
  });

  // What a boundary in it catches reaches the host's `onError` too (D40).
  const view = (
    <RecordParts
      workbench={workbench}
      runtime={runtime?.kind === 'record' ? runtime : null}
      messages={wording}
      locale={locale}
      optionsFor={optionsFor}
      features={effectiveFeatures}
      editorOpen={editorFold.open}
      onEditorOpenChange={moveEditorFold}
      onRenderFailure={onRenderFailure}
      detailBridgeRef={detailBridgeRef}
      {...record}
    >
      {recordParts => (
        <AnalysisParts
          workbench={workbench}
          runtime={runtime?.kind === 'analysis' ? runtime : null}
          messages={wording}
          locale={locale}
          optionsFor={optionsFor}
          features={effectiveFeatures}
          editorOpen={editorFold.open}
          onEditorOpenChange={moveEditorFold}
        >
          {analysisParts => (
            <WorkbenchShell
              workbench={workbench}
              definitionId={definitionId}
              title={engine.definitions.get(definitionId)?.title}
              colorMode={colorMode}
              preset={preset}
              density={density}
              tokens={tokens}
              messages={wording}
              locale={locale}
              timeZone={engine.environment.timeZone}
              clock={engine.environment}
              optionsFor={optionsFor}
              defaultSidebarOpen={defaultSidebarOpen}
              onSidebarOpenChange={onSidebarOpenChange}
              editorOpen={editorFold.open}
              onEditorOpenChange={moveEditorFold}
              headerBelow={headerBelow}
              expandable={expandable}
              landmark={landmark}
              manage={featuresOf(effectiveFeatures).manage}
              onRenderFailure={onRenderFailure}
              // At most one of the two says anything at a time: the other
              // hands back no parts, so the spread is a merge, not a fight.
              {...recordParts}
              {...analysisParts}
            />
          )}
        </AnalysisParts>
      )}
    </RecordParts>
  );
  return (
    <FailureSink environment={engine.environment} runtime={runtime}>
      {view}
    </FailureSink>
  );
}

function useDataWorkbenchSurfaceRegistration({
  engine,
  definitionId,
  workbench,
  wording,
  onNavigate,
  record,
  detailBridgeRef,
}: {
  engine: ViewEngine;
  definitionId: string;
  workbench: WorkbenchController;
  wording: ViewMessages | undefined;
  onNavigate: ((to: ViewNavigation) => void) | undefined;
  record: RecordViewOptions | undefined;
  detailBridgeRef: { readonly current: SurfaceDetailBridge | null };
}): void {
  const surfaceHost = useSurfaceHost();
  const uid = useId();
  const { runtime } = workbench;
  const binding = useMemo<
    MountedRecordSurface | MountedAnalysisSurface | null
  >(() => {
    if (
      !surfaceHost ||
      !runtime ||
      (runtime.kind !== 'record' && runtime.kind !== 'analysis')
    ) {
      return null;
    }
    const base = {
      targetId: `workbench:${definitionId}:${uid}`,
      surfaceRole: 'workbench' as const,
      engine,
      ...(wording ? { textWords: wording } : {}),
      ...surfaceViews(workbench, definitionId, 'view'),
      explore: {
        canBack: workbench.held !== null,
        canReturnToDashboard: workbench.dashboardOrigin !== null,
        ...(workbench.canDrill
          ? {
              drill: (
                conditions: Parameters<WorkbenchController['drill']>[0],
                title: string,
                subject?: string,
              ) => workbench.drill(conditions, title, subject),
            }
          : {}),
        follow: (
          config: AnalysisViewConfig | RecordViewConfig,
          title: string,
          conditions?: Parameters<WorkbenchController['follow']>[2],
          subject?: string,
        ) => workbench.follow(config, title, conditions ?? [], subject),
        back: () => workbench.back(),
        toDashboard: () => workbench.toDashboard(),
        ...(onNavigate ? { navigate: onNavigate } : {}),
      },
    };
    if (runtime.kind === 'analysis') {
      return { ...base, kind: 'analysis', runtime };
    }
    return {
      ...base,
      kind: 'record',
      runtime,
      ...(record?.actions ? { declaredActions: record.actions } : {}),
      detail: {
        get openKey() {
          return detailBridgeRef.current?.openKey ?? null;
        },
        get status() {
          return detailBridgeRef.current?.status ?? 'idle';
        },
        get record() {
          return detailBridgeRef.current?.record ?? null;
        },
        open: rowKey => detailBridgeRef.current?.open(rowKey),
        close: () => detailBridgeRef.current?.close(),
      },
    };
  }, [
    surfaceHost,
    runtime,
    definitionId,
    uid,
    engine,
    wording,
    workbench,
    onNavigate,
    record,
    detailBridgeRef,
  ]);
  useRegisterMountedSurface(binding, surfaceHost);
}
