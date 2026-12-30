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

import { useCallback, useMemo } from 'react';
import {
  AggregationDateUnits,
  approximateMetrics,
  dateDiffUnitsOf,
  overlaid,
  WindowFunctions,
} from '../model/index.js';
import type {
  WindowFunctionName,
  FieldGroupDefinition,
  FilterTree,
  DateDiffUnitName,
  AggregationDateUnitName,
  AnalysisElement,
  AnalysisGroup,
  AnalysisHavingExpression,
  AnalysisTop,
  AnalysisMetric,
  AnalysisSort,
  AnalysisViewConfig,
  ChartSpec,
  ChartType,
  FieldDefinition,
  Issue,
} from '../model/index.js';
import {
  analysisScope,
  limitBounds,
  withoutLevelsFrom,
  elementFilterFields,
  withLevel,
  fitChartSlots,
  switchChartType,
  havingRows,
  levelLabel,
  metricMeasures,
  momentMetrics,
  nextLevel,
  withElements,
  rangeSpan,
  recommendDateUnit,
  resultSpan,
  type AnalysisLimitBounds,
  type AnalysisScope,
  type HavingRow,
} from '../analysis/index.js';
import { allowsMetricFilterField } from '../analysis/metricFilterField.js';
import { isFieldlessKind } from '../model/index.js';
import {
  questionEditing,
  type DropCause,
  type QuestionEditing,
} from './analysisEditing.js';
import { fieldOptions, type AnalysisFieldOption } from './analysisFields.js';
import { openCondition, settleOpenConditions } from './openConditions.js';
import {
  useReshape,
  type DropNotice,
  type MetricRemoval,
} from './useReshape.js';
import type { FieldKindRegistry } from '../filter/index.js';
import type { OptionSource } from '../runtime/index.js';
import type { AnalysisViewRuntime } from '../runtime/viewRuntimeTypes.js';
import { outOfDate } from '../runtime/autoApply.js';
import { comparePending, pendingBesides } from '../runtime/pending.js';
import { storedShapeIssues } from '../runtime/storedConfig.js';
import { useViewRuntime } from './useViewRuntime.js';

const NO_WINDOWS: readonly WindowFunctionName[] = [];

/**
 * What `useAnalysisEditor` answers: the analysis draft's groups, metrics and
 * chart, and the edits on them.
 * @experimental
 */
