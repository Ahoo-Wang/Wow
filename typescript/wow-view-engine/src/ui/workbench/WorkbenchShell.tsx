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

import { useId, useState, type ReactNode } from 'react';
import { cn } from 'cn';
import type { Issue } from '../../model/index.js';
import type { WorkbenchController } from '../../react/index.js';
import { retryableOpen } from '../../react/useOpenView.js';
import { SurfaceKind } from '../kit/kinds.js';
import { SPACE } from '../kit/layout.js';
import { LeaveDialog } from './LeaveGuard.js';
import { useSay } from '../kit/MessagesProvider.js';
import type { RenderFailureHandler } from '../kit/RenderBoundary.js';
import type { ViewMessages } from '../kit/messages.js';
import { ViewManager } from '../manage/ViewManager.js';
import {
  ViewSurface,
  type ViewSurfaceProps,
  type ColorMode,
} from '../kit/ViewSurface.js';
import type { NewViewCommand } from './NewView.js';
import { NoViews } from './NoViews.js';
import { OpenViewColumn } from './OpenViewColumn.js';
import { FoldedSidebar, SidebarColumn } from './Sidebar.js';
import { useStableHeader } from './stableHeader.js';
import { Unopenable } from './Unopenable.js';
import { filled } from './useEditorFold.js';
import { useNarrowSurface } from './useSidebarFold.js';
import { useWorkbenchFolds } from './useWorkbenchFolds.js';
import { useHostHeight } from './ViewEngineProvider.js';
import type { ViewDensity, ViewPreset } from '../kit/presets.js';

/**
 * The landmark the work column is (Q64): `main`, the page's main content, or
 * a named `region` for a host whose own `<main>` the workbench stands in —
 * a page has one `main`, and one inside another is no longer top level.
 */
export type WorkbenchLandmark = 'main' | 'region';

