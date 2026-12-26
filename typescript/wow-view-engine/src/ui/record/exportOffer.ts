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

import { useCallback, useMemo } from 'react';
import type { RecordData, RuntimeLimits } from '../../model/index.js';
import type { RecordViewRuntime } from '../../runtime/index.js';
import { exportPlan } from '../../runtime/exportRows.js';
import { viewFile } from '../../runtime/viewFile.js';
import {
  useRecordExport,
  type FilterEditorController,
  type RecordExportExtent,
  type RecordTableController,
} from '../../react/index.js';
import { csvCell } from '../kit/display.js';
import { isoDay } from '../kit/displayTime.js';
import { downloadFile, fileName } from '../kit/download.js';
import type { ExportWindowOptions } from '../kit/ExportDialog.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { useHostCellRenderers } from './hostCellRenderers.js';

/** The media type every export is handed over as: a UTF-8 CSV. */
export const CSV_TYPE = 'text/csv;charset=utf-8';

/**
 * Whether the host's limits leave an export's formulas neutralized
 * (`RuntimeLimits.exportNeutralizeFormulas`): only an explicit `false` turns
 * it off, so limits a host spelled out by hand without the member still
 * write a safe file.
 */
export function neutralizesFormulas(
  limits: Pick<RuntimeLimits, 'exportNeutralizeFormulas'>,
): boolean {
  return limits.exportNeutralizeFormulas !== false;
}

/** One file an export produced, as it was handed over. */
export interface ExportedFile {
  name: string;
  text: string;
  scope: RecordExportExtent;
  rows: number;
}

/**
 * What the export window is handed (`ExportWindowOptions`) for one open record view
 * — the workbench's toolbar and an embed's head alike.
 *
 * The rows go out as a CSV of the columns the table is drawing, in its
 * order, each value through the same reading the cell above it uses: an
 * export that said `1789723315014` where the screen said a date would be a
 * second, quieter view of the data. When an enclosing `ViewHost` registered a
 * `cellRenderers[column.field]` object with a `text(value, column, row)` hook,
 * that hook is asked first; returning `undefined` falls back to `csvCell`, and
 * any returned string is written as non-numeric text (`numeric: false`) so
 * `writeCsv` still applies RFC 4180 escaping and formula neutralization
 * (`neutralizeFormulas`). The host's scope narrows the export exactly as it
 * narrows the rows, so the window names both kinds of condition.
 *
 * Everything else it reads for itself: the wording and the language and zone
 * a value reads in from the surface it is drawn on, the clock from the
 * runtime, and the columns and the ceiling (`exportPlan`) off the table and
 * the runtime — so a caller hands over the view and nothing it could get
 * wrong. It is therefore called **inside** the surface (`ViewSurface`), where
 * the window it feeds is drawn.
 */
export function useExportOffer({
  runtime,
  table,
  filter,
  title,
  onExported,
}: {
  runtime: RecordViewRuntime;
  table: RecordTableController;
  filter: FilterEditorController;
  /** The view's title, which names the file. */
  title: string;
  onExported?(file: ExportedFile): void;
}): ExportWindowOptions {
  const messages = useViewMessages();
  const cellRenderers = useHostCellRenderers();
  // The language and zone a value reads in, as the cells read it, and the
  // runtime's reference names where the surface carries none: the
  // export waits for them before it hands the rows over.
  const surface = useSurfaceDisplay();
  const display = useMemo(
    () => (surface.labels ? surface : { ...surface, labels: runtime.labels }),
    [surface, runtime.labels],
  );
  // The clock a file's day is read from: the engine's.
  const now = runtime.environment.now;
  const columns = table.columns;
  // Named before it exists, because the export window says what the file
  // will be called before there is a file (D14). The clock is read when the
  // window asks — once, as it opens — rather than on every render and again
  // at delivery: a name holds a day in it, and an export that ran across
  // midnight used to be handed over under a name nobody was shown.
  const nameFile = useCallback(
    () => fileName(messages.say(title), isoDay(now(), display), 'csv'),
    [display, messages, now, title],
  );
  // The host's switch for the file's formulas (`RuntimeLimits`), on unless
  // it is explicitly off.
  const neutralizeFormulas = neutralizesFormulas(runtime.limits);
  const deliver = useCallback(
    (rows: readonly RecordData[], scope: RecordExportExtent, name: string) => {
      // The file's headers are the columns' names in the surface's words (D2).
      const { text } = viewFile(
        rows,
        columns.map(column => ({
          ...column,
          label: messages.say(column.label),
        })),
        {
          words: messages,
          cell: (value, column, row) => {
            const custom = cellRenderers[column.field];
            if (custom && typeof custom !== 'function' && custom.text) {
              const formatted = custom.text(value, column, row);
              if (formatted !== undefined) {
                return { value: formatted, text: formatted, numeric: false };
              }
            }
            return csvCell(value, column, messages, display);
          },
        },
        { neutralizeFormulas },
      );
      downloadFile({ name, content: text, type: CSV_TYPE });
      onExported?.({ name, text, scope, rows: rows.length });
    },
    [cellRenderers, columns, display, messages, neutralizeFormulas, onExported],
  );
  const control = useRecordExport(runtime, { table, deliver });
  return {
    control,
    conditions: [...filter.applied, ...filter.scoped, ...filter.implied],
    nameFile,
    columns,
    // The ceiling the export will really stop at: the limit, and the
    // source's paging window below it where one is declared.
    max: exportPlan(runtime.limits, runtime.definition.record).max,
  };
}
