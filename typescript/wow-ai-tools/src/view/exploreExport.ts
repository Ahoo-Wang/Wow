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
  DataViewConfig,
  RecordData,
  TextResolver,
} from '@ahoo-wang/wow-view-engine';
import {
  plainFile,
  type FileColumn,
  type PlainFile,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import type { ExportCsvColumn, SurfaceRegistrationEntry } from './types.js';
import type { BudgetShrinkStep } from '../core/budget.js';
import { sameCaller, type CallerMark } from '../core/confirmedTool.js';
import { redactObjectFields } from './redact.js';
import {
  exportFilename,
  exportMarksOf,
  exportWarnings,
  filterLines,
  titleOf,
  type BuiltExport,
} from './exportFile.js';
import type { ToolLocale } from './titles.js';
import { PERIODS_WITHHELD, withholdsPeriods } from './insights.js';
import { answerOnPanel, withheldOnPanel } from './withheldBoard.js';
import { withheldOrUnnamed, withheldSafeError } from './withheldConditions.js';
import { withheldInAnswer } from './projectedView.js';
import {
  formatBoundedList,
  formatUnknownArg,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJsonObject,
  truncateText,
} from './text.js';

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

/** What a file is built from: the rows, and what of them it may hold. */
interface ExportSource {
  readonly rows: readonly RecordData[];
  /** The rows with what is withheld taken away, one for one. */
  readonly shown: readonly ToolJsonObject[];
  readonly columns: readonly FileColumn[];
  /** Whether a column's values are withheld. */
  readonly withholds: (column: FileColumn) => boolean;
  /** Whether the condition a column counts under names a withheld field. */
  readonly unsaid?: (column: FileColumn) => boolean;
}

/**
 * The CSV as the view's own export writes it, each column headed and each
 * cell read by the column of the view (`plainFile`).
 */
function buildCsvContent(
  runtime: ViewRuntime<DataViewConfig>,
  { rows, shown, columns, withholds, unsaid }: ExportSource,
  resolver: TextResolver,
  locale: ToolLocale,
): PlainFile {
  return plainFile(
    rows,
    columns,
    {
      context: {
        locale,
        timeZone: runtime.environment.timeZone,
        labels: runtime.labels,
        say: words => resolveText(words, resolver),
      },
      wording: key =>
        resolver(key) ??
        (key === 'label.value.yes'
          ? resolver('label.boolean.true')
          : key === 'label.value.no'
            ? resolver('label.boolean.false')
            : undefined),
      other: value =>
        typeof value === 'string'
          ? resolveText(value, resolver)
          : JSON.stringify(value),
      shown,
      withholds,
      unsaid: unsaid ?? (() => false),
    },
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
    ...exportMarksOf(built),
    filename: built.filename,
    preview: extractCsvPreview(built.csv, previewLines),
    note,
    warnings: [note, ...built.warnings],
  });
}

function resolveExportRuntime(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
): ViewRuntime<DataViewConfig> | null {
  if (entry.binding.kind === 'record' || entry.binding.kind === 'analysis') {
    return entry.binding.runtime;
  }
  if (entry.binding.kind === 'dashboard' && panelId) {
    const child = entry.binding.runtime.panelRuntime(panelId);
    if (child?.kind === 'record' || child?.kind === 'analysis') return child;
  }
  return null;
}

function staleResultError(
  snap: {
    readonly applied: DataViewConfig;
    readonly query: {
      readonly status: 'idle' | 'loading' | 'success' | 'error';
      readonly error?: { readonly code: string } | null;
    };
    readonly result: { readonly own?: DataViewConfig } | null;
  },
  noun: 'analysis' | 'record',
): ToolJsonObject | null {
  if (snap.query.status === 'loading') {
    return toolError(
      'conflict',
      `The ${noun} query is still loading; the rows on hand belong to an earlier question and cannot be exported yet.`,
      {
        hint: `Wait for the ${noun} query to finish before exporting.`,
      },
    );
  }
  if (snap.query.status === 'error') {
    return toolError(
      'failed',
      `The latest ${noun} query failed (${snap.query.error?.code ?? 'error'}); the rows on hand belong to an earlier question and are not exported under the current filter.`,
      {
        hint: 'Inspect the query error with view_inspect and fix or re-run the query with view_query before exporting.',
      },
    );
  }
  if (
    snap.query.status !== 'success' ||
    (snap.result?.own !== undefined && snap.result.own !== snap.applied)
  ) {
    return toolError(
      'conflict',
      `The ${noun} result on hand does not match the current applied query and cannot be exported.`,
      {
        hint: 'Re-run the query with view_query before exporting.',
      },
    );
  }
  return null;
}

/**
 * Returns a refusal error when an export would read cached rows (`analysis`,
 * or `record` with `scope: "selected"`) while the runtime's current query has
 * not settled on the result in hand.
 */
export function staleExportError(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
  scope: 'all' | 'selected',
): ToolJsonObject | null {
  const dataRuntime = resolveExportRuntime(entry, panelId);
  if (!dataRuntime || (dataRuntime.kind === 'record' && scope !== 'selected')) {
    return null;
  }
  const snap = dataRuntime.getSnapshot();
  if (!snap.result) return null;
  return staleResultError(snap, dataRuntime.kind);
}

/**
 * Builds a formula-neutralized, redacted CSV of a record or analysis
 * surface (or a dashboard's data panel) within its row limits; an error
 * object where there is nothing to export. The mark of a period under way is
 * left out over withheld dates where the assistant reads it, and stays in the
 * user's file, which without it tells part of a period as the whole.
 */
