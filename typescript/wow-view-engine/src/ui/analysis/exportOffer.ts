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

import { useCallback, useMemo, useState } from 'react';
import {
  rowCurrency,
  type AnalysisColumnView,
  type AnalysisProjection,
} from '../../analysis/index.js';
import { analysisCellValue } from '../../analysis/chartRows.js';
import {
  isExactNumberText,
  type Issue,
  type RecordData,
} from '../../model/index.js';
import {
  writeCsv,
  type CsvCell,
  type CsvOptions,
} from '../../record/export.js';
import { toIssue } from '../../runtime/failure/issues.js';
import { reportViewFailure } from '../../runtime/failure/failures.js';
import type { ViewRuntime } from '../../runtime/index.js';
import {
  useFilterEditor,
  useViewRuntime,
  type RecordExportController,
  type RecordExportOutcome,
} from '../../react/index.js';
import { columnTitle } from '../kit/display.js';
import { type DisplayContext } from '../../runtime/reading/display.js';
import { isoDay } from '../kit/displayTime.js';
import { currencyCsvText } from '../../runtime/reading/currency.js';
import { downloadFile, fileName } from '../kit/download.js';
import type { ExportWindowOptions } from '../kit/ExportDialog.js';
import {
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { CSV_TYPE, neutralizesFormulas } from '../record/exportOffer.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { analysisCsvCell } from './tableColumns.js';
import { totalsCellText } from './totalsScope.js';

/** An analysis result as the file that takes it away holds it. */
interface AnalysisFile {
  /** The header row: what each column is headed in the table. */
  columns: readonly { label: string }[];
  /**
   * Every row the file holds, as read — before the writer escapes it or
   * neutralizes a formula in it; the totals row last, where shown.
   */
  rows: readonly (readonly string[])[];
  /** The CSV itself (`writeCsv`), byte order mark included. */
  text: string;
}

/**
 * The result as its table reads it, as a file: the group columns
 * first and the metrics after them, each in the order the table draws it
 * and headed as the table heads it (`columnTitle`); every group on screen —
 * the first N, never the probe row that said there are more; and the totals
 * row last where the table shows one, 「合计」 in its first column.
 *
 * It is read off the view (`AnalysisProjection`), never off the chart's
 * projection: the 0 a chart fills into a missing combination and the
 * 「其他」 a pie folds its tail into are drawn, not measured (D23 Q14), so
 * the file is the same whether the table or the chart is showing.
 *
 * Every cell is read as the table's cell reads it (`analysisCellText`) —
 * a count as 1,204 and an amount in its currency, as on screen: every
 * metric carries the format the kernel settled for it (`metricFormat`), so
 * the file writes the figure the reader saw rather than a second, rawer one.
 */
export function analysisFile(
  view: AnalysisProjection,
  messages: MessageFormatters,
  display: DisplayContext,
  options: CsvOptions = {},
): AnalysisFile {
  const columns: AnalysisColumnView[] = [
    ...view.columns.filter(column => column.role === 'group'),
    ...view.columns.filter(column => column.role === 'metric'),
  ];
  // Each cell carries whether its text is the number's own reading
  // (`CsvCell.numeric`), so a negative sum reading 「-$12.00」 stays as
  // written while a label resolved for a numeric id or code is neutralized.
  //
  // Money the source's semantics format (`numeric`) is written as the number
  // it is, its currency in a column of its own beside it — the one it is
  // in, or 「多种货币」 where a group's records are in several and there is
  // no amount (`currencyCsvText`); a spreadsheet can add the one up and
  // tell the other apart.
  const read = (row: RecordData): CsvCell[] =>
    columns.flatMap(column => {
      const value = analysisCellValue(row, column.alias);
      const currency = rowCurrency(row, column);
      const cell: CsvCell =
        column.numeric === undefined
          ? analysisCsvCell(value, column, messages, display, row)
          : typeof value === 'number'
            ? {
                value,
                text: Number.isFinite(value) ? String(value) : '',
                numeric: true,
              }
            : // No amount where the records mix currencies: the column
              // beside it says so, and this one stays a column of numbers.
              currency?.type === 'mixed'
              ? { value, text: '', numeric: false }
              : isExactNumberText(value)
                ? { value, text: value, numeric: true }
                : analysisCsvCell(value, column, messages, display, row);
      if (column.numeric?.type !== 'money') return [cell];
      const code = currencyCsvText(column.numeric, currency, messages);
      return [cell, { value: code, text: code, numeric: false }];
    });
  const cells = view.rows.map(read);
  if (view.totals) {
    const totals = read(view.totals);
    // The word the table's totals row starts with, in the group column it
    // is said in — there is always one: no dimension, no totals row.
    // With its scope and what it holds that the rows above it do not, as
    // the table says them under the word: a file of the first N groups and
    // a total of all of them says why the two disagree (#9956).
    if (columns[0]?.role === 'group') {
      const total = totalsCellText(view, messages, display.locale);
      totals[0] = { value: total, text: total, numeric: false };
    }
    cells.push(totals);
  }
  const header = columns.flatMap(column => {
    const label = columnTitle(column, messages);
    return column.numeric?.type === 'money'
      ? [
          { label },
          {
            label: messages.label('label.export.currency-column', {
              field: label,
            }),
          },
        ]
      : [{ label }];
  });
  // Handed over already read, so the writer escapes and never reads: a row
  // is its cells by position, whatever the aliases are called.
  const text = writeCsv(
    header.map(column => column.label),
    cells,
    options,
  );
  const rows = cells.map(row => row.map(cell => cell.text));
  return { columns: header, rows, text };
}

/**
 * What the file holds, in groups rather than records: 「12 组」, 「前 50 组
 * （后面还有组，不在文件里）」 where the result was cut short, 「前 50 组（可能还有
 * 组，不在文件里）」 where it filled its limit and may have been, 「1 行：范围内的
 * 全部记录」 with no dimension — each 「，另加一行合计」 where the totals row
 * is shown.
 */
export function holding(
  view: AnalysisProjection,
  messages: MessageFormatters,
): NonNullable<ExportWindowOptions['holds']> {
  const count = view.rows.length;
  const grouped = view.columns.some(column => column.role === 'group');
  const groups = !grouped
    ? messages.label('label.export.whole')
    : view.truncated
      ? messages.label('label.export.groups-first', { count })
      : view.atLimit !== undefined
        ? messages.label('label.export.groups-maybe-first', { count })
        : messages.label('label.export.groups', { count });
  const rows = view.totals
    ? messages.label('label.export.and-totals', { rows: groups })
    : groups;
  return {
    rows,
    done: messages.label('label.export.done-analysis', { rows }),
  };
}

/** One press of 「导出」 answered: what the file held, or why it did not go. */
interface Answer {
  outcome: RecordExportOutcome | null;
  error: Issue | null;
}

const UNANSWERED: Answer = { outcome: null, error: null };

/**
 * What the export window (`ExportDialog`) is handed for one analysis —
 * the workbench's result toolbar and an analysis panel's 「导出数据…」 alike
 * — or `null` while there is no group to take away: before the
 * first answer, after one that failed, and over a range that matched
 * nothing, as the record view offers no export over no result (P-17).
 *
 * The rows are in hand, so there is no scope to pick and nothing to wait
 * for: the window says what the file holds (`holds`), and 「导出」 goes
 * straight to the outcome. The conditions are those the rows came back
 * under — the view's own, the host's scope and, in a panel, the board's
 * filters as they reach it — named as the record export names them.
 *
 * Called inside the surface (`ViewSurface`), as `useExportOffer` is: the
 * wording, the language and the zone are the surface's.
 */
export function useAnalysisExportOffer({
  runtime,
  title,
}: {
  runtime: ViewRuntime | null;
  /** The view's or the panel's title, which names the file. */
  title: string;
}): ExportWindowOptions | null {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const state = useViewRuntime(runtime);
  const filter = useFilterEditor(runtime);
  const data = state?.result?.data;
  const view = data?.kind === 'analysis' ? data.view : null;
  // The host's switch for the file's formulas, as the record export reads it.
  const neutralizeFormulas = runtime
    ? neutralizesFormulas(runtime.limits)
    : true;
  const file = useMemo(
    () =>
      view
        ? analysisFile(view, messages, display, { neutralizeFormulas })
        : null,
    [display, messages, neutralizeFormulas, view],
  );
  const [answer, setAnswer] = useState<Answer>(UNANSWERED);
  const now = runtime?.environment.now;
  // Named before it exists and asked once, as the window opens (D14).
  const nameFile = useCallback(
    () =>
      fileName(
        messages.say(title),
        isoDay(now ? now() : new Date(), display),
        'csv',
      ),
    [display, messages, now, title],
  );
  if (!view || !file || view.rows.length === 0) return null;
  // The groups, the totals row not counted: 「已导出 12 组」 is about groups.
  const groups = view.rows.length;
  const control: RecordExportController = {
    extents: { all: groups },
    running: null,
    progress: null,
    ...answer,
    run: (_scope, name) => {
      try {
        downloadFile({ name, content: file.text, type: CSV_TYPE });
        setAnswer({
          outcome: { extent: 'all', rows: groups, capped: false },
          error: null,
        });
      } catch (caught) {
        reportViewFailure(runtime, 'export', 'deliver', caught);
        setAnswer({ outcome: null, error: toIssue(caught, 'export.failed') });
      }
    },
    cancel: () => undefined,
    reset: () => setAnswer(UNANSWERED),
  };
  return {
    control,
    conditions: [...filter.applied, ...filter.scoped, ...filter.implied],
    nameFile,
    columns: file.columns,
    // Nothing to cut: every group on screen is in hand.
    max: groups,
    holds: holding(view, messages),
  };
}