export interface AnalysisEditorController extends QuestionEditing {
  /**
   * What the latest edit took out beyond what it was asked to, while the
   * draft is still the one that edit made; `null` otherwise. Said with an
   * undo rather than asked before (D71: no confirmation dialog).
   */
  dropped: DropNotice | null;
  /** Puts the question back as it was before the edit `dropped` reports. */
  undoDrop(): void;
  /**
   * Whether the draft is still the one `undoDrop` put back — what lets
   * 「已撤销」 stay said until the next edit, not a render later.
   */
  undone: boolean;
  /** Takes the notice away and keeps the edit. */
  dismissDrop(): void;
  /** Whether the metric at `index` may be removed, and if not, why. */
  metricRemoval(index: number): MetricRemoval;
  /**
   * The expansion chain in force, outermost first (D20 屏 G): the arrays
   * the analysis counts inside. Empty when it counts records.
   */
  elements: AnalysisElement[];
  /** The next level the capability declares beyond the chain, or none. */
  expandable: { path: string; label: string } | null;
  /** Whether the capability declares a chain at all: the slot exists then. */
  expansible: boolean;
  /**
   * What is being counted: the innermost element, else the definition's
   * `recordNoun`; `null` where the definition names none, and a surface
   * says its own word for a record.
   */
  unit: string | null;
  /** The array a level expands, as its field is labelled. */
  elementLabel(index: number): string;
  /** The fields a level's own gate may name. */
  elementFields(index: number): FieldDefinition[];
  /** One level deeper, along the declared chain; re-scopes the question. */
  expand(path: string): void;
  /** Cuts the chain at `index`: that level and every level inside it leave. */
  collapse(index: number): void;
  /** A level's gate on the entries it lets through, or none. */
  setElementFilter(index: number, filter: FilterTree | undefined): void;
  groups: AnalysisGroup[];
  metrics: AnalysisMetric[];
  sort: AnalysisSort[];
  limit: number;
  /**
   * The range 「前 N 组」 may take and the N a blank stands for, from the one
   * `limitBounds` admission reads, so a field can say the bounds Apply is
   * refused by. `{ max: 0, fallback: 0 }` without an analysis capability.
   */
  limitBounds: AnalysisLimitBounds;
  layout: AnalysisViewConfig['layout'];
  chart: ChartSpec;
  totals: boolean;
  /** Issues about the analysis and its chart, not the whole view. */
  issues: Issue[];
  /** Aliases a chart or a sort may reference. */
  aliases: { groups: string[]; metrics: string[] };
  /**
   * The draft's metrics that are moments (`momentMetrics`) — the earliest or
   * the latest of a date — by alias: read in the table and on a card, never
   * measured by a mark, compared by 「只保留」 or calculated with.
   */
  moments: ReadonlySet<string>;
  /** What the definition allows, already expanded for configured elements. */
  fields: AnalysisFieldOption[];
  /** The picker groups the definition declares. */
  fieldGroups: readonly FieldGroupDefinition[];
  countable: boolean;
  /**
   * The window functions the source computes over every group (D87–D89):
   * the computed lines and the per-group top N it may take on. Empty where
   * the descriptor lists none.
   */
  windows: readonly WindowFunctionName[];
  /**
   * True while the rows on screen answer an older question than the one
   * being asked: the runtime is about to run the draft on its own
   * (`autoApplyDue`), or has sent it and the answer is on its way
   * (`answeringAnew`) — however slow it is. The result is drawn faded rather
   * than cleared, because a blank in between reads as a failure.
   */
  stale: boolean;
  /** Whether 「只保留」 exists here: the capability declares `having`. */
  havingAllowed: boolean;
  /**
   * Whether 「每个〈维度〉只留前 N 个」 (D89) exists here: the source ranks
   * (`windows` lists `RANK`) and keeps groups (`having`).
   */
  topAllowed: boolean;
  /** The per-group top N the draft keeps, if any. */
  top: AnalysisTop | undefined;
  /**
   * The per-group top N the rows on screen ran under, read like
   * `ranHaving`: groups it left out are not groups without data.
   */
  ranTop: AnalysisTop | undefined;
  /** Whether a formula or a derived metric may be written: `expressions`. */
  expressionsAllowed: boolean;
  /**
   * The metric types 「只保留」 may compare (`havingMetrics`); `null` where
   * the capability names none, which is every type.
   */
  havingMetrics: readonly string[] | null;
  /**
   * The field an opening or closing value (FIRST / LAST) at the root is
   * ordered by when it names none (`firstLastOrderBy`, the model's event
   * time); `null` where the capability does not say.
   */
  firstLastOrderBy: string | null;
  /**
   * The units a time between two moments may be measured in
   * (`dateDiffUnitsOf`); empty where the capability offers no computed
   * expressions, which takes 「两个时刻之差」 away.
   */
  dateDiffUnits: readonly DateDiffUnitName[];
  /** Whether the rows may be ordered by a metric (`metricSort`). */
  metricSortAllowed: boolean;
  /** Whether a date dimension may fill its empty buckets (`dense`). */
  denseAllowed: boolean;
  /**
   * The metric types the source estimates (`approximateMetrics`): a metric
   * of one is named with 「≈」 wherever it is mentioned.
   */
  approximate: readonly string[];
  /**
   * 「只保留」 as rows of one comparison each, or `null` when the stored
   * having is a shape the rows cannot say.
   */
  having: HavingRow[] | null;
  /**
   * The 「只保留」 the rows on screen ran under — the result's config, not
   * the draft — or `undefined` when nothing ran or it kept every group. The
   * result's reading says it (`AnalysisToolbar`): a saved view opens with
   * the tray folded, and groups missing from the table with nothing on
   * screen saying why read as groups with no data.
   */
  ranHaving: AnalysisHavingExpression | undefined;
  /**
   * The fields a metric's own condition may name (D20 屏 H): the scalar
   * fields of the analysis scope — never a search, an array or an element
   * match, which Wow refuses in metric position — as the range's editor
   * names them, so the condition is built of the same pills.
   */
  conditionFields: readonly FieldDefinition[];
  /** The kinds those fields are read by; absent without a runtime. */
  kinds: FieldKindRegistry | undefined;
  /** Candidates for a remote value editor, as the range's editor has them. */
  optionSource?(remote: string): OptionSource | null;
  /**
   * True while the draft says something the last Run did not (D17-6): the
   * groups, metrics, sort, limit, chart and totals all wait for Run, and a
   * Run that was refused leaves them waiting. The same reading as the filter
   * editor's `pending` — both buttons run the whole draft.
   */
  pending: boolean;

