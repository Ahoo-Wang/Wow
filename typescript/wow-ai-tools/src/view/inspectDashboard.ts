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
  analysisScope,
  boardWidth,
  filterTypeOf,
  stageValue,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisViewConfig,
  DataViewConfig,
  PieData,
  TextResolver,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { DASHBOARD_EDIT_ACTIONS } from './controlDashboard.js';
import type {
  DashboardInspectOutput,
  ViewInspectBase,
} from './inspectTypes.js';
import { resolveDashboardFilterLookupModes } from './lookupModes.js';
import { projectDashboardView } from './projectedView.js';
import {
  maskMetricLabel,
  withheldAnalysisAliases,
  withheldPaths,
} from './withheldConditions.js';
import { safePanelTitle, safeViewTitle } from './withheldTitles.js';
import { isSensitiveKanban, LANES_WITHHELD } from './inspectRecord.js';
import { chartShowsSensitive, WITHHELD } from './insights.js';
import { REDACTED_VALUE, redactObjectFields } from './redact.js';
import {
  formatBoundedList,
  resolveJsonText,
  toolError,
  toToolJson,
  toToolJsonObject,
  truncateText,
} from './text.js';
import type { DashboardSurfaceBinding } from './types.js';

const MAX_PANEL_ANALYSIS_ROWS = 5;
const MAX_PANEL_RECORD_ROWS = 3;
const MAX_PANEL_SLICES = 5;
const MAX_PANEL_LANES = 6;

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

