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

import type {
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import { scopeHandedOn, type TextWords } from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisViewRuntime,
  ViewNavigation,
} from '@ahoo-wang/wow-view-engine';
import type {
  ExportCsvHandler,
  SurfaceRegistrationEntry,
  ViewToolRegistry,
} from './types.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from '../core/budget.js';
import { inAppPathProblem } from './contentUrls.js';
import { boardHolds } from './boardScope.js';
import { handleOpenAdHoc } from './exploreAdHoc.js';
import { handleAnalysisDrillAction } from './exploreDrill.js';
import { EXPORT_CSV_SHRINK_STEPS, handleExportCsv } from './exploreExport.js';
import { RESOLVED_LABELS_SHRINK_STEPS } from './resolveLabels.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  formatBoundedList,
  isRecordObject,
  resolveJsonText,
  toolError,
  toToolJsonObject,
} from './text.js';
import type { ToolLocale } from './titles.js';
import { isClosedKanbanEntry } from './inspectRecord.js';
import { misplacedFilterRefusal } from './misplacedFilter.js';
import { openedPanelRefusal } from './withheldBoard.js';
import { switchedTitle } from './withheldTitles.js';
import { leaveRefusal, UNSAVED_WORK_HINT } from './unsavedWork.js';
import {
  surfaceListingGaps,
  viewListingFields,
  viewListingWarnings,
} from './viewListing.js';
import { resolveSurfaceOrError } from './wait.js';

const VIEW_EXPLORE_ACTIONS = [
  'drill_records',
  'focus_group',
  'split_by',
  'cross_dataset_drill',
  'open_ad_hoc',
  'open_view',
  'navigate',
  'back',
  'to_dashboard',
  'export_csv',
] as const;

const VIEW_EXPLORE_ACTION_SET = new Set<string>(VIEW_EXPLORE_ACTIONS);

const VIEW_EXPLORE_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: [...VIEW_EXPLORE_ACTIONS],
      description:
        'Explore action: drill_records/focus_group (requires row), split_by (requires row + splitField), cross_dataset_drill (requires row + targetDefinitionId), open_ad_hoc (requires adHoc { kind, config }), open_view/navigate (requires navigation), back, to_dashboard, or export_csv (a preview of the CSV only: it never hands a file to the user; view_export does, after asking).',
    },
    targetId: { type: 'string' },
    panelId: {
      type: 'string',
      description:
        'Optional dashboard panel ID for action="export_csv". To drill from a dashboard, open the panel first with dashboard_control (action: "open_panel").',
    },
    row: {
      type: 'object',
      description: 'Analysis result bucket row keyed by group alias.',
    },
    throughRow: {
      type: 'object',
      description: 'Optional end bucket row for time-span drill.',
    },
    splitField: {
      type: 'string',
      description: 'Target dimension field name when action=split_by.',
    },
    targetDefinitionId: {
      type: 'string',
      description:
        'Target dataset/view definition ID for cross_dataset_drill or open_ad_hoc.',
    },
    adHoc: {
      type: 'object',
      additionalProperties: false,
      required: ['kind', 'config'],
      properties: {
        title: { type: 'string', maxLength: 120 },
        kind: { type: 'string', enum: ['record', 'analysis'] },
        config: {
          type: 'object',
          description:
            'Partial or complete RecordViewConfig / AnalysisViewConfig (including wow_aggregate visualSuggestion.suggestedAnalysisConfig). Omitted defaults (filter, filterMode: "simple", refresh: { interval: null }, table, sort, limit, chart slots) are filled automatically. filter accepts either a FilterTree ({ op: "and" | "or", children: [{ field, operator, value }] }) or a Wow DSL FilterExpression, and is refused where the view cannot hold it as written: leave timeZone, stringComparison, and the fields and mode of a search out to take the view\'s own. On date/datetime fields, values accept DateTimeFilterValue ({ type: "absolute", from, to? } | { type: "relative", amount, unit, direction? } | { type: "preset", preset }) as well as ISO-8601 strings, epoch ms, or [from, to] tuples.',
        },
        showInWorkbench: {
          type: 'boolean',
          description:
            'When true (default), displays in the active workbench if targetDefinitionId matches or navigates cross-definition when supported; set false to compute headlessly without altering the active workbench.',
        },
        resolveLabels: {
          type: 'boolean',
          description:
            'Optional (analysis only): when true, resolves group ID keys via static options or remote OptionSource into resolvedLabels in one step without extra field_lookup_values calls (default false).',
        },
      },
    },
    resolveLabels: {
      type: 'boolean',
      description:
        'Optional for action="open_ad_hoc" (analysis): when true, resolves group ID keys via static options or remote OptionSource into resolvedLabels in one step (default false).',
    },
    navigation: {
      type: 'object',
      additionalProperties: false,
      properties: {
        definitionId: { type: 'string' },
        instanceId: { type: 'string' },
        dashboardId: { type: 'string' },
        tabId: { type: 'string' },
        path: {
          type: 'string',
          description:
            'A path inside this application, starting with a single "/"; never a URL with a scheme or a host.',
        },
      },
    },
    export: {
      type: 'object',
      description:
        'Options for action="export_csv", a preview: it never hands a file to the user (downloaded is always false); view_export does, after asking.',
      additionalProperties: false,
      properties: {
        scope: { type: 'string', enum: ['all', 'selected'] },
        filename: { type: 'string', maxLength: 120 },
        previewLines: { type: 'integer', minimum: 0, maximum: 20 },
      },
    },
  },
};