  /**
   * The granularity a new time dimension on this field starts at (K4): read
   * off the applied range's conditions on the field, failing that off the
   * buckets a result already has on it, else the field's first unit.
   */
  dateUnitFor(field: AnalysisFieldOption): AggregationDateUnitName;
  setSort(sort: AnalysisSort[]): void;
  /**
   * Sets the sort and runs it now — unless something else in the draft is
   * waiting for Apply. A press on a result header asks to see *this* result
   * in another order; running would apply the other edits too (a range
   * condition not yet applied, a dimension added in the tray), which is not
   * that gesture's to do. Then the sort joins them, the pending dot shows,
   * and Apply runs them together — the rule the metric card's whole
   * (`useAnalysisResult`) keeps. Whether it ran is returned.
   */
  sortNow(sort: AnalysisSort[]): boolean;
  /**
   * Makes `gesture`'s edit and runs it now — unless something else in the
   * draft was already waiting for Apply, which `sortNow`'s rule keeps for
   * Apply: the edit then joins it and the pending dot shows. For a control
   * whose press asks for a result (the totals switch, 「按币种分组」) and
   * is not the analyst's Apply (#9951). Whether it ran is returned.
   */
  editNow(gesture: () => void): boolean;
  setLimit(limit: number): void;
  /** A redraw of the same rows, never a run; nor does it count as pending. */
  setLayout(layout: AnalysisViewConfig['layout']): void;
  setChartType(type: ChartType): void;
  updateChart(patch: Partial<ChartSpec>): void;
  setTotals(totals: boolean): void;
  /** Runs the draft, the condition blocks open over it settled first. */
  submit(): void;
  /**
   * Registers an open condition block's settle against this editor's
   * runtime, for every press that runs or stores the draft to call first
   * (`openConditions.ts`, #7918); the result unregisters it.
   */
  openCondition(settle: () => void): () => void;
  /** Auto-refresh pauses between these two, so typing is never interrupted. */
  focus(): void;
  blur(): void;
}

const EMPTY_CHART: ChartSpec = { type: 'bar' };
const NO_MOMENTS: ReadonlySet<string> = new Set();

/**
 * Editing of an analysis draft: what to group by, what to measure, and how to
 * draw it.
 *
 * What may be grouped or measured comes from the definition's capability
 * rather than from the field list, because a backend that cannot sum a column
 * should not be offered the option.
 */
const EMPTY_GROUPS: readonly FieldGroupDefinition[] = [];
const NO_LIMIT_BOUNDS: AnalysisLimitBounds = { max: 0, fallback: 0 };

