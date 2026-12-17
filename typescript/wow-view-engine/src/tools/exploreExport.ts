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
import {
  AggregationGroupTypes,
  AggregationMetricTypes,
  DerivedExpressionTypes,
  expressionFieldsOf,
  groupFieldsOf,
  type AnalysisDerivedExpression,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewConfig,
  type FieldDefinition,
  type FieldOption,
  type RecordData,
  type TextResolver,
} from '../model/index.js';
import { analysisScope } from '../analysis/index.js';
import { serializeCsv } from '../record/index.js';
import { validateDataConfig } from '../runtime/execute.js';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
  ViewEngine,
  ViewRuntime,
} from '../runtime/index.js';
import type { SurfaceRegistrationEntry } from './types.js';
import { extractChartInsights } from './insights.js';
import { normalizeAdHocConfig } from './normalizeConfig.js';
import {
  buildAdHocValidationError,
  validateAdHocKindMatch,
} from './normalizeDateValue.js';
import {
  isSensitiveFieldDefinition,
  REDACTED_VALUE,
  redactRecordCells,
} from './redact.js';
import {
  formatBoundedList,
  formatUnknownArg,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';
import { waitForRuntimeQuery } from './wait.js';

function resolveOptionLabel(
  value: unknown,
  options: readonly FieldOption[],
  resolver: TextResolver,
): string | undefined {
  const findLabel = (item: unknown): string | undefined => {
    const key = typeof item === 'boolean' ? String(item) : item;
    const matched = options.find(opt => opt.value === key);
    return matched ? resolveText(matched.label, resolver) : undefined;
  };
  if (Array.isArray(value)) {
    const resolved = value.map(item => findLabel(item));
    if (resolved.some(label => label !== undefined)) {
      return value.map((item, idx) => resolved[idx] ?? String(item)).join(', ');
    }
    return undefined;
  }
  return findLabel(value);
}

function formatCellValue(
  value: unknown,
  field: FieldDefinition | undefined,
  resolver: TextResolver,
): string {
  if (value === null || value === undefined) return '';
  if (value === REDACTED_VALUE) return REDACTED_VALUE;
  if (field?.options && field.options.length > 0) {
    const optionText = resolveOptionLabel(value, field.options, resolver);
    if (optionText !== undefined) return optionText;
  }
  if (typeof value === 'boolean') {
    const key = value ? 'label.boolean.true' : 'label.boolean.false';
    return resolver(key) ?? (value ? 'Yes' : 'No');
  }
  if (typeof value === 'string') return resolveText(value, resolver);
  if (typeof value === 'number') return String(value);
  return JSON.stringify(value);
}

function collectFieldDefinitions(
  fields: readonly FieldDefinition[],
  prefix: string,
  out: Map<string, FieldDefinition>,
): void {
  for (const field of fields) {
    const qualified = prefix === '' ? field.name : `${prefix}.${field.name}`;
    out.set(qualified, { ...field, name: qualified });
    if (field.elements) collectFieldDefinitions(field.elements, qualified, out);
  }
}

function collectDerivedMetricRefs(
  expression: AnalysisDerivedExpression,
  out: string[],
): void {
  if ('metric' in expression && typeof expression.metric === 'string') {
    out.push(expression.metric);
    return;
  }
  if (expression.type === DerivedExpressionTypes.BINARY) {
    collectDerivedMetricRefs(expression.left, out);
    collectDerivedMetricRefs(expression.right, out);
  }
}

function metricSourceFields(metric: AnalysisMetric): readonly string[] {
  const fields: string[] = [];
  if ('field' in metric) fields.push(metric.field);
  if ('orderBy' in metric && typeof metric.orderBy === 'string')
    fields.push(metric.orderBy);
  if (
    metric.type !== AggregationMetricTypes.DERIVED &&
    'expression' in metric
  ) {
    fields.push(...expressionFieldsOf(metric.expression));
  }
  return fields;
}

function buildAnalysisExportFieldMaps(
  defFields: readonly FieldDefinition[],
  config: AnalysisViewConfig,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): {
  readonly redactionMap: ReadonlyMap<string, FieldDefinition>;
  readonly displayMap: ReadonlyMap<string, FieldDefinition>;
} {
  const allFields = new Map<string, FieldDefinition>();
  collectFieldDefinitions(defFields, '', allFields);
  for (const [name, field] of reachable ?? []) allFields.set(name, field);
  const redactionMap = new Map<string, FieldDefinition>(allFields);
  const displayMap = new Map<string, FieldDefinition>(allFields);
  const findSensitiveSource = (
    paths: readonly string[],
  ): FieldDefinition | undefined => {
    for (const path of paths) {
      const field = allFields.get(path);
      if (isSensitiveFieldDefinition(field, path)) {
        return field ?? { name: path, label: path, kind: 'string' };
      }
    }
    return undefined;
  };
  for (const group of config.groups) {
    if (
      group.type === AggregationGroupTypes.TERMS &&
      'field' in group &&
      typeof group.field === 'string'
    ) {
      const sourceField = allFields.get(group.field);
      if (sourceField) displayMap.set(group.alias, sourceField);
    }
    const sensitive = findSensitiveSource(groupFieldsOf(group));
    if (sensitive) redactionMap.set(group.alias, sensitive);
  }
  for (const metric of config.metrics) {
    if (metric.type === AggregationMetricTypes.DERIVED) continue;
    if ('field' in metric) {
      const sourceField = allFields.get(metric.field);
      if (sourceField) displayMap.set(metric.alias, sourceField);
    }
    const sensitive = findSensitiveSource(metricSourceFields(metric));
    if (sensitive) redactionMap.set(metric.alias, sensitive);
  }
  for (const metric of config.metrics) {
    if (metric.type !== AggregationMetricTypes.DERIVED) continue;
    const refs: string[] = [];
    collectDerivedMetricRefs(metric.expression, refs);
    const refSensitive = refs
      .map(ref => ({ ref, field: redactionMap.get(ref) }))
      .find(
        ({ ref, field }) => field && isSensitiveFieldDefinition(field, ref),
      )?.field;
    if (refSensitive) redactionMap.set(metric.alias, refSensitive);
  }
  return { redactionMap, displayMap };
}

function formatCsvPreview(
  rows: readonly RecordData[],
  columns: readonly { readonly field: string; readonly label: string }[],
  fieldMap: ReadonlyMap<string, FieldDefinition>,
  resolver: TextResolver,
  previewLines: number,
): readonly string[] {
  const csv = serializeCsv(
    rows,
    columns,
    (value, col) => formatCellValue(value, fieldMap.get(col.field), resolver),
    { neutralizeFormulas: true },
  );
  return csv
    .replace(/^\uFEFF/, '')
    .split('\r\n')
    .filter(Boolean)
    .slice(0, previewLines + 1);
}

/** Exports record or analysis rows to formula-neutralized CSV with preview lines and row limits. */
export async function handleExportCsv(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
  exportArg: Record<string, unknown> | null,
  resolver: TextResolver,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const previewLines = Math.min(
    20,
    Math.max(
      0,
      typeof exportArg?.previewLines === 'number'
        ? Math.floor(exportArg.previewLines)
        : 5,
    ),
  );
  const rawScope = exportArg?.scope;
  if (rawScope !== undefined && rawScope !== 'all' && rawScope !== 'selected') {
    return toolError(
      'invalid_arguments',
      `Invalid export.scope "${formatUnknownArg(rawScope)}".`,
      {
        hint: 'Set export.scope to "all" or "selected".',
      },
    );
  }
  const scope = rawScope === 'selected' ? 'selected' : 'all';

  let dataRuntime: ViewRuntime<DataViewConfig> | null = null;
  if (entry.binding.kind === 'record' || entry.binding.kind === 'analysis') {
    dataRuntime = entry.binding.runtime;
  } else if (entry.binding.kind === 'dashboard' && panelId) {
    const child = entry.binding.runtime.panelRuntime(panelId);
    if (child?.kind === 'record' || child?.kind === 'analysis')
      dataRuntime = child;
  }
  if (!dataRuntime) {
    const dashBinding =
      entry.binding.kind === 'dashboard' ? entry.binding : null;
    const availablePanels = dashBinding
      ? dashBinding.runtime
          .getSnapshot()
          .draft.panels.filter(
            p => dashBinding.runtime.panelRuntime(p.id) !== null,
          )
          .map(p => p.id)
      : [];
    return toolError(
      'unsupported',
      'export_csv requires a record or analysis surface (or dashboard panelId).',
      {
        ...(availablePanels.length > 0 ? { availablePanels } : {}),
        hint:
          availablePanels.length > 0
            ? `Pass panelId of an active dashboard data panel (${formatBoundedList(availablePanels)}) or target a record/analysis surface via targetId.`
            : 'Pass targetId of a record/analysis surface, or pass panelId when targeting a dashboard surface.',
      },
    );
  }

  if (dataRuntime.kind === 'record') {
    const recordRuntime = dataRuntime as RecordViewRuntime;
    const snap = recordRuntime.getSnapshot();
    const view =
      snap.result?.data.kind === 'record' ? snap.result.data.view : null;
    if (!view) {
      return toolError(
        'not_found',
        'No record result is available to export.',
        {
          hint: 'Run view_query or wait for the view to finish loading before calling export_csv.',
        },
      );
    }
    const columns = view.columns.map(col => ({
      field: col.field,
      label: resolveText(col.label, resolver),
    }));
    let rows: readonly RecordData[];
    let truncated = false;
    if (scope === 'selected') {
      const selectedSet = new Set(snap.selection);
      rows = view.rows
        .filter(row => selectedSet.has(row.key))
        .map(row => row.data);
    } else {
      const exported = await recordRuntime.exportRows({ signal });
      rows = exported.rows;
      truncated = exported.capped;
    }
    const fieldsByName = new Map(
      recordRuntime.definition.fields.map(field => [field.name, field]),
    );
    const redactedRows = rows.map(row => redactRecordCells(row, fieldsByName));
    const warnings: string[] = [
      ...(truncated
        ? [
            `CSV export was capped at ${recordRuntime.limits.maxExportRows} rows; narrow filters to export all matching records.`,
          ]
        : []),
      ...(scope === 'selected' && rows.length === 0
        ? [
            'No rows are currently selected; pass export: { scope: "all" } or select rows via view_query first.',
          ]
        : []),
    ];
    return toToolJsonObject({
      ok: true,
      action: 'export_csv',
      kind: 'record',
      scope,
      rowCount: rows.length,
      maxExportRows: recordRuntime.limits.maxExportRows,
      truncated,
      filename:
        typeof exportArg?.filename === 'string'
          ? exportArg.filename
          : `${recordRuntime.definition.id}.csv`,
      preview: formatCsvPreview(
        redactedRows,
        columns,
        fieldsByName,
        resolver,
        previewLines,
      ),
      ...(warnings.length > 0 ? { warnings } : {}),
    });
  }

  const analysisRuntime = dataRuntime as AnalysisViewRuntime;
  const snap = analysisRuntime.getSnapshot();
  const view =
    snap.result?.data.kind === 'analysis' ? snap.result.data.view : null;
  if (!view) {
    return toolError(
      'not_found',
      'No analysis result is available to export.',
      {
        hint: 'Run view_query or wait for the analysis to finish loading before calling export_csv.',
      },
    );
  }
  const columns = view.columns.map(col => ({
    field: col.alias,
    label: resolveText(col.label, resolver),
  }));
  const def = analysisRuntime.definition;
  const appliedScope = def.analysis
    ? analysisScope(def, def.analysis, snap.applied)
    : null;
  const { redactionMap, displayMap } = buildAnalysisExportFieldMaps(
    def.fields,
    snap.applied,
    appliedScope?.reachable,
  );
  const redactedRows = view.rows.map(row =>
    redactRecordCells(row, redactionMap),
  );
  const warnings = view.truncated
    ? [
        'Analysis result is truncated at the group limit; narrow filters or adjust limit to export all groups.',
      ]
    : undefined;
  return toToolJsonObject({
    ok: true,
    action: 'export_csv',
    kind: 'analysis',
    rowCount: view.rows.length,
    truncated: view.truncated,
    filename:
      typeof exportArg?.filename === 'string'
        ? exportArg.filename
        : `${analysisRuntime.definition.id}.csv`,
    preview: formatCsvPreview(
      redactedRows,
      columns,
      displayMap,
      resolver,
      previewLines,
    ),
    ...(warnings ? { warnings } : {}),
  });
}

/** Opens an ad-hoc validated record or analysis view in the workbench or computes it headlessly. */
export async function handleOpenAdHoc(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  targetDefinitionId: string | undefined,
  adHoc: Record<string, unknown>,
  signal: AbortSignal,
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
  const adHocKind = adHoc.kind;
  const kindError = validateAdHocKindMatch(adHocKind, rawConfig.kind);
  if (kindError) return kindError;
  const config = normalizeAdHocConfig(def, engine.limits, adHocKind, rawConfig);
  const issues = validateDataConfig(
    { definition: def, kinds: engine.kinds, limits: engine.limits },
    config,
  );
  const errors = issues.filter(found => found.severity === 'error');
  if (errors.length > 0) {
    return buildAdHocValidationError(def, errors);
  }

  const title =
    typeof adHoc.title === 'string' && adHoc.title.trim() !== ''
      ? adHoc.title.trim()
      : `${def.title} (Ad-hoc)`;
  const showInWorkbench = adHoc.showInWorkbench !== false;
  const sameDefinition = entry !== null && activeDefId === defId;

  const workbenchResponse = () =>
    toToolJsonObject({
      ok: true,
      action: 'open_ad_hoc',
      displayedInWorkbench: true,
      definitionId: defId,
      kind: config.kind,
      title,
    });

  if (showInWorkbench && sameDefinition && entry.binding.explore?.follow) {
    await entry.binding.explore.follow(config, title, []);
    return workbenchResponse();
  }
  if (showInWorkbench && entry?.binding.explore?.navigate) {
    entry.binding.explore.navigate({
      kind: 'unsaved',
      definitionId: defId,
      title,
      config,
      scopeFilter: null,
    });
    return workbenchResponse();
  }
  if (showInWorkbench && entry !== null && !sameDefinition) {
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
  const runtime = engine.create(defId, { title, audience: 'personal', config });
  try {
    const dataRuntime = runtime as ViewRuntime<DataViewConfig>;
    const settled = await waitForRuntimeQuery(
      dataRuntime,
      () => dataRuntime.apply(),
      { signal },
    );
    const data = settled.result?.data;
    const insights =
      data?.kind === 'analysis'
        ? extractChartInsights(data.view.chart)
        : undefined;
    const rowCount = data ? data.view.rows.length : 0;
    return toToolJsonObject({
      ok: true,
      action: 'open_ad_hoc',
      displayedInWorkbench: false,
      definitionId: defId,
      kind: config.kind,
      title,
      queryStatus: settled.query.status,
      rowCount,
      ...(insights ? { insights } : {}),
    });
  } finally {
    engine.close(runtime);
  }
}
