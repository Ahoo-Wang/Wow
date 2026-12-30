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
import { GROUPS_HIDDEN } from '../core/groupsHidden.js';
import { say } from '@ahoo-wang/wow-view-engine/spi';
import {
  isExportCancelledError,
  type DataViewConfig,
  type ExportedRows,
  type Issue,
  type ReadFreshness,
  type RecordViewRuntime,
  type TextResolver,
  type ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { toolError, toToolJsonObject } from './text.js';
import {
  conditionLines,
  scopeLines,
  withheldInView,
  withheldSafeError,
} from './withheldConditions.js';
import type {
  ExportCsvColumn,
  ExportCsvHandler,
  ExportCsvPayload,
  SurfaceRegistrationEntry,
} from './types.js';

/** What a file name may not hold: a path, a reserved or a hidden character. */
const FILENAME_UNSAFE =
  /[\\/:*?"<>|\p{Cc}\p{Cf}\p{Zl}\p{Zp}\p{Default_Ignorable_Code_Point}\ud800-\udfff]/gu;

/**
 * The file name an export is offered under: the asked name without path
 * separators, reserved or hidden characters, leading dots or surrounding
 * space, at most 120 characters, ending in `.csv`; the definition's id
 * where nothing is left.
 */
export function exportFilename(asked: unknown, definitionId: string): string {
  const clean = (text: string): string => {
    // Cut by code point, so no pair is split; leading dots and spaces go
    // together, so none is left at the front.
    const points = Array.from(
      text
        .replace(FILENAME_UNSAFE, '')
        .replace(/\s+/g, ' ')
        .replace(/^[\s.]+/, '')
        .replace(/\s+$/, '')
        .replace(/\.csv$/i, ''),
    );
    return points
      .slice(0, 116)
      .join('')
      .replace(/[\s.]+$/, '');
  };
  const own = typeof asked === 'string' ? clean(asked) : '';
  const base = own !== '' ? own : clean(definitionId) || 'export';
  // A name a Windows file system reserves for a device is not a file's.
  return WINDOWS_RESERVED.test(base) ? `_${base}.csv` : `${base}.csv`;
}

const WINDOWS_RESERVED = /^(con|prn|aux|nul|com\d|lpt\d)(\..*)?$/i;

/** `row` with only the values at `fields` (dotted paths): what the CSV holds. */
export function onlyFields(
  row: Readonly<Record<string, unknown>>,
  fields: readonly string[],
): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const field of fields) {
    const path = field.split('.');
    let from: unknown = row;
    for (const key of path) {
      from =
        from !== null &&
        typeof from === 'object' &&
        Object.prototype.hasOwnProperty.call(from, key)
          ? (from as Record<string, unknown>)[key]
          : undefined;
    }
    if (from === undefined) continue;
    let into = out;
    for (const key of path.slice(0, -1)) {
      const next = Object.prototype.hasOwnProperty.call(into, key)
        ? into[key]
        : undefined;
      if (next === null || typeof next !== 'object') {
        const made: Record<string, unknown> = {};
        Object.defineProperty(into, key, {
          value: made,
          enumerable: true,
          writable: true,
          configurable: true,
        });
        into = made;
      } else {
        into = next as Record<string, unknown>;
      }
    }
    Object.defineProperty(into, path[path.length - 1], {
      value: from,
      enumerable: true,
      writable: true,
      configurable: true,
    });
  }
  return out;
}

/** In what a file's rows are not all there is, or not as it is now. */
export interface ExportMarks {
  /** Rows, or groups, known to be beyond the limit were left out. */
  readonly truncated: boolean;
  /** Records changed while they were read. */
  readonly changed?: boolean;
  /** The group limit the rows reached: whether there are more is not known. */
  readonly atLimit?: number;
  /** The source leaves out groups with too few records. */
  readonly hidesGroups?: boolean;
  /** How fresh the source said the rows are; `current` is no mark. */
  readonly freshness?: ReadFreshness;
}

