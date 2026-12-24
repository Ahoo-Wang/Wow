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
import type {
  AnalysisViewConfig,
  AnalysisViewRuntime,
  DashboardRuntime,
  DataViewConfig,
  RecordViewRuntime,
  ViewEngine,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import {
  analysisScope,
  rootSearch,
  searchFieldOf,
} from '@ahoo-wang/wow-view-engine/spi';
import { isDescribedAnew } from './describedAnew.js';
import { hiddenFilterReason, withheldFilterReason } from './lookupModes.js';
import { REDACTED_VALUE } from './redact.js';
import type { SurfaceToolBinding } from './types.js';
import { maskBoardFilterValues, withheldOnBoard } from './withheldBoard.js';
import {
  conditionLines,
  maskHaving,
  maskMetricLabel,
  maskMetrics,
  questionsOf,
  scopeLines,
  withheldAnalysisAliases,
  withheldCurrencies,
  withheldInView,
  withheldMetricConditions,
  withheldOrUnnamed,
  type Withholds,
  type WithholdsPath,
} from './withheldConditions.js';
import { safeViewTitle } from './withheldTitles.js';

/**
 * Assistant-safe projection of a record view's query state, title, and filter
 * summaries. Built once per inspection or tool turn at the projection boundary.
 *
 * @experimental
 */
export interface ProjectedRecordView {
  readonly kind: 'record';
  readonly title: string;
  readonly search: string | null;
  readonly appliedFilterSummary: readonly string[];
  readonly lockedScopeFilterSummary: readonly string[];
  readonly withholds: Withholds;
  readonly withholdsPath: WithholdsPath;
}

/**
 * Assistant-safe projection of an analysis element filter summary.
 *
 * @experimental
 */
export interface ProjectedAnalysisElement {
  readonly path: string;
  readonly filterSummary: readonly string[];
}

/**
 * Assistant-safe projection of an analysis view's question, title, and filter
 * summaries, with withheld metric filters and `having` operands replaced by
 * {@link WithheldToken}.
 *
 * @experimental
 */
export interface ProjectedAnalysisView {
  readonly kind: 'analysis';
  readonly title: string;
  readonly appliedFilterSummary: readonly string[];
  readonly lockedScopeFilterSummary: readonly string[];
  readonly elements: readonly ProjectedAnalysisElement[];
  readonly metrics: readonly ToolJsonObject[];
  readonly having: ToolJsonValue;
  readonly withholds: Withholds;
  readonly withholdsPath: WithholdsPath;
  readonly withholdsAlias: WithholdsPath;
  readonly maskLabel: (label: string) => string;
}

/**
 * Assistant-safe projection of a single dashboard filter's value and hiding
 * metadata.
 *
 * @experimental
 */
export interface ProjectedDashboardFilter {
  readonly name: string;
  readonly value: ToolJsonValue;
  readonly withheldReason: string | null;
  readonly hiddenReason: string | null;
}

/**
 * Assistant-safe projection of a dashboard's filters, values, and fixed scope.
 *
 * @experimental
 */
export interface ProjectedDashboardView {
  readonly kind: 'dashboard';
  readonly title: string;
  readonly filterValues: Readonly<Record<string, ToolJsonValue>>;
  readonly filters: readonly ProjectedDashboardFilter[];
  readonly fixedScopeSummary: readonly string[];
  readonly withholds: Withholds;
}

/**
 * Canonical `O(1)` assistant-safe projection of any active view surface
 * (`record`, `analysis`, or `dashboard`). Every read/inspect tool consumes
 * this projection instead of re-deriving redaction rules ad hoc.
 *
 * @experimental
 */
export type ProjectedViewSnapshot =
  ProjectedRecordView | ProjectedAnalysisView | ProjectedDashboardView;

/**
 * Options controlling {@link projectRecordView}, {@link projectAnalysisView}, and {@link projectForAssistant}.
 * @experimental
 */
export interface ProjectViewOptions {
  /** Engine used for title and dashboard filter safety resolution. */
  readonly engine?: ViewEngine;
  /** Panel fields carrying board-withheld scope values (`withheldOnPanel`). */
  readonly withheldScope?: ReadonlySet<string>;
}

/**
 * Projects a `RecordViewRuntime` into a {@link ProjectedRecordView}.
 * @experimental
 */
export function projectRecordView(
  runtime: RecordViewRuntime,
  options: ProjectViewOptions = {},
): ProjectedRecordView {
  const snap = runtime.getSnapshot();
  const def = runtime.definition;
  const withholds = withheldInView(def);
  const withholdsPath = withheldOrUnnamed(def);
  const appliedFilterSummary = conditionLines(
    def.fields,
    snap.applied.filter,
    runtime.kinds,
    withholds,
  );
  const lockedScopeFilterSummary = scopeLines(runtime, options.withheldScope);
  const searchField = searchFieldOf(def.fields);
  const searched = searchField
    ? rootSearch(snap.applied.filter, searchField.name) || null
    : null;
  const search =
    searched !== null && searchField && withholds(searchField)
      ? REDACTED_VALUE
      : searched;
  const title = options.engine
    ? safeViewTitle(runtime, options.engine)
    : snap.title;
  return {
    kind: 'record',
    title,
    search,
    appliedFilterSummary,
    lockedScopeFilterSummary,
    withholds,
    withholdsPath,
  };
}

/**
 * What of an analysis's answer on hand is withheld, by {@link questionsOf} the
 * view: its columns by alias, the currencies they are in, and the conditions
 * they count under; and the question it ran as.
 */
export function withheldInAnswer(runtime: AnalysisViewRuntime): {
  readonly config: AnalysisViewConfig;
  readonly withholdsAlias: WithholdsPath;
  readonly hidesCurrency: (alias: string) => boolean;
  readonly unsaid: (column: object) => boolean;
} {
  const def = runtime.definition;
  const questions = questionsOf(runtime.getSnapshot());
  const judged = questions.map(config => {
    const reachable =
      def.analysis && analysisScope(def, def.analysis, config).reachable;
    return {
      alias: withheldAnalysisAliases(def, config, reachable),
      currency: withheldCurrencies(def, config, reachable),
      condition: withheldMetricConditions(def, config, reachable),
    };
  });
  return {
    config: questions[0],
    withholdsAlias: alias => judged.some(each => each.alias(alias)),
    hidesCurrency: alias => judged.some(each => each.currency(alias)),
    unsaid: column => judged.some(each => each.condition(column)),
  };
}

/**
 * Projects an `AnalysisViewRuntime` into a {@link ProjectedAnalysisView}.
 * @experimental
 */
export function projectAnalysisView(
  runtime: AnalysisViewRuntime,
  options: ProjectViewOptions = {},
): ProjectedAnalysisView {
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const def = runtime.definition;
  const cap = def.analysis;
  const scope = cap ? analysisScope(def, cap, draft) : null;
  const withholds = withheldInView(def);
  const withholdsPath = withheldOrUnnamed(def);
  const appliedFilterSummary = conditionLines(
    def.fields,
    snap.applied.filter,
    runtime.kinds,
    field =>
      withholds(field) || options.withheldScope?.has(field.name) === true,
  );
  const lockedScopeFilterSummary = scopeLines(runtime, options.withheldScope);
  const elements = (draft.elements ?? []).map((element, index) => {
    const elFields = scope?.elements[index]
      ? [...scope.elements[index].fields.values()]
      : [];
    return {
      path: element.path,
      filterSummary: conditionLines(
        elFields,
        element.filter,
        runtime.kinds,
        withholds,
      ),
    };
  });
  const title = options.engine
    ? safeViewTitle(runtime, options.engine)
    : snap.title;
  return {
    kind: 'analysis',
    title,
    appliedFilterSummary,
    lockedScopeFilterSummary,
    elements,
    metrics: maskMetrics(draft.metrics, withholdsPath),
    having: maskHaving(draft, withholdsPath),
    withholds,
    withholdsPath,
    withholdsAlias: withheldInAnswer(runtime).withholdsAlias,
    maskLabel: maskMetricLabel,
  };
}

const DESCRIBED_ANEW =
  'is on a dashboard whose data has described itself anew since it was opened';

/**
 * Projects a `DashboardRuntime` into a {@link ProjectedDashboardView}.
 * @experimental
 */
export function projectDashboardView(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): ProjectedDashboardView {
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const anew = isDescribedAnew(runtime, engine) ? DESCRIBED_ANEW : null;
  const withholds = anew ? () => true : withheldOnBoard(runtime, engine);
  const filterValues = maskBoardFilterValues(runtime, engine, withholds);
  const runtimeFieldsByName = new Map(
    runtime.fields.map(field => [field.name, field]),
  );
  const filters: ProjectedDashboardFilter[] = draft.fields.map(field => {
    const runtimeField = runtimeFieldsByName.get(field.name) ?? field;
    return {
      name: field.name,
      value: filterValues[field.name] ?? null,
      withheldReason:
        anew ?? withheldFilterReason(runtimeField, runtime, engine),
      hiddenReason: anew ?? hiddenFilterReason(runtimeField, runtime, engine),
    };
  });
  const fixedScopeSummary = conditionLines(
    runtime.fields,
    draft.fixed,
    runtime.kinds,
    withholds,
  );
  return {
    kind: 'dashboard',
    title: snap.title,
    filterValues,
    filters,
    fixedScopeSummary,
    withholds,
  };
}

/**
 * Projects any active surface binding (`record`, `analysis`, or `dashboard`)
 * into a {@link ProjectedViewSnapshot} at the single assistant-facing boundary.
 *
 * @experimental
 */
export function projectForAssistant(
  binding: SurfaceToolBinding,
  options: Omit<ProjectViewOptions, 'engine'> = {},
): ProjectedViewSnapshot {
  if (binding.kind === 'record') {
    return projectRecordView(binding.runtime, {
      ...options,
      engine: binding.engine,
    });
  }
  if (binding.kind === 'analysis') {
    return projectAnalysisView(binding.runtime, {
      ...options,
      engine: binding.engine,
    });
  }
  return projectDashboardView(binding.runtime, binding.engine);
}

/** Returns the assistant-safe title of any registered surface binding. */
export function projectedSurfaceTitle(binding: SurfaceToolBinding): string {
  return binding.kind === 'dashboard'
    ? binding.runtime.getSnapshot().title
    : safeViewTitle(
        binding.runtime as ViewRuntime<DataViewConfig>,
        binding.engine,
      );
}

export {
  isWithheldToken,
  withheldSafeError,
  type WithheldToken,
} from './withheldConditions.js';
