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
  AggregationMetric,
  FilterExpression,
  QueryModelDescriptor,
  SemanticMetricDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  AggregationDateUnits,
  AggregationExpressionTypes,
  AggregationFunctions,
  AggregationGroupTypes,
  AggregationMetricTypes,
  fieldAliasSegment,
  QueryFieldRoles,
  QuerySemanticTypes,
  SortDirections,
  TEMPORAL_FIELD_KIND_IDS,
  text,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type RecordViewConfig,
  type SystemView,
} from '../../model/index.js';
import {
  defaultAnalysisConfig,
  fitChartSlots,
  validateAnalysis,
} from '../../analysis/index.js';
import { admittedAlias } from '../../analysis/validateAliases.js';
import {
  builtinFieldKindRegistry,
  type FieldKindRegistry,
} from '../../filter/index.js';
import { defaultRecordConfig } from '../../record/index.js';
import { defineView, type DefineViewOptions } from './defineView.js';
import { filterExpressionToTree } from './semanticFilter.js';

/** System technical columns folded out of default dataset table views. */
const SYSTEM_COLUMN_NAMES: ReadonlySet<string> = new Set([
  'aggregateId',
  'tenantId',
  'ownerId',
  'spaceId',
  'version',
  'deleted',
  'commitTime',
  'firstEventTime',
  'lastEventTime',
  'aggregate_id',
  'tenant_id',
  'owner_id',
  'space_id',
  'commit_time',
]);

const SYSTEM_ROLES: ReadonlySet<string> = new Set([
  QueryFieldRoles.AGGREGATE_ID,
  QueryFieldRoles.TENANT_ID,
  QueryFieldRoles.OWNER_ID,
  QueryFieldRoles.SPACE_ID,
  QueryFieldRoles.DELETED,
]);

/**
 * Options for {@link synthesizeDefaultDatasetViews}.
 * @experimental
 */
export interface SynthesizeDatasetViewsOptions extends DefineViewOptions {
  /** Pre-built definition to synthesize views against; derived from `descriptor` when omitted. */
  definition?: DataViewDefinition;
}

/**
 * Deterministically synthesizes default system views for a dataset when no
 * saved views exist yet:
 *
 * 1. **Detail record table view** (`detail`): placed first so opening a dataset
 *    in `DatasetWorkbench` / `DataWorkbench` opens the business-column record
 *    table by default (preserving existing table-first expectations while
 *    folding system technical columns such as `tenant_id`, `owner_id`,
 *    `space_id`, `version`, and `deleted` as hidden columns).
 * 2. **Overview trend analysis view** (`overview`): groups by the derived
 *    `timeField` (`DATE_HISTOGRAM`) when available — else by the first
 *    non-system categorical `TERMS` field, else a KPI summary — and measures
 *    the first valid semantic KPI from top-level `descriptor.metrics` (falling
 *    back to the first summable numeric metric or `COUNT`). A KPI that counts
 *    only some records keeps its filter, or is passed over where a view cannot
 *    say that filter whole (`filterExpressionToTree`).
 * @experimental
 */
export function synthesizeDefaultDatasetViews(
  descriptor: QueryModelDescriptor,
  options: SynthesizeDatasetViewsOptions = {},
): SystemView[] {
  const definition =
    options.definition ?? deriveBaseDefinition(descriptor, options);
  const views: SystemView[] = [];
  const detail = synthesizeDetail(descriptor, definition);
  if (detail) {
    views.push({
      id: 'detail',
      title: text('label.dataset.view.detail'),
      config: detail,
    });
  }
  const kinds = options.kinds ?? builtinFieldKindRegistry;
  const overview = synthesizeOverview(descriptor, definition, kinds);
  if (overview) {
    views.push({
      id: 'overview',
      title: text('label.dataset.view.overview'),
      config: overview,
    });
  }
  return views;
}

function deriveBaseDefinition(
  descriptor: QueryModelDescriptor,
  options: DefineViewOptions,
): DataViewDefinition {
  const fields: Record<string, string> = {};
  for (const field of descriptor.fields) {
    if (field.scope === undefined) {
      const label =
        nonBlank(field.title) ?? nonBlank(field.description) ?? field.path;
      fields[field.path] = label;
    }
  }
  const timeField = deriveDatasetTimeField(descriptor, Object.keys(fields));
  const definition = defineView(
    descriptor,
    {
      id: 'dataset',
      source: 'dataset',
      title: 'Dataset',
      ...(timeField ? { timeField } : {}),
      fields,
    },
    options,
  );
  if (descriptor.metrics && descriptor.metrics.length > 0)
    definition.metrics = descriptor.metrics;
  return definition;
}

/**
 * Derives a dataset's primary time field from its descriptor:
 * 1. First visible root field with `role === QueryFieldRoles.EVENT_TIME` and temporal semantic.
 * 2. Else first visible temporal root field supporting `DATE_HISTOGRAM`.
 * 3. Else first visible temporal root field.
 */
