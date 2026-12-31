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

import { BOARD_INSET, resolveRowHeight } from './dashboard/gridBlocks.js';
import {
  useCallback,
  useEffect,
  useId,
  useMemo,
  useRef,
  type ReactNode,
} from 'react';
import type { DashboardFilters, Issue, ViewKind } from '../model/index.js';
import { admitFilters } from '../dashboard/index.js';
import type { FilterSummaryItem } from '../filter/index.js';
import type {
  AnyViewRuntime,
  DashboardRuntime,
  HeldFilters,
} from '../runtime/index.js';
import { blocksBoard } from '../runtime/dashboard/panels.js';
import {
  type MountedDashboardSurface,
  useDashboard,
  useFilterEditor,
  type DashboardController,
  useOpenView,
  useRegisterMountedSurface,
  useSurfaceHost,
  useViewRuntime,
} from '../react/index.js';
import { Alert, AlertDescription, AlertTitle } from './components/alert.js';
import type { PanelHeadingLevel } from './dashboard/DashboardPanelCard.js';
import { SurfaceAnnouncer, useAnnouncer } from './kit/Announcer.js';
import {
  DashboardGrid,
  type DashboardGridProps,
} from './dashboard/DashboardGrid.js';
import { useBoardFilters } from './dashboard/BoardFilters.js';
import { drawsFilterBar } from './dashboard/FilterBar.js';
import { DashboardTabs } from './dashboard/DashboardTabs.js';
import { boardFindingNamer } from './dashboard/findings.js';
import {
  heldFilters,
  heldOf,
  holdsGrouping,
  readersOf,
  staticModes,
  type DashboardFilterModes,
} from './dashboard/filterModes.js';
import { EmbedFrame } from './embed/EmbedFrame.js';
import {
  EmbedFreshness,
  EmbedHead,
  useEmbedExpand,
} from './embed/EmbedHead.js';
import type { EmbedBaseProps, EmbedInteraction } from './embed/options.js';
import { useKindIssue, useKindWord } from './kit/kinds.js';
import { StartingWords, useViewMessages } from './kit/MessagesProvider.js';
import { useSurfaceDisplay } from './kit/ViewSurface.js';
import { useReadingDay } from './kit/calendarClock.js';
import { useEngine } from '../react/engineContext.js';
import { useRoutedNavigate } from './workbench/ViewEngineProvider.js';
import { boardKey, useAddressedBoard } from './workbench/address.js';
import { ErrorStrip, WarningStrip } from './kit/StatusStrip.js';
import { boardErrorTitle } from './workbench/panelsToFix.js';
import { useAutoRefresh } from '../react/useAutoRefresh.js';

export type {
  DashboardFilterModes,
  DashboardFilterMode,
} from './dashboard/filterModes.js';

