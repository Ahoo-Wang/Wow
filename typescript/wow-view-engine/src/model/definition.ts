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
  DatasetAccessDescriptor,
  SemanticMetricDescriptor,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AggregationDatePartName,
  AggregationDateUnitName,
  AggregationFunctionName,
  AggregationGroupTypeName,
  DateDiffUnitName,
  AnalysisMetric,
} from './analysis.js';
import type { FieldDefinition } from './field.js';
import type { Issue } from './issue.js';
import type {
  RecordViewConfig,
  RecordPagingMode,
  RecordLayout,
} from './record.js';
import type { ViewConfig } from './config.js';
import { AggregationMetricTypes } from './wire.js';

/**
 * What a dataset offers. Definitions are code: they come from the Wow
 * aggregate's query schema and ship with the application, so they may use the
 * Wow enums directly.
 */
export type ViewDefinition = DataViewDefinition | DashboardDefinition;

/**
 * The names this release understands in a definition's `requires`: none, as
 * for a config's (`VIEW_CONFIG_FEATURES`).
 */
export const VIEW_DEFINITION_FEATURES: ReadonlySet<string> = new Set();

/**
 * A data view's definition: its source, fields, capabilities and the views it
 * ships.
 */
export interface DataViewDefinition {
  /** Must not contain ':': system view ids are composed with it. */
  id: string;
  title: string;
  /**
   * The features whoever reads this definition has to understand, by name,
   * for one that is kept as JSON. A release that does not know one of them
   * refuses the definition whole (`definition.requires.unsupported`), as
   * `ViewConfigBase.requires` does a config. Left out or empty, it asks for
   * none.
   */
  requires?: readonly string[];
  /**
   * What one record is, as a reader counts them: 「订单」, 「客户」,
   * 「定价事件」. The analysis says it as its counting unit (「计数单位：订单」)
   * where nothing is expanded. The title names the dataset — 「事件流分析台」
   * — and read there it counted consoles (2026-09-23 audit); left out, the
   * unit is the catalogue's word for a record.
   */
  recordNoun?: string;
  kind: 'data';
  /** Key passed to `resolveSource`. */
  source: string;
  fields: FieldDefinition[];
  /**
   * The groups a picker lists fields under, in this order, each naming the
   * fields it holds. A field no group names is listed before them all. A
   * group naming a field the definition does not declare, or one another
   * group already names, is a definition error, so a typo is caught at
   * admission rather than shown as a field gone missing.
   */
  fieldGroups?: FieldGroupDefinition[];
  record?: RecordCapability;
  analysis?: AnalysisCapability;
  /** System views declared in code; they deploy with the definition. */
  views?: SystemView[];
  /**
   * The moment a record is read as happening at, when something reads the
   * records over a span of time: a board's time filter reaches a panel
   * over this definition through it, unless the panel is wired to the
   * filter already or says it reads whole (`DashboardViewPanel
   * .ignoresTime`), and a system view may name another
   * (`SystemView.timeField`). A date field of the definition's own; left
   * out, nothing is timed by default.
   */
  timeField?: string;
  /**
   * What building the definition from its source's descriptor found
   * (`defineView`), and against which snapshot: a field the descriptor
   * does not list, a capability asked beyond what it offers. Admission
   * says it with the rest (`validateDefinition`); a definition written in
   * full by hand has none.
   */
  described?: DefinitionDescribed;
  /**
   * Predefined business metrics (KPIs) carried from a dataset descriptor's
   * top-level `metrics` array (distinct from `analysis.metrics`).
   */
  metrics?: readonly SemanticMetricDescriptor[];
  /**
   * Caller-scoped row and column access summary carried from a dataset
   * descriptor's top-level `access` object so surfaces can gently show active
   * scoping and masking via an info strip.
   */
  access?: DatasetAccessDescriptor;
  /**
   * What narrowing this definition to its source's capability descriptor
   * took away, and against which version (capabilities.md): written by the
   * engine on the definition a view runs on, never by a definition in code.
   * A control reads it to say why it offers what it offers — a phrase
   * search the source only matches as words says so in its placeholder.
   */
  narrowing?: DefinitionNarrowing;
}

