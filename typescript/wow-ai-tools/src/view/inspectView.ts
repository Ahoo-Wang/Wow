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
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import {
  isSystemInstanceId,
  type DataViewConfig,
  type RecordKey,
  type TextResolver,
} from '@ahoo-wang/wow-view-engine';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import type { SurfaceRegistrationEntry, ViewToolRegistry } from './types.js';
import type { ViewInspectBase } from './inspectTypes.js';
import {
  applyOutputBudget,
  DEFAULT_MAX_OUTPUT_BYTES,
  type BudgetShrinkStep,
} from '../core/budget.js';
import {
  attachAnalysisResolvedLabels,
  buildAnalysisInspect,
} from './inspectAnalysis.js';
import { buildDashboardInspect } from './inspectDashboard.js';
import { buildRecordInspect } from './inspectRecord.js';
import { projectedSurfaceTitle } from './projectedView.js';
import { RESOLVED_LABELS_SHRINK_STEPS } from './resolveLabels.js';
import { safeListedTitle, safeViewTitle } from './withheldTitles.js';
import { answerOnPanel, withheldOnPanel } from './withheldBoard.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  isRecordObject,
  resolveText,
  toolError,
} from './text.js';
import {
  surfaceListingGaps,
  viewListingFields,
  viewListingWarnings,
} from './viewListing.js';
import { resolveSurfaceOrError } from './wait.js';

const DEFAULT_ROW_LIMIT = 20;
const MAX_ROW_LIMIT = 50;

const NO_ACTIVE_SURFACE_HINT =
  'No view surface is currently registered on this page (e.g., a non-view-engine page). Use catalog_discover, wow_query, or wow_aggregate to query data directly, or navigate to a view page first.';

const DEFAULT_INCLUDE = [
  'views',
  'schema',
  'data',
  'insights',
  'actions',
  'panels',
  'detail',
] as const;

const VIEW_INSPECT_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  properties: {
    targetId: {
      type: 'string',
      description:
        'Optional target surface ID; omitted resolves by role and focus priority, or returns hasActiveSurface: false when no surface is registered.',
    },
    panelId: {
      type: 'string',
      description:
        'Optional dashboard data panel ID to drill into its record or analysis state.',
    },
    include: {
      type: 'array',
      items: {
        type: 'string',
        enum: [
          'views',
          'schema',
          'data',
          'insights',
          'actions',
          'panels',
          'detail',
        ],
      },
      description:
        'Optional sections to include; all core sections are included by default within the 24 KB soft budget. In "views", isDefault marks the default view the user stored; where no view has it, the first of the list opens.',
    },
    rowLimit: {
      type: 'integer',
      minimum: 0,
      maximum: MAX_ROW_LIMIT,
      description: 'Maximum record or analysis rows returned; defaults to 20.',
    },
    actionRowKeys: {
      type: 'array',
      maxItems: 10,
      items: { type: ['string', 'number'] },
      description:
        'Optional row keys to evaluate row-level actions and disabledReason for.',
    },
    resolveLabels: {
      type: 'boolean',
      description:
        'Optional (analysis surfaces and dashboard analysis panelId): when true, resolves group ID keys via static options or remote OptionSource into resolvedLabels in one step without extra field_lookup_values calls (default false).',
    },
  },
};

export interface InspectViewDeps {
  readonly registry: ViewToolRegistry;
  readonly textWords?: TextWords;
  readonly maxOutputBytes?: number;
  readonly allowDashboardDraftEdit?: boolean;
}

/** The default view stored for a definition, or that it could not be read. */
type StoredDefault =
  | { readonly isRead: true; readonly instanceId: string | null }
  | { readonly isRead: false };

const DEFAULT_UNREAD =
  'The stored default view could not be read, so no view says whether it is the default (isDefault is left out).';

async function readStoredDefault(
  { engine, runtime }: SurfaceRegistrationEntry['binding'],
  signal: AbortSignal,
): Promise<StoredDefault> {
  try {
    const { defaultInstanceId } = await engine.preferences(
      runtime.definition.id,
      { signal },
    );
    return { isRead: true, instanceId: defaultInstanceId };
  } catch {
    return { isRead: false };
  }
}