export interface EmbeddedDashboardProps extends EmbedBaseProps {
  /**
   * How far the reader may go (`EmbedInteraction`): `static` by default —
   * the board as its author laid it out, its filters read as what they
   * hold, nothing on it answering a press; `interactive` lets the reader
   * change the filters and adds the follow-up menu, cross-filtering and
   * 在工作台中打开, for this viewing only. Neither builds nor saves the board
   * (D36): a page whose readers build boards embeds `DashboardWorkbench`.
   */
  interaction?: EmbedInteraction;
  /** Whether the panels' titles are drawn (on by default). */
  withPanelTitles?: boolean;
  /**
   * 「导出数据…」 in a panel's 「⋯」 — the export window over its rows (D14),
   * as `EmbeddedView`'s `withExport` is for one view (off by default). The
   * tier is the ceiling and the switch opts in within it (D36, amending D24
   * Q24): it has no effect in the static tier.
   */
  withExport?: boolean;
  /**
   * How each of the board's filters is offered (`DashboardFilterModes`, as
   * `DashboardGridProps.filterModes`): by name in `filters`, each
   * `adjustable` — on the bar, the reader's — unless named there; `locked` —
   * on the bar as what it holds, fixed; `hidden` — not on the bar, still
   * narrowing what it is wired to; and the time grouping's in `grouping`,
   * `adjustable` when left out. A locked or hidden filter holds what
   * `pageValues` gives it, or its default, whatever the reader does. In the
   * static tier the reader changes none of them: an adjustable one reads as
   * what it holds, as a locked one does. Not a security boundary: see the
   * README's embedding section.
   */
  filterModes?: DashboardFilterModes;
  /**
   * What the page holds (D22): the value of each locked or hidden filter —
   * its default where this names none — and, with `filterModes.grouping`
   * locked or hidden, the time grouping's unit. In force from the first query, and
   * followed as it changes: a customer page moving to the next customer. It
   * is the page's own, never the address's — a reader can edit an address.
   * An entry for an adjustable filter is ignored. What the board refuses of
   * it is said above the board, as a refused narrowing is.
   */
  pageValues?: DashboardFilters | null;
  /**
   * What the reader's filters open at, as the host's address has them (D22
   * F), read as the board opens — as `DashboardWorkbench` reads it: when it
   * names any of them it is the whole of what they hold; when it names none
   * they start at their defaults. An entry for a locked or hidden filter is
   * ignored: `pageValues` holds those.
   */
  defaultFilters?: DashboardFilters | null;
  /**
   * Told what the reader's filters hold whenever that changes — the board
   * opening included — so a host can write them into its address. Only the
   * adjustable filters, and the time grouping unless the page holds it: a
   * locked or hidden value is the page's, and written into an address it
   * would come back as the reader's. Under a routed `ViewHost` when omitted,
   * `useAddressedBoard` keeps them in history state (and `?boards=` when
   * `boardsInAddress` is on); duplicate embeds of the same `instanceId` share
   * that slot unless given their own callbacks.
   */
  onFiltersChange?(filters: DashboardFilters): void;
  /** The tab the board opens on, as the host's route has it (D22 E). */
  defaultTab?: string | null;
  /**
   * Told which tab is on screen whenever that changes, opening included. Under
   * a routed `ViewHost` when omitted, shares the same history/address slot as
   * `onFiltersChange` (so duplicate embeds of one `instanceId` share it unless
   * given their own callbacks).
   */
  onTabChange?(tabId: string | null): void;
  /**
   * 「读取于 10:32」 in the first row — when the panels on screen were read,
   * the earliest of them — and, in the interactive tier, the refresh button
   * beside it (off by default: a row of chrome nobody asked for is what an
   * embed exists not to add, D10). The button runs the board's refresh, as
   * the workbench's does, and writes nothing (D36); it offers no interval,
   * which stays the author's and `autoRefresh`'s. The static tier has no
   * controls, so it draws the time alone.
   */
  withRefresh?: boolean;
  /**
   * What the board's numbers are read as, in the host's words — 「指标卡读
   * 9 月 21 日（昨日），较前一日」 — drawn under the title while the board
   * fills the screen, and never otherwise (D70): on the page the host draws
   * it itself, beside its own title, and the expanded board covers both.
   * Written from what the host is told (`onFiltersChange`), it follows the
   * reader's filters into the expansion. The host's own actions stay on its
   * page: filling the screen keeps what reading the board needs.
   */
  caption?: ReactNode;
  /**
   * Pixel height of one grid row: `80` when left out, and for a value that is
   * not a positive finite number.
   */
  rowHeight?: number;
}

/** Nothing refused, as one object. */
const NO_ISSUES: Issue[] = [];

/** No filter or grouping the page holds: every one `adjustable`. */
const NO_MODES: DashboardFilterModes = {};

/** The one kind this entry draws; a record or analysis is `EmbeddedView`'s. */
const DASHBOARD: readonly ViewKind[] = ['dashboard'];

/**
 * One saved dashboard inside a business page: the board, its filter
 * bar with each filter in the mode the page gives it, and what the host
 * switched on — a tier (`interaction`), the title, the panel titles, a
 * panel's export, auto-refresh, filling the screen, 在工作台中打开. Split
 * from `EmbeddedView` by resource, as the workbenches are: a host that
 * embeds a board says so, and a record view named here is refused as one
 * this entry cannot show.
 *
 * It reads the board and never writes (D36): no 「编辑」, no save, no
 * 另存为, no preference — what the reader changes lives in this viewing
 * alone. Building a board is `DashboardWorkbench`'s.
 */