/** What `defineView` found; see `DataViewDefinition.described`. */
export interface DefinitionDescribed {
  /** The version of the descriptor snapshot the definition was built from. */
  version: string;
  findings: readonly Issue[];
  /**
   * The capabilities the host left to the source (host-integration.md 3,
   * D67): what a path sorts and aggregates by depends on the store, and the
   * snapshot is one store's word. The definition carries the snapshot's —
   * what a source with no descriptor of its own runs on — and narrowing
   * against a source's descriptor (`narrowDefinition`, the one place that
   * reads it) fills these from that descriptor instead: the host's
   * narrowing within whatever that source grants. A definition written by
   * hand has none, and only narrows.
   */
  open?: OpenCapabilities;
}

/** What a `defineView` definition leaves to its source; see `DefinitionDescribed.open`. */
export interface OpenCapabilities {
  /** The root fields whose sort the host did not turn off. */
  sort: readonly string[];
  /**
   * The fields whose comparisons the host did not narrow, by path (an
   * entry's as `array.field`): the snapshot's are written on them, for a
   * source with no descriptor, and a source's descriptor says its own.
   */
  operators: readonly string[];
  /** The analyses, unless the host offers none. */
  analysis?: {
    spec: AnalysisSpec;
    /** Each root field that analyses, with the host's narrowing of it. */
    fields: Readonly<Record<string, FieldAnalysisSpec>>;
    /** Each array's entries that analyse, by the array's path and the entry field. */
    elements: Readonly<
      Record<string, Readonly<Record<string, FieldAnalysisSpec>>>
    >;
  };
}

/**
 * How one field analyses, as a host narrows it (`defineView`): each member
 * given is a subset of what the path offers, each left out is whatever the
 * source grants.
 */
export interface FieldAnalysisSpec {
  groups?: AggregationGroupTypeName[];
  functions?: AggregationFunctionName[];
  dateUnits?: AggregationDateUnitName[];
  dateParts?: AggregationDatePartName[];
  any?: boolean;
  distinctCount?: boolean;
  percentile?: boolean;
  firstLast?: boolean;
  expressionInput?: boolean;
  missingKey?: boolean;
  inMetricFilter?: boolean;
  steps?: boolean;
}

/**
 * The analyses a host offers, narrowed from what the model grants.
 */
export interface AnalysisSpec {
  count?: boolean;
  expressions?: boolean;
  having?: boolean;
  dateDiffUnits?: DateDiffUnitName[];
  limits?: AnalysisLimits;
  /**
   * Whether a dimension of a config that expands elements may name a root
   * field, where the source offers it (`analysis.rootGroups`, Wow 9.9).
   */
  rootGroups?: boolean;
}

/** What one narrowing found; see `DataViewDefinition.narrowing`. */
export interface DefinitionNarrowing {
  /** The descriptor's version the definition was narrowed against. */
  version: string;
  findings: readonly Issue[];
  /**
   * Each field the definition named by an alias, by that alias: the path
   * the source answers by (#3519). A config saved under the alias is read
   * under the path (`withCanonicalNames`), and saved under it next time.
   */
  renamed?: Readonly<Record<string, string>>;
  /**
   * Every name of a withheld field that the definition does not withhold it
   * by. Of one its fields or its `access` withhold, the source's aliases,
   * which a record may hold inside another field; of one the source alone
   * marks (`isWithheldField`), its path too: the definition does not name it,
   * or names it where the source has none.
   *
   * @experimental
   */
  withheld?: readonly string[];
  /**
   * The paths declared non-null (`FieldDescriptor.nullable: false`) where the
   * source grants no presence check, an element's field by its full path:
   * every record holds a value there, and a test for `null` is refused. One
   * declared so that takes such a check may read `null`, as a masked column
   * does, and one that takes no operator at all proves nothing; neither is
   * here. Any other may be empty: `FieldDefinition.operators` lacking
   * `IS_NULL` does not say that it is not. Absent where there is none.
   *
   * @experimental
   */
  nonNull?: readonly string[];
  /**
   * The paths not proven to hold a value (`nonNull`) that the source takes no
   * `IS_NULL` or no `IS_NOT_NULL` at, as one that turns its expensive operators
   * off does at every such path: nothing can be asked of the records that lack
   * a value there. A path that takes both is in neither list, whatever it is
   * declared. Named as `nonNull` names them; absent where there is none.
   *
   * @experimental
   */
  presenceDenied?: readonly string[];
}

