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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type {
  DataViewConfig,
  DataViewDefinition,
  FilterTree,
  TextResolver,
} from '../model/index.js';
import { validateDataConfig } from '../runtime/execute.js';
import type {
  DashboardRuntime,
  ViewEngine,
  ViewRuntime,
} from '../runtime/index.js';
import type { SurfaceRegistrationEntry } from './types.js';
import { buildAnalysisExportFieldMaps } from './exploreExport.js';
import { chartInsightsShown } from './insights.js';
import { normalizeAdHocConfig } from './normalizeConfig.js';
import { blankConditionRefusal } from './filterShape.js';
import {
  entryFiltersShapeRefusal,
  filterShapeRefusal,
} from './filterInputShape.js';
import {
  buildAdHocValidationError,
  validateAdHocKindMatch,
} from './normalizeDateValue.js';
import {
  resolveAnalysisLabelFields,
  WORKBENCH_RESOLVE_LABELS_WARNING,
} from './resolveLabels.js';
import { toolError, toToolJsonObject } from './text.js';
import { mapFilterAcross } from '../analysis/mapAcross.js';
import { isEmptyFilter, mergeFilters } from '../filter/index.js';
import {
  admittedOn,
  carriedScopeRefusal,
  refusedFor,
  scopeNotCarried,
} from './carriedScope.js';
import { isSensitiveKanban } from './inspectRecord.js';
import { qualifiedFields } from './redact.js';
import { waitForRuntimeQuery } from './wait.js';

export interface OpenAdHocOptions {
  readonly resolveLabels?: boolean;
  readonly resolver?: TextResolver;
  /** Refuses leaving the page while unsaved work would be lost. */
  readonly beforeLeave?: (what: string) => ToolJsonObject | undefined;
}

/** Opens an ad-hoc validated record or analysis view in the workbench or computes it headlessly. */
export async function handleOpenAdHoc(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  targetDefinitionId: string | undefined,
  adHoc: Record<string, unknown>,
  signal: AbortSignal,
  options?: OpenAdHocOptions,
): Promise<ToolJsonObject> {
  const activeDefId = entry?.binding.runtime.definition.id;
  const defId = targetDefinitionId ?? activeDefId;
  if (!defId) {
    return toolError(
      'invalid_arguments',
      'open_ad_hoc requires targetDefinitionId when no surface is active.',
      {
        hint: 'Call catalog_discover(action: "list", scope: "definitions") and pass a data definition id as targetDefinitionId.',
      },
    );
  }
  const def = engine.definitions.get(defId);
  if (!def || def.kind !== 'data') {
    const dataDefIds = [...engine.definitions.values()]
      .filter(d => d.kind === 'data')
      .map(d => d.id);
    return toolError(
      'not_found',
      `Data view definition "${defId}" was not found.`,
      {
        availableDefinitionIds: dataDefIds,
        hint:
          dataDefIds.length > 0
            ? `Choose targetDefinitionId from availableDefinitionIds (${dataDefIds.slice(0, 10).join(', ')}).`
            : 'No data view definitions are registered in ViewEngine.',
      },
    );
  }
  const rawConfig = adHoc.config as Record<string, unknown>;
  const kindError = validateAdHocKindMatch(adHoc.kind, rawConfig.kind);
  if (kindError) return kindError;
  const shape =
    filterShapeRefusal(rawConfig.filter) ??
    entryFiltersShapeRefusal(rawConfig.elements, rawConfig.metrics);
  if (shape) return toolError('invalid_arguments', shape);
  const config = normalizeAdHocConfig(
    def,
    engine.limits,
    adHoc.kind,
    rawConfig,
  );
  const errors = validateDataConfig(
    { definition: def, kinds: engine.kinds, limits: engine.limits },
    config,
  ).filter(found => found.severity === 'error');
  if (errors.length > 0) return buildAdHocValidationError(def, errors);
  const blank = [
    config.filter,
    ...(config.kind === 'analysis'
      ? config.metrics.map(metric =>
          'filter' in metric ? metric.filter : undefined,
        )
      : []),
  ]
    .map(filter => blankConditionRefusal(filter, def.fields, engine.kinds))
    .find(found => found !== undefined);
  if (blank) return toolError('invalid_arguments', blank);
  if (
    config.kind === 'record' &&
    isSensitiveKanban(config, qualifiedFields(def.fields))
  ) {
    return toolError(
      'forbidden',
      'An ad-hoc kanban over a sensitive lane field is not opened by the tools: its lanes would tell which lane each record is in.',
      {
        hint: 'Use a table or card layout, or a lane field that is not sensitive.',
      },
    );
  }

  // The active view's scope travels with an ad-hoc question (#9914): as it
  // is within its dataset, carried whole onto another, or refused.
  const scoped = scopeCarriedOnto(entry, def, config, engine);
  if ('error' in scoped) return scoped.error;

  const title =
    typeof adHoc.title === 'string' && adHoc.title.trim() !== ''
      ? adHoc.title.trim()
      : `${def.title} (Ad-hoc)`;
  const basePayload = {
    ok: true,
    action: 'open_ad_hoc',
    definitionId: defId,
    kind: config.kind,
    title,
  };
  const resolveLabels = options?.resolveLabels === true;
  const workbenchResponse = () =>
    toToolJsonObject({
      ...basePayload,
      displayedInWorkbench: true,
      ...(resolveLabels && config.kind === 'analysis'
        ? { warnings: [WORKBENCH_RESOLVE_LABELS_WARNING] }
        : {}),
    });

  if (adHoc.showInWorkbench !== false) {
    if (
      entry !== null &&
      activeDefId === defId &&
      entry.binding.explore?.follow
    ) {
      await entry.binding.explore.follow(config, title, []);
      return workbenchResponse();
    }
    if (entry?.binding.explore?.navigate) {
      const left = options?.beforeLeave?.('Opening the ad-hoc view');
      if (left) return left;
      entry.binding.explore.navigate({
        kind: 'unsaved',
        definitionId: defId,
        title,
        config,
        scopeFilter: scoped.scope,
      });
      return workbenchResponse();
    }
    if (entry !== null && activeDefId !== defId) {
      return toolError(
        'definition_mismatch',
        `Active workbench definition "${activeDefId}" does not match targetDefinitionId "${defId}", and no cross-definition navigation bridge is available.`,
        {
          activeDefinitionId: activeDefId,
          targetDefinitionId: defId,
          hint: `Navigate to a "${defId}" page first, or re-run view_explore(action: "open_ad_hoc") with adHoc.showInWorkbench: false to compute headlessly.`,
        },
      );
    }
  }
  // The scope is in force from the first query, not set after it.
  const runtime = engine.create(defId, {
    title,
    audience: 'personal',
    config,
    scopeFilter: scoped.scope,
  });
  try {
    const dataRuntime = runtime as ViewRuntime<DataViewConfig>;
    const settled = await waitForRuntimeQuery(
      dataRuntime,
      () => dataRuntime.apply(),
      { signal },
    );
    const data = settled.result?.data;
    const labelFields =
      resolveLabels && config.kind === 'analysis' && data?.kind === 'analysis'
        ? await resolveAnalysisLabelFields(def, config, data.view.rows, {
            engine,
            runtime: dataRuntime,
            resolver: options?.resolver,
            signal,
          })
        : {};
    return toToolJsonObject({
      ...basePayload,
      displayedInWorkbench: false,
      queryStatus: settled.query.status,
      rowCount: data ? data.view.rows.length : 0,
      ...(data?.kind === 'analysis' && config.kind === 'analysis'
        ? {
            insights: chartInsightsShown(
              data.view.chart,
              config,
              buildAnalysisExportFieldMaps(def.fields, config).redactionMap,
            ),
          }
        : {}),
      ...labelFields,
    });
  } finally {
    engine.close(runtime);
  }
}