/** Props of `WorkbenchShell`. */
export interface WorkbenchShellProps {
  workbench: WorkbenchController;
  /** The definition id this shell is drawing, so switching definitions resets held header chrome. */
  definitionId?: string;
  /** The definition's title, which names the sidebar and the header. */
  title?: string;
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
   * The zone times show in — the engine's, so a row's time reads on the same
   * clock a relative condition was filtered by.
   */
  timeZone?: string;
  /** The clock "now" is read from — the engine's `environment`. */
  clock?: ViewSurfaceProps['clock'];
  /** Synchronous remote options lookup passed down to `ViewSurface` cells. */
  optionsFor?: ViewSurfaceProps['optionsFor'];
  /** The host's own global actions, at the end of the right-hand group. */
  actions?: ReactNode;
  /**
   * Optional host content rendered directly below the title bar, staying
   * mounted across view switches and loading transitions (for example,
   * preset view tabs or summary strips).
   */
  headerBelow?: ReactNode;
  /**
   * How this view is renewed, as the last of the view-level controls. Left
   * out, the shell draws the refresh control from `workbench.refresh`, busy
   * while the view's own query runs; a dashboard passes its own, because
   * its panels are what run and what the note beside the control names.
   */
  freshness?: ReactNode;
  /**
   * The way into building the view, beside its save commands on the title
   * bar — a dashboard's 「编辑」 (D22 A).
   */
  build?: ReactNode;
  /**
   * The view is saved and reverted elsewhere: the title bar leaves off its
   * save commands and the "edited" mark's ↺ — see `ViewHeader`.
   */
  commitElsewhere?: boolean;
  /** The view's own editor, between the title bar and the strips. */
  editor?: ReactNode;
  /**
   * The view's search box (`SearchBox`), at the end of the applied band: the
   * one condition kept on hand rather than in the fold, beside the
   * conditions the rows were fetched under.
   */
  search?: ReactNode;
  /**
   * What the editor is called. Given one, the editor lives in a fold whose
   * toggle sits in the title bar; left out, the editor is drawn open on its
   * own block. It is opt-in because only a view whose editor *has* a settled
   * shape can fold it — `docs/design/decisions.md` Q2 leaves the analysis
   * editor's form open, so that workbench passes none.
   */
  editorLabel?: string;
  /**
   * Menu items for a chevron beside the editor's toggle: the ways of
   * editing this editor offers. Left out, the toggle stands alone.
   */
  editorModes?: ReactNode;
  /** Controlled fold state; the shell holds its own when left out. */
  editorOpen?: boolean;
  /**
   * The fold a view opens on. A view that was never saved opens out — there
   * is nothing to look at until it has been told what to ask for — and a
   * saved one opens folded, because its author already decided, unless the
   * author left a condition blank for the reader to fill in (`leftBlank`).
   */
  defaultEditorOpen?: boolean;
  onEditorOpenChange?(open: boolean): void;
  /**
   * How many nodes of the editor say something other than what ran. The
   * toggle carries the dot and the count, so the one credential for
   * "edited, not applied" survives the editor being folded away.
   */
  editorPending?: number;
  /**
   * How many applied filters are currently active. Shown on the toggle while
   * the editor is folded away so active narrowing stays visible.
   */
  editorActiveFilters?: number;
  /**
   * The result block's first row (D12 Ⅳ): what may be done to the result
   * and how it is shown. It is its own slot rather than the head of
   * `result` because the failure strip goes between the two — the toolbar
   * is the block's first row whatever else the block holds, and a red line
   * above it read as a banner over the whole view rather than as something
   * the rows below had to say.
   */
  toolbar?: ReactNode;
  /**
   * The strip between the toolbar and the rows. Left out, the shell draws
   * the query strip from the view's own query — failed, stale or not, retry
   * — which is what a record and an analysis view both say there; a
   * dashboard, whose panels fail one by one, passes `null`.
   */
  strips?: ReactNode;
  /** The rows, the chart, the panels — what the page is for. */
  result?: ReactNode;
  /**
   * The way out of an error the status line reports, at the end of its
   * line. A record view offers its column settings, an analysis view its
   * tray or its chart options. Given as a function, it is asked whether the
   * editor is open: a way out that only opens the editor is no way out
   * while the editor is already open under it (2026-09-23 audit).
   */
  errorAction?: ReactNode | ((editorOpen: boolean) => ReactNode);
  /**
   * The codes of the findings a result makes about itself that the kind
   * draws beside that result — an analysis's 「只显示了前 N 组」 over its
   * table — and that the status line therefore leaves out, so a sentence is
   * said once and where it is about.
   */
  besideResult?: readonly string[];
  /**
   * The sidebar a workbench opens on. One boolean governs it, so collapsing
   * is a change in one place rather than in the layout of every part beside
   * it. It is view state and nothing else: never saved, never asked about by
   * the leave guard.
   *
   * Left out, the list starts folded at every width (`useSidebarFold`, D94):
   * the view is what a reader came for, and the collapsed row unfolds the
   * list in one press. Once the user has pressed the fold themselves, their
   * answer stands. A host that says `true` or `false` is obeyed at every
   * width — it knows something about its page that a default does not.
   */
  defaultSidebarOpen?: boolean;
  /** Told whenever the sidebar opens or closes, for a host that mirrors it. */
  onSidebarOpenChange?(open: boolean): void;
  /**
   * Whether the workbench offers to fill the screen. It is the same kind of
   * state as the sidebar's fold — this screen at this moment, never saved,
   * never asked about by the leave guard — so the shell holds it; the host
   * only says whether the control is there at all. A page that is already a
   * full-screen view of one thing has nothing to gain from it.
   */
  expandable?: boolean;
  /**
   * Whether the view manager is on offer at all (D18 XI). On by default;
   * off, neither the sidebar's gear nor the switcher's item exists. What
   * the user may do inside it is the store's permissions, read separately.
   */
  manage?: boolean;
  /**
   * Whether the result below was ever asked for; the applied bar renders
   * nothing until it was. The open view's own result when left out — a
   * dashboard has none of its own and answers from its panels instead.
   */
  hasResult?: boolean;
  /**
   * Whether the applied-conditions band is drawn. On by default; a
   * dashboard turns it off (D27): its filters run as they change, so its
   * filter bar is what the panels are showing, its fixed scope read there.
   */
  applied?: boolean;
  /**
   * Whether a request is on its way, which is the other reason a result
   * block exists before there is a result: the rows are drawn loading in
   * it. The open view's own query when left out.
   */
  resultPending?: boolean;
  /**
   * The warnings to show. Left out, every one the view reports, plus what
   * this result says about itself, judged for the chart the draft draws
   * (`drawnResultIssues`): a summary row that fell
   * back to the page, a grouping that filled its limit, are facts about the
   * numbers below, and they outlive the next keystroke because they ride
   * with the result rather than with the draft's admission.
   */
  warnings?: readonly Issue[];
  /**
   * How a finding is said in the status line, where it stands away from the
   * part it is about. A dashboard names the panel a finding belongs to —
   * 「这个面板」 means something inside a panel and nothing above the grid.
   * Every finding is said as it is when left out.
   */
  nameIssue?(issue: Issue): Issue;
  /**
   * Whether the result is drawn inside one frame — toolbar on top, rows to
   * the edge, pagination at the bottom (D12). A dashboard opts out: its
   * result is already a grid of cards, and a frame round cards is a frame
   * round frames.
   */
  resultFramed?: boolean;
  /**
   * What this kind's own parts wear inside that frame, from `resultSlots()`
   * (`ui/kit/variants.tsx`). The shell dresses the two slots it fills itself —
   * the toolbar as the frame's first row, a strip's margin — and carries
   * this through untouched: which of a kind's parts is the caption row and
   * which keeps the frame's padding is the kind's to say, not the shell's
   * (D18-1 — one shell, no `if` per kind).
   */
  resultSlots?: string;
  /**
   * Whether the kind's result has something to say before anything was
   * asked: a record view on a source that wants a condition first (Q3)
   * draws its 「先添加一个条件」 where the rows would be.
   */
  resultWithoutQuery?: boolean;
  /**
   * Where a render failure caught by one of the shell's boundaries goes —
   * the host's own action slot, the editor or the result. The part shows a
   * recoverable error state in place either way; this is how the host
   * learns of it.
   */
  onRenderFailure?: RenderFailureHandler;
  /**
   * What stands in the sidebar column in place of the view list while it is
   * given: the visualization panel (D20 屏 I). The list is navigation, and
   * navigation is not needed while a chart is being configured, so the one
   * column serves both — the panel carries its own way back. It shows
   * whether or not the list is folded.
   *
   * Read as React reads a child, so `open && <Panel />` is the way a part
   * says "not now": every other slot is filled that way, and a column held
   * open by a `false` would take the list off the screen for good.
   */
  panel?: ReactNode;
  /**
   * The panel was dismissed as a drawer — on a surface too narrow for a
   * column beside the view it is drawn as one (`SidebarColumn`).
   */
  onPanelClose?(): void;
  /**
   * The landmark the work column is (Q64). `main` by default: a workbench is
   * usually what the page is for. A host that already draws its own `<main>`
   * and places the workbench inside it says `region`, and the column is a
   * `<section>` named as `main` would be — by the open view's title, or by
   * the definition's while none is open. Nothing else changes: the layout
   * reads the column by its slot, never by its tag.
   */
  landmark?: WorkbenchLandmark;
  /** Extra classes for the main column. */
  className?: string;
}