export function deriveDatasetTimeField(
  descriptor: QueryModelDescriptor,
  visibleNames: readonly string[],
): string | undefined {
  const visible = new Set(visibleNames);
  const rootFields = descriptor.fields.filter(
    field => field.scope === undefined && visible.has(field.path),
  );
  const isTemporal = (field: (typeof rootFields)[number]) => {
    const type = field.semantic?.type;
    return (
      type === QuerySemanticTypes.TEMPORAL_DATE ||
      type === QuerySemanticTypes.TEMPORAL_EPOCH ||
      type === QuerySemanticTypes.TEMPORAL_FORMATTED
    );
  };
  const eventTime = rootFields.find(
    field => field.role === QueryFieldRoles.EVENT_TIME && isTemporal(field),
  );
  if (eventTime) return eventTime.path;
  const histogramTime = rootFields.find(
    field =>
      isTemporal(field) &&
      field.aggregate?.groups.includes(AggregationGroupTypes.DATE_HISTOGRAM),
  );
  if (histogramTime) return histogramTime.path;
  return rootFields.find(isTemporal)?.path;
}

function synthesizeOverview(
  descriptor: QueryModelDescriptor,
  definition: DataViewDefinition,
  kinds: FieldKindRegistry,
): AnalysisViewConfig | null {
  if (!definition.analysis) return null;
  const base = defaultAnalysisConfig(definition);
  const analysis = definition.analysis;

  const picked =
    pickSemanticMetric(descriptor.metrics, definition, base, kinds) ??
    pickFallbackMetric(definition) ??
    base.metrics[0];
  if (!picked) return null;
  // Both are named after what the dataset calls its fields and KPIs, which
  // need be no alias Wow takes, and may be one name for the two.
  const taken = new Set<string>();
  const aliased = <T extends { alias: string }>(
    one: T,
    fallback: string,
  ): T => {
    const alias = admittedAlias(one.alias, fallback, taken);
    taken.add(alias);
    return alias === one.alias ? one : { ...one, alias };
  };
  const dimension = pickOverviewGroup(descriptor, definition);
  const group = dimension && aliased(dimension, 'overview_group');
  const metric = aliased(picked, 'overview_metric');

  const groups: AnalysisGroup[] = group ? [group] : [];
  const chartType =
    group?.type === AggregationGroupTypes.DATE_HISTOGRAM
      ? 'line'
      : group
        ? 'bar'
        : 'metric';
  return {
    ...base,
    groups,
    metrics: [metric],
    sort:
      group?.type === AggregationGroupTypes.DATE_HISTOGRAM
        ? [{ alias: group.alias, direction: SortDirections.ASC }]
        : group
          ? [{ alias: metric.alias, direction: SortDirections.DESC }]
          : [],
    layout: 'chart',
    chart: fitChartSlots({ type: chartType }, groups, [metric]),
    table: { columns: [] },
    ...(analysis.limits?.defaultLimit
      ? { limit: analysis.limits.defaultLimit }
      : {}),
  };
}

function pickOverviewGroup(
  descriptor: QueryModelDescriptor,
  definition: DataViewDefinition,
): AnalysisGroup | null {
  const capabilities = definition.analysis?.fields ?? [];
  const timeField = definition.timeField;
  if (timeField) {
    const cap = capabilities.find(entry => entry.field === timeField);
    if (cap?.groups.includes(AggregationGroupTypes.DATE_HISTOGRAM)) {
      const units = cap.dateUnits ?? [];
      const unit = units.includes(AggregationDateUnits.DAY)
        ? AggregationDateUnits.DAY
        : (units[0] ?? AggregationDateUnits.DAY);
      return {
        type: AggregationGroupTypes.DATE_HISTOGRAM,
        field: timeField,
        unit,
        alias: fieldAliasSegment(timeField),
      };
    }
  }
  const systemPaths = systemFieldPaths(descriptor);
  const identityPaths = new Set(
    descriptor.fields
      .filter(f => f.scope === undefined && f.role === QueryFieldRoles.IDENTITY)
      .map(f => f.path),
  );
  let fallbackIdentityGroup: AnalysisGroup | null = null;
  for (const field of definition.fields) {
    if (
      systemPaths.has(field.name) ||
      TEMPORAL_FIELD_KIND_IDS.includes(field.kind)
    )
      continue;
    const cap = capabilities.find(entry => entry.field === field.name);
    if (cap?.groups.includes(AggregationGroupTypes.TERMS)) {
      const candidate: AnalysisGroup = {
        type: AggregationGroupTypes.TERMS,
        field: field.name,
        alias: fieldAliasSegment(field.name),
      };
      if (!identityPaths.has(field.name)) return candidate;
      fallbackIdentityGroup ??= candidate;
    }
  }
  return fallbackIdentityGroup;
}

/**
 * The first KPI a view can hold as the dataset declares it: one whose
 * measure and filter it can say, and which the analysis admits as a metric
 * — a field may refuse to be filtered on inside one (`inMetricFilter`).
 */