/** What a result's freshness issue says of its rows, the worst first. */
const FRESHNESS_BY_ISSUE = [
  ['runtime.freshness.behind', 'behind'],
  ['runtime.freshness.rebuilding', 'rebuilding'],
  ['runtime.freshness.unknown', 'unknown'],
] as const satisfies readonly (readonly [string, ReadFreshness])[];

/**
 * How fresh the rows on screen are, read off their result's issues
 * (`result.data.issues`); `undefined` where the source confirmed them current.
 * Of several the worst stands, in the engine's order (`FreshnessCollector`).
 */
export function freshnessFromIssues(
  issues: readonly Issue[],
): ReadFreshness | undefined {
  return FRESHNESS_BY_ISSUE.find(([code]) =>
    issues.some(found => found.code === code),
  )?.[1];
}

/** What an answer about a file says of rows that may not be current. */
const FRESHNESS_WARNINGS: Readonly<
  Record<Exclude<ReadFreshness, 'current'>, string>
> = {
  behind:
    'The exported rows came from data that is behind recent changes (freshness: behind); the latest updates may be missing, so do not call the file current.',
  rebuilding:
    'The exported rows came from data that is rebuilding (freshness: rebuilding); they may be incomplete or out of date until it finishes, so do not call the file complete or current.',
  unknown:
    'Whether the exported rows are up to date could not be confirmed (freshness: unknown); the latest updates may be missing, so do not call the file current.',
};

/** The marks of `from` alone, those that do not hold left out. */
export function exportMarksOf(from: ExportMarks): ExportMarks {
  return {
    truncated: from.truncated,
    ...(from.changed ? { changed: true } : {}),
    ...(from.atLimit !== undefined ? { atLimit: from.atLimit } : {}),
    ...(from.hidesGroups ? { hidesGroups: true } : {}),
    ...(from.freshness !== undefined && from.freshness !== 'current'
      ? { freshness: from.freshness }
      : {}),
  };
}

/** What an answer about a file warns of; `maxRows` is a record export's cap. */
export function exportWarnings(marks: ExportMarks, maxRows?: number): string[] {
  return [
    ...(marks.truncated
      ? [
          maxRows !== undefined
            ? `CSV export was capped at ${maxRows} rows; narrow filters to export all matching records.`
            : 'Analysis result is truncated at the group limit; narrow filters or adjust limit to export all groups.',
        ]
      : []),
    ...(marks.changed
      ? [
          'The records changed while the file was written, so some may be missing; export again for a whole one.',
        ]
      : []),
    ...(marks.atLimit !== undefined
      ? [
          `The file holds as many groups as the limit allows (${marks.atLimit}); there may be more, so do not call it complete. Narrow filters to be sure.`,
        ]
      : []),
    ...(marks.hidesGroups ? [GROUPS_HIDDEN] : []),
    ...(marks.freshness !== undefined && marks.freshness !== 'current'
      ? [FRESHNESS_WARNINGS[marks.freshness]]
      : []),
  ];
}

/** The refusal of an export whose view or caller was gone before its rows were read. */
export function readForNobody(hint: string): ToolJsonObject {
  return toolError(
    'conflict',
    'The view was closed, or who is signed in changed, while its rows were read: none of them are shown.',
    { hint },
  );
}

/**
 * Every row the view matches, or the error to answer with. The engine cancels
 * the read once its caller changes or the view closes; only where `signal`
 * is what called it off does the cancel go on to whoever aborted.
 */
export async function readExportRows(
  runtime: RecordViewRuntime,
  target: Parameters<typeof withheldSafeError>[1],
  signal: AbortSignal,
): Promise<
  | { readonly ok: true; readonly value: ExportedRows }
  | { readonly error: ToolJsonObject }
> {
  try {
    return await withheldSafeError(
      () => runtime.exportRows({ signal }),
      target,
      signal,
    );
  } catch (error) {
    if (signal.aborted || !isExportCancelledError(error)) throw error;
    return {
      error: readForNobody(
        'Call view_inspect to see what is on screen now, then ask again.',
      ),
    };
  }
}

