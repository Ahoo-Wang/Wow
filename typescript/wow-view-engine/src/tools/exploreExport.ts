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
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
  ViewRuntime,
} from '../runtime/index.js';
import type {
  ExportCsvColumn,
  ExportCsvHandler,
  ExportCsvPayload,
  SurfaceRegistrationEntry,
} from './types.js';
import type { BudgetShrinkStep } from './budget.js';
import {
  isSensitiveFieldDefinition,
  REDACTED_VALUE,
  redactObjectFields,
} from './redact.js';
import { collectDefinitionFields } from './resolveLabels.js';
import {
  formatBoundedList,
  formatUnknownArg,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJsonObject,
  truncateText,
} from './text.js';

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

/**
 * The one map from an analysis's aliases (and field paths) to the field a
 * tool masks or formats them by: a group or metric over a sensitive field,
 * a derived metric over a sensitive one, is that field. Every tool output
 * of analysis rows, totals and insights reads it.
 */
export function buildAnalysisExportFieldMaps(
  defFields: readonly FieldDefinition[],
  config: AnalysisViewConfig,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): {
  readonly redactionMap: ReadonlyMap<string, FieldDefinition>;
  readonly displayMap: ReadonlyMap<string, FieldDefinition>;
} {
  const allFields = new Map<string, FieldDefinition>();
  collectDefinitionFields(defFields, '', allFields);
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

const PREVIEW_ONLY_NO_HANDLER_NOTE =
  'Preview only: no file download was triggered in the user browser because no onExportCsv handler is configured. Do not tell the user that a CSV file was downloaded or saved.';

const PREVIEW_ONLY_DECLINED_NOTE =
  'Preview only: the host onExportCsv handler declined delivery (returned false), so no file download was triggered. Do not tell the user that a CSV file was downloaded or saved.';

function shrinkExportPreview(
  current: ToolJsonObject,
  maxLines: number,
  maxLineChars: number,
): ToolJsonObject | null {
  if (!Array.isArray(current.preview) || current.preview.length === 0) {
    return null;
  }
  const preview =
    maxLines === 0
      ? []
      : (current.preview as readonly string[])
          .slice(0, maxLines)
          .map(line => truncateText(line, maxLineChars));
  return { ...current, preview };
}

/**
 * Budget shrink steps for `export_csv` outputs. Trims or drops `preview` lines
 * first so `downloaded`, `filename`, `rowCount`, `note`, and preview-only
 * `warnings` are preserved even under tight `maxOutputBytes` limits.
 */
export const EXPORT_CSV_SHRINK_STEPS: readonly BudgetShrinkStep<ToolJsonObject>[] =
  [
    current => shrinkExportPreview(current, 3, 200),
    current => shrinkExportPreview(current, 1, 120),
    current => shrinkExportPreview(current, 0, 0),
  ];

function buildCsvContent(
  rows: readonly RecordData[],
  columns: readonly ExportCsvColumn[],
  fieldMap: ReadonlyMap<string, FieldDefinition>,
  resolver: TextResolver,
): string {
  return serializeCsv(
    rows,
    columns,
    (value, col) => formatCellValue(value, fieldMap.get(col.field), resolver),
    { neutralizeFormulas: true },
  );
}

function extractCsvPreview(
  csv: string,
  previewLines: number,
): readonly string[] {
  return csv
    .replace(/^\uFEFF/, '')
    .split('\r\n')
    .filter(Boolean)
    .slice(0, previewLines + 1);
}

function resolveExportFilename(
  exportArg: Record<string, unknown> | null,
  definitionId: string,
): string {
  if (typeof exportArg?.filename === 'string') {
    const trimmed = exportArg.filename.trim();
    if (trimmed !== '') return trimmed;
  }
  return `${definitionId}.csv`;
}

async function deliverAndBuildExportResult(input: {
  readonly kind: 'record' | 'analysis';
  readonly scope?: 'all' | 'selected';
  readonly maxExportRows?: number;
  readonly filename: string;
  readonly columns: readonly ExportCsvColumn[];
  readonly rows: readonly Record<string, unknown>[];
  readonly csv: string;
  readonly truncated: boolean;
  readonly previewLines: number;
  readonly baseWarnings: readonly string[];
  readonly onExportCsv?: ExportCsvHandler;
}): Promise<ToolJsonObject> {
  let downloaded = false;
  let note: string | undefined;

  if (input.onExportCsv) {
    const payload: ExportCsvPayload = {
      filename: input.filename,
      columns: input.columns,
      rows: input.rows,
      csv: input.csv,
      rowCount: input.rows.length,
      truncated: input.truncated,
    };
    try {
      const outcome = await input.onExportCsv(payload);
      if (outcome === false) {
        note = PREVIEW_ONLY_DECLINED_NOTE;
      } else {
        downloaded = true;
      }
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      return toolError(
        'failed',
        `CSV export delivery failed for "${input.filename}": ${message}. No file was downloaded.`,
        {
          downloaded: false,
          filename: input.filename,
          hint: 'The host onExportCsv handler threw an error and no file was downloaded. Tell the user the CSV export failed and do not claim a file was downloaded or saved.',
        },
      );
    }
  } else {
    note = PREVIEW_ONLY_NO_HANDLER_NOTE;
  }

  const warnings = note ? [note, ...input.baseWarnings] : input.baseWarnings;

  return toToolJsonObject({
    ok: true,
    action: 'export_csv',
    kind: input.kind,
    ...(input.scope !== undefined ? { scope: input.scope } : {}),
    downloaded,
    rowCount: input.rows.length,
    ...(input.maxExportRows !== undefined
      ? { maxExportRows: input.maxExportRows }
      : {}),
    truncated: input.truncated,
    filename: input.filename,
    preview: extractCsvPreview(input.csv, input.previewLines),
    ...(note ? { note } : {}),
    ...(warnings.length > 0 ? { warnings } : {}),
  });
}

/** Exports record or analysis rows to formula-neutralized CSV with optional host delivery, preview lines, and row limits. */
export async function handleExportCsv(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
  exportArg: Record<string, unknown> | null,
  resolver: TextResolver,
  signal: AbortSignal,
  onExportCsv?: ExportCsvHandler,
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
    const columns: readonly ExportCsvColumn[] = view.columns.map(col => ({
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
    const fieldsByName = new Map<string, FieldDefinition>();
    collectDefinitionFields(recordRuntime.definition.fields, '', fieldsByName);
    const redactedRows = rows.map(
      row =>
        resolveJsonText(
          redactObjectFields(row, fieldsByName),
          resolver,
        ) as ToolJsonObject,
    );
    const csv = buildCsvContent(redactedRows, columns, fieldsByName, resolver);
    const baseWarnings: string[] = [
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
    return deliverAndBuildExportResult({
      kind: 'record',
      scope,
      maxExportRows: recordRuntime.limits.maxExportRows,
      filename: resolveExportFilename(exportArg, recordRuntime.definition.id),
      columns,
      rows: redactedRows,
      csv,
      truncated,
      previewLines,
      baseWarnings,
      onExportCsv,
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
  const columns: readonly ExportCsvColumn[] = view.columns.map(col => ({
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
  const redactedRows = view.rows.map(
    row =>
      resolveJsonText(
        redactObjectFields(row, redactionMap),
        resolver,
      ) as ToolJsonObject,
  );
  const csv = buildCsvContent(redactedRows, columns, displayMap, resolver);
  const baseWarnings = view.truncated
    ? [
        'Analysis result is truncated at the group limit; narrow filters or adjust limit to export all groups.',
      ]
    : [];
  return deliverAndBuildExportResult({
    kind: 'analysis',
    filename: resolveExportFilename(exportArg, analysisRuntime.definition.id),
    columns,
    rows: redactedRows,
    csv,
    truncated: view.truncated,
    previewLines,
    baseWarnings,
    onExportCsv,
  });
}
