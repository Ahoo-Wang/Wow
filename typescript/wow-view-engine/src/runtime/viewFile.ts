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

/**
 * A view's rows as the file that takes them away holds them, for every way a
 * file is written: a record view's export, an analysis's, and one written
 * without a surface (`@ahoo-wang/wow-ai-tools`). What only a surface's words
 * can say — a yes or no, a list, a record's structure — stays with whoever
 * writes the file (`FileReading.cell`).
 */

import { rowCurrency, type AnalysisColumnView } from '../analysis/index.js';
import { analysisCellValue } from '../analysis/chartRows.js';
import {
  isExactNumberText,
  type Issue,
  type RecordData,
} from '../model/index.js';
import { isCurrencyCode } from '../model/currency.js';
import { writeCsv, type CsvCell, type CsvOptions } from '../record/export.js';
import { recordValue, type RecordColumnView } from '../record/index.js';
import { currencyCsvText, currencyText } from './reading/currency.js';
import {
  displayValue,
  type DisplayContext,
  type DisplayField,
} from './reading/display.js';
import { formatNumber } from './reading/numbers.js';
import { fileWords } from './reading/words.js';

/** A column of a view, record or analysis, as its rows are read. */
export type FileColumn = RecordColumnView | AnalysisColumnView;

/** The words a file needs beside its values (`fileWords`). */
export interface FileWords {
  label(key: keyof (typeof fileWords)['en'], params?: Issue['params']): string;
}

/** How a file's cells are read. */
export interface FileReading<C extends FileColumn = FileColumn> {
  words: FileWords;
  /** The value of a column as its cell; money and decimals are read before. */
  cell(value: unknown, column: C, row: RecordData): CsvCell;
  /**
   * The text that stands for a value this file may not hold, or `undefined`
   * for one it may: no name and no currency is read for such a value.
   */
  withheld?(row: RecordData, column: C): string | undefined;
}

/**
 * The labels one column of a view heads in a file: its own and, for money,
 * the one of the currency beside it (`fileCells`).
 */
export function fileLabels(
  label: string,
  column: FileColumn,
  words: FileWords,
): string[] {
  return column.numeric?.type === 'money'
    ? [label, words.label('label.export.currency-column', { field: label })]
    : [label];
}

/**
 * One row's cells of one column. A number the source's semantics format
 * (`numeric`: a decimal, money) is written as the number it is, and money is
 * followed by a cell for its currency (`currencyCsvText`): the field's fixed
 * one, the record's own, or an aggregate's. A column of `¥1,204.50` and
 * `JP¥1,205` is text no spreadsheet adds up, nor tells apart.
 */
export function fileCells<C extends FileColumn>(
  row: RecordData,
  column: C,
  reading: FileReading<C>,
): CsvCell[] {
  const beside = (text: string): CsvCell[] =>
    column.numeric?.type === 'money'
      ? [{ value: text, text, numeric: false }]
      : [];
  const withheld = reading.withheld?.(row, column);
  if (withheld !== undefined)
    return [{ value: withheld, text: withheld, numeric: false }, ...beside('')];
  if ('field' in column) {
    const held = recordValue(row, column.currencyPath ?? column.field);
    return [
      reading.cell(recordValue(row, column.field), column, row),
      ...beside(
        currencyCsvText(
          column.numeric,
          isCurrencyCode(held)
            ? { type: 'one', code: held.toUpperCase() }
            : undefined,
          reading.words,
        ),
      ),
    ];
  }
  const value = analysisCellValue(row, column.alias);
  const currency = rowCurrency(row, column);
  const cell =
    column.numeric === undefined
      ? undefined
      : (numberCell(value) ??
        // No amount where the records mix currencies: the column beside it
        // says so, and this one stays a column of numbers.
        (currency?.type === 'mixed'
          ? { value, text: '', numeric: false }
          : undefined));
  return [
    cell ?? reading.cell(value, column, row),
    ...beside(currencyCsvText(column.numeric, currency, reading.words)),
  ];
}

/** A view's rows as a CSV, every column read by `reading` (`fileCells`). */
export function viewFile<C extends FileColumn>(
  rows: readonly RecordData[],
  columns: readonly C[],
  reading: FileReading<C>,
  options: CsvOptions = {},
): { header: string[]; text: string } {
  const header = columns.flatMap(column =>
    fileLabels(column.label, column, reading.words),
  );
  const cells = rows.map(row =>
    columns.flatMap(column => fileCells(row, column, reading)),
  );
  return { header, text: writeCsv(header, cells, options) };
}