/** @experimental */
export function useAnalysisEditor(
  runtime: AnalysisViewRuntime | null,
): AnalysisEditorController {
  const state = useViewRuntime(runtime);
  // A draft whose skeleton does not hold is the stored data admission
  // refused, not an analysis (#9068): the editor offers what it offers with
  // none open, and the runtime's issues say which view and why (#9145).
  const draft = state?.draft;
  const config = useMemo(
    () => (draft && storedShapeIssues(draft).length === 0 ? draft : undefined),
    [draft],
  );

  // Without an analysis open there are no fields and no capabilities; the
  // controller then reports an empty scope rather than editing something
  // that is not there.
  const definition = runtime?.definition;
  const capability = definition?.analysis;
  const scope = useMemo<AnalysisScope | null>(
    () =>
      definition && capability
        ? analysisScope(definition, capability, config)
        : null,
    [definition, capability, config],
  );

  const edit = useCallback(
    (patch: Partial<AnalysisViewConfig>) => runtime?.edit(patch),
    [runtime],
  );
  // The chart fitted to a shape, with what its metrics are read against the
  // scope of that shape, because a change to the expansion chain moves the
  // fields a metric summarises: which are moments, and what each measures.
  const fitTo = useCallback(
    (
      chart: ChartSpec,
      shape: Pick<AnalysisViewConfig, 'groups' | 'metrics' | 'elements'>,
    ) => {
      if (!definition || !capability)
        return fitChartSlots(chart, shape.groups, shape.metrics);
      const { fields } = analysisScope(definition, capability, shape);
      return fitChartSlots(
        chart,
        shape.groups,
        shape.metrics,
        momentMetrics(shape.metrics, fields),
        metricMeasures(shape.metrics, fields),
      );
    },
    [definition, capability],
  );
  const moments = useMemo(
    () =>
      config && scope
        ? momentMetrics(config.metrics, scope.fields)
        : NO_MOMENTS,
    [config, scope],
  );

  /** Reads the live draft, so several edits in one event compose. */
  const change = useCallback(
    (update: (current: AnalysisViewConfig) => Partial<AnalysisViewConfig>) => {
      if (!runtime) return;
      const current = runtime.getSnapshot().draft;
      if (current.kind !== 'analysis') return;
      runtime.edit(update(current));
    },
    [runtime],
  );

  const { reshape, dropped, undone, undoDrop, dismissDrop, metricRemoval } =
    useReshape({ runtime, draft: state?.draft, config, change, fitTo });

  const fields = useMemo<AnalysisFieldOption[]>(
    () => (scope ? fieldOptions(scope, runtime?.kinds) : []),
    [scope, runtime],
  );

  const dateUnitFor = useCallback(
    (field: AnalysisFieldOption): AggregationDateUnitName => {
      const applied = state?.applied;
      const result = state?.result;
      if (!runtime || !applied)
        return field.dateUnits[0] ?? AggregationDateUnits.DAY;
      const { timeZone } = runtime.environment;
      const span =
        rangeSpan(
          applied.filter,
          field.field,
          runtime.environment.now(),
          timeZone,
        ) ??
        (result?.config.kind === 'analysis' && result.data.kind === 'analysis'
          ? resultSpan(
              result.data.view.rows,
              result.config.groups,
              field.field,
              timeZone,
            )
          : null);
      return recommendDateUnit(span, field.dateUnits);
    },
    [runtime, state],
  );

  const groups = config?.groups ?? [];
  const metrics = config?.metrics ?? [];
  const elements = useMemo(() => config?.elements ?? [], [config?.elements]);
  const elementLabel = useCallback(
    (index: number): string =>
      scope && definition ? levelLabel(definition, scope, index) : '',
    [scope, definition],
  );
  const expandable = useMemo(
    () =>
      scope && definition
        ? (nextLevel(definition, scope, elements) ?? null)
        : null,
    [scope, definition, elements],
  );
  const rescope = useCallback(
    (next: AnalysisElement[], cause: DropCause) =>
      reshape(
        current =>
          definition && capability
            ? withElements(current, next, definition, capability)
            : undefined,
        cause,
      ),
    [reshape, definition, capability],
  );
  const conditionFields = useMemo<FieldDefinition[]>(() => {
    if (!scope || !runtime) return [];
    return [...scope.fields.values()].filter((field: FieldDefinition) => {
      const kind = runtime.kinds.get(field.kind);
      return (
        kind !== undefined &&
        kind.scalar !== false &&
        !isFieldlessKind(field.kind, kind) &&
        // Only fields admitted for metric conditions (`allowsMetricFilterField`).
        allowsMetricFilterField(definition, scope, field.name)
      );
    });
  }, [definition, scope, runtime]);

  const editing = useMemo(
    () => questionEditing({ reshape, edit, scope }),
    [reshape, edit, scope],
  );

  return {
    dropped,
    undoDrop,
    undone,
    dismissDrop,
    metricRemoval,
    elements,
    expandable,
    expansible: (scope?.declaredChain.length ?? 0) > 0,
    unit:
      elements.length > 0
        ? elementLabel(elements.length - 1)
        : (definition?.recordNoun ?? null),
    elementLabel,
    elementFields: useCallback(
      // A search asks nothing of an expansion (Wow refuses `SEARCH` in
      // an element's gate), so it is not offered there.
      (index: number) =>
        scope
          ? elementFilterFields(scope, index).filter(
              field => field.kind !== 'search',
            )
          : [],
      [scope],
    ),
    expand: useCallback(
      (path: string) =>
        rescope(withLevel(elements, path), {
          kind: 'expand',
          name:
            expandable?.path === path
              ? expandable.label
              : elementLabel(elements.length),
        }),
      [rescope, elements, expandable, elementLabel],
    ),
    collapse: useCallback(
      (index: number) =>
        rescope(withoutLevelsFrom(elements, index), {
          kind: 'collapse',
          name: elementLabel(index),
        }),
      [rescope, elements, elementLabel],
    ),
    setElementFilter: useCallback(
      (index: number, filter: FilterTree | undefined) =>
        change(current => ({
          elements: (current.elements ?? []).map((element, at) =>
            at !== index ? element : overlaid(element, { filter }),
          ),
        })),
      [change],
    ),
    groups,
    metrics,
    sort: config?.sort ?? [],
    limit: config?.limit ?? 0,
    limitBounds: useMemo(
      () =>
        capability && runtime
          ? limitBounds(capability, runtime.limits)
          : NO_LIMIT_BOUNDS,
      [capability, runtime],
    ),
    layout: config?.layout ?? 'table',
    chart: config?.chart ?? EMPTY_CHART,
    totals: config?.table.totals === true,
    issues: (state?.issues ?? []).filter(
      found =>
        found.code.startsWith('analysis.') || found.code.startsWith('chart.'),
    ),
    aliases: {
      groups: groups.map(group => group.alias),
      metrics: metrics.map(metric => metric.alias),
    },
    moments,
    fields,
    fieldGroups: definition?.fieldGroups ?? EMPTY_GROUPS,
    countable: capability?.count === true,
    windows: capability?.windows ?? NO_WINDOWS,
    stale: state ? outOfDate(state, runtime?.scopeFilter) : false,
    havingAllowed: capability?.having === true,
    topAllowed:
      capability?.having === true &&
      (capability.windows ?? []).includes(WindowFunctions.RANK),
    top: config?.top,
    ranTop:
      state?.result?.config.kind === 'analysis'
        ? state.result.config.top
        : undefined,
    expressionsAllowed: capability?.expressions === true,
    havingMetrics: capability?.havingMetrics ?? null,
    firstLastOrderBy: capability?.firstLastOrderBy ?? null,
    dateDiffUnits: dateDiffUnitsOf(capability),
    metricSortAllowed: capability?.metricSort !== false,
    denseAllowed: capability?.dense !== false,
    approximate: approximateMetrics(capability),
    having: havingRows(config?.having),
    ranHaving:
      state?.result?.config.kind === 'analysis'
        ? state.result.config.having
        : undefined,
    conditionFields,
    kinds: runtime?.kinds,
    ...(runtime ? { optionSource: runtime.optionSource.bind(runtime) } : {}),
    dateUnitFor,
    pending: state
      ? comparePending(state.draft, state.applied, state.issues).pending
      : false,

    ...editing,
    setSort: useCallback((sort: AnalysisSort[]) => edit({ sort }), [edit]),
    sortNow: useCallback(
      (sort: AnalysisSort[]) => {
        if (!runtime) return false;
        const { draft, applied, issues } = runtime.getSnapshot();
        if (draft.kind !== 'analysis' || applied.kind !== 'analysis')
          return false;
        // What waits besides the sort: a sort edited in the tray and not
        // yet run — which this one replaces — does not hold it back. The
        // record table's writes keep the same rule (`pendingBesides`).
        const others = pendingBesides({ draft, applied, issues }, { sort });
        runtime.edit({ sort });
        if (others) return false;
        runtime.apply();
        return true;
      },
      [runtime],
    ),
    editNow: useCallback(
      (gesture: () => void) => {
        if (!runtime) return false;
        const { draft, applied, issues } = runtime.getSnapshot();
        const waiting = comparePending(draft, applied, issues).pending;
        gesture();
        if (waiting) return false;
        runtime.apply();
        return true;
      },
      [runtime],
    ),
    setLimit: useCallback((limit: number) => edit({ limit }), [edit]),
    // A redraw, not a run: the result's rows are drawn as a table or as a
    // chart from the same answer (`ANALYSIS_PRESENTATION_MEMBERS`). Under
    // the table the chart is not judged (D20), so the one it saved may name
    // slots of an older shape; turning to it fits it to the shape in force,
    // which keeps every slot that still names something. A shape no chart
    // draws is drawn as the table, and the kernel says so (`chart.as-table`).
    setLayout: useCallback(
      (layout: AnalysisViewConfig['layout']) =>
        change(current =>
          layout === 'chart' && current.layout !== 'chart'
            ? { layout, chart: fitTo(current.chart, current) }
            : { layout },
        ),
      [change, fitTo],
    ),
    setChartType: useCallback(
      (type: ChartType) =>
        // The new type's family sub-object is built from the groups and
        // metrics in force, because a type without one is `chart.family.missing`
        // and draws nothing; every other family is carried over, so switching
        // type and back returns to the settings that family had.
        change(current => ({
          chart: fitTo(switchChartType(current.chart, type), current),
        })),
      [change, fitTo],
    ),
    updateChart: useCallback(
      // A member given as `undefined` is taken out, as `edit` takes out a
      // config's: the value labels set back to 「自动」 left the view
      // unsaved otherwise.
      (patch: Partial<ChartSpec>) =>
        change(current => ({ chart: overlaid(current.chart, patch) })),
      [change],
    ),
    setTotals: useCallback(
      (totals: boolean) =>
        change(current => ({ table: { ...current.table, totals } })),
      [change],
    ),
    submit: useCallback(() => {
      settleOpenConditions(runtime);
      runtime?.apply();
    }, [runtime]),
    openCondition: useCallback(
      (settle: () => void) =>
        runtime ? openCondition(runtime, settle) : () => {},
      [runtime],
    ),
    focus: useCallback(() => runtime?.setEditing(true), [runtime]),
    blur: useCallback(() => runtime?.setEditing(false), [runtime]),
  };
}
