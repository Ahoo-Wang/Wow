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
import { validationIssueHint } from './normalizeDateValue.js';
import {
  isSensitiveFieldDefinition,
  REDACTED_VALUE,
  redactRecordCells,
} from './redact.js';
import { resolveText, toolError, toToolJsonObject } from './text.js';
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
    if (field.elements) {
      collectFieldDefinitions(field.elements, qualified, out);
    }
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
  if ('field' in metric) {
    fields.push(metric.field);
  }
  if ('orderBy' in metric && typeof metric.orderBy === 'string') {
    fields.push(metric.orderBy);
  }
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
  if (reachable) {
    for (const [name, field] of reachable) {
      allFields.set(name, field);
    }
  }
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
    if (sensitive) {
      redactionMap.set(group.alias, sensitive);
    }
  }
  for (const metric of config.metrics) {
    if (metric.type === AggregationMetricTypes.DERIVED) continue;
    if ('field' in metric) {
      const sourceField = allFields.get(metric.field);
      if (sourceField) displayMap.set(metric.alias, sourceField);
    }
    const sensitive = findSensitiveSource(metricSourceFields(metric));
    if (sensitive) {
      redactionMap.set(metric.alias, sensitive);
    }
  }
  for (const metric of config.metrics) {
    if (metric.type !== AggregationMetricTypes.DERIVED) continue;
    const refs: string[] = [];
    collectDerivedMetricRefs(metric.expression, refs);
    for (const ref of refs) {
      const refField = redactionMap.get(ref);
      if (refField && isSensitiveFieldDefinition(refField, ref)) {
        redactionMap.set(metric.alias, refField);
        break;
      }
    }
  }
  return { redactionMap, displayMap };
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
  const scope = exportArg?.scope === 'selected' ? 'selected' : 'all';

  let dataRuntime: ViewRuntime<DataViewConfig> | null = null;
  if (entry.binding.kind === 'record' || entry.binding.kind === 'analysis') {
    dataRuntime = entry.binding.runtime;
  } else if (entry.binding.kind === 'dashboard' && panelId) {
    const child = entry.binding.runtime.panelRuntime(panelId);
    if (child?.kind === 'record' || child?.kind === 'analysis') {
      dataRuntime = child;
    }
  }
  if (!dataRuntime) {
    return toolError(
      'unsupported',
      'export_csv requires a record or analysis surface (or dashboard panelId).',
    );
  }

  if (dataRuntime.kind === 'record') {
    const recordRuntime = dataRuntime as RecordViewRuntime;
    const snap = recordRuntime.getSnapshot();
    const view =
      snap.result?.data.kind === 'record' ? snap.result.data.view : null;
    if (!view) {
      return toolError('not_found', 'No record result is available to export.');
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
    const csv = serializeCsv(
      redactedRows,
      columns,
      (value, col) =>
        formatCellValue(value, fieldsByName.get(col.field), resolver),
      { neutralizeFormulas: true },
    );
    const lines = csv
      .replace(/^\uFEFF/, '')
      .split('\r\n')
      .filter(Boolean);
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
      preview: lines.slice(0, previewLines + 1),
    });
  }

  const analysisRuntime = dataRuntime as AnalysisViewRuntime;
  const snap = analysisRuntime.getSnapshot();
  const view =
    snap.result?.data.kind === 'analysis' ? snap.result.data.view : null;
  if (!view) {
    return toolError('not_found', 'No analysis result is available to export.');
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
  const csv = serializeCsv(
    redactedRows,
    columns,
    (value, col) => formatCellValue(value, displayMap.get(col.field), resolver),
    { neutralizeFormulas: true },
  );
  const lines = csv
    .replace(/^\uFEFF/, '')
    .split('\r\n')
    .filter(Boolean);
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
    preview: lines.slice(0, previewLines + 1),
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
    );
  }
  const def = engine.definitions.get(defId);
  if (!def || def.kind !== 'data') {
    return toolError(
      'not_found',
      `Data view definition "${defId}" was not found.`,
    );
  }
  const rawConfig = adHoc.config as Record<string, unknown>;
  const adHocKind = adHoc.kind;
  const configKind = rawConfig.kind;
  if (
    adHocKind !== undefined &&
    adHocKind !== 'record' &&
    adHocKind !== 'analysis'
  ) {
    const printedKind =
      typeof adHocKind === 'string' ? adHocKind : JSON.stringify(adHocKind);
    return toolError(
      'invalid_arguments',
      `Invalid adHoc.kind "${printedKind}"; expected "record" or "analysis".`,
      {
        adHocKind: printedKind,
        hint: 'Set adHoc.kind to "record" or "analysis" to match adHoc.config.',
      },
    );
  }
  if (
    typeof adHocKind === 'string' &&
    typeof configKind === 'string' &&
    adHocKind !== configKind
  ) {
    return toolError(
      'invalid_arguments',
      `adHoc.kind ("${adHocKind}") does not match adHoc.config.kind ("${configKind}").`,
      {
        adHocKind,
        configKind,
        hint: `Align adHoc.kind and adHoc.config.kind: set both to "${adHocKind}" or both to "${configKind}".`,
      },
    );
  }
  const config = normalizeAdHocConfig(def, engine.limits, adHocKind, rawConfig);
  const issues = validateDataConfig(
    { definition: def, kinds: engine.kinds, limits: engine.limits },
    config,
  );
  const errors = issues.filter(found => found.severity === 'error');
  if (errors.length > 0) {
    return toolError(
      'validation_failed',
      'Ad-hoc view config failed validation.',
      {
        issues: errors.map(found => {
          const hint = validationIssueHint(found.code);
          return {
            severity: found.severity,
            code: found.code,
            path: found.path.join('.'),
            ...(hint ? { hint } : {}),
          };
        }),
      },
    );
  }

  const title =
    typeof adHoc.title === 'string' && adHoc.title.trim() !== ''
      ? adHoc.title.trim()
      : `${def.title} (Ad-hoc)`;
  const showInWorkbench = adHoc.showInWorkbench !== false;
  const sameDefinition = entry !== null && activeDefId === defId;

  if (showInWorkbench && sameDefinition && entry.binding.explore?.follow) {
    await entry.binding.explore.follow(config, title, []);
    return toToolJsonObject({
      ok: true,
      action: 'open_ad_hoc',
      displayedInWorkbench: true,
      definitionId: defId,
      kind: config.kind,
      title,
    });
  }

  if (showInWorkbench && entry?.binding.explore?.navigate) {
    entry.binding.explore.navigate({
      kind: 'unsaved',
      definitionId: defId,
      title,
      config,
      scopeFilter: null,
    });
    return toToolJsonObject({
      ok: true,
      action: 'open_ad_hoc',
      displayedInWorkbench: true,
      definitionId: defId,
      kind: config.kind,
      title,
    });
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

  const runtime = engine.create(defId, {
    title,
    audience: 'personal',
    config,
  });
  try {
    const dataRuntime = runtime as ViewRuntime<DataViewConfig>;
    const settled = await waitForRuntimeQuery(
      dataRuntime,
      () => dataRuntime.apply(),
      { signal },
    );
    const insights =
      settled.result?.data.kind === 'analysis'
        ? extractChartInsights(settled.result.data.view.chart)
        : undefined;
    const rowCount =
      settled.result?.data.kind === 'analysis'
        ? settled.result.data.view.rows.length
        : settled.result?.data.kind === 'record'
          ? settled.result.data.view.rows.length
          : 0;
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