/** A CSV export built from a surface's data, before it is shown or handed over. */
export interface BuiltExport extends ExportMarks {
  readonly kind: 'record' | 'analysis';
  readonly scope?: 'all' | 'selected';
  readonly maxExportRows?: number;
  /** The view it is built from, as the user knows it. */
  readonly title: string;
  /** The conditions in force, as the filter bar reads them. */
  readonly filters: readonly string[];
  /** The conditions the application set, which the user cannot change. */
  readonly scopeFilters: readonly string[];
  readonly filename: string;
  readonly columns: readonly ExportCsvColumn[];
  /** The file's first line: the columns, a currency's beside its amount. */
  readonly header: readonly string[];
  readonly rows: readonly Record<string, unknown>[];
  readonly csv: string;
  readonly warnings: readonly string[];
}

/** The payload a host's `onExportCsv` is handed for `built`. */
export function exportPayloadOf(built: BuiltExport): ExportCsvPayload {
  const fields = built.columns.map(column => column.field);
  return {
    filename: built.filename,
    columns: built.columns,
    // Only what the prompt lists: the shown columns, no other field.
    rows: built.rows.map(row => onlyFields(row, fields)),
    csv: built.csv,
    rowCount: built.rows.length,
    ...exportMarksOf(built),
  };
}

/**
 * Hands `payload` to the host's `onExportCsv` and says what became of it, with
 * the `warnings` of the file the user was shown.
 */
export async function deliverExport(
  payload: ExportCsvPayload,
  warnings: readonly string[],
  onExportCsv: ExportCsvHandler,
): Promise<ToolJsonObject> {
  try {
    const outcome = await onExportCsv(payload);
    if (outcome === false) {
      return toolError(
        'refused',
        `The application declined to deliver "${payload.filename}". No file was downloaded.`,
        {
          downloaded: false,
          filename: payload.filename,
          hint: 'Tell the user the file was not delivered; do not claim a file was downloaded or saved.',
        },
      );
    }
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    return toolError(
      'failed',
      `CSV export delivery failed for "${payload.filename}": ${message}. No file was downloaded.`,
      {
        downloaded: false,
        filename: payload.filename,
        hint: 'The host onExportCsv handler threw an error and no file was downloaded. Tell the user the CSV export failed and do not claim a file was downloaded or saved.',
      },
    );
  }
  return toToolJsonObject({
    ok: true,
    downloaded: true,
    filename: payload.filename,
    rowCount: payload.rowCount,
    ...exportMarksOf(payload),
    ...(warnings.length > 0 ? { warnings } : {}),
  });
}

export function filterLines(
  runtime: ViewRuntime<DataViewConfig>,
  resolver: TextResolver,
  withheldScope?: ReadonlySet<string>,
  filterConfig: DataViewConfig = runtime.getSnapshot().applied,
): { readonly filters: string[]; readonly scopeFilters: string[] } {
  const withholds = withheldInView(runtime.definition);
  const filters = conditionLines(
    runtime.definition.fields,
    filterConfig.filter,
    runtime.kinds,
    field => withholds(field) || withheldScope?.has(field.name) === true,
  ).map(line => say(line, resolver));
  const scopeFilters = scopeLines(runtime, withheldScope).map(line =>
    say(line, resolver),
  );
  return { filters, scopeFilters };
}

export function titleOf(
  entry: SurfaceRegistrationEntry,
  runtime: ViewRuntime<DataViewConfig>,
  panelId: string | undefined,
  resolver: TextResolver,
): string {
  const own = say(runtime.definition.title, resolver);
  if (entry.binding.kind === 'dashboard') {
    const board = entry.binding.title ?? entry.binding.targetId;
    return `${board} · ${panelId ?? ''} (${own})`;
  }
  return entry.binding.title ?? own;
}
