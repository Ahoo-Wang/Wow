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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import {
  boardFindings,
  boardWidth,
  filterTypeOf,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisViewConfig,
  AnalysisViewRuntime,
  DataViewConfig,
  RecordViewRuntime,
  TextResolver,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { DASHBOARD_EDIT_ACTIONS } from './controlDashboard.js';
import type {
  DashboardInspectOutput,
  ViewInspectBase,
} from './inspectTypes.js';
import { resolveDashboardFilterLookupModes } from './lookupModes.js';
import { projectDashboardView, withheldInAnswer } from './projectedView.js';
import { withheldOrUnnamed } from './withheldConditions.js';
import { safePanelTitle, safeViewTitle } from './withheldTitles.js';
import { answerOnPanel } from './withheldBoard.js';
import {
  analysisMarks,
  analysisRowShown,
  namedAnalysisColumns,
} from './inspectAnalysis.js';
import { isClosedKanban, LANES_WITHHELD } from './inspectRecord.js';
import {
  chartInsightsShown,
  chartShowsSensitive,
  WITHHELD,
} from './insights.js';
import { REDACTED_VALUE, redactObjectFields } from './redact.js';
import {
  formatBoundedList,
  resolveJsonText,
  summarizeIssues,
  toolError,
  toToolJson,
  toToolJsonObject,
  truncateText,
} from './text.js';
import type { DashboardSurfaceBinding } from './types.js';

const MAX_PANEL_ANALYSIS_ROWS = 5;
const MAX_PANEL_RECORD_ROWS = 3;
const MAX_PANEL_LANES = 6;

const FRESHNESS_ISSUE_CODES: ReadonlySet<string> = new Set([
  'runtime.freshness.behind',
  'runtime.freshness.rebuilding',
  'runtime.freshness.unknown',
]);

/**
 * When every ready view panel on a multi-panel dashboard carries the exact
 * same freshness warning, lift it once to board-level `issues` instead of
 * repeating ~88 bytes per panel across up to 24 panels.
 */
function uniformPanelFreshnessCode(
  snap: ReturnType<DashboardSurfaceBinding['runtime']['getSnapshot']>,
): string | null {
  let readyCount = 0;
  let shared: string | null = null;
  for (const panelState of snap.panels) {
    if (panelState.panel.kind !== 'view') continue;
    if (panelState.waiting || !panelState.runtime) continue;
    const childSnap = panelState.runtime.getSnapshot();
    if (
      panelState.issues.some(found => found.severity === 'error') ||
      childSnap.query.status !== 'success'
    ) {
      continue;
    }
    readyCount += 1;
    const code =
      panelState.issues.find(found => FRESHNESS_ISSUE_CODES.has(found.code))
        ?.code ?? null;
    if (code === null) return null;
    if (shared === null) {
      shared = code;
    } else if (shared !== code) {
      return null;
    }
  }
  return readyCount >= 2 ? shared : null;
}

export interface BuildDashboardInspectOptions {
  readonly base: ViewInspectBase;
  readonly binding: DashboardSurfaceBinding;
  readonly allowDraftEdit?: boolean;
  readonly include: ReadonlySet<string>;
  readonly panelId?: string;
  readonly rowLimit: number;
  readonly resolver: TextResolver;
  readonly inspectPanelRuntime: (
    panelId: string,
    runtime: ViewRuntime<DataViewConfig>,
    rowLimit: number,
  ) => ToolJsonObject;
}

/** The charts a panel is told by, rather than by its rows. */
const TOLD_BY_CHART: ReadonlySet<string> = new Set([
  'metric',
  'gauge',
  'funnel',
  'pie',
]);

/**
 * What a panel leaves out of a chart's insights: the type, as `chartType` says
 * it, and the figures of a listed value that the values beside it give.
 */
const LEFT_TO_DETAIL: ReadonlySet<string> = new Set(['type', 'share', 'drop']);

/**
 * A chart's insights as a panel tells them: of a funnel's stages, which are
 * counted, the first five. A pie's slices are few, and its folded rest is of
 * those not listed, so they are listed whole.
 */
function insightsOfPanel(insights: ToolJsonObject = {}): ToolJsonObject {
  const short = (told: ToolJsonObject) =>
    Object.fromEntries(
      Object.entries(told).filter(([name]) => !LEFT_TO_DETAIL.has(name)),
    );
  return Object.fromEntries(
    Object.entries(short(insights)).map(([name, value]) => [
      name,
      Array.isArray(value)
        ? (value as readonly ToolJsonObject[])
            .slice(0, name === 'stages' ? MAX_PANEL_ANALYSIS_ROWS : undefined)
            .map(short)
        : value,
    ]),
  );
}

function summarizeLoadedPanel(
  binding: DashboardSurfaceBinding,
  panelId: string,
  childRuntime: ViewRuntime<DataViewConfig>,
): ToolJsonObject | undefined {
  const childSnap = childRuntime.getSnapshot();
  if (!childSnap.result) return undefined;

  if (childSnap.result.data.kind === 'analysis') {
    const view = childSnap.result.data.view;
    const draft = childSnap.draft as AnalysisViewConfig;
    const analysis = childRuntime as AnalysisViewRuntime;
    const { config, withholdsAlias } = withheldInAnswer(analysis);
    const namedColumns = namedAnalysisColumns(view, config);
    const chart = view.chart;
    const totals = view.totals
      ? analysisRowShown(view.totals, namedColumns, withholdsAlias)
      : undefined;
    const overall = view.overall
      ? analysisRowShown(view.overall, namedColumns, withholdsAlias)
      : undefined;
    const answer = answerOnPanel(binding, panelId, analysis);
    const marks = analysisMarks(view, withholdsAlias, answer);

    // A drawn chart's figures name its categories and values whole: none
    // where it shows a withheld field. Its masked table rows still are.
    if (
      chart !== undefined &&
      chart.type !== 'cartesian' &&
      chartShowsSensitive(config, withholdsAlias)
    ) {
      return toToolJsonObject({
        kind: 'analysis',
        chartType: chart.type,
        withheld: WITHHELD,
        ...marks,
        ...(totals ? { totals } : {}),
        ...(overall ? { overall } : {}),
      });
    }

    if (chart && TOLD_BY_CHART.has(chart.type)) {
      return toToolJsonObject({
        kind: 'analysis',
        chartType: chart.type,
        ...insightsOfPanel(
          chartInsightsShown(chart, config, withholdsAlias, answer),
        ),
        ...marks,
      });
    }

    return toToolJsonObject({
      kind: 'analysis',
      layout: draft.layout,
      chartType: draft.chart.type,
      rowCount: view.rows.length,
      ...marks,
      ...(totals ? { totals } : {}),
      ...(overall ? { overall } : {}),
      topRows: view.rows
        .slice(0, MAX_PANEL_ANALYSIS_ROWS)
        .map(row => analysisRowShown(row, namedColumns, withholdsAlias)),
    });
  }

  const rec = childSnap.result.data;
  const view = rec.view;
  // Element fields too (`items.cost`): a row is masked at every depth.
  const withholdsPath = withheldOrUnnamed(childRuntime.definition);
  const paging = view.paging.mode === 'paged' ? view.paging : undefined;

  let summaries: Record<string, ToolJsonValue> | undefined;
  if (rec.summaries) {
    summaries = {};
    for (const cell of rec.summaries.cells) {
      const fieldName = cell.field;
      const sensitive = withholdsPath(fieldName);
      summaries[fieldName] = toToolJson({
        function: cell.function,
        value: sensitive ? REDACTED_VALUE : cell.value,
        scope: rec.summaries.over,
      });
    }
  }

  const sensitiveLane = isClosedKanban(childRuntime as RecordViewRuntime);
  const total = sensitiveLane ? null : (paging?.total ?? null);
  const folded = rec.issues.find(
    found => found.code === 'runtime.kanban.lanes-folded',
  );

  return toToolJsonObject({
    kind: 'record',
    total,
    // The engine leaves `exact` out of a total that is: it writes `false` alone.
    exact: total !== null && paging?.exact !== false,
    pageRowCount: sensitiveLane ? 0 : view.rows.length,
    ...(summaries ? { summaries } : {}),
    ...(sensitiveLane
      ? { lanes: [], lanesWithheld: LANES_WITHHELD }
      : view.lanes
        ? {
            laneCount: view.lanes.length,
            ...(folded ? { foldedLaneCount: folded.params?.count } : {}),
            lanes: view.lanes.slice(0, MAX_PANEL_LANES).map(lane => ({
              id: lane.id,
              label: lane.label || lane.id,
              count: lane.total,
            })),
          }
        : {}),
    sampleRows: (sensitiveLane ? [] : view.rows)
      .slice(0, MAX_PANEL_RECORD_ROWS)
      .map(row => redactObjectFields(row.data, withholdsPath)),
  });
}

function contentPreviewOf(panel: {
  readonly kind: string;
  readonly content?: unknown;
  readonly alt?: unknown;
  readonly src?: unknown;
  readonly items?: unknown;
}): string {
  if (panel.kind === 'heading' || panel.kind === 'markdown') {
    return typeof panel.content === 'string'
      ? truncateText(panel.content, 120)
      : '';
  }
  if (panel.kind === 'image') {
    if (typeof panel.alt === 'string') return panel.alt;
    return typeof panel.src === 'string' ? panel.src : '';
  }
  if (panel.kind === 'links') {
    const count = Array.isArray(panel.items) ? panel.items.length : 0;
    return `${count} links`;
  }
  return '';
}

function buildDashboardPanelDetail(
  binding: DashboardSurfaceBinding,
  snap: ReturnType<DashboardSurfaceBinding['runtime']['getSnapshot']>,
  panelId: string,
  rowLimit: number,
  inspectPanelRuntime: BuildDashboardInspectOptions['inspectPanelRuntime'],
): ToolJsonObject {
  const targetPanel = snap.panels.find(entry => entry.id === panelId);
  const availablePanelIds = snap.panels.map(entry => entry.id);
  if (!targetPanel) {
    return toolError(
      'not_found',
      `Panel "${panelId}" was not found on dashboard "${binding.targetId}".`,
      {
        ...(availablePanelIds.length > 0 ? { availablePanelIds } : {}),
        hint:
          availablePanelIds.length > 0
            ? `Choose panelId from availablePanelIds (${formatBoundedList(availablePanelIds)}) or omit panelId to inspect the whole dashboard.`
            : 'This dashboard currently has no panels; omit panelId to inspect dashboard metadata.',
      },
    );
  }
  if (targetPanel.waiting) {
    return toolError(
      'waiting_inactive_tab',
      `Panel "${panelId}" sits on an inactive tab and has not loaded yet. Switch to its tab with dashboard_control(action="show_tab") first.`,
      {
        panelId,
        tabId: targetPanel.tab,
        hint: `Call dashboard_control(action: "show_tab", tabId: "${targetPanel.tab}") first, then re-inspect panelId "${panelId}".`,
      },
    );
  }
  if (!targetPanel.runtime) {
    const dataPanelIds = snap.panels
      .filter(entry => entry.runtime !== null && entry.runtime !== undefined)
      .map(entry => entry.id);
    const detailIssues =
      targetPanel.panel.kind === 'view' && snap.resolving
        ? []
        : summarizeIssues(
            targetPanel.issues.length > 0
              ? targetPanel.issues
              : targetPanel.panel.kind === 'view'
                ? boardFindings(snap)
                : [],
          );
    return toolError(
      'unsupported',
      `Panel "${panelId}" does not have an active data runtime.`,
      {
        panelId,
        ...(detailIssues.length > 0 ? { issues: detailIssues } : {}),
        ...(dataPanelIds.length > 0
          ? { availableDataPanels: dataPanelIds }
          : {}),
        hint:
          dataPanelIds.length > 0
            ? `Static or unloaded panels cannot be drilled into; pick an active data panelId (${formatBoundedList(dataPanelIds)}) or read panel content from panels[].`
            : 'Static content panels have no data runtime; inspect their preview in panels[] instead.',
      },
    );
  }
  return inspectPanelRuntime(panelId, targetPanel.runtime, rowLimit);
}

/** Builds a polymorphic `DashboardInspectOutput` snapshot for a `DashboardRuntime`. */
export function buildDashboardInspect({
  base,
  binding,
  allowDraftEdit = true,
  include,
  panelId,
  rowLimit,
  resolver,
  inspectPanelRuntime,
}: BuildDashboardInspectOptions): DashboardInspectOutput {
  const runtime = binding.runtime;
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const activeTabId = snap.tab;
  const editable = binding.editable !== false && allowDraftEdit !== false;
  const allowedDraftActions = editable ? [...DASHBOARD_EDIT_ACTIONS] : [];

  const tabs = draft.tabs.map(tab => ({
    id: tab.id,
    title: tab.title,
    active: tab.id === activeTabId,
    panelCount: snap.panels.filter(panel => panel.tab === tab.id).length,
  }));

  const timeGrouping = draft.timeGrouping
    ? {
        units: [...draft.timeGrouping.units],
        currentUnit: snap.filters.unit ?? draft.timeGrouping.default ?? null,
        lockedByHost: runtime.holdsTimeGrouping?.() === true,
      }
    : null;

  const projected = projectDashboardView(runtime, binding.engine);
  const projectedByName = new Map(
    projected.filters.map(entry => [entry.name, entry]),
  );
  const runtimeFieldsByName = new Map(
    runtime.fields.map(field => [field.name, field]),
  );
  const filters = draft.fields.map(field => {
    const type = filterTypeOf(field.kind) ?? 'text';
    const fromPanel = snap.filters.from?.[field.name] ?? null;
    const runtimeField = runtimeFieldsByName.get(field.name) ?? field;
    const filterProj = projectedByName.get(field.name);
    const withheld = filterProj?.withheldReason ?? null;
    const hidden = filterProj?.hiddenReason ?? null;
    const options = withheld
      ? undefined
      : (field.options ?? runtime.wiredOptions(field.name) ?? undefined);
    const lookupModes = resolveDashboardFilterLookupModes(
      runtimeField,
      runtime,
      binding.engine,
    );
    return toToolJsonObject({
      name: field.name,
      label: field.label,
      type,
      value: filterProj?.value ?? null,
      ...(hidden === null ? {} : { withheld: hidden }),
      required: field.required === true,
      multiple: field.multiple === true,
      lockedByHost: runtime.holdsFilter?.(field.name) === true,
      crossFilteredFromPanelId: fromPanel,
      options: options?.map(option => ({
        value: option.value,
        label: option.label,
      })),
      searchable: field.remote !== undefined,
      ...(lookupModes.length > 0 ? { lookupModes } : {}),
    });
  });

  const fixedScopeSummary = [...projected.fixedScopeSummary];

  const includeData = include.has('data');
  const sharedFreshness = include.has('panels')
    ? uniformPanelFreshnessCode(snap)
    : null;
  const panels = include.has('panels')
    ? snap.panels.map(panelState => {
        const panel = panelState.panel;
        if (panel.kind !== 'view') {
          const panelIssues = summarizeIssues(panelState.issues);
          return toToolJsonObject({
            id: panel.id,
            kind: panel.kind,
            title: panel.title ?? panel.id,
            tabId: panelState.tab,
            layout: {
              x: panel.layout.x,
              y: panel.layout.y,
              w: panel.layout.w,
              h: panel.layout.h,
            },
            status: 'static',
            grouping: null,
            clickKind: 'follow_up',
            contentPreview: contentPreviewOf(panel),
            ...(panelIssues.length > 0 ? { issues: panelIssues } : {}),
          });
        }

        const childSnap = panelState.runtime?.getSnapshot();
        const status = panelState.waiting
          ? 'waiting_inactive_tab'
          : !panelState.runtime
            ? snap.resolving
              ? 'loading'
              : 'error'
            : panelState.issues.some(found => found.severity === 'error') ||
                childSnap?.query.status === 'error'
              ? 'error'
              : childSnap?.query.status === 'loading'
                ? 'loading'
                : 'ready';
        const panelIssues =
          !panelState.runtime && status === 'loading'
            ? []
            : summarizeIssues(
                sharedFreshness && status === 'ready'
                  ? panelState.issues.filter(
                      found => found.code !== sharedFreshness,
                    )
                  : panelState.issues,
              );
        const mode = 'owned' in panel && panel.owned ? 'owned' : 'saved';
        const definitionId =
          'owned' in panel && panel.owned
            ? panel.owned.definitionId
            : panelState.runtime?.definition.id;
        const instanceId = 'instanceId' in panel ? panel.instanceId : undefined;
        const viewKind =
          panelState.runtime?.kind ??
          ('owned' in panel && panel.owned
            ? panel.owned.config.kind
            : undefined);
        const dataSummary =
          includeData &&
          status === 'ready' &&
          panelState.runtime !== null &&
          panelState.runtime !== undefined
            ? summarizeLoadedPanel(binding, panel.id, panelState.runtime)
            : undefined;
        return toToolJsonObject({
          id: panel.id,
          kind: 'view',
          title:
            panel.title !== undefined
              ? safePanelTitle(panel.title, panelState.runtime, {
                  panel,
                  board: binding.runtime,
                  engine: binding.engine,
                })
              : panelState.runtime
                ? safeViewTitle(panelState.runtime, binding.engine)
                : panel.id,
          tabId: panelState.tab,
          layout: {
            x: panel.layout.x,
            y: panel.layout.y,
            w: panel.layout.w,
            h: panel.layout.h,
          },
          source: {
            mode,
            definitionId,
            instanceId,
            viewKind,
          },
          status,
          grouping:
            panelState.grouping === 'taken'
              ? 'taken'
              : panelState.grouping === 'kept'
                ? 'kept'
                : null,
          clickKind: panelState.click?.kind ?? 'follow_up',
          bindings: panel.bindings.map(bindingEntry => ({
            dashboardField: bindingEntry.dashboardField,
            panelField: bindingEntry.panelField,
          })),
          ...(panelIssues.length > 0 ? { issues: panelIssues } : {}),
          ...(dataSummary ? { dataSummary } : {}),
        });
      })
    : undefined;

  const boardIssues = summarizeIssues(boardFindings(snap));
  const issues =
    sharedFreshness &&
    !boardIssues.some(found => found.code === sharedFreshness)
      ? [
          ...boardIssues,
          { severity: 'warning', code: sharedFreshness, path: '' },
        ]
      : boardIssues;

  const panelDetail = panelId
    ? buildDashboardPanelDetail(
        binding,
        snap,
        panelId,
        rowLimit,
        inspectPanelRuntime,
      )
    : undefined;

  const output: DashboardInspectOutput = {
    ...base,
    kind: 'dashboard',
    editable,
    allowedDraftActions,
    building: snap.building,
    width: boardWidth(draft),
    history: {
      canUndo: snap.history.undo !== null,
      canRedo: snap.history.redo !== null,
    },
    tabs,
    activeTabId,
    timeGrouping,
    filters,
    fixedScopeSummary,
    ...(issues.length > 0 ? { issues } : {}),
    ...(panels ? { panels } : {}),
    ...(panelDetail ? { panelDetail } : {}),
  };

  return resolveJsonText(
    output as unknown as ToolJsonObject,
    resolver,
  ) as unknown as DashboardInspectOutput;
}
