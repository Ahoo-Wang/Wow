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

import { toolTitleOf, type ToolTitleOptions } from '../core/approval.js';
import type { WowTool } from '../core/contract.js';
import type {
  AggregationDateUnitName,
  FilterValue,
  RecordData,
} from '@ahoo-wang/wow-view-engine';
import { filterTypeOf, type TextWords } from '@ahoo-wang/wow-view-engine/spi';
import { VIEW_TOOL_TITLES } from './titles.js';
import type { DashboardSurfaceBinding, ViewToolRegistry } from './types.js';
import { maskedPressRefusal, withheldClickRefusal } from './withheldPress.js';
import { IN_APP_ONLY, type ContentUrlRule } from './contentUrls.js';
import { handleDraftEdit } from './controlDashboardDraft.js';
import { dateValueRefusal } from './filterMembers.js';
import { isDateField } from './normalizeDateValue.js';
import { discardRefusal, hasDraftEdits, leaveRefusal } from './unsavedWork.js';
import {
  buildDashboardControlSchema,
  DASHBOARD_EDIT_ACTIONS,
  DASHBOARD_READ_ACTIONS,
} from './controlDashboardSchema.js';
import {
  buildTextResolver,
  formatBoundedList,
  isRecordObject,
  resolveJsonText,
  summarizeIssues,
  toolError,
  toToolJsonObject,
} from './text.js';
import {
  hidesFilter,
  lostWireRefusal,
  maskBoardFilterValues,
  maskCrossFilterOutcome,
  openedPanelRefusal,
  withheldOnBoard,
} from './withheldBoard.js';
import { panelOpenedByTool } from './withheldTitles.js';
import { hiddenDefaultRefusal, holdsShownMask } from './withheldToken.js';
import { resolveSurfaceOrError } from './wait.js';

export { DASHBOARD_EDIT_ACTIONS };

const EDIT_ACTIONS: ReadonlySet<string> = new Set(DASHBOARD_EDIT_ACTIONS);

export interface ControlDashboardDeps extends ToolTitleOptions {
  readonly registry: ViewToolRegistry;
  readonly allowDraftEdit: boolean;
  readonly allowSaveAsPersonal?: boolean;
  readonly textWords?: TextWords;
  /** Where a URL the model writes into a panel may lead; in-app only when absent. */
  readonly contentUrls?: ContentUrlRule;
}

function draftEditForbiddenError(
  deps: ControlDashboardDeps,
  binding: DashboardSurfaceBinding,
  action: string,
): ReturnType<typeof toToolJsonObject> {
  const message = `Draft editing action "${action}" is not allowed on this dashboard.`;
  if (!deps.allowDraftEdit) {
    return toolError('forbidden', message, {
      reason: 'draft_edit_disabled',
      hint: 'Dashboard draft editing is disabled by host configuration. Do not retry draft editing actions with dashboard_control; use read-only actions (show_tab, set_filter, clear_filters, set_time_grouping, refresh) instead.',
    });
  }
  if (binding.surfaceRole === 'embed') {
    return toolError('forbidden', message, {
      reason: 'locked_by_host',
      hint: 'This embedded dashboard is read-only and locked by the host. Do not retry draft editing actions here; use read-only actions (show_tab, set_filter, set_time_grouping, refresh) or open the dashboard in a workbench.',
    });
  }
  const scope = binding.runtime.getSnapshot().scope;
  const canCreatePersonal = binding.engine.permissions(
    binding.runtime.definition.id,
  ).createPersonal;
  const scopeLabel =
    scope === 'system'
      ? 'a read-only system dashboard'
      : scope === 'shared'
        ? 'a read-only shared dashboard'
        : 'read-only';
  if (deps.allowSaveAsPersonal === true && canCreatePersonal) {
    return toolError('forbidden', message, {
      reason: 'read_only_dashboard',
      scope,
      suggestedAction: 'save_as',
      hint: `This dashboard is ${scopeLabel}. Call view_manage(action: "save_as", title: "<name>", audience: "personal") first to save an editable personal copy, then retry dashboard_control.`,
    });
  }
  const hint = !canCreatePersonal
    ? `This dashboard is ${scopeLabel} and the current user lacks permission to create a personal copy. Do not retry draft editing actions; ask the user to switch to an editable dashboard.`
    : `This dashboard is ${scopeLabel} and view_manage(action: "save_as") is disabled by host policy. Do not retry draft editing actions; ask the user to save a personal copy in the UI or switch to an editable dashboard.`;
  return toolError('forbidden', message, {
    reason: 'read_only_dashboard',
    scope,
    hint,
  });
}