export interface ExploreViewDeps {
  readonly registry: ViewToolRegistry;
  readonly textWords?: TextWords;
  readonly maxOutputBytes?: number;
  readonly onExportCsv?: ExportCsvHandler;
  /** The language a previewed file reads in; English when left out. */
  readonly locale?: ToolLocale;
}

function resolveAnalysisRuntime(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
): AnalysisViewRuntime | null {
  if (entry.binding.kind === 'analysis') return entry.binding.runtime;
  if (entry.binding.kind === 'dashboard' && panelId) {
    const child = entry.binding.runtime.panelRuntime(panelId);
    return child?.kind === 'analysis' ? (child as AnalysisViewRuntime) : null;
  }
  return null;
}

async function handleNavigationAction(
  deps: ExploreViewDeps,
  action: string,
  targetId: string | undefined,
  args: ToolJsonObject,
): Promise<ToolJsonObject> {
  const nav = isRecordObject(args.navigation) ? args.navigation : null;
  if (
    !nav ||
    (typeof nav.path !== 'string' &&
      typeof nav.instanceId !== 'string' &&
      typeof nav.dashboardId !== 'string')
  ) {
    return toolError(
      'invalid_arguments',
      `action="${action}" requires navigation options.`,
      {
        hint: 'Pass navigation with { path }, { definitionId, instanceId }, { definitionId, dashboardId }, or { instanceId }.',
      },
    );
  }
  const hostCtx = deps.registry.getHostContext();
  const resolvedSurface = deps.registry.resolveSurface(targetId);
  const entry = resolvedSurface.status === 'ok' ? resolvedSurface.entry : null;
  if (typeof nav.path === 'string' && hostCtx.router) {
    const problem = inAppPathProblem(nav.path);
    if (problem !== null) {
      return toolError(
        'invalid_arguments',
        `navigation.path "${nav.path}" was refused: ${problem}.`,
        {
          hint: 'navigation.path takes only a path inside this application, starting with a single "/" (such as /orders); to open a saved view or a dashboard pass { definitionId, instanceId } or { definitionId, dashboardId } instead.',
        },
      );
    }
    const left = leaveRefusal(deps.registry, `Navigating to "${nav.path}"`);
    if (left) return left;
    hostCtx.router.go(nav.path);
    return toToolJsonObject({ ok: true, action, navigatedTo: nav.path });
  }
  if (
    typeof nav.instanceId === 'string' &&
    typeof nav.definitionId === 'string' &&
    entry?.binding.explore?.navigate
  ) {
    const handed =
      entry.binding.kind !== 'dashboard'
        ? scopeHandedOn(entry.binding.runtime)
        : null;
    const sameDefinition =
      entry.binding.kind !== 'dashboard' &&
      entry.binding.runtime.definition.id === nav.definitionId;
    const target: ViewNavigation = {
      kind: 'view',
      definitionId: nav.definitionId,
      instanceId: nav.instanceId,
      scopeFilter: sameDefinition ? handed : null,
      filter: null,
    };
    const left = leaveRefusal(deps.registry, 'Opening another view');
    if (left) return left;
    entry.binding.explore.navigate(target);
    return toToolJsonObject({
      ok: true,
      action,
      definitionId: nav.definitionId,
      instanceId: nav.instanceId,
      ...(handed !== null && !sameDefinition
        ? {
            warnings: [
              'The page scope filter was not carried over because the target view belongs to another definition.',
            ],
          }
        : {}),
    });
  }
  if (
    typeof nav.dashboardId === 'string' &&
    typeof nav.definitionId === 'string' &&
    entry?.binding.explore?.navigate
  ) {
    const target: ViewNavigation = {
      kind: 'dashboard',
      definitionId: nav.definitionId,
      instanceId: nav.dashboardId,
      ...(typeof nav.tabId === 'string' ? { tab: nav.tabId } : {}),
      filters: { values: {} },
    };
    const left = leaveRefusal(deps.registry, 'Opening a dashboard');
    if (left) return left;
    entry.binding.explore.navigate(target);
    return toToolJsonObject({
      ok: true,
      action,
      dashboardId: nav.dashboardId,
    });
  }
  if (typeof nav.instanceId === 'string' && entry?.binding.switchView) {
    const switched = await entry.binding.switchView(nav.instanceId);
    if (switched.ok) {
      return toToolJsonObject({
        ok: true,
        action,
        instanceId: switched.instanceId,
        title: switchedTitle(
          switched.title,
          switched.instanceId,
          entry.binding,
        ),
      });
    }
    const gaps =
      switched.blockedBy === 'not_found'
        ? surfaceListingGaps(entry.binding)
        : undefined;
    const baseHint =
      switched.blockedBy === 'dirty'
        ? UNSAVED_WORK_HINT
        : switched.blockedBy === 'unknown_write'
          ? 'A write to this view has an unknown outcome; ask the user to retry or abandon it in the interface (or resolve it via view_manage(action: "resolve_conflict")) before switching views.'
          : 'Inspect available saved views via view_inspect(include: ["views"]) and verify instanceId.';
    return toolError(
      switched.blockedBy === 'dirty' ? 'blocked_dirty' : 'refused',
      switched.message,
      {
        ...(switched.blockedBy ? { blockedBy: switched.blockedBy } : {}),
        ...(gaps ? viewListingFields(gaps) : {}),
        hint: [baseHint, ...(gaps ? viewListingWarnings(gaps) : [])].join(' '),
      },
    );
  }
  return toolError(
    'unsupported',
    'No router or workbench navigation bridge is available for this target.',
    {
      hint: 'Use view_explore(action: "open_ad_hoc", targetDefinitionId, adHoc: { kind, config, showInWorkbench: false }) to query headlessly without page navigation.',
    },
  );
}