/**
 * The frame the three default workbenches share: the view list beside it, the
 * title bar over it, the findings under that, and the two slots that make one
 * kind different from another.
 *
 * The main column is **blocks**, not a stack of rows: the title bar as a
 * banner ruled off from what follows, the status line, the conditions in a
 * tray, the band of applied conditions, and the result — which sits on no
 * card at all (D12), because a table draws its own header layer, its own
 * hairlines and its own held edges, and a border round that is a frame
 * round a frame. The blocks are what make grouping visible — when the space
 * between two blocks is the space between two buttons, nothing reads as
 * belonging to anything — which is why every distance comes from one scale
 * (`layout.ts`) rather than from whatever looked right at each call site.
 *
 * Within that, the order is by how close each part stands to the result:
 * which view this is, the editor folded out of the way, anything the view has
 * to say in a line, what the result was fetched under, then the result.
 *
 * The title bar reads as two groups and nothing crosses between them: on the
 * left, everything about *which view this is* — the way back to the list, the
 * view's name and the commands that save it; on the right, everything about
 * *how it is being looked at* — the editor's fold and the host's own actions.
 *
 * Almost everything the shell draws it reads from one `WorkbenchController`.
 * The two exceptions are the two things that are neither the view nor the
 * list: whether the sidebar is folded away, and whether the editor is. Both
 * belong to this screen at this moment — nothing about them is worth saving,
 * and the leave guard has nothing to ask about them — so the shell holds them
 * rather than handing every workbench the same two `useState` calls.
 *
 * The shell composes its columns and blocks rather than drawing them: the
 * sidebar in its two forms, the title bar, the status line, the condition
 * tray and the filled result block are `workbench/`'s, and what stays here
 * is the state they share and the order they stand in.
 */