/**
 * The active surface's scope as an ad-hoc view of `def` running `config`
 * takes it: as it is within the same dataset, carried whole onto another,
 * and admitted with `config` as the runtime admits it (which runs
 * un-narrowed where it refuses a scope), or an error where any of it cannot
 * be; none where no surface is active.
 */
function scopeCarriedOnto(
  entry: SurfaceRegistrationEntry | null,
  def: DataViewDefinition,
  config: DataViewConfig,
  engine: ViewEngine,
): { readonly scope: FilterTree | null } | { readonly error: ToolJsonObject } {
  if (!entry) return { scope: null };
  const { binding } = entry;
  let scope: FilterTree | null;
  if (binding.kind === 'dashboard') {
    const held = boardScopeOnto(binding.runtime, def);
    if ('error' in held) return held;
    scope = held.scope;
  } else {
    const source = binding.runtime;
    const carried =
      source.definition.id === def.id || !source.scopeFilter
        ? { filter: source.scopeFilter, unmapped: [] }
        : mapFilterAcross(
            source.scopeFilter,
            source.definition.fields,
            def.fields,
            admittedOn(def.fields, engine.kinds),
          );
    if (carried.unmapped.length > 0) {
      return {
        error: scopeNotCarried(
          def.id,
          carried.unmapped.map(
            field => `${field} has no field there that admits it`,
          ),
        ),
      };
    }
    scope = carried.filter;
  }
  if (!scope) return { scope: null };
  const refused = carriedScopeRefusal(def, config, scope, engine);
  if (refused.length > 0)
    return { error: scopeNotCarried(def.id, refusedFor(refused)) };
  return { scope };
}

/**
 * What a board holds that is not its reader's — the filters its host holds,
 * at a value, and its fixed scope — over `def`: what its panels of `def` run
 * under, every one's together. An error where it holds any and no panel says
 * how that narrows `def`.
 */
function boardScopeOnto(
  board: DashboardRuntime,
  def: DataViewDefinition,
): { readonly scope: FilterTree | null } | { readonly error: ToolJsonObject } {
  const { applied, filters, panels } = board.getSnapshot();
  const holds =
    !isEmptyFilter(applied.fixed) ||
    Object.entries(filters.values).some(
      ([name, value]) => value != null && board.holdsFilter?.(name) === true,
    );
  if (!holds) return { scope: null };
  const over = panels.filter(
    panel =>
      panel.runtime?.definition.id === def.id ||
      (panel.panel.kind === 'view' &&
        panel.panel.owned?.definitionId === def.id),
  );
  if (over.length === 0)
    return {
      error: scopeNotCarried(def.id, [
        'no panel of the dashboard shows it, so nothing says how what the dashboard holds narrows it',
      ]),
    };
  let scope: FilterTree | null = null;
  for (const { id } of over) {
    const handed = board.handOver(id);
    if (!handed)
      return {
        error: scopeNotCarried(def.id, [`panel "${id}" cannot be read`]),
      };
    if (handed.scopeFilter)
      scope = scope
        ? mergeFilters(scope, handed.scopeFilter)
        : handed.scopeFilter;
  }
  return { scope };
}