/** Creates the `view_explore` read-only tool for drilling, splitting, cross-dataset drill, ad-hoc charts, navigation, and a CSV export preview. */
export function createViewExploreTool(deps: ExploreViewDeps): WowTool {
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'view_explore',
    title: 'Explore & Drill Views',
    description:
      'Drill from analysis buckets into underlying records (including cross-dataset drill), focus or split analysis groups, open ad-hoc interactive charts in the workbench, navigate/go back/return to dashboard, or preview a CSV export with formula neutralization (export_csv never hands a file to the user; view_export does, after the user approves it).',
    domain: 'view',
    safety: 'read',
    risk: 'safe',
    parameters: VIEW_EXPLORE_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'View exploration was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const action = typeof args.action === 'string' ? args.action : '';
      if (!VIEW_EXPLORE_ACTION_SET.has(action)) {
        return toolError(
          'invalid_arguments',
          `Unsupported explore action "${action}".`,
          {
            hint: `Use one of: ${VIEW_EXPLORE_ACTIONS.join(', ')}.`,
          },
        );
      }
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const panelId =
        typeof args.panelId === 'string' ? args.panelId : undefined;
      const hostCtx = deps.registry.getHostContext();

      if (action === 'open_ad_hoc') {
        const adHoc = isRecordObject(args.adHoc) ? args.adHoc : null;
        if (!adHoc || !isRecordObject(adHoc.config)) {
          return toolError(
            'invalid_arguments',
            'action="open_ad_hoc" requires adHoc { kind, config }.',
            {
              hint: 'Pass adHoc: { kind: "record" | "analysis", config: { ... }, showInWorkbench?: boolean } (for example from wow_aggregate visualSuggestion.suggestedAnalysisConfig).',
            },
          );
        }
        const misplaced = misplacedFilterRefusal(
          'view_explore(action: "open_ad_hoc")',
          "give the view's filter as adHoc.config.filter",
          [
            { name: '', given: args },
            { name: 'adHoc', given: adHoc },
          ],
          { name: 'adHoc.config', given: adHoc.config, isRead: true },
        );
        if (misplaced) return misplaced;
        const resolvedSurface = deps.registry.resolveSurface(targetId);
        // A surface's scope is not left behind by naming a surface that is
        // not there, or none among several (#9914): asked which, instead.
        const others =
          resolvedSurface.status === 'not_found'
            ? resolvedSurface.available
            : resolvedSurface.status === 'ambiguous'
              ? resolvedSurface.candidates
              : [];
        if (others.some(holdsScope)) {
          const unresolved = resolveSurfaceOrError(deps.registry, targetId);
          if (!unresolved.ok) return unresolved.error;
        }
        const entry =
          resolvedSurface.status === 'ok' ? resolvedSurface.entry : null;
        const engine = entry?.binding.engine ?? hostCtx.engine;
        if (!engine) {
          return toolError('not_found', 'No ViewEngine is available.', {
            hint: 'Mount a view surface or register a ViewEngine in host context before calling open_ad_hoc.',
          });
        }
        const resolver = buildTextResolver(
          entry?.binding.textWords ?? deps.textWords,
          hostCtx.textWords,
          engine,
        );
        const resolveLabels =
          adHoc.resolveLabels === true || args.resolveLabels === true;
        const res = await handleOpenAdHoc(
          engine,
          entry,
          typeof args.targetDefinitionId === 'string'
            ? args.targetDefinitionId
            : undefined,
          adHoc,
          ctx.signal,
          hostCtx,
          {
            resolveLabels,
            resolver,
            beforeLeave: what => leaveRefusal(deps.registry, what),
          },
        );
        return applyOutputBudget(
          resolveJsonText(res, resolver) as ToolJsonObject,
          maxBytes,
          RESOLVED_LABELS_SHRINK_STEPS,
        );
      }

      if (action === 'navigate' || action === 'open_view') {
        return handleNavigationAction(deps, action, targetId, args);
      }

      const resolved = resolveSurfaceOrError(deps.registry, targetId);
      if (!resolved.ok) return resolved.error;
      const { entry } = resolved;
      const resolver = buildTextResolver(
        entry.binding.textWords ?? deps.textWords,
        hostCtx.textWords,
        entry.binding.engine,
      );

      if (action === 'back') {
        if (!entry.binding.explore?.canBack || !entry.binding.explore.back) {
          return toolError(
            'unsupported',
            'No previous view exists in the workbench navigation stack.',
            {
              hint: 'There is no previous view to return to; use action: "navigate" or "open_view" to go to a specific view.',
            },
          );
        }
        entry.binding.explore.back();
        return toToolJsonObject({ ok: true, action: 'back' });
      }

      if (action === 'to_dashboard') {
        if (
          !entry.binding.explore?.canReturnToDashboard ||
          !entry.binding.explore.toDashboard
        ) {
          return toolError(
            'unsupported',
            'Current view was not opened from a dashboard.',
            {
              hint: 'Use action: "navigate" with navigation: { definitionId, dashboardId } to open a dashboard directly.',
            },
          );
        }
        const left = leaveRefusal(deps.registry, 'Returning to the dashboard');
        if (left) return left;
        entry.binding.explore.toDashboard();
        return toToolJsonObject({ ok: true, action: 'to_dashboard' });
      }

      if (action === 'export_csv' && isClosedKanbanEntry(entry, panelId)) {
        return toolError(
          'forbidden',
          'This record view is a kanban over a sensitive lane field; its rows are not exported by the tools.',
          {
            hint: 'Switch the view to a table or card layout, or ask the user to export it in the interface.',
          },
        );
      }

      if (action === 'export_csv') {
        const exportArg = isRecordObject(args.export) ? args.export : null;
        const res = await handleExportCsv(
          entry,
          panelId,
          exportArg,
          resolver,
          ctx.signal,
          deps.onExportCsv !== undefined,
          deps.locale ?? 'en',
        );
        return applyOutputBudget(
          resolveJsonText(res, resolver) as ToolJsonObject,
          maxBytes,
          EXPORT_CSV_SHRINK_STEPS,
        );
      }

      const analysisRuntime = resolveAnalysisRuntime(entry, panelId);
      if (!analysisRuntime) {
        const analysisPanels =
          entry.binding.kind === 'dashboard'
            ? entry.binding.runtime
                .getSnapshot()
                .draft.panels.filter(
                  p =>
                    entry.binding.kind === 'dashboard' &&
                    entry.binding.runtime.panelRuntime(p.id)?.kind ===
                      'analysis',
                )
                .map(p => p.id)
            : [];
        return toolError(
          'kind_mismatch',
          `action="${action}" requires an analysis surface or dashboard analysis panelId.`,
          {
            ...(analysisPanels.length > 0
              ? { availableAnalysisPanels: analysisPanels }
              : {}),
            hint:
              analysisPanels.length > 0
                ? `Pass panelId of a dashboard analysis panel: ${formatBoundedList(analysisPanels)}.`
                : 'Target an analysis view surface via targetId (call view_inspect to see active surfaces and kinds).',
          },
        );
      }
      if (entry.binding.kind === 'dashboard' && panelId !== undefined) {
        const shown = openedPanelRefusal(entry.binding, panelId);
        if (shown) return shown;
      }
      return handleAnalysisDrillAction(
        entry,
        analysisRuntime,
        action,
        args,
        resolver,
        maxBytes,
        what => leaveRefusal(deps.registry, what),
        hostCtx,
      );
    },
  };
}

/** Whether a surface runs within a host's scope, or a board's. */
function holdsScope(entry: SurfaceRegistrationEntry): boolean {
  return entry.binding.kind === 'dashboard'
    ? boardHolds(entry.binding.runtime)
    : scopeHandedOn(entry.binding.runtime) !== null;
}