export function WorkbenchShell({
  workbench,
  definitionId,
  title,
  colorMode,
  preset,
  density,
  tokens,
  messages: wording,
  locale,
  timeZone,
  clock,
  optionsFor,
  defaultSidebarOpen,
  onSidebarOpenChange,
  expandable = true,
  manage = true,
  resultFramed = true,
  panel,
  onPanelClose,
  landmark = 'main',
  className,
  ...view
}: WorkbenchShellProps) {
  const titleId = useId();
  const say = useSay(wording);
  const hostHeight = useHostHeight();
  const Column = landmark === 'region' ? 'section' : 'main';
  const { leave, list, manager, opened, runtime, state, unopenable } =
    workbench;
  // A view that opened and is this page's to draw. Anything else is reported
  // instead of being dressed up as a title bar over an empty body.
  const open = state !== null && runtime !== null && !unopenable;
  // The kind on screen names the title bar's icon and the switcher's face.
  // Before anything is open, a workbench of one kind still has a face; one
  // of several shows none until a view says which it is.
  const kind =
    runtime?.kind ??
    (workbench.viewKinds.length === 1 ? workbench.viewKinds[0] : undefined);

  // One dialog behind two ways in — the sidebar's gear and the switcher's
  // last item — so the state is here rather than inside either of them.
  const [managing, setManaging] = useState(false);
  const canManage = manage && manager.can.anything;
  // Only when something on the list can actually be managed: a reader with
  // no write permission at all would otherwise get a button whose only
  // lesson is that it leads to a dialog of read-only rows.
  const onManage = canManage ? () => setManaging(true) : undefined;
  const currentId = state?.saved?.id ?? null;
  // One command behind three ways in — the sidebar's `+`, the switcher's
  // item and the empty work area's button — and none of the three exists
  // without it (D4). Each draws it as `NewViewControl`: one kind is a
  // press, several are a menu of them (D20 Ⅱ).
  const create: NewViewCommand | undefined =
    workbench.creatable.length > 0
      ? { creatable: workbench.creatable, create: workbench.create }
      : undefined;
  // Nothing to open and nothing on its way: the list is in and has no view
  // of this kind, and no view was made from nothing either. Said in the
  // work area rather than left blank, because blank reads as broken.
  const none =
    !open &&
    !unopenable &&
    opened.status !== 'loading' &&
    list.status !== 'loading' &&
    workbench.openId === null;

  // Keep the title bar mounted while switching from one opened view to the
  // next so neither the header nor the folded sidebar unmounts in between.
  const stable = useStableHeader({
    workbench,
    definitionId,
    open,
    none,
    editorLabel:
      view.editorLabel !== undefined && view.editor != null
        ? view.editorLabel
        : undefined,
    hasEditorModes: filled(view.editorModes),
  });
  const { held, switching } = stable;
  const shownKind = open ? runtime.kind : (held?.kind ?? kind);
  const shownId = open ? currentId : (held?.currentId ?? currentId);
  const shownTitle = open ? state.title : (held?.state.title ?? '');

  // Whether the list is beside the view, and whether the view fills the
  // screen: two folds that are one concern, because the second decides the
  // first. The buttons each press takes off the screen are the hook's too —
  // focus moves to whichever undoes the press.
  const {
    surfaceRef,
    expandViewRef,
    collapseRef,
    expandRef,
    sidebarOpen,
    toggleSidebar,
    fill,
  } = useWorkbenchFolds({
    expandable,
    open,
    opening: opened.status === 'loading',
    defaultSidebarOpen,
    onSidebarOpenChange,
  });
  // Too narrow for a column beside the view: the panel is a drawer.
  const narrow = useNarrowSurface(surfaceRef);

  // The way back to the list, and the list itself as one control, in the
  // title bar while the sidebar is away.
  const collapsed = !sidebarOpen && (
    <FoldedSidebar
      title={title}
      expandRef={expandRef}
      onExpand={() => toggleSidebar(true)}
      list={list}
      kind={shownKind}
      currentId={shownId}
      currentTitle={shownTitle}
      onOpen={workbench.choose}
      create={create}
      onManage={onManage}
    />
  );

  return (
    // What the chrome calls the thing open: a dashboard workbench says
    // 仪表盘 in its new, save, delete and manager words (Q34).
    <SurfaceKind.Provider value={shownKind}>
      <ViewSurface
        ref={surfaceRef}
        // The kind on screen, said on the root: a board is laid out in
        // cards, so it stands on the theme's `canvas` (`styles.css`).
        data-kind={shownKind}
        colorMode={colorMode}
        preset={preset}
        density={density}
        tokens={tokens}
        messages={wording}
        locale={locale}
        timeZone={timeZone}
        clock={clock}
        // The engine's one cache of reference names, whichever view is open.
        labels={runtime?.labels}
        optionsFor={optionsFor}
        // The container's height, always: the result takes what the parts
        // above it leave and the footer sits at the bottom, whatever the rows
        // (`styles.css`, "A workbench fills its container"). A container of
        // no definite height makes `h-full` nothing, and the floor is then
        // the whole of it — 36rem, or the host's `--fve-workbench-min-height`.
        data-height={hostHeight}
        className={cn(
          'fve:gap-0 fve:md:flex-row',
          hostHeight === 'auto'
            ? 'fve:h-auto fve:flex-1 fve:min-h-[var(--fve-workbench-min-height,36rem)]'
            : 'fve:h-full fve:min-h-[var(--fve-workbench-min-height,36rem)]',
        )}
      >
        <SidebarColumn
          panel={panel}
          narrow={narrow}
          onPanelClose={onPanelClose}
          open={sidebarOpen}
          list={list}
          title={title}
          currentId={shownId}
          onOpen={workbench.choose}
          create={create}
          onManage={onManage}
          onCollapse={() => toggleSidebar(false)}
          collapseRef={collapseRef}
        />

        <Column
          // What the layout reads the column by, whichever landmark it is.
          data-slot="workbench-main"
          // Only while the title is on screen: an id that addresses nothing is
          // a broken label rather than a missing one.
          aria-labelledby={open || switching ? titleId : undefined}
          // A region is one only while it has a name, so without a view's
          // title it takes the definition's; a `main` is one either way.
          aria-label={
            Column === 'section' && !open && !switching && title !== undefined
              ? say(title)
              : undefined
          }
          className={cn(
            'fve:flex fve:min-w-0 fve:flex-1 fve:flex-col fve:p-4',
            SPACE.BLOCKS,
            className,
          )}
        >
          <OpenViewColumn
            {...view}
            open={open}
            stable={stable}
            workbench={workbench}
            kind={shownKind}
            titleId={titleId}
            namesView={sidebarOpen}
            leading={collapsed || undefined}
            fallbackBody={
              <>
                {unopenable && (
                  <Unopenable
                    issue={unopenable}
                    // A store that could not be reached or could not answer may
                    // well answer the next time; nothing else changes by asking.
                    onRetry={
                      retryableOpen(opened.error) ? opened.retry : undefined
                    }
                    // The way back is the view the user would have got without
                    // asking for this one — and only where that is somewhere else,
                    // because an action that re-opens the view that just failed is
                    // a button whose whole effect is to redraw this screen.
                    onDefault={
                      list.defaultInstanceId !== null &&
                      list.defaultInstanceId !== workbench.openId
                        ? () => workbench.choose(list.defaultInstanceId)
                        : undefined
                    }
                  />
                )}
                {none && (
                  <NoViews
                    error={list.error}
                    onRetry={list.error ? () => list.refresh() : undefined}
                    create={create}
                  />
                )}
              </>
            }
            fill={fill}
            expandViewRef={expandViewRef}
            expandable={expandable}
            resultFramed={resultFramed}
          />
        </Column>

        {canManage && (
          <ViewManager
            manager={manager}
            list={list}
            open={managing}
            onOpenChange={setManaging}
            openDirtyId={state?.dirty ? (state.saved?.id ?? null) : null}
          />
        )}

        {/* Outside the surface, and so handed the wording directly: it is the
          one dialog an override would otherwise never reach. */}
        <LeaveDialog leave={leave} messages={wording} />
      </ViewSurface>
    </SurfaceKind.Provider>
  );
}