function panelIdError(
  runtime: DashboardSurfaceBinding['runtime'],
  code: string,
  message: string,
  withPanelsHint: (list: string) => string,
  emptyHint: string,
): ReturnType<typeof toToolJsonObject> {
  const panelIds = runtime.getSnapshot().draft.panels.map(panel => panel.id);
  const hasPanels = panelIds.length > 0;
  return toolError(code, message, {
    ...(hasPanels ? { availablePanelIds: panelIds } : {}),
    hint: hasPanels ? withPanelsHint(formatBoundedList(panelIds)) : emptyHint,
  });
}

function handleSetFilter(
  { runtime, engine }: DashboardSurfaceBinding,
  args: Readonly<Record<string, unknown>>,
): ReturnType<typeof toToolJsonObject> {
  const name = typeof args.filterName === 'string' ? args.filterName : '';
  const filterNames = runtime
    .getSnapshot()
    .draft.fields.map(field => field.name);
  if (!name) {
    const hasFilters = filterNames.length > 0;
    return toolError(
      'invalid_arguments',
      'action="set_filter" requires filterName.',
      {
        ...(hasFilters ? { availableFilters: filterNames } : {}),
        hint: hasFilters
          ? `Pass filterName set to one of: ${formatBoundedList(filterNames)}.`
          : 'This dashboard declares no filters; inspect view_inspect().filters before calling set_filter.',
      },
    );
  }
  const value = (
    args.filterValue === undefined ? null : args.filterValue
  ) as FilterValue | null;
  if (holdsShownMask(value) && hidesFilter(name, runtime, engine)) {
    return toolError(
      'invalid_arguments',
      `Dashboard filter "${name}" was given the mask its value is shown as, not a value.`,
      {
        hint: 'Leave the filter as it is, pass the value the user gives, or filterValue: null to clear it.',
      },
    );
  }
  const field = runtime
    .getSnapshot()
    .draft.fields.find(entry => entry.name === name);
  const unheld =
    field &&
    isDateField(field) &&
    dateValueRefusal(value, `in the value of dashboard filter "${name}"`);
  if (unheld) return toolError('invalid_arguments', unheld);
  const issues = runtime.setFilterValue(name, value);
  if (issues.length > 0) {
    const held = issues.some(found => found.code === 'dashboard.filter.held');
    const declared = filterNames.includes(name);
    const hasFilters = filterNames.length > 0;
    const hint = held
      ? `Filter "${name}" is locked by the host (lockedByHost: true). Do not retry set_filter for "${name}"; inspect view_inspect().filters for unlocked filters.`
      : !declared && hasFilters
        ? `Filter "${name}" is not declared on this dashboard. Retry set_filter with filterName set to one of: ${formatBoundedList(filterNames)}.`
        : !declared
          ? 'This dashboard declares no filters; inspect view_inspect().filters before calling set_filter.'
          : `Check the expected filter type and options for "${name}" via view_inspect().filters, or pass filterValue: null to clear it.`;
    return toolError(
      held ? 'forbidden' : 'validation_failed',
      held
        ? `Dashboard filter "${name}" is locked by the host and cannot be modified.`
        : `Dashboard filter "${name}" rejected the value.`,
      {
        ...(held ? { reason: 'locked_by_host' } : {}),
        ...(!held && !declared && hasFilters
          ? { availableFilters: filterNames }
          : {}),
        issues: summarizeIssues(issues),
        hint,
      },
    );
  }
  return toToolJsonObject({
    ok: true,
    action: 'set_filter',
    filterName: name,
    value: maskBoardFilterValues(runtime, engine)[name] ?? null,
    ...(value !== null && hidesFilter(name, runtime, engine)
      ? {
          note: `Dashboard filter "${name}" is set as given; its value is not shown back.`,
        }
      : {}),
  });
}