/**
 * A value of a record's field as its cell where no surface's words are
 * needed: what the screen reads a value as (`displayValue`: a time, a
 * choice's label, a reference's name), else a number as the number it is, so
 * that a spreadsheet can add it up — unless its author declared a format,
 * which then says how it reads (`numberFormat`). `undefined` for everything
 * else; a list always is, since its entries are joined in the catalogue's way.
 */
export function valueCell(
  value: unknown,
  field: DisplayField,
  context: DisplayContext,
): CsvCell | undefined {
  if (Array.isArray(value)) return undefined;
  return (
    shownCell(value, field, context) ??
    (field.numberFormat && !field.numeric ? undefined : numberCell(value))
  );
}

/**
 * An analysis's amount in the currency its row's records are in, where the
 * column is written in it, or that they are in several (`currencyText`);
 * `undefined` for a column that has no such reading.
 */
export function amountCell(
  value: unknown,
  column: AnalysisColumnView,
  row: RecordData | undefined,
  words: FileWords,
  locale: string | undefined,
): CsvCell | undefined {
  const currency = rowCurrency(row, column);
  if (currency?.type !== 'mixed' && !column.currency?.writes) return undefined;
  const text = currencyText(
    value,
    currency,
    column.numberFormat,
    words,
    locale,
  );
  return text === undefined
    ? undefined
    : { value, text, numeric: currency?.type === 'one' };
}

/** What a file written without a surface is read with (`plainFile`). */
export interface PlainReading {
  /** Where the file is read: its language is one this package has words in. */
  context: DisplayContext & { locale: keyof typeof fileWords };
  /** A value as text where a surface's words would say it: a yes, a list. */
  other(value: unknown, column: FileColumn): string;
  /**
   * The rows as the file may hold them, one for one: a value that differs
   * there is written as it stands there, by `other`, with no name and no
   * currency read for what was taken away.
   */
  shown: readonly RecordData[];
}

/**
 * A view's rows as a CSV, written where no surface is: every time, choice,
 * reference, number and amount as the view's own export writes it
 * (`viewFile`). `header` is the file's first line, a money column's currency
 * included.
 */
export function plainFile(
  rows: readonly RecordData[],
  columns: readonly FileColumn[],
  { context, other, shown }: PlainReading,
  options: CsvOptions = {},
): { header: string[]; text: string } {
  const words: FileWords = {
    label: (key, params) =>
      fileWords[context.locale][key].replace('{field}', () =>
        String(params?.field),
      ),
  };
  const shownAs = new Map(rows.map((row, at) => [row, shown[at]]));
  /** What the file may hold of a row's column: a moment as its text. */
  const mayHold = (row: RecordData, column: FileColumn) =>
    storedAt(shownAs.get(row) ?? {}, column);
  const formatted = (value: unknown, column: FileColumn) =>
    typeof value === 'number' ||
    typeof value === 'bigint' ||
    (column.numberFormat !== undefined && isExactNumberText(value))
      ? {
          value,
          text: formatNumber(value, column.numberFormat, context.locale),
          numeric: true,
        }
      : undefined;
  return viewFile(
    rows,
    columns,
    {
      words,
      cell(value, column, row) {
        const read =
          'field' in column
            ? valueCell(mayHold(row, column), column, context)
            : (amountCell(value, column, row, words, context.locale) ??
              shownCell(value, column, context));
        return (
          read ??
          formatted(value, column) ?? {
            value,
            text: other(mayHold(row, column), column),
            numeric: false,
          }
        );
      },
      withheld(row, column) {
        const may = mayHold(row, column);
        return written(storedAt(row, column)) === written(may)
          ? undefined
          : other(may, column);
      },
    },
    options,
  );
}

/** A value as JSON writes it, by which a moment and its text are the same. */
function written(value: unknown): string {
  return JSON.stringify(value ?? null, (_key, each: unknown) =>
    typeof each === 'bigint' ? String(each) : each,
  );
}

/** What `row` holds for a column, as it is stored. */
function storedAt(row: RecordData, column: FileColumn): unknown {
  return 'field' in column ? recordValue(row, column.field) : row[column.alias];
}

/** What the screen reads a value as (`displayValue`), as its cell. */
function shownCell(
  value: unknown,
  field: DisplayField,
  context: DisplayContext,
): CsvCell | undefined {
  const text = displayValue(value, field, context);
  return text === undefined ? undefined : { value, text, numeric: false };
}

/** A number, or a number's exact text, written as the number it is. */
function numberCell(value: unknown): CsvCell | undefined {
  if (typeof value === 'number')
    return {
      value,
      text: Number.isFinite(value) ? String(value) : '',
      numeric: true,
    };
  if (typeof value === 'bigint' || isExactNumberText(value))
    return { value, text: String(value), numeric: true };
  return undefined;
}