function buildInspectBase(
  registry: ViewToolRegistry,
  entry: SurfaceRegistrationEntry,
  include: ReadonlySet<string>,
  resolver: TextResolver,
  storedDefault: StoredDefault | undefined,
  listingGaps: ReturnType<typeof surfaceListingGaps> | undefined,
): ViewInspectBase {
  const snapshot = registry.getSnapshot();
  const runtime = entry.binding.runtime;
  const runtimeState = runtime.getSnapshot();
  const targets = snapshot.surfaces.map(surface => ({
    targetId: surface.targetId,
    kind: surface.binding.kind,
    definitionId: surface.binding.runtime.definition.id,
    title: resolveText(
      surface.binding.title ?? projectedSurfaceTitle(surface.binding),
      resolver,
    ),
    surfaceRole: surface.binding.surfaceRole,
    active: surface.targetId === entry.targetId,
  }));

  const currentInstanceId = runtimeState.saved?.id ?? null;
  const views =
    include.has('views') && entry.binding.listViews
      ? entry.binding.listViews().map(summary => ({
          id: summary.id,
          title: safeListedTitle(
            resolveText(summary.title, resolver),
            summary.config ??
              (runtimeState.saved?.id === summary.id &&
              runtimeState.saved.revision === summary.revision
                ? runtimeState.saved.config
                : undefined),
            runtime.definition,
            resolveText(runtime.definition.title, resolver),
          ),
          scope: summary.scope,
          isSystem:
            isSystemInstanceId(summary.id) || summary.scope === 'system',
          ...(storedDefault?.isRead
            ? { isDefault: summary.id === storedDefault.instanceId }
            : {}),
          isCurrent: summary.id === currentInstanceId,
        }))
      : undefined;

  const page = entry.binding.pageContext?.();
  return {
    ok: true,
    hasActiveSurface: true,
    targets,
    target: {
      targetId: entry.targetId,
      kind: entry.binding.kind,
      runtimeId: runtime.id,
      definitionId: runtime.definition.id,
      title: resolveText(
        entry.binding.title ?? projectedSurfaceTitle(entry.binding),
        resolver,
      ),
      surfaceRole: entry.binding.surfaceRole,
      instanceId: currentInstanceId,
      dirty: runtimeState.dirty,
      ...(page ? { page } : {}),
    },
    ...(views
      ? {
          views,
          ...(listingGaps ? viewListingFields(listingGaps) : {}),
        }
      : {}),
    outputTruncated: false,
  };
}

/** What a panel's summary lists beside the counts that stay when it is cut. */
const PANEL_LISTS: ReadonlySet<string> = new Set([
  'sampleRows',
  'topRows',
  'topSlices',
  'stages',
]);

const INSPECT_SHRINK_STEPS: readonly BudgetShrinkStep<ToolJsonObject>[] = [
  current => {
    if (!current.rows || typeof current.rows !== 'object') return null;
    const rowsObj = current.rows as ToolJsonObject;
    const items = Array.isArray(rowsObj.items) ? rowsObj.items : [];
    if (items.length <= 5) return null;
    const nextItems = items.slice(0, Math.max(5, Math.floor(items.length / 2)));
    return {
      ...current,
      rows: {
        ...rowsObj,
        items: nextItems,
        returnedCount: nextItems.length,
        truncated: true,
      },
    };
  },
  current => {
    if (!current.result || typeof current.result !== 'object') return null;
    const resObj = current.result as ToolJsonObject;
    const rows = Array.isArray(resObj.rows) ? resObj.rows : [];
    if (rows.length <= 5) return null;
    const nextRows = rows.slice(0, Math.max(5, Math.floor(rows.length / 2)));
    return {
      ...current,
      result: {
        ...resObj,
        rows: nextRows,
        truncated: true,
      },
    };
  },
  ...RESOLVED_LABELS_SHRINK_STEPS,
  current => {
    if (!current.fields) return null;
    const next = { ...current };
    delete next.fields;
    return next;
  },
  current => {
    if (!current.fieldOptions) return null;
    const next = { ...current };
    delete next.fieldOptions;
    return next;
  },
  current => {
    if (!Array.isArray(current.panels)) return null;
    let changed = false;
    const panels = current.panels as readonly ToolJsonValue[];
    const nextPanels: ToolJsonValue[] = panels.map(panel => {
      const panelObj = panel as ToolJsonObject;
      const summary = panelObj.dataSummary;
      if (!summary || typeof summary !== 'object' || Array.isArray(summary)) {
        return panelObj;
      }
      const summaryObj = summary as ToolJsonObject;
      const trimmed = Object.fromEntries(
        Object.entries(summaryObj).filter(([name]) => !PANEL_LISTS.has(name)),
      );
      if (Object.keys(trimmed).length === Object.keys(summaryObj).length) {
        return panelObj;
      }
      changed = true;
      return { ...panelObj, dataSummary: trimmed };
    });
    return changed ? { ...current, panels: nextPanels } : null;
  },
  current => {
    if (!Array.isArray(current.panels)) return null;
    let changed = false;
    const panels = current.panels as readonly ToolJsonValue[];
    const nextPanels: ToolJsonValue[] = panels.map(panel => {
      const panelObj = panel as ToolJsonObject;
      if (!('dataSummary' in panelObj)) return panelObj;
      changed = true;
      const stripped = { ...panelObj };
      delete stripped.dataSummary;
      return stripped;
    });
    return changed ? { ...current, panels: nextPanels } : null;
  },
];