/** One group of a field picker: a stable id, a label, and its fields in order. */
export interface FieldGroupDefinition {
  id: string;
  label: string;
  /** Names of the definition's root fields, in the order the picker lists them. */
  fields: string[];
}

/** Dashboards own no data; the definition is their catalogue entry. */
export interface DashboardDefinition {
  id: string;
  title: string;
  /** As `DataViewDefinition.requires`. */
  requires?: readonly string[];
  kind: 'dashboard';
  views?: SystemView[];
}

/**
 * A baseline view shipped with the definition. Everyone sees it, nobody
 * overwrites it, anyone may save a copy.
 */
export interface SystemView {
  /** Unique within the definition and free of ':'. */
  id: string;
  title: string;
  config: ViewConfig;
  /**
   * The moment this view reads its records as happening at, where it is
   * not the definition's (`DataViewDefinition.timeField`): 「每日新增失败」
   * counts failures by when they first failed. `null` for a view read
   * whole — the pile as it stands — which a board's time filter does not
   * reach.
   */
  timeField?: string | null;
}

/** Instance ids of code-declared system views start with this segment. */
export const SYSTEM_INSTANCE_ID_PREFIX = 'system';

/** Separator of the composed `system:<definition>:<view>` instance id. */
export const SYSTEM_INSTANCE_ID_SEPARATOR = ':';

/**
 * Instance id of a code-declared system view. Neither part may contain the
 * separator, which `validateDefinition` enforces, so the composition is
 * unambiguous and can be taken apart again.
 */
export function systemInstanceId(definitionId: string, viewId: string): string {
  return [SYSTEM_INSTANCE_ID_PREFIX, definitionId, viewId].join(
    SYSTEM_INSTANCE_ID_SEPARATOR,
  );
}

/** Reads back a composed id, or `null` when the id belongs to a store. */
export function parseSystemInstanceId(
  id: string,
): { definitionId: string; viewId: string } | null {
  const parts = id.split(SYSTEM_INSTANCE_ID_SEPARATOR);
  if (parts.length !== 3 || parts[0] !== SYSTEM_INSTANCE_ID_PREFIX) return null;
  return { definitionId: parts[1], viewId: parts[2] };
}

/** True for any id in the namespace a `ViewStore` must not issue. */
export function isSystemInstanceId(id: string): boolean {
  return id.startsWith(
    `${SYSTEM_INSTANCE_ID_PREFIX}${SYSTEM_INSTANCE_ID_SEPARATOR}`,
  );
}

