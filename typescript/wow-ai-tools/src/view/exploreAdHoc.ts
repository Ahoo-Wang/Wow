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

import type { ToolJsonObject } from '../core/contract.js';
import type {
  AnalysisViewConfig,
  AnalysisViewRuntime,
  DataViewConfig,
  DataViewDefinition,
  FilterTree,
  RecordViewRuntime,
  TextResolver,
} from '@ahoo-wang/wow-view-engine';
import {
  definitionOnceDescribed,
  drawnResultIssues,
  validateDataConfig,
} from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine, ViewRuntime } from '@ahoo-wang/wow-view-engine';
import type { SurfaceRegistrationEntry, ToolHostContext } from './types.js';
import { chartInsightsShown } from './insights.js';
import { normalizeAdHocConfig } from './normalizeConfig.js';
import { configBlankRefusal, configFiltersRefusal } from './filterMembers.js';
import {
  buildAdHocValidationError,
  validateAdHocKindMatch,
} from './normalizeDateValue.js';
import {
  resolveAnalysisLabelFields,
  WORKBENCH_RESOLVE_LABELS_WARNING,
} from './resolveLabels.js';
import {
  ABORTED_HINT,
  summarizeIssues,
  toolError,
  toToolJsonObject,
} from './text.js';
import { mapFilterAcross } from '@ahoo-wang/wow-view-engine/spi';
import { boardScopeOnto } from './boardScope.js';
import {
  admitsUnshown,
  admittedOn,
  carriedScopeRefusal,
  namedAsIn,
  refusedFor,
  scopeNotCarried,
  whyNotCarried,
} from './carriedScope.js';
import { underCurrentNames } from './definitionFields.js';
import {
  analysisIssuesShown,
  analysisMarks,
  answerWarnings,
  resultIssueWarnings,
} from './inspectAnalysis.js';
import {
  isClosedKanban,
  isSensitiveKanban,
  pagingWarnings,
  recordPagingOf,
} from './inspectRecord.js';
import { withheldInAnswer } from './projectedView.js';
import { withheldPaths } from './withheldConditions.js';
import { titledByTool } from './withheldTitles.js';
import { shownMaskRefusal } from './withheldToken.js';
import { unknownDefinition } from './unknownDefinition.js';
import { waitFailureError, waitForRuntimeQueryOutcome } from './wait.js';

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
  host: ToolHostContext,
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
  const def = await definitionOnceDescribed(engine, defId);
  if (signal.aborted)
    return toolError('aborted', 'View exploration was aborted.', {
      hint: ABORTED_HINT,
    });
  if (!def || def.kind !== 'data') {
    const dataDefIds = [...engine.definitions.values()]
      .filter(d => d.kind === 'data')
      .map(d => d.id);
    const message = `Data view definition "${defId}" was not found.`;
    const extra = {
      availableDefinitionIds: dataDefIds,
      hint:
        dataDefIds.length > 0
          ? `Choose targetDefinitionId from availableDefinitionIds (${dataDefIds.slice(0, 10).join(', ')}).`
          : 'No data view definitions are registered in ViewEngine.',
    };
    return def
      ? toolError('not_found', message, extra)
      : unknownDefinition(host, defId, message, extra);
  }
  const rawConfig = underCurrentNames(
    def,
    adHoc.config as Record<string, unknown>,
  );
  const kindError = validateAdHocKindMatch(adHoc.kind, rawConfig.kind);
  if (kindError) return kindError;
  const mask = shownMaskRefusal(withheldPaths(def), rawConfig);
  if (mask) return mask;
  const unheld = configFiltersRefusal(def, rawConfig);
  if (unheld) return toolError('invalid_arguments', unheld);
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
  const blank = configBlankRefusal(def, { ...config }, engine.kinds);
  if (blank) return toolError('invalid_arguments', blank);
  if (
    config.kind === 'record' &&
    isSensitiveKanban(config, withheldPaths(def))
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
    titledByTool(engine, title);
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
    const outcome = await waitForRuntimeQueryOutcome(
      dataRuntime,
      () => dataRuntime.apply(),
      { signal },
    );
    const failure = waitFailureError(outcome, 'Ad-hoc view query');
    if (failure) return failure;
    const settled = outcome.state;
    const data = settled.result?.data;
    // Said here in full: this answer is open in no view that could be
    // inspected for what it lacks.
    const told =
      config.kind === 'record'
        ? recordAnswer(dataRuntime as RecordViewRuntime)
        : analysisAnswer(dataRuntime as AnalysisViewRuntime, config);
    const labelFields: Record<string, unknown> =
      resolveLabels && config.kind === 'analysis' && data?.kind === 'analysis'
        ? await resolveAnalysisLabelFields(
            dataRuntime.definition,
            config,
            data.view.rows,
            {
              engine,
              runtime: dataRuntime,
              resolver: options?.resolver,
              signal,
            },
          )
        : {};
    const warnings = [
      ...told.warnings,
      ...((labelFields.warnings as readonly string[] | undefined) ?? []),
    ];
    return toToolJsonObject({
      ...basePayload,
      displayedInWorkbench: false,
      queryStatus: settled.query.status,
      ...(settled.query.error ? { queryError: settled.query.error.code } : {}),
      ...told.answer,
      ...labelFields,
      ...(warnings.length > 0 ? { warnings } : {}),
    });
  } finally {
    engine.close(runtime);
  }
}