export function EmbeddedDashboard(given: EmbeddedDashboardProps) {
  const engine = useEngine(given.engine);
  const onNavigate = useRoutedNavigate(given.onNavigate);
  const props = {
    ...useAddressedBoard(given, boardKey(given.instanceId)),
    engine,
    onNavigate,
  };
  const { instanceId } = props;
  // Where the board opens and what its filters hold as it does — the
  // page's held filters among them, so the first query is already under
  // them — read as it opens; what the page holds is followed below.
  const latest = useRef(props);
  useEffect(() => {
    latest.current = props;
  });
  const opening = useCallback(() => {
    const {
      pageValues,
      defaultFilters,
      filterModes: modes = {},
      defaultTab: tab,
    } = latest.current;
    const held = heldOf(modes, pageValues);
    const reader = defaultFilters ? readersOf(modes, defaultFilters) : null;
    const named =
      reader !== null &&
      (Object.keys(reader.values).length > 0 || reader.unit !== undefined);
    return {
      ...(tab == null ? {} : { tab }),
      ...(named ? { filters: reader } : {}),
      ...(held ? { held } : {}),
    };
  }, []);
  const opened = useOpenView(engine, instanceId, { opening });
  return (
    <StartingWords engine={engine}>
      <EmbedFrame
        engine={engine}
        opened={opened}
        kinds={DASHBOARD}
        props={props}
      >
        {runtime => <EmbeddedBoard runtime={runtime} props={props} />}
      </EmbedFrame>
    </StartingWords>
  );
}

