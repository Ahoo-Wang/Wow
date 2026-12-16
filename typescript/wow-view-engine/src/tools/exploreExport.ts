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
  RecordData,
  TextResolver,
} from '../model/index.js';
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
import { redactRecordCells } from './redact.js';
import { resolveText, toolError, toToolJsonObject } from './text.js';
import { waitForRuntimeQuery } from './wait.js';

function formatCellValue(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'string') return value;
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  return JSON.stringify(value);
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
      value => formatCellValue(value),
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
  const fieldsByName = new Map(
    analysisRuntime.definition.fields.map(field => [field.name, field]),
  );
  const redactedRows = view.rows.map(row =>
    redactRecordCells(row, fieldsByName),
  );
  const csv = serializeCsv(
    redactedRows,
    columns,
    value => formatCellValue(value),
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
  const config = normalizeAdHocConfig(
    def,
    engine.limits,
    adHoc.kind,
    adHoc.config as Record<string, unknown>,
  );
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