export interface RecordCapability {
  /** Field holding each row's identity. */
  rowKey: string;
  /**
   * The field a reader names a row by — an order number, an aggregate's id
   * — where the key is an id nobody reads aloud. The row's controls are
   * named after it (「选择 SO-1002」, the 「⋯」 menu, the row's own action
   * button), and an action's sentences say it as `{record}`. Every page
   * fetches it, as `rowFields`. Left out, or blank in a row, the key names
   * the row.
   */
  rowName?: string;
  /** Decides whether the runtime calls `source.paged` or `source.cursor`. */
  paging: RecordPagingMode;
  /**
   * The most rows a paged query may reach: page × size.
   *
   * A search-backed source refuses a page whose window runs past a bound of
   * its own — Wow over Elasticsearch answers 400 once `index × size` passes
   * 10 000 — so a pager that divides the total by the size offers pages the
   * source will not serve. Declared, the pager stops at the last page inside
   * it and says why. Left out, the source has no window. A `paged` source
   * only: a cursor is a position, and has no window to run past.
   */
  maxWindow?: number;
  /**
   * The most fields a view's sort may name, not counting the row key every
   * query ends on. A source bounds how many fields one sort takes; left
   * out, a paged view sorts by as many fields as it has and a cursor view
   * by Wow's cursor bound. It only lowers either (`maxSortFields`); a
   * source's descriptor writes its own bound here (capabilities.md 4.3).
   */
  maxSortFields?: number;
  /**
   * Whether a page must carry a condition: the source counts only what a
   * condition narrows (its descriptor's `COUNT_REQUIRES_FILTER`), and a
   * view without one says 「先添加一个条件」 and sends nothing (Q3).
   */
  requiresFilter?: boolean;
  /**
   * Groups of array fields a sort may name only one of from each: the
   * source cannot order by two independent arrays (its descriptor's
   * `PARALLEL_ARRAY_SORT`, #3515).
   */
  parallelArrays?: string[][];
  layouts: RecordLayout[];
  /**
   * Fields every fetched row carries whatever the view shows, because the
   * host's own code reads them: a row action that offers "retry" only while
   * `state.isRetryable`, a bulk action, a custom cell.
   *
   * A page asks its source for the fields the view shows and no more
   * (`recordProjection`), so a row handed to an action holds its row key,
   * its visible columns, its card fields and its sort — not the document.
   * What the host reads beyond that is said here, once, beside the fields it
   * names: each must be a declared field a row holds, which admission checks.
   * There is no "fetch everything when there are actions": the document is
   * what made a page of failed executions 808 KB.
   */
  rowFields?: string[];
  defaults?: Partial<RecordViewConfig>;
}

/**
 * What a definition lets an analysis ask for: counting, the fields and how each
 * groups and aggregates, derived expressions, having, windows and the limits.
 */
export interface AnalysisCapability {
  count: boolean;
  fields: AggregationFieldCapability[];
  /** Expandable array paths: element fields and their aggregations. */
  elements?: AnalysisElementCapability[];
  /** Allows BINARY expressions and DERIVED metrics. */
  expressions?: boolean;
  having?: boolean;
  /**
   * The metric types 「只保留」 may compare, when `having` is on. Left out,
   * every one; a source's descriptor writes its own here.
   */
  havingMetrics?: AnalysisMetric['type'][];
  /**
   * Whether the result rows may be ordered by a metric. Left out, they may;
   * a source that orders groups only by their keys says `false`.
   */
  metricSort?: boolean;
  /**
   * Whether a date dimension may fill its empty buckets (`dense`). Left
   * out, it may.
   */
  dense?: boolean;
  /**
   * The metric types the source estimates rather than computes exactly: a
   * column of one wears 「≈」 and a boxplot says its quartiles are
   * approximate. Left out, `DEFAULT_APPROXIMATE_METRICS` — Wow estimates
   * percentiles on every store it ships with; a source's descriptor writes
   * its own list here (`analysis.approximate`).
   */
  approximate?: AnalysisMetric['type'][];
  /**
   * The field a `FIRST` / `LAST` metric at the root is ordered by when it
   * names none: the model's event time, as the descriptor says
   * (`analysis.firstLastOrderBy`). Left out, the source's own default —
   * the metric is sent without an `orderBy`.
   */
  firstLastOrderBy?: string;
  /**
   * The units a time between two moments (`DATE_DIFF`, N3) may be measured
   * in, when `expressions` is on. Left out, every one
   * (`ANALYSIS_DATE_DIFF_UNITS`); empty, none. A descriptor writes its own
   * `analysis.dateDiffUnits` here — empty where the entry turns computed
   * expressions off.
   */
  dateDiffUnits?: DateDiffUnitName[];
  /**
   * The window functions the source computes over every group (D87), as its
   * descriptor says (`analysis.windows`). Left out, none: running lines are
   * computed over the rows that came back, as before.
   */
  windows?: WindowFunctionName[];
  /**
   * Whether a dimension of a config that expands elements may name a root
   * field, grouping the elements by a field of the record they belong to, as
   * the descriptor says (`analysis.rootGroups`, Wow 9.9). Left out, no: such
   * a dimension stands outside the counting unit.
   */
  rootGroups?: boolean;
  /**
   * Whether the source leaves the groups of few records out of its answers,
   * as its descriptor says (`analysis.hidesGroups`: a dataset policy's
   * minimum group count). A group the rows lack is then not known to have had
   * no records, and is drawn as not known, never as 0. Left out, it leaves
   * none out.
   */
  hidesGroups?: boolean;
  limits?: AnalysisLimits;
}