export async function buildCsvExport(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
  exportArg: Record<string, unknown> | null,
  resolver: TextResolver,
  signal: AbortSignal,
  locale: ToolLocale,
  reader: 'assistant' | 'user',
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

  const dataRuntime = resolveExportRuntime(entry, panelId);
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
    let rows: readonly RecordData[];
    let truncated = false;
    let changed = false;
    let staleWarning: string | null = null;
    if (scope === 'selected') {
      const stale = staleResultError(snap, 'record');
      if (stale) {
        if (reader === 'user') return stale;
        staleWarning = String(stale.message);
      }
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
      changed = exported.changed === true;
    }
    const withholdsPath = withheldOrUnnamed(recordRuntime.definition);
    const redactedRows = rows.map(
      row =>
        resolveJsonText(
          redactObjectFields(row, withholdsPath),
          resolver,
        ) as ToolJsonObject,
    );
    const {
      titles,
      header,
      text: csv,
    } = buildCsvContent(
      recordRuntime,
      {
        rows,
        shown: redactedRows,
        // A withheld currency is not read, and the amount stays.
        columns: view.columns.map(column =>
          column.currencyPath !== undefined &&
          withholdsPath(column.currencyPath)
            ? { ...column, currencyPath: undefined }
            : column,
        ),
        withholds: column => 'field' in column && withholdsPath(column.field),
      },
      resolver,
      locale,
    );
    const columns: readonly ExportCsvColumn[] = view.columns.map(
      ({ field }, at) => ({ field, label: titles[at] }),
    );
    const { maxExportRows } = recordRuntime.limits;
    const marks = { truncated, ...(changed ? { changed: true } : {}) };
    return {
      kind: 'record',
      scope,
      maxExportRows,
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
        scope === 'selected'
          ? (snap.result?.own ?? snap.applied)
          : snap.applied,
      ),
      filename: exportFilename(
        exportArg?.filename,
        recordRuntime.definition.id,
      ),
      columns,
      header,
      rows: redactedRows,
      csv,
      ...marks,
      warnings: [
        ...(staleWarning ? [staleWarning] : []),
        ...exportWarnings(marks, maxExportRows),
        ...(scope === 'selected' && rows.length === 0
          ? [
              `No rows are currently selected; pass ${reader === 'user' ? 'scope: "all"' : 'export: { scope: "all" }'} or select rows via view_query first.`,
            ]
          : []),
      ],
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
  const stale = staleResultError(snap, 'analysis');
  if (stale && reader === 'user') return stale;
  const staleWarning = stale ? String(stale.message) : null;
  const { withholdsAlias, hidesCurrency, unsaid } =
    withheldInAnswer(analysisRuntime);
  const redactedRows = view.rows.map(
    row =>
      resolveJsonText(
        redactObjectFields(row, withholdsAlias),
        resolver,
      ) as ToolJsonObject,
  );
  const arePeriodsWithheld =
    reader === 'assistant' &&
    entry.binding.kind === 'dashboard' &&
    panelId !== undefined &&
    withholdsPeriods(answerOnPanel(entry.binding, panelId, analysisRuntime));
  const {
    titles,
    header,
    text: csv,
  } = buildCsvContent(
    analysisRuntime,
    {
      rows: view.rows,
      shown: redactedRows,
      // Where a metric's currency is withheld, drop currency formatting so the
      // projection's single-currency code cannot leak, while keeping group and
      // non-currency formats intact.
      columns: view.columns.map(column =>
        column.role === 'metric' && hidesCurrency(column.alias)
          ? {
              ...column,
              currency: undefined,
              numberFormat:
                column.currency?.writes ||
                column.numberFormat?.style === 'currency'
                  ? undefined
                  : column.numberFormat,
            }
          : arePeriodsWithheld
            ? { ...column, unfinished: undefined, cutPeriods: undefined }
            : column,
      ),
      withholds: column => 'alias' in column && withholdsAlias(column.alias),
      unsaid,
    },
    resolver,
    locale,
  );
  const columns: readonly ExportCsvColumn[] = view.columns.map(
    ({ alias }, at) => ({ field: alias, label: titles[at] }),
  );
  const marks = {
    truncated: view.truncated,
    ...(view.atLimit !== undefined ? { atLimit: view.atLimit } : {}),
    ...(view.hidesGroups ? { hidesGroups: true } : {}),
  };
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
      snap.result?.own ?? snap.applied,
    ),
    filename: exportFilename(
      exportArg?.filename,
      analysisRuntime.definition.id,
    ),
    columns,
    header,
    rows: redactedRows,
    csv,
    ...marks,
    warnings: [
      ...(staleWarning ? [staleWarning] : []),
      ...exportWarnings(marks),
      ...(arePeriodsWithheld ? [PERIODS_WITHHELD] : []),
    ],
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
  locale: ToolLocale,
  callerNow: () => CallerMark | null | undefined,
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
  const caller = callerNow();
  const built = await buildCsvExport(
    entry,
    panelId,
    exportArg,
    resolver,
    signal,
    locale,
    'assistant',
  );
  if (!isBuiltExport(built)) return built;
  if (!sameCaller(caller, callerNow())) {
    return toolError(
      'conflict',
      'The view was closed, or who is signed in changed, while its rows were read: none of them are shown.',
      {
        hint: 'Call view_inspect to see what is on screen now, then ask for the preview again.',
      },
    );
  }
  return exportPreviewResult(built, previewLines, exportTool);
}

/** Whether `value` is a built export rather than an error. */
export function isBuiltExport(
  value: BuiltExport | ToolJsonObject,
): value is BuiltExport {
  return typeof (value as BuiltExport).csv === 'string';
}