function finalizeInspectOutput(
  raw: ToolJsonObject,
  maxBytes: number,
  said: readonly string[],
): ToolJsonObject {
  const budgeted = applyOutputBudget(raw, maxBytes, INSPECT_SHRINK_STEPS);
  const existing = Array.isArray(budgeted.warnings)
    ? (budgeted.warnings as readonly string[])
    : [];
  const nextWarnings = [...existing, ...said];
  if (Array.isArray(budgeted.panels)) {
    const panels = budgeted.panels as readonly ToolJsonObject[];
    if (panels.some(p => p.status === 'error')) {
      nextWarnings.push(
        'One or more dashboard panels failed to load (status: "error"); inspect failing panels via view_inspect(panelId).',
      );
    }
    if (panels.some(p => p.status === 'loading')) {
      nextWarnings.push(
        'One or more dashboard panels are still loading (status: "loading").',
      );
    }
  }
  if (budgeted.outputTruncated === true) {
    nextWarnings.push(
      'View inspection output was truncated to fit the response byte budget. Pass a narrower include list or smaller rowLimit.',
    );
  }
  return nextWarnings.length > existing.length
    ? { ...budgeted, warnings: nextWarnings }
    : budgeted;
}

/** Creates the polymorphic `view_inspect` read-only tool covering record, analysis, and dashboard surfaces. */
export function createViewInspectTool(deps: InspectViewDeps): WowTool {
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'view_inspect',
    title: 'Inspect Active View',
    description:
      'Inspect the active record table/cards/kanban, analysis chart/table, or dashboard (and optionally a specific dashboard panelId). Omitting targetId and panelId safely probes current page state (returns ok: true with hasActiveSurface: false when no view surface is registered). Returns schema, filters, paging, rows, structured chart insights, and action disabledReason within a 24 KB budget.',
    domain: 'view',
    safety: 'read',
    risk: 'safe',
    parameters: VIEW_INSPECT_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'View inspection was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const panelId =
        typeof args.panelId === 'string' ? args.panelId : undefined;
      const resolveLabels = args.resolveLabels === true;
      const rowLimit = Math.min(
        MAX_ROW_LIMIT,
        Math.max(
          0,
          typeof args.rowLimit === 'number'
            ? Math.floor(args.rowLimit)
            : DEFAULT_ROW_LIMIT,
        ),
      );
      const include = new Set<string>(
        Array.isArray(args.include) && args.include.length > 0
          ? args.include.filter(
              (item): item is string => typeof item === 'string',
            )
          : DEFAULT_INCLUDE,
      );
      const actionRowKeys = Array.isArray(args.actionRowKeys)
        ? args.actionRowKeys.filter(
            (key): key is RecordKey =>
              typeof key === 'string' || typeof key === 'number',
          )
        : undefined;

      if (
        args.targetId === undefined &&
        args.panelId === undefined &&
        deps.registry.getSnapshot().surfaces.length === 0
      ) {
        return {
          ok: true,
          hasActiveSurface: false,
          availableTargetIds: [],
          hint: NO_ACTIVE_SURFACE_HINT,
        };
      }

      const resolved = resolveSurfaceOrError(deps.registry, targetId);
      if (!resolved.ok) return resolved.error;
      const { entry } = resolved;
      const hostWords = deps.registry.getHostContext().textWords;
      const resolver = buildTextResolver(
        entry.binding.textWords ?? deps.textWords,
        hostWords,
        entry.binding.engine,
      );
      const storedDefault =
        include.has('views') && entry.binding.listViews
          ? await readStoredDefault(entry.binding, ctx.signal)
          : undefined;
      const listingGaps =
        include.has('views') && entry.binding.listViews
          ? surfaceListingGaps(entry.binding)
          : undefined;
      const base = buildInspectBase(
        deps.registry,
        entry,
        include,
        resolver,
        storedDefault,
        listingGaps,
      );
      const finalize = (raw: ToolJsonObject) =>
        finalizeInspectOutput(raw, maxBytes, [
          ...(storedDefault?.isRead === false ? [DEFAULT_UNREAD] : []),
          ...(listingGaps ? viewListingWarnings(listingGaps) : []),
        ]);

      if (entry.binding.kind === 'record') {
        const out = buildRecordInspect({
          base,
          runtime: entry.binding.runtime,
          declaredActions: entry.binding.declaredActions,
          actionProvider: entry.binding.actionProvider,
          detail: entry.binding.detail,
          include,
          rowLimit,
          actionRowKeys,
          resolver,
        });
        return finalize(out as unknown as ToolJsonObject);
      }

      if (entry.binding.kind === 'analysis') {
        let raw = buildAnalysisInspect({
          base,
          runtime: entry.binding.runtime,
          include,
          rowLimit,
          resolver,
        }) as unknown as ToolJsonObject;
        if (resolveLabels) {
          raw = await attachAnalysisResolvedLabels({
            output: raw,
            runtime: entry.binding.runtime,
            engine: entry.binding.engine,
            include,
            rowLimit,
            resolver,
            signal: ctx.signal,
          });
        }
        return finalize(raw);
      }

      const board = entry.binding;
      const inspectPanelRuntime = (
        id: string,
        childRuntime: ViewRuntime<DataViewConfig>,
        panelRows: number,
      ): ToolJsonObject => {
        const childState = childRuntime.getSnapshot();
        const withheldScope = withheldOnPanel(
          board.runtime,
          board.engine,
          id,
          childRuntime.scopeFilter,
        );
        const childBase: ViewInspectBase = {
          ok: true,
          targets: [],
          target: {
            targetId: `${entry.targetId}#${id}`,
            kind: childRuntime.kind,
            runtimeId: childRuntime.id,
            definitionId: childRuntime.definition.id,
            title: resolveText(
              safeViewTitle(childRuntime, board.engine),
              resolver,
            ),
            surfaceRole: entry.binding.surfaceRole,
            instanceId: childState.saved?.id ?? null,
            dirty: childState.dirty,
          },
          outputTruncated: false,
        };
        const raw =
          childRuntime.kind === 'record'
            ? (buildRecordInspect({
                base: childBase,
                runtime: childRuntime as RecordViewRuntime,
                include,
                rowLimit: panelRows,
                resolver,
                withheldScope,
              }) as unknown as ToolJsonObject)
            : (buildAnalysisInspect({
                base: childBase,
                runtime: childRuntime as AnalysisViewRuntime,
                include,
                rowLimit: panelRows,
                resolver,
                withheldScope,
                answer: answerOnPanel(
                  board,
                  id,
                  childRuntime as AnalysisViewRuntime,
                ),
              }) as unknown as ToolJsonObject);
        const withoutTargets = { ...raw };
        delete withoutTargets.targets;
        return withoutTargets;
      };

      let out = buildDashboardInspect({
        base,
        binding: entry.binding,
        allowDraftEdit: deps.allowDashboardDraftEdit,
        include,
        panelId,
        rowLimit,
        resolver,
        inspectPanelRuntime,
      }) as unknown as ToolJsonObject;
      if (
        resolveLabels &&
        panelId &&
        isRecordObject(out.panelDetail) &&
        out.panelDetail.ok === true
      ) {
        const childRuntime = entry.binding.runtime.panelRuntime(panelId);
        if (childRuntime?.kind === 'analysis') {
          const enrichedDetail = await attachAnalysisResolvedLabels({
            output: out.panelDetail,
            runtime: childRuntime as AnalysisViewRuntime,
            engine: entry.binding.engine,
            include,
            rowLimit,
            resolver,
            signal: ctx.signal,
          });
          out = { ...out, panelDetail: enrichedDetail };
        }
      }
      return finalize(out);
    },
  };
}
