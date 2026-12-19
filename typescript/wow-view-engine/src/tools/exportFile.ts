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
import { describeFilter } from '../filter/index.js';
import {
  say,
  type DataViewConfig,
  type FilterTree,
  type TextResolver,
} from '../model/index.js';
import type { ViewRuntime } from '../runtime/index.js';
import { toolError, toToolJsonObject } from './text.js';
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
  const cleaned =
    typeof asked === 'string'
      ? asked
          .replace(FILENAME_UNSAFE, '')
          .replace(/\s+/g, ' ')
          .trim()
          .replace(/^\.+/, '')
          .replace(/\.csv$/i, '')
          .slice(0, 116)
          .trim()
      : '';
  const base =
    cleaned !== ''
      ? cleaned
      : definitionId.replace(FILENAME_UNSAFE, '').replace(/[\\/]/g, '');
  return `${base === '' ? 'export' : base}.csv`;
}

/** A CSV export built from a surface's data, before it is shown or handed over. */
export interface BuiltExport {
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
  readonly rows: readonly Record<string, unknown>[];
  readonly csv: string;
  readonly truncated: boolean;
  readonly warnings: readonly string[];
}

/** The payload a host's `onExportCsv` is handed for `built`. */
export function exportPayloadOf(built: BuiltExport): ExportCsvPayload {
  return {
    filename: built.filename,
    columns: built.columns,
    rows: built.rows,
    csv: built.csv,
    rowCount: built.rows.length,
    truncated: built.truncated,
  };
}

/** Hands `payload` to the host's `onExportCsv` and says what became of it. */
export async function deliverExport(
  payload: ExportCsvPayload,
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
    truncated: payload.truncated,
  });
}

export function filterLines(
  runtime: ViewRuntime<DataViewConfig>,
  resolver: TextResolver,
): { readonly filters: string[]; readonly scopeFilters: string[] } {
  const { fields } = runtime.definition;
  const read = (tree: FilterTree | null) =>
    tree
      ? describeFilter(fields, tree, runtime.kinds).map(item =>
          say(item.text, resolver),
        )
      : [];
  return {
    filters: read(runtime.getSnapshot().applied.filter),
    scopeFilters: read(runtime.scopeFilter),
  };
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