function handleSetTimeGrouping(
  runtime: DashboardSurfaceBinding['runtime'],
  args: Readonly<Record<string, unknown>>,
): ReturnType<typeof toToolJsonObject> {
  const grouping = runtime.getSnapshot().applied.timeGrouping;
  if (
    args.timeUnit !== null &&
    (typeof args.timeUnit !== 'string' || args.timeUnit.trim() === '')
  ) {
    return toolError(
      'invalid_arguments',
      'action="set_time_grouping" requires timeUnit (a valid unit or null to reset to default).',
      {
        ...(grouping ? { allowedUnits: [...grouping.units] } : {}),
        hint: grouping
          ? `Pass timeUnit set to one of (${grouping.units.join(', ')}) or null to reset to default.`
          : 'Pass timeUnit set to a supported date unit or null to reset to default.',
      },
    );
  }
  if (!grouping) {
    return toolError(
      'unsupported',
      'This dashboard does not declare time grouping.',
      {
        hint: 'Check view_inspect().timeGrouping before calling set_time_grouping; this dashboard has no time grouping configured.',
      },
    );
  }
  if (runtime.holdsTimeGrouping?.() === true) {
    return toolError(
      'forbidden',
      'Dashboard time grouping is locked by the host and cannot be modified.',
      {
        reason: 'locked_by_host',
        hint: 'Time grouping is locked by the host (lockedByHost: true). Do not retry set_time_grouping on this dashboard.',
      },
    );
  }
  if (args.timeUnit === null) {
    runtime.setGroupingUnit(grouping.default);
    return toToolJsonObject({
      ok: true,
      action: 'set_time_grouping',
      currentUnit: runtime.getSnapshot().filters.unit ?? null,
    });
  }
  if (!(grouping.units as readonly string[]).includes(args.timeUnit)) {
    return toolError(
      'validation_failed',
      `Time grouping unit "${args.timeUnit}" is not supported by this dashboard. Allowed units: ${grouping.units.join(', ')}.`,
      {
        allowedUnits: [...grouping.units],
        hint: `Retry set_time_grouping with timeUnit set to one of (${grouping.units.join(', ')}) or null to reset to default.`,
      },
    );
  }
  runtime.setGroupingUnit(args.timeUnit as AggregationDateUnitName);
  return toToolJsonObject({
    ok: true,
    action: 'set_time_grouping',
    currentUnit: runtime.getSnapshot().filters.unit ?? null,
  });
}

