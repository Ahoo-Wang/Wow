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

import {
  metricReferenceText,
  rowCurrency,
  wordReferences,
  type AnalysisColumnView,
} from '../analysis/index.js';
import { analysisCellValue } from '../analysis/chartRows.js';
import { isExactNumberText, type RecordData } from '../model/index.js';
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
import { SAID } from './reading/options.js';
import { fileWords } from './reading/words.js';
import { columnTitle, missingText, type TitleWords } from './columnTitle.js';

/**
 * A column of a view, record or analysis, as its rows are read.
 * @experimental
 */
export type FileColumn = RecordColumnView | AnalysisColumnView;

/** How a file's cells are read. */
export interface FileReading<C extends FileColumn = FileColumn> {
  words: TitleWords;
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
  words: TitleWords,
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
    const held =
      column.currencyPath === undefined
        ? undefined
        : recordValue(row, column.currencyPath);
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
    textCell(value, displayValue(value, field, context)) ??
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
  words: TitleWords,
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

/**
 * `cell` as what it says of a period still under way or cut short by the
 * question's dates (#10310): 「2026年9月（进行中）」, 「2026年7月（只含一段）」, or
 * 「2026年9月（只含一段，进行中）」 when both hold.
 */
export function ongoingCell(
  cell: CsvCell,
  column: Pick<AnalysisColumnView, 'unfinished' | 'cutPeriods'>,
  words: TitleWords,
): CsvCell {
  const ongoing =
    column.unfinished !== undefined && cell.value === column.unfinished;
  const cut = column.cutPeriods?.includes(cell.value) === true;
  if (!ongoing && !cut) return cell;
  const key =
    ongoing && cut
      ? 'label.chart.cut-ongoing'
      : ongoing
        ? 'label.chart.ongoing'
        : 'label.chart.cut-period';
  return {
    value: cell.value,
    text: words.label(key, { period: cell.text }),
    numeric: false,
  };
}

/**
 * What a file written without a surface is read with (`plainFile`).
 * @experimental
 */
export interface PlainReading {
  /** Where the file is read: its language is one this package has words in. */
  context: DisplayContext & { locale: 'en' | 'zh-CN' };
  /** The host's own wording of one of the file's words, where it has one. */
  wording?(key: string): string | undefined;
  /** A text or a structure as the file writes it, which no reading says. */
  other(value: unknown): string;
  /**
   * The rows as the file may hold them, one for one: a value that differs
   * there is written as it stands there, by `other`, with no name and no
   * currency read for what was taken away.
   */
  shown: readonly RecordData[];
  /** Whether a column's values are taken away, one that is missing too. */
  withholds(column: FileColumn): boolean;
  /**
   * Whether the condition a column counts under may not be told: its title
   * then says that there is one, not what it keeps.
   */
  unsaid(column: FileColumn): boolean;
}

/**
 * A file written without a surface (`plainFile`).
 * @experimental
 */
export interface PlainFile {
  /** What each column is headed by, one for one. */
  titles: string[];
  /** The file's first line: the titles, a currency's beside its amount. */
  header: string[];
  /** The CSV itself, byte order mark included. */
  text: string;
}

/**
 * A view's rows as a CSV, written where no surface is, each column headed and
 * every time, choice, reference, number and amount read as the view's own
 * export does it (`viewFile`). Three things the view's own file says are left
 * as they are stored, since only `/ui` has the words: a band of numbers is its
 * lower bound, a structure is what `other` makes of it, and there is no
 * totals row.
 * @experimental
 */
export function plainFile(
  rows: readonly RecordData[],
  columns: readonly FileColumn[],
  reading: PlainReading,
  options: CsvOptions = {},
): PlainFile {
  const { context, other } = reading;
  const words: TitleWords = {
    label: (key, params) =>
      (reading.wording?.(key) ?? fileWords[context.locale][key]).replace(
        /\{(\w+)\}/g,
        (_whole, name: string) => String(params?.[name] ?? ''),
      ),
    say: context.say ?? SAID,
  };
  const shownAs = new Map(rows.map((row, at) => [row, reading.shown[at]]));
  /** What the file may hold of a row's column: a moment as its text. */
  const mayHold = (row: RecordData, column: FileColumn) =>
    storedAt(shownAs.get(row) ?? {}, column);
  /** One value where neither the column nor its number says more. */
  const textOf = (value: unknown, column: FileColumn): string => {
    if (value === null || value === undefined) return '';
    if (typeof value === 'boolean')
      return words.label(value ? 'label.value.yes' : 'label.value.no');
    if (typeof value === 'number')
      return formatNumber(value, column.numberFormat, context.locale);
    if (Array.isArray(value) && !value.some(isStructured))
      return value
        .map(
          item => displayValue(item, column, context) ?? textOf(item, column),
        )
        .join(words.label('label.filter.join'));
    return column.numberFormat !== undefined && isExactNumberText(value)
      ? formatNumber(value, column.numberFormat, context.locale)
      : other(value);
  };
  const titled = columns.map(column => {
    const label =
      'field' in column
        ? words.say(column.label)
        : columnTitle(
            reading.unsaid(column) ? withoutCondition(column) : column,
            words,
          );
    return { ...column, label };
  });
  const file = viewFile(
    rows,
    titled,
    {
      words,
      cell(value, column, row) {
        const given = 'field' in column ? mayHold(row, column) : value;
        let read: CsvCell | undefined;
        if ('field' in column) {
          read = valueCell(given, column, context);
        } else {
          const shown =
            missingText(value, column, words) ??
            displayValue(value, column, context);
          read =
            amountCell(value, column, row, words, context.locale) ??
            textCell(
              value,
              shown !== undefined && shown !== ''
                ? shown
                : column.role === 'group' && value === ''
                  ? words.label('label.value.blank')
                  : undefined,
            );
        }
        const cell = read ?? {
          value: given,
          text: textOf(given, column),
          numeric: typeof given === 'number' || isExactNumberText(given),
        };
        return 'field' in column ? cell : ongoingCell(cell, column, words);
      },
      withheld(row, column) {
        const may = mayHold(row, column);
        return !reading.withholds(column) &&
          written(storedAt(row, column)) === written(may)
          ? undefined
          : textOf(may, column);
      },
    },
    options,
  );
  return { titles: titled.map(({ label }) => label), ...file };
}

/** A column whose title says that it has a condition, never which. */
function withoutCondition(column: AnalysisColumnView): AnalysisColumnView {
  return {
    ...column,
    ...(column.condition ? { condition: { items: [] } } : {}),
    label: wordReferences(column.label, (fn, label, condition) =>
      metricReferenceText(fn, label, condition && {}),
    ),
  };
}

/** Whether a value has parts of its own to read: a record, or a list. */
function isStructured(value: unknown): value is object {
  return typeof value === 'object' && value !== null;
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

/** What a value reads as, where it reads as something, as its cell. */
function textCell(
  value: unknown,
  text: string | undefined,
): CsvCell | undefined {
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