/**
 * A window function of Wow's derived expressions.
 */
export type WindowFunctionName = WindowFunction;

/**
 * What a source estimates when nobody said otherwise: percentiles, which
 * Wow computes approximately on every store it ships with.
 */
export const DEFAULT_APPROXIMATE_METRICS: readonly AnalysisMetric['type'][] = [
  AggregationMetricTypes.PERCENTILE,
];

/**
 * Whether a result column is estimated: what the projection said
 * (`approximate`), else whether its function is one of the defaults.
 */
export function isApproximate(column: {
  approximate?: boolean;
  function?: string;
}): boolean {
  return (
    column.approximate ??
    (column.function !== undefined &&
      (DEFAULT_APPROXIMATE_METRICS as readonly string[]).includes(
        column.function,
      ))
  );
}

/** The metric types a capability says its source estimates. */
export function approximateMetrics(
  capability: Pick<AnalysisCapability, 'approximate'> | undefined,
): readonly AnalysisMetric['type'][] {
  return capability?.approximate ?? DEFAULT_APPROXIMATE_METRICS;
}

/**
 * How an element's fields may be aggregated. The path names a field that
 * declares `elements`; what those elements hold is declared there, and only
 * the aggregation capability is analysis's to state.
 */
export interface AnalysisElementCapability {
  path: string;
  aggregations: AggregationFieldCapability[];
}

/**
 * How one field may be aggregated; shared by root and element fields.
 */
export interface AggregationFieldCapability {
  /**
   * The field this aggregates, named as its declaration names it: a root
   * field by its own name, an element field by its name within the element.
   * A *config* refers to an element field as `path.field`, because it points
   * at one from outside; a capability sits beside the path already.
   */
  field: string;
  groups: AggregationGroupTypeName[];
  functions: AggregationFunctionName[];
  dateUnits?: AggregationDateUnitName[];
  /**
   * The calendar parts a `DATE_PART` dimension may take (the weekday, the
   * hour…), when `groups` lists `DATE_PART`. Left out, every one
   * (`ANALYSIS_DATE_PARTS`): unlike a unit, a part says nothing of how many
   * groups come back — at most 31 — so there is nothing to hold back by
   * default. A descriptor narrows it to its `analysis.dateParts`.
   */
  dateParts?: AggregationDatePartName[];
  any?: boolean;
  distinctCount?: boolean;
  percentile?: boolean;
  /**
   * Whether a `FIRST` / `LAST` metric (期初值／期末值) may read its value —
   * a single-valued field, as Wow requires. Left out, it may not.
   */
  firstLast?: boolean;
  /**
   * Whether a value dimension on it may keep the records missing a value as
   * a group of their own. Left out, wherever it holds one string
   * (`isSingleStringField`); `false` takes that group away.
   */
  missingKey?: boolean;
  /** Whether a metric's own condition may name it. Left out, it may. */
  inMetricFilter?: boolean;
  /** Whether a formula may take it as an operand. Left out, it may. */
  expressionInput?: boolean;
  /**
   * Whether its values are the steps of one process, in order — an order's
   * status from placed to completed — rather than categories side by side.
   * A funnel over a dimension on it is offered as fitting the result; over
   * any other category it is still drawn, but offered among the other types
   * with why, since a funnel reads its stages as a sequence and a drop from
   * one to the next as a loss (second review R2-P1-5: 「总转化 15.5%（安徽省
   * ／江苏省）」). Left out, it is not.
   */
  steps?: boolean;
}

/**
 * A definition's bounds on an analysis: how many groups, metrics and elements
 * it may hold, and its row limit and default.
 */
export interface AnalysisLimits {
  maxGroups?: number;
  maxMetrics?: number;
  maxElements?: number;
  maxLimit?: number;
  defaultLimit?: number;
}