async function handleReadAction(
  deps: ControlDashboardDeps,
  binding: DashboardSurfaceBinding,
  action: string,
  args: Readonly<Record<string, unknown>>,
): Promise<ReturnType<typeof toToolJsonObject>> {
  const runtime = binding.runtime;
  if (action === 'show_tab') {
    if (args.tabId === undefined || args.tabId === null) {
      runtime.showTab(null);
    } else if (typeof args.tabId !== 'string' || args.tabId.trim() === '') {
      return toolError(
        'invalid_arguments',
        'action="show_tab" requires tabId to be a non-empty string or null.',
      );
    } else {
      const tabs = runtime.getSnapshot().draft.tabs;
      if (!tabs.some(tab => tab.id === args.tabId)) {
        const tabIds = tabs.map(tab => tab.id);
        return toolError(
          'not_found',
          `Tab "${args.tabId}" was not found on dashboard "${binding.targetId}".`,
          {
            ...(tabIds.length > 0 ? { availableTabIds: tabIds } : {}),
            hint:
              tabIds.length > 0
                ? `Pass tabId set to one of: ${formatBoundedList(tabIds)}, or null to show the default tab.`
                : 'This dashboard has no tabs; pass tabId: null or omit it.',
          },
        );
      }
      runtime.showTab(args.tabId);
    }
    return toToolJsonObject({
      ok: true,
      action,
      activeTabId: runtime.getSnapshot().tab,
    });
  }
  if (action === 'set_filter') return handleSetFilter(binding, args);
  if (action === 'clear_filters') {
    runtime.clearFilters();
    return toToolJsonObject({
      ok: true,
      action,
      filters: maskBoardFilterValues(runtime, binding.engine),
    });
  }
  if (action === 'set_time_grouping') {
    return handleSetTimeGrouping(runtime, args);
  }
  if (action === 'cross_filter') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    const row = isRecordObject(args.row) ? (args.row as RecordData) : null;
    if (!panelId || !row) {
      return toolError(
        'invalid_arguments',
        'action="cross_filter" requires panelId and row.',
        {
          hint: 'Pass panelId (from view_inspect(include: ["panels"])) and row (a data row object from that panel).',
        },
      );
    }
    const click = runtime
      .getSnapshot()
      .panels.find(entry => entry.id === panelId)?.click;
    const masked = maskedPressRefusal(
      binding,
      panelId,
      click?.kind === 'filter' ? click.filter : undefined,
    );
    if (masked) return masked;
    return toToolJsonObject({
      ok: true,
      action,
      panelId,
      outcome: maskCrossFilterOutcome(
        runtime.crossFilter(panelId, row),
        withheldOnBoard(runtime, binding.engine),
      ),
    });
  }
  if (action === 'brush_span') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    const filterName =
      typeof args.filterName === 'string' ? args.filterName : '';
    const row = isRecordObject(args.row) ? (args.row as RecordData) : null;
    const throughRow = isRecordObject(args.throughRow)
      ? (args.throughRow as RecordData)
      : null;
    if (!panelId || !filterName || !row || !throughRow) {
      return toolError(
        'invalid_arguments',
        'action="brush_span" requires panelId, filterName, row, and throughRow.',
        {
          hint: 'Pass panelId, filterName (from view_inspect().filters), and both start row and end throughRow objects from the panel.',
        },
      );
    }
    const masked = maskedPressRefusal(binding, panelId, filterName);
    if (masked) return masked;
    return toToolJsonObject({
      ok: true,
      action,
      panelId,
      filterName,
      outcome: maskCrossFilterOutcome(
        runtime.pressSpan(panelId, filterName, row, throughRow),
        withheldOnBoard(runtime, binding.engine),
      ),
    });
  }
  if (action === 'refresh') {
    runtime.refresh();
    return toToolJsonObject({ ok: true, action });
  }
  if (action === 'refresh_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    if (!panelId) {
      return panelIdError(
        runtime,
        'invalid_arguments',
        'action="refresh_panel" requires panelId.',
        list =>
          `Pass panelId set to one of: ${list}, or use action="refresh" to refresh all panels.`,
        'Call view_inspect(include: ["panels"]) to list panel IDs, or use action="refresh" to refresh the dashboard.',
      );
    }
    if (
      !runtime.getSnapshot().draft.panels.some(panel => panel.id === panelId)
    ) {
      return panelIdError(
        runtime,
        'not_found',
        `Panel "${panelId}" was not found on dashboard "${binding.targetId}".`,
        list =>
          `Pass panelId set to one of: ${list}, or use action="refresh" to refresh all panels.`,
        'Call view_inspect(include: ["panels"]) to list panel IDs, or use action="refresh" to refresh the dashboard.',
      );
    }
    runtime.refreshPanel(panelId);
    return toToolJsonObject({ ok: true, action, panelId });
  }
  if (action === 'open_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    if (!panelId) {
      return panelIdError(
        runtime,
        'invalid_arguments',
        'action="open_panel" requires panelId.',
        list => `Pass panelId set to one of: ${list}.`,
        'Call view_inspect(include: ["panels"]) to list panel IDs before calling open_panel.',
      );
    }
    if (!binding.openPanelInWorkbench) {
      return toolError(
        'unsupported',
        'This dashboard surface does not expose openPanelInWorkbench.',
        {
          hint: 'Opening panels in a workbench is not supported on this surface; call view_inspect(panelId: "...") to inspect the panel inline instead.',
        },
      );
    }
    // Only a panel that can be opened leaves the board.
    const known = runtime
      .getSnapshot()
      .draft.panels.some(panel => panel.id === panelId);
    const left = known
      ? leaveRefusal(deps.registry, 'Opening the panel in a workbench')
      : undefined;
    if (left) return left;
    const shown = openedPanelRefusal(binding, panelId);
    if (shown) return shown;
    // Before the host opens it: the view can be read as soon as it is there.
    panelOpenedByTool(runtime, binding.engine, panelId);
    if (await binding.openPanelInWorkbench(panelId)) {
      return toToolJsonObject({ ok: true, action, panelId });
    }
    return panelIdError(
      runtime,
      'not_found',
      `Could not open panel "${panelId}" in workbench.`,
      list =>
        `Verify panelId is an openable view panel from view_inspect(include: ["panels"]) (available: ${list}).`,
      'Call view_inspect(include: ["panels"]) to verify panelId exists and is a view panel.',
    );
  }
  const allowedActions = deps.allowDraftEdit
    ? [...DASHBOARD_READ_ACTIONS, ...DASHBOARD_EDIT_ACTIONS]
    : [...DASHBOARD_READ_ACTIONS];
  return toolError(
    'invalid_arguments',
    `Unsupported dashboard_control action "${action}".`,
    {
      allowedActions,
      hint: `Use one of the supported dashboard_control actions: ${allowedActions.join(', ')}.`,
    },
  );
}