/** What a headless answer holds, and what it is told with. */
interface HeadlessAnswer {
  readonly answer: Readonly<Record<string, unknown>>;
  readonly warnings: readonly string[];
}

/** A record question's answer: of a closed kanban, neither rows nor paging. */
function recordAnswer(runtime: RecordViewRuntime): HeadlessAnswer {
  const snap = runtime.getSnapshot();
  const paging = recordPagingOf(runtime);
  const issues = drawnResultIssues(snap);
  return {
    answer: {
      rowCount:
        snap.result && !isClosedKanban(runtime)
          ? snap.result.data.view.rows.length
          : 0,
      paging,
      resultIssues: summarizeIssues(issues),
    },
    warnings: [
      ...pagingWarnings(paging),
      ...resultIssueWarnings('Record', issues.length, 'resultIssues'),
    ],
  };
}

/** An analysis's answer: its marks, its insights and its own issues. */
function analysisAnswer(
  runtime: AnalysisViewRuntime,
  config: AnalysisViewConfig,
): HeadlessAnswer {
  const snap = runtime.getSnapshot();
  const view =
    snap.result?.data.kind === 'analysis' ? snap.result.data.view : null;
  const issues = drawnResultIssues(snap);
  const { withholdsAlias } = withheldInAnswer(runtime);
  return {
    answer: {
      rowCount: view?.rows.length ?? 0,
      // As no board's answer: a scope the board withholds is not carried here.
      ...(view
        ? {
            ...analysisMarks(view, withholdsAlias, undefined),
            insights: chartInsightsShown(
              view.chart,
              config,
              withholdsAlias,
              undefined,
              view.columns,
            ),
          }
        : {}),
      resultIssues: analysisIssuesShown(issues),
    },
    warnings: [
      ...(view ? answerWarnings(view, { changedBy: 'in adHoc.config' }) : []),
      ...resultIssueWarnings('Analysis', issues.length, 'resultIssues'),
    ],
  };
}

/**
 * The active surface's scope as an ad-hoc view of `def` running `config`
 * takes it: as it is within the same dataset, carried whole onto another,
 * and admitted with `config` as the runtime admits it (which asks
 * nothing where it refuses a scope), or an error where any of it cannot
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
    const held = boardScopeOnto(binding.runtime, def, engine);
    if ('error' in held) return held;
    scope = held.scope;
  } else {
    const source = binding.runtime;
    if (source.refusedScopeFilter.length > 0 && source.scopeFilter === null)
      return {
        error: scopeNotCarried(def.id, refusedFor(source.refusedScopeFilter)),
      };
    const named = namedAsIn(source.definition, def);
    const carried =
      source.definition.id === def.id || !source.scopeFilter
        ? { filter: source.scopeFilter, unmapped: [] }
        : mapFilterAcross(
            source.scopeFilter,
            source.definition.fields,
            named.fields,
            admitsUnshown(
              admittedOn(named.fields, engine.kinds),
              source.definition,
              named,
            ),
          );
    if (carried.unmapped.length > 0) {
      return {
        error: scopeNotCarried(
          def.id,
          whyNotCarried(
            carried.unmapped,
            source.scopeFilter,
            source.definition,
            named,
          ),
        ),
      };
    }
    scope = carried.filter && underCurrentNames(def, carried.filter);
  }
  if (!scope) return { scope: null };
  const refused = carriedScopeRefusal(def, config, scope, engine);
  if (refused.length > 0)
    return { error: scopeNotCarried(def.id, refusedFor(refused)) };
  return { scope };
}
