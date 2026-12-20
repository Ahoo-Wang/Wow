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
import { AggregationGroupTypes, AggregationMetricTypes } from './wire.js';
import { groupFieldsOf } from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisViewConfig,
  DataViewConfig,
  FieldDefinition,
  FieldOption,
  RecordData,
  TextResolver,
} from '@ahoo-wang/wow-view-engine';
import { analysisScope } from '@ahoo-wang/wow-view-engine/spi';
import { serializeCsv } from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import type { ExportCsvColumn, SurfaceRegistrationEntry } from './types.js';
import type { BudgetShrinkStep } from '../core/budget.js';
import {
  isSensitiveFieldDefinition,
  REDACTED_VALUE,
  redactObjectFields,
} from './redact.js';
import {
  exportFilename,
  filterLines,
  titleOf,
  type BuiltExport,
} from './exportFile.js';
import {
  collectDefinitionFields,
  collectDerivedMetricRefs,
  metricSourceFields,
} from './definitionFields.js';
import { withheldOnPanel } from './withheldBoard.js';
import { maskMetricLabel, withheldSafeError } from './withheldConditions.js';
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

const PREVIEW_ONLY_NOTE =
  'Preview only: view_explore never hands a file to the user. Do not tell the user that a CSV file was downloaded or saved.';

const PREVIEW_EXPORT_TOOL_NOTE =
  ' To give the user the file, call view_export, which shows the user what it exports and asks first.';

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

/** What `view_explore`'s `export_csv` answers: a preview, never a file. */
export function exportPreviewResult(
  built: BuiltExport,
  previewLines: number,
  exportTool: boolean,
): ToolJsonObject {
  const note = PREVIEW_ONLY_NOTE + (exportTool ? PREVIEW_EXPORT_TOOL_NOTE : '');
  return toToolJsonObject({
    ok: true,
    action: 'export_csv',
    kind: built.kind,
    ...(built.scope !== undefined ? { scope: built.scope } : {}),
    downloaded: false,
    rowCount: built.rows.length,
    ...(built.maxExportRows !== undefined
      ? { maxExportRows: built.maxExportRows }
      : {}),
    truncated: built.truncated,
    filename: built.filename,
    preview: extractCsvPreview(built.csv, previewLines),
    note,
    warnings: [note, ...built.warnings],
  });
}

/**
 * Builds a formula-neutralized, redacted CSV of a record or analysis
 * surface (or a dashboard's data panel) within its row limits; an error
 * object where there is nothing to export.
 */
export async function buildCsvExport(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
  exportArg: Record<string, unknown> | null,
  resolver: TextResolver,
  signal: AbortSignal,
): Promise<BuiltExport | ToolJsonObject> {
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
      const read = await withheldSafeError(
        () => recordRuntime.exportRows({ signal }),
        panelId === undefined
          ? { view: recordRuntime }
          : {
              boardOf: entry.binding.engine,
              ...(entry.binding.kind === 'dashboard'
                ? { board: entry.binding.runtime }
                : {}),
              panel: recordRuntime,
            },
        signal,
      );
      if ('error' in read) return read.error;
      const exported = read.value;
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
    return {
      kind: 'record',
      scope,
      maxExportRows: recordRuntime.limits.maxExportRows,
      title: titleOf(entry, recordRuntime, panelId, resolver),
      ...filterLines(
        recordRuntime,
        resolver,
        entry.binding.kind === 'dashboard' && panelId
          ? withheldOnPanel(
              entry.binding.runtime,
              entry.binding.engine,
              panelId,
              recordRuntime.scopeFilter,
            )
          : undefined,
      ),
      filename: exportFilename(
        exportArg?.filename,
        recordRuntime.definition.id,
      ),
      columns,
      rows: redactedRows,
      csv,
      truncated,
      warnings: baseWarnings,
    };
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
    label: resolveText(maskMetricLabel(col.label), resolver),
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
  return {
    kind: 'analysis',
    title: titleOf(entry, analysisRuntime, panelId, resolver),
    ...filterLines(
      analysisRuntime,
      resolver,
      entry.binding.kind === 'dashboard' && panelId
        ? withheldOnPanel(
            entry.binding.runtime,
            entry.binding.engine,
            panelId,
            analysisRuntime.scopeFilter,
          )
        : undefined,
    ),
    filename: exportFilename(
      exportArg?.filename,
      analysisRuntime.definition.id,
    ),
    columns,
    rows: redactedRows,
    csv,
    truncated: view.truncated,
    warnings: baseWarnings,
  };
}

/** `view_explore`'s `export_csv`: the export's preview, never a file. */
export async function handleExportCsv(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
  exportArg: Record<string, unknown> | null,
  resolver: TextResolver,
  signal: AbortSignal,
  exportTool: boolean,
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
  const built = await buildCsvExport(
    entry,
    panelId,
    exportArg,
    resolver,
    signal,
  );
  return isBuiltExport(built)
    ? exportPreviewResult(built, previewLines, exportTool)
    : built;
}

/** Whether `value` is a built export rather than an error. */
export function isBuiltExport(
  value: BuiltExport | ToolJsonObject,
): value is BuiltExport {
  return typeof (value as BuiltExport).csv === 'string';
}