/** Creates the `dashboard_control` tool covering reading mode and optional zero-persistence draft authoring. */
export function createDashboardControlTool(
  deps: ControlDashboardDeps,
): WowTool {
  return {
    name: 'dashboard_control',
    title: toolTitleOf(VIEW_TOOL_TITLES, 'dashboard_control', deps),
    description: deps.allowDraftEdit
      ? 'Control dashboard tabs, global filters (respecting fixed/held locks), time grouping, cross-filtering, refreshes, and in-memory draft layout/panel authoring without persisting to storage.'
      : 'Read-only dashboard control for tabs, global filters (respecting fixed/held locks), time grouping, cross-filtering, refreshes, and opening panels in workbench.',
    domain: 'view',
    safety: deps.allowDraftEdit ? 'draft' : 'read',
    risk: 'safe',
    parameters: buildDashboardControlSchema(deps.allowDraftEdit),
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Dashboard control was aborted.', {
          hint: 'The operation was cancelled; only retry if the user asks again.',
        });
      }
      const action = typeof args.action === 'string' ? args.action : '';
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const resolved = resolveSurfaceOrError(deps.registry, targetId, [
        'dashboard',
      ]);
      if (!resolved.ok) return resolved.error;
      const binding = resolved.entry.binding as DashboardSurfaceBinding;

      if (EDIT_ACTIONS.has(action)) {
        if (!deps.allowDraftEdit || binding.editable === false) {
          return draftEditForbiddenError(deps, binding, action);
        }
        // A revert takes back every unsaved change, the user's included.
        if (action === 'revert' && hasDraftEdits(resolved.entry)) {
          return discardRefusal('Reverting the dashboard', binding.targetId);
        }
        const lost =
          lostWireRefusal(binding, action, args) ??
          withheldClickRefusal(binding, action, args) ??
          hiddenDefaultRefusal(
            args,
            name => hidesFilter(name, binding.runtime, binding.engine),
            name =>
              filterTypeOf(
                binding.runtime
                  .getSnapshot()
                  .draft.fields?.find(field => field?.name === name)?.kind,
              ) ?? undefined,
          );
        if (lost) return lost;
        const resolver = buildTextResolver(
          binding.textWords ?? deps.textWords,
          deps.registry.getHostContext().textWords,
          binding.engine,
        );
        return resolveJsonText(
          handleDraftEdit(
            binding,
            action,
            args,
            deps.contentUrls ?? IN_APP_ONLY,
          ),
          resolver,
        );
      }

      return handleReadAction(deps, binding, action, args);
    },
  };
}