function EmbeddedBoard({
  runtime: opened,
  props,
}: {
  runtime: AnyViewRuntime;
  props: EmbeddedDashboardProps;
}) {
  const {
    interaction = 'static',
    withTitle = false,
    headingLevel = 2,
    withPanelTitles = true,
    withExport = false,
    openInWorkbench = true,
    expandable = false,
    onNavigate,
    onRenderFailure,
    filterModes: modes = NO_MODES,
    pageValues,
    onFiltersChange,
    onTabChange,
    withRefresh = false,
    autoRefresh = true,
    caption,
    rowHeight,
  } = props;
  const runtime = opened as DashboardRuntime;
  const state = useViewRuntime(runtime);
  const dashboard = useDashboard(runtime);
  const surfaceHost = useSurfaceHost();
  const surfaceUid = useId();
  const engineForHost = props.engine;
  const dashboardBinding = useMemo<MountedDashboardSurface | null>(() => {
    if (!surfaceHost || !engineForHost) return null;
    return {
      kind: 'dashboard',
      targetId: `embed-dashboard:${runtime.definition.id}:${surfaceUid}`,
      surfaceRole: 'embed',
      editable: false,
      engine: engineForHost,
      runtime,
      ...(props.messages ? { textWords: props.messages } : {}),
    };
  }, [surfaceHost, engineForHost, runtime, surfaceUid, props.messages]);
  useRegisterMountedSurface(dashboardBinding, surfaceHost);
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const today = useReadingDay(
    withRefresh ? dashboard.readAt : null,
    runtime.environment,
    display.timeZone,
  );
  // The board's fixed scope, read-only on the filter bar's row (D27): an
  // embedded board draws no 「正在显示」 band, as the workbench does not.
  const { fixed } = useFilterEditor(runtime);
  const interactive = interaction === 'interactive';
  // 「铺满屏幕」, held here so that the row it stands in (below) can change
  // without ending the expansion.
  const { toggle: expand, expanded } = useEmbedExpand(
    interactive && expandable,
  );
  // The workbench's refresh, the menu left off. With the host's
  // `autoRefresh` off the timer never runs, so the button claims no cadence.
  const renewing = useAutoRefresh(runtime);
  const refresh = autoRefresh
    ? renewing
    : { ...renewing, interval: null, dueAt: null, remaining: () => null };

  // What the page holds, handed to the runtime, which keeps every command
  // of the reader's off it — followed as the page changes it (a customer
  // page moving to the next customer), keyed by what it says, so a host
  // writing its modes and values out in render does not hold them again
  // every time. What the board refuses of it is said, as a refused scope
  // is (D17-5): the page asked for one customer and must not quietly get
  // everyone's.
  const heldKey = JSON.stringify(heldOf(modes, pageValues));
  const heldNames = JSON.stringify([heldFilters(modes), holdsGrouping(modes)]);
  useEffect(() => {
    runtime.holdFilters(JSON.parse(heldKey) as HeldFilters | null);
  }, [runtime, heldKey]);
  // The refusal is the kernel's answer to the page's values over the board
  // on screen, worked out here rather than kept from the command: the same
  // question, the same answer, whenever either side moves.
  const applied = state?.applied;
  const panels = state?.panels;
  const refused = useMemo(() => {
    const held = JSON.parse(heldKey) as HeldFilters | null;
    if (!held || !applied) return NO_ISSUES;
    const values = Object.fromEntries(
      Object.entries(held.values).filter(([, value]) => value !== null),
    ) as DashboardFilters['values'];
    const ready = new Set(panels?.map(entry => entry.id));
    return admitFilters(applied, { values }, runtime.kinds, panel =>
      ready.has(panel.id)
        ? runtime.panelRuntime(panel.id)?.definition.fields
        : undefined,
    ).refused;
  }, [applied, heldKey, panels, runtime]);
  // What the board refused of the address it opened on, the reader's part
  // alone: a refusal of what the page holds is said above, as the page's.
  const addressRefused = useMemo(() => {
    const [names, grouping] = JSON.parse(heldNames) as [string[], boolean];
    return runtime.refusedFilters.filter(found =>
      found.path[0] === 'unit'
        ? !grouping
        : !names.includes(String(found.path[1])),
    );
  }, [runtime, heldNames]);

  // What the filters hold and the tab on screen, told to the host (or to
  // `useAddressedBoard` under a routed `ViewHost`) as they change — the board
  // opening included. An embed never writes where its reader was (D36): the
  // tab a workbench remembers is a preference, and an embed keeps none. The
  // reader's values alone: what the page holds is its own, and would come back
  // from the address as the reader's.
  const filtersNow = dashboard.filters;
  const readerValues = useMemo(() => {
    const [names, grouping] = JSON.parse(heldNames) as [string[], boolean];
    return readersOf(
      {
        filters: Object.fromEntries(names.map(name => [name, 'locked'])),
        grouping: grouping ? 'locked' : 'adjustable',
      },
      filtersNow,
    );
  }, [filtersNow, heldNames]);
  const tab = dashboard.tab;
  useEffect(() => {
    onTabChange?.(tab);
  }, [tab, onTabChange]);
  useEffect(() => {
    onFiltersChange?.(readerValues);
  }, [readerValues, onFiltersChange]);

  // The filter bar as the tier reads it: a static board's reader changes
  // nothing on it, so every filter the page left adjustable reads as what it
  // holds, as a locked one does. The page's own modes are still what the
  // runtime holds and what the address is told.
  const barModes = interactive
    ? modes
    : staticModes(dashboard.filterFields, modes);

  // Filling the screen, the board is titled whatever the host asked (D70):
  // the host's own title is under it. Its panels go a level down with it,
  // as under a title the host asked for. A board with no title — none of
  // its own, or not opened yet — draws no heading at all: an empty one is a
  // landmark that names nothing, and its panels stay where they were.
  const title = state?.title || undefined;
  const titled = (withTitle || expanded) && title !== undefined;
  const panelLevel = (
    titled ? Math.min(headingLevel + 1, 6) : headingLevel
  ) as PanelHeadingLevel;

  // What the board says above its panels, the one reading the workbench
  // shares (`DashboardController.issues`): a panel's own findings stay in
  // its frame, its errors as much as its warnings, and a filter is said by
  // its name on the bar, never its key (X-03). Only an error of the board's
  // own — "too many panels" among them — stops the whole board: one
  // panel's error drew no grid around a board where every other panel was
  // fine (R3). What the engine reports about the thing open says 仪表盘, as
  // the frame names it (`SurfaceKind`, Q34).
  const word = useKindWord();
  const ownWord = useKindIssue();
  const named = boardFindingNamer(dashboard, state?.draft, messages);
  const nameIssue = (found: Issue) => ownWord(named(found));
  const errors = dashboard.issues.filter(found => found.severity === 'error');
  const warnings = dashboard.issues.filter(found => found.severity !== 'error');
  const blocked = blocksBoard(errors);

  // 「铺满屏幕」 joins a row the embed draws anyway, never one of its own
  // (D10): the first row where the host asked for a title or the time (or
  // the board is stopped, and draws nothing else); else a row of the
  // board's own (`ReadBoard`). Not the title filling the screen draws: the
  // button stays where it was pressed, and the keyboard with it.
  const headed = withTitle || withRefresh || blocked;

  return (
    <>
      <EmbedHead
        title={titled ? title : undefined}
        caption={expanded ? caption : undefined}
        headingLevel={headingLevel}
        inset={BOARD_INSET}
      >
        {withRefresh && (
          <EmbedFreshness
            readAt={dashboard.readAt}
            today={today}
            refresh={interactive ? refresh : undefined}
            busy={dashboard.resolving || dashboard.status === 'loading'}
          />
        )}
        {headed && expand}
      </EmbedHead>
      {refused.length > 0 && (
        <Alert variant="destructive">
          <AlertTitle>{messages.label(word('label.scope.refused'))}</AlertTitle>
          <AlertDescription>
            {messages.issues(refused.map(nameIssue))}
          </AlertDescription>
        </Alert>
      )}
      {errors.length > 0 && (
        <ErrorStrip
          issues={errors.map(nameIssue)}
          title={boardErrorTitle(errors, messages)}
        />
      )}
      <WarningStrip issues={warnings.map(nameIssue)} />
      {!blocked && (
        <ReadBoard
          dashboard={dashboard}
          modes={barModes}
          refused={addressRefused}
          fixed={fixed}
          trailing={headed ? null : expand}
          grid={{
            headingLevel: panelLevel,
            panelTitles: withPanelTitles,
            readOnly: !interactive,
            openInWorkbench,
            // The tier is the ceiling (D36): a static board offers no
            // export, whatever the host switched on.
            panelExport: interactive && withExport,
            onRenderFailure,
            onNavigate: interactive ? onNavigate : undefined,
            rowHeight: resolveRowHeight(rowHeight),
          }}
        />
      )}
    </>
  );
}