function pickSemanticMetric(
  metrics: readonly SemanticMetricDescriptor[] | undefined,
  definition: DataViewDefinition,
  base: AnalysisViewConfig,
  kinds: FieldKindRegistry,
): AnalysisMetric | null {
  for (const entry of metrics ?? []) {
    const measure = toAnalysisMetric(entry, definition);
    if (!measure) continue;
    const { filter } = entry.metric as { filter?: FilterExpression };
    const tree = filterExpressionToTree(filter, definition, kinds);
    if (tree === null) continue;
    const metric = tree ? { ...measure, filter: tree } : measure;
    // The alias is settled later, beside the dimension's.
    const asked = { ...metric, alias: 'overview_metric' };
    const refused = validateAnalysis(
      definition,
      { ...base, groups: [], metrics: [asked], sort: [], layout: 'table' },
      kinds,
    ).some(found => found.severity === 'error' && found.path[0] === 'metrics');
    if (!refused) return metric;
  }
  return null;
}

/** What a KPI measures, over every record; its filter is read beside it. */
function toAnalysisMetric(
  entry: SemanticMetricDescriptor,
  definition: DataViewDefinition,
): AnalysisMetric | null {
  const analysis = definition.analysis;
  if (!analysis) return null;
  const raw = entry.metric as AggregationMetric & {
    field?: string;
    function?: string;
  };
  const alias = fieldAliasSegment(entry.name);
  if (raw.type === AggregationMetricTypes.COUNT) {
    if (!analysis.count) return null;
    return { type: AggregationMetricTypes.COUNT, alias };
  }
  const expressionField =
    typeof raw.field === 'string'
      ? raw.field
      : typeof (raw as { expression?: { type?: string; field?: string } })
            .expression?.field === 'string'
        ? (raw as { expression: { field: string } }).expression.field
        : undefined;
  if (
    raw.type === AggregationMetricTypes.NUMERIC &&
    expressionField !== undefined &&
    typeof raw.function === 'string'
  ) {
    const cap = analysis.fields.find(f => f.field === expressionField);
    if (cap && (cap.functions as readonly string[]).includes(raw.function)) {
      return {
        type: AggregationMetricTypes.NUMERIC,
        expression: {
          type: AggregationExpressionTypes.FIELD,
          field: expressionField,
        },
        function: raw.function,
        alias,
      };
    }
  }
  if (
    raw.type === AggregationMetricTypes.DISTINCT_COUNT &&
    expressionField !== undefined
  ) {
    const cap = analysis.fields.find(f => f.field === expressionField);
    if (cap?.distinctCount) {
      return {
        type: AggregationMetricTypes.DISTINCT_COUNT,
        expression: {
          type: AggregationExpressionTypes.FIELD,
          field: expressionField,
        },
        alias,
      };
    }
  }
  return null;
}

function pickFallbackMetric(
  definition: DataViewDefinition,
): AnalysisMetric | null {
  const analysis = definition.analysis;
  if (!analysis) return null;
  for (const field of definition.fields) {
    if (!field.numeric) continue;
    const cap = analysis.fields.find(entry => entry.field === field.name);
    if (cap?.functions.includes(AggregationFunctions.SUM)) {
      return {
        type: AggregationMetricTypes.NUMERIC,
        expression: {
          type: AggregationExpressionTypes.FIELD,
          field: field.name,
        },
        function: AggregationFunctions.SUM,
        alias: `${fieldAliasSegment(field.name)}_sum`,
      };
    }
  }
  if (analysis.count) {
    return { type: AggregationMetricTypes.COUNT, alias: 'count' };
  }
  return null;
}

function synthesizeDetail(
  descriptor: QueryModelDescriptor,
  definition: DataViewDefinition,
): RecordViewConfig | null {
  if (!definition.record) return null;
  const base = defaultRecordConfig(definition);
  const systemPaths = systemFieldPaths(descriptor);
  const hasBusiness = definition.fields.some(
    field => !systemPaths.has(field.name),
  );
  const columns = definition.fields.map(field => ({
    field: field.name,
    ...(hasBusiness && systemPaths.has(field.name)
      ? { hidden: true as const }
      : {}),
  }));
  const timeField = definition.timeField;
  const sortableTime =
    timeField !== undefined &&
    definition.fields.some(f => f.name === timeField && f.sortable === true);
  return {
    ...base,
    table: { ...base.table, columns },
    sort: sortableTime
      ? [{ field: timeField, direction: SortDirections.DESC }]
      : base.sort,
  };
}

function systemFieldPaths(descriptor: QueryModelDescriptor): Set<string> {
  const paths = new Set<string>();
  for (const field of descriptor.fields) {
    if (field.scope !== undefined) continue;
    if (
      SYSTEM_COLUMN_NAMES.has(field.path) ||
      (field.role !== undefined && SYSTEM_ROLES.has(field.role))
    ) {
      paths.add(field.path);
    }
  }
  return paths;
}

function nonBlank(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() !== '' ? value : undefined;
}
