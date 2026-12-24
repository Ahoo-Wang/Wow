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
 * A value as its field reads it, in a language and a zone: a time, a choice's
 * label, a reference's name. It needs no React, so what writes a cell without
 * a surface (`@ahoo-wang/wow-ai-tools`) reads it as `/ui` does. What draws a
 * cell, a list or a record's structure stays in `src/ui`.
 */

import type {
  AggregationDatePartName,
  AggregationDateUnitName,
  EpochTimeUnit,
  FieldNumeric,
  FieldOption,
  NumberFormat,
} from '../../model/index.js';
import type { ReferenceLabelReader } from '../referenceLabels.js';
import { datePartValue } from './datePart.js';
import { effectiveOptions, optionLabel } from './options.js';
import { bucket, format, readTime } from './time.js';

/** Where a value is shown: the language, and the zone its times read in. */
export interface DisplayContext {
  /** A BCP 47 tag; the runtime's own when left out. */
  locale?: string;
  /** An IANA zone; the runtime's own when left out. */
  timeZone?: string;
  /**
   * How a definition's words are shown here (`useSay`): an option's label
   * is said in them. Left out, a label reads as it is written — a keyed
   * definition's (`text(key)`) as its key, marker and all — so a host that
   * calls `cellText` or `displayValue` itself for such a definition passes
   * `useSay()` here (a surface's own context, `useSurfaceDisplay`, carries
   * it already).
   */
  say?: (value: string) => string;
  /**
   * The clock "now" is read from: a table cell leaves out the year of a
   * time in the current one (`tableTime`). A workbench and an embed pass
   * their engine's `environment`, so a page whose clock is pinned reads
   * the same every day; the runtime's own when left out.
   */
  clock?: { now(): Date };
  /**
   * What reference ids read as (`ViewRuntime.labels`): a value of a
   * field with a `remote` reads as its name once resolved, as its id until
   * then. A surface's own context carries its runtime's; left out, an id
   * reads as itself.
   */
  labels?: ReferenceLabelReader;
  /**
   * Synchronous remote options lookup, matching `FilterPanel` /
   * `DataWorkbench` (`optionsFor`). When a field carries a `remote` key and
   * no static `options`, table cells and text formatters resolve option labels
   * (including ID arrays) through this lookup before falling back to
   * `labels` or raw IDs.
   */
  optionsFor?(remote: string): FieldOption[] | undefined;
}

/** What a column knows about the field behind it. */
export interface DisplayField {
  kind?: string;
  /** Renderer key; the kind's when the field names none. */
  cell?: string;
  options?: readonly FieldOption[];
  /**
   * For a `reference` field: the remote its ids are named by
   * (`DisplayContext.labels`).
   */
  remote?: string;
  /** How a number of this field is written, when the field says. */
  numberFormat?: NumberFormat;
  /**
   * For money whose currency each record holds: where the row holds it
   * (`currencyPathOf`). A reader holding the row writes the value in that
   * currency (`inRowCurrency`).
   */
  currencyPath?: string;
  /**
   * What the number is by the source's semantics, where that decides how
   * it reads (`RecordColumnView.numeric`): a file holds it raw.
   */
  numeric?: FieldNumeric;
  /** For a date histogram group: its keys are the starts of these buckets. */
  dateUnit?: AggregationDateUnitName;
  /** The zone those buckets were cut in, when the group named one. */
  timeZone?: string;
  /** For a calendar part group: its keys are this part's integers. */
  datePart?: AggregationDatePartName;
  /**
   * For an array of objects, the element field each element is read by and
   * its name within the element (`FieldDefinition.elementTitle`).
   */
  elementTitle?: ElementTitleField;
  /**
   * For an array of objects that declares its elements, each element field
   * by its name within an element — what the record detail lays one
   * element out by (`RecordCardField.elements`).
   */
  elements?: readonly ElementField[];
  /** A time field kept in epoch seconds (`epochUnitOf`); milliseconds when unsaid. */
  timeUnit?: EpochTimeUnit;
  /**
   * How finely a time of day is read where the reading is short.
   *
   * A filter's times are set to the minute (用户 2026-09-25), so a condition
   * says 「09:05」, not 「09:05:00」 — `'minute'`, used by the date control's
   * trigger and the condition's summary (`displayValue`). A time that does
   * carry seconds still says them, so no bound is ever shown other than it
   * runs.
   *
   * A table cell is short by default (`tableTime`): to the minute, unless
   * the column says `'second'` (`RecordColumnView.timePrecision`). Every
   * other reading of a record's value keeps the seconds.
   */
  timePrecision?: 'minute' | 'second';
}

/** One field of an element, by its name within the element. */
export interface ElementField extends DisplayField {
  field: string;
  label: string;
}

/** The element field an array of objects is read by, one element each. */
export interface ElementTitleField extends DisplayField {
  /** Its name within one element. */
  name: string;
}

/**
 * A value as its field shows it, or `undefined` when the field's kind has
 * nothing to add and the caller's own rendering stands: a number keeps its
 * format, a boolean its wording.
 *
 * Wow keeps a time as epoch milliseconds, so a raw table is a column of
 * thirteen-digit numbers; and an enum is a code the definition has already
 * named. Times read in the context's zone, which is the engine's: the one a
 * relative filter such as "today" is evaluated in, so what a row is filtered
 * by and what it shows agree.
 * @experimental
 */
export function displayValue(
  value: unknown,
  field: DisplayField,
  context: DisplayContext,
): string | undefined {
  if (value === null || value === undefined) return undefined;
  const options = effectiveOptions(field, context);
  if (options && options.length > 0) {
    const label = optionLabel(value, options, context.say);
    if (label !== undefined) return label;
  }
  const named = referenceText(value, field, context);
  if (named !== undefined) return named;
  if (field.datePart !== undefined)
    return datePartValue(value, field.datePart, context.locale);
  if (field.dateUnit !== undefined) {
    const time = readTime(value, field.timeZone ?? context.timeZone);
    return time
      ? bucket(time.date, field.dateUnit, time.timeZone, context.locale)
      : undefined;
  }
  switch (field.cell ?? field.kind) {
    case 'datetime': {
      const time = readTime(value, context.timeZone, field.timeUnit);
      return time
        ? format(time.date, context.locale, {
            dateStyle: 'medium',
            // A wall-clock string that names only a day is a day, on a
            // datetime field as anywhere else: it is how a date condition
            // says "the whole day" (kernels.md), and printing 12:00:00 AM
            // beside it states a moment nobody wrote.
            // `short` is hours and minutes: a filter's time on the minute.
            timeStyle: time.dayOnly
              ? undefined
              : field.timePrecision === 'minute' &&
                  time.date.getTime() % 60_000 === 0
                ? 'short'
                : 'medium',
            timeZone: time.timeZone,
          })
        : undefined;
    }
    case 'date': {
      const time = readTime(value, context.timeZone, field.timeUnit);
      return time
        ? format(time.date, context.locale, {
            dateStyle: 'medium',
            timeZone: time.timeZone,
          })
        : undefined;
    }
    default:
      return undefined;
  }
}

/**
 * A reference id as its name, or the id while the name is pending or
 * missing; `undefined` for a field that names no remote, a value that is
 * no id, or a context without `labels`.
 */
export function referenceText(
  value: unknown,
  field: Pick<DisplayField, 'remote'>,
  context: Pick<DisplayContext, 'labels'>,
): string | undefined {
  return field.remote !== undefined &&
    context.labels &&
    (typeof value === 'string' || typeof value === 'number')
    ? context.labels.text(field.remote, value)
    : undefined;
}