/**
 * The board as an embed reads it: the filter bar and the tabs over the
 * grid, and one voice for all three (Q-03). Nothing here builds — the edit
 * bar, the pickers and the dialogs are `DashboardBoard`'s, the workbench's.
 */
function ReadBoard({
  dashboard,
  modes,
  refused,
  fixed,
  trailing,
  grid,
}: {
  dashboard: DashboardController;
  modes: DashboardFilterModes;
  refused: readonly Issue[];
  fixed: readonly FilterSummaryItem[];
  /**
   * The embed's own control when it has no first row to stand in: at the
   * end of the filter bar, after 「清空」; else at the end of the tabs; and
   * only on a board with neither — nothing else above its panels — in a row
   * alone.
   */
  trailing: ReactNode;
  grid: Pick<
    DashboardGridProps,
    | 'headingLevel'
    | 'panelTitles'
    | 'readOnly'
    | 'openInWorkbench'
    | 'panelExport'
    | 'onRenderFailure'
    | 'onNavigate'
    | 'rowHeight'
  >;
}) {
  const { say, region } = useAnnouncer('dashboard-announcement');
  const filters = useBoardFilters({
    dashboard,
    editing: false,
    say,
    modes,
    refused,
    fixed,
  });
  const trailingAt = !trailing
    ? null
    : drawsFilterBar({ dashboard, modes, fixed })
      ? 'filters'
      : dashboard.tabs.length > 1
        ? 'tabs'
        : 'alone';
  return filters.wrap(
    <SurfaceAnnouncer say={say}>
      <DashboardGrid
        {...grid}
        dashboard={dashboard}
        filterModes={modes}
        header={({ narrow }) => (
          <>
            {/* The filters over everything else: they are what the whole
              board is read under, every tab alike (D22 E, F). */}
            {trailingAt === 'alone' && (
              <div
                data-slot="dashboard-board-controls"
                className="fve:flex fve:justify-end"
              >
                {trailing}
              </div>
            )}
            {filters.bar(
              narrow,
              trailingAt === 'filters' ? trailing : undefined,
            )}
            <DashboardTabs
              dashboard={dashboard}
              end={trailingAt === 'tabs' ? trailing : undefined}
            />
          </>
        )}
      />
      {region}
    </SurfaceAnnouncer>,
  );
}