function summarizeLoadedPanel(
  childRuntime: ViewRuntime<DataViewConfig>,
): ToolJsonObject | undefined {
  const childSnap = childRuntime.getSnapshot();
  if (!childSnap.result) return undefined;

  if (childSnap.result.data.kind === 'analysis') {
    const view = childSnap.result.data.view;
    const draft = childSnap.draft as AnalysisViewConfig;
    const applied = childSnap.applied as AnalysisViewConfig;
    const appliedScope = childRuntime.definition.analysis
      ? analysisScope(
          childRuntime.definition,
          childRuntime.definition.analysis,
          applied,
        )
      : null;
    // The rows are the applied question's: masked by its aliases.
    const withholdsAlias = withheldAnalysisAliases(
      childRuntime.definition,
      applied,
      appliedScope?.reachable,
    );
    const chart = view.chart;
    const totals = view.totals
      ? redactObjectFields(view.totals, withholdsAlias)
      : undefined;
    const overall = view.overall
      ? redactObjectFields(view.overall, withholdsAlias)
      : undefined;

    // A drawn chart's figures name its categories and values whole: none
    // where it shows a withheld field. Its masked table rows still are.
    if (
      chart !== undefined &&
      chart.type !== 'cartesian' &&
      chartShowsSensitive(applied, withholdsAlias)
    ) {
      return toToolJsonObject({
        kind: 'analysis',
        chartType: chart.type,
        withheld: WITHHELD,
        ...(totals ? { totals } : {}),
        ...(overall ? { overall } : {}),
      });
    }

    if (chart?.type === 'metric') {
      const firstMetric = draft.metrics[0];
      const sensitive =
        firstMetric !== undefined && withholdsAlias(firstMetric.alias);
      return toToolJsonObject({
        kind: 'analysis',
        chartType: 'metric',
        headline: sensitive ? REDACTED_VALUE : toToolJson(chart.value),
        ...(chart.target !== undefined
          ? { target: toToolJson(chart.target) }
          : {}),
        ...(chart.compare !== undefined
          ? { compare: toToolJson(chart.compare) }
          : {}),
      });
    }

    if (chart?.type === 'gauge') {
      return toToolJsonObject({
        kind: 'analysis',
        chartType: 'gauge',
        value: chart.value,
        target: chart.target ?? null,
        reached: chart.reached ?? null,
      });
    }

    if (chart?.type === 'funnel') {
      return toToolJsonObject({
        kind: 'analysis',
        chartType: 'funnel',
        stages: chart.stages.slice(0, MAX_PANEL_SLICES).map(stage => ({
          label: maskMetricLabel(stage.label),
          value: stageValue(stage),
          conversion: stage.conversion ?? null,
        })),
      });
    }

    if (chart?.type === 'pie') return pieSummary(chart);

    return toToolJsonObject({
      kind: 'analysis',
      layout: draft.layout,
      chartType: draft.chart.type,
      rowCount: view.rows.length,
      truncated: view.truncated,
      ...(totals ? { totals } : {}),
      ...(overall ? { overall } : {}),
      topRows: view.rows
        .slice(0, MAX_PANEL_ANALYSIS_ROWS)
        .map(row => redactObjectFields(row, withholdsAlias)),
    });
  }

  const rec = childSnap.result.data;
  const view = rec.view;
  // Element fields too (`items.cost`): a row is masked at every depth.
  const withholdsPath = withheldPaths(childRuntime.definition);
  const total =
    view.paging.mode === 'paged' ? (view.paging.total ?? null) : null;

  let summaries: Record<string, ToolJsonValue> | undefined;
  if (rec.summaries) {
    summaries = {};
    for (const cell of rec.summaries.cells) {
      const fieldName = cell.field;
      const sensitive = withholdsPath(fieldName);
      summaries[fieldName] = toToolJson({
        function: cell.function,
        value: sensitive ? REDACTED_VALUE : cell.value,
      });
    }
  }

  const sensitiveLane = isSensitiveKanban(childSnap.applied, withholdsPath);
  const lanes = sensitiveLane
    ? []
    : view.lanes
      ? view.lanes.slice(0, MAX_PANEL_LANES).map(lane => ({
          id: lane.id,
          label: lane.label || lane.id,
          count: lane.total,
        }))
      : undefined;

  return toToolJsonObject({
    kind: 'record',
    total: sensitiveLane ? null : total,
    pageRowCount: sensitiveLane ? 0 : view.rows.length,
    ...(summaries ? { summaries } : {}),
    ...(lanes ? { lanes } : {}),
    ...(sensitiveLane ? { lanesWithheld: LANES_WITHHELD } : {}),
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
    return toolError(
      'unsupported',
      `Panel "${panelId}" does not have an active data runtime.`,
      {
        panelId,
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
  const panels = include.has('panels')
    ? snap.panels.map(panelState => {
        const panel = panelState.panel;
        if (panel.kind !== 'view') {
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
          });
        }

        const childSnap = panelState.runtime?.getSnapshot();
        const status = panelState.waiting
          ? 'waiting_inactive_tab'
          : panelState.issues.some(found => found.severity === 'error') ||
              childSnap?.query.status === 'error'
            ? 'error'
            : childSnap?.query.status === 'loading'
              ? 'loading'
              : 'ready';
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
            ? summarizeLoadedPanel(panelState.runtime)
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
          ...(dataSummary ? { dataSummary } : {}),
        });
      })
    : undefined;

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
    ...(panels ? { panels } : {}),
    ...(panelDetail ? { panelDetail } : {}),
  };

  return resolveJsonText(
    output as unknown as ToolJsonObject,
    resolver,
  ) as unknown as DashboardInspectOutput;
}

/**
 * A dashboard panel's pie: its slices above zero, their total, and how many
 * groups it left out — with no number (`omitted`), or with one not above
 * zero (`notAboveZero`, #9933) — so the summary never drops a group without
 * saying so.
 */
export function pieSummary(chart: PieData): ToolJsonObject {
  const total = chart.slices.reduce((sum, slice) => sum + slice.value, 0);
  return toToolJsonObject({
    kind: 'analysis',
    chartType: 'pie',
    sliceCount: chart.slices.length,
    total,
    omitted: chart.omitted ?? 0,
    notAboveZero: chart.notAboveZero ?? 0,
    topSlices: chart.slices.slice(0, MAX_PANEL_SLICES).map(slice => ({
      category: toToolJson(slice.category),
      value: slice.value,
    })),
  });
}
