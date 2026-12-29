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

import { zonedDay } from '../../../analysis/index.js';
import { useEffect, useState } from 'react';
import { sameJson, type FilterValue } from '../../../model/index.js';
import {
  DATE_TIME_PRESETS,
  resolveDateTimeRange,
  writeValue,
  type DateTimeFilterValue,
  type DateTimePreset,
} from '../../../filter/index.js';
import { ONE_DAY_PRESETS } from '../../../dashboard/index.js';
import { useViewMessages } from '../../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../../kit/ViewSurface.js';
import { AbsoluteDate } from './daterange.js';
import { PresetDate, RelativeDate } from './relative.js';
import { ChoiceValue, type ValueProps } from './shared.js';

type DateShape = DateTimeFilterValue['type'];

/** `relative` no longer means backwards, so the shape no longer says it. */
const DATE_SHAPES: readonly DateShape[] = ['absolute', 'relative', 'preset'];

/**
 * A one-day filter's shapes (`DashboardField.oneDay`): a day off the
 * calendar, or one named. A window is never one day.
 */
const ONE_DAY_SHAPES: readonly DateShape[] = ['absolute', 'preset'];

/** The shape of no value at all, where the control offers one (`blank`). */
const UNSET = 'unset';

/**
 * A moment in time, said in one of three ways: off a calendar, as a window
 * measured from now, or as a named period.
 *
 * The shape is chosen first, and each one has its own controls beside it.
 * `date`, `dateRange` and `relativeDate` all arrive here — the kind's input
 * decides whether the calendar picks one bound or two, not which shapes are
 * on offer.
 *
 * A `required` value is never blanked from here: a board's starred date
 * filter puts its default back the moment it is emptied, so 「指定日期」
 * writing nothing-yet was undone before its calendar could be drawn, and the
 * shape jumped back to 「时间段」. There the value in force stays until a
 * date is picked, and the calendar waits beside it with nothing on it —
 * and says so (`onAwaiting`), so what the value in force shows can say a
 * date is to be picked rather than go on showing the old answer.
 *
 * `blank` words a value of nothing as a shape of its own, for a filter that
 * may hold nothing: a board's optional date filter left unset narrows no
 * panel, and its control says that — 「各面板自己的范围」 — rather than
 * 「指定日期 · 选择日期 – 选择日期」 over panels reading last month.
 *
 * `oneDay` holds it to one day (`DashboardField.oneDay`): one calendar day,
 * or one of the days by name that have come; no window, no longer period.
 */
export function DateValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  range,
  withTime,
  edge,
  required = false,
  oneDay = false,
  blank,
  onAwaiting,
}: ValueProps & {
  range: boolean;
  withTime: boolean;
  edge?: 'start' | 'end';
  required?: boolean;
  oneDay?: boolean;
  blank?: string;
  onAwaiting?: (awaiting: boolean) => void;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const stored = readDateValue(value);
  const unsettable = blank !== undefined && !required;
  const empty: DateShape | typeof UNSET = unsettable ? UNSET : 'absolute';
  // Which shape the controls are in: the stored value's, until the user
  // picks another. Emptying the amount of "in the last 7 days" blanks the
  // leaf, and a required value keeps its old answer while a calendar date
  // is still to be picked — either way the editor must not jump back under
  // the user's hands, so the shape follows the value only when the value
  // itself moves (a date picked, 「清空」, a brush on a panel).
  const [shape, setShape] = useState<DateShape | typeof UNSET>(
    stored?.type ?? empty,
  );
  const [seen, setSeen] = useState<FilterValue>(value);
  if (!sameJson(value, seen)) {
    setSeen(value);
    setShape(stored?.type ?? (unsettable ? UNSET : shape));
  }
  const current =
    shape === UNSET
      ? null
      : stored !== null && stored.type === shape
        ? stored
        : blankDateValue(shape);
  const write = (next: FilterValue) => {
    if (next === null && required) return;
    onChange(next);
  };
  // 「指定日期」 with no day on it: the control asks for a date the value
  // in force is not.
  const awaiting =
    current !== null && current.type === 'absolute' && current.from === '';
  useEffect(() => {
    onAwaiting?.(awaiting);
  }, [awaiting, onAwaiting]);
  useEffect(() => () => onAwaiting?.(false), [onAwaiting]);
  const shapes = [
    ...(unsettable ? [UNSET] : []),
    ...(oneDay ? ONE_DAY_SHAPES : DATE_SHAPES),
  ];

  return (
    <div className="fve:flex fve:min-w-0 fve:flex-wrap fve:items-center fve:gap-2">
      <ChoiceValue
        label={messages.label('label.date.shape-of', { field: label })}
        disabled={disabled}
        invalid={invalid}
        value={current?.type ?? UNSET}
        items={shapes.map(shape => ({
          label:
            shape === UNSET && blank !== undefined
              ? blank
              : messages.label(`label.date.${shape as DateShape}`),
          value: shape,
        }))}
        onChange={next => {
          const picked = next as DateShape | typeof UNSET;
          // `absolute` writes nothing, so the shape has to be remembered
          // here: the leaf stays blank and would otherwise report the
          // calendar's own default back on the next render.
          setShape(picked);
          if (picked === UNSET) {
            if (stored !== null) write(null);
            return;
          }
          // A required one-day date turned to 「指定日期」 starts on the day
          // in force — 「昨天」 is that day off the calendar — so the board
          // goes on reading what it read rather than blanking every panel
          // to 「请选择日期」 until a day is picked (R2-41). A span has no
          // one day to start on, and waits for its two.
          const seeded =
            picked === 'absolute' &&
            required &&
            oneDay &&
            stored !== null &&
            stored.type !== 'absolute'
              ? daysInForce(stored, display)
              : null;
          if (seeded) write(writeValue(seeded));
          // Back to the shape the value in force is in: that value again,
          // not the shape's default over it.
          else if (picked !== stored?.type) write(shapeDefault(picked));
        }}
      />
      {current?.type === 'absolute' && (
        <AbsoluteDate
          value={current}
          onChange={write}
          label={label}
          disabled={disabled}
          invalid={invalid}
          range={range && !oneDay}
          withTime={withTime && !oneDay}
          edge={edge}
          oneDay={oneDay}
        />
      )}
      {current?.type === 'relative' && (
        <RelativeDate
          value={current}
          onChange={write}
          label={label}
          disabled={disabled}
          invalid={invalid}
        />
      )}
      {current?.type === 'preset' && (
        <PresetDate
          value={current}
          presets={oneDay ? ONE_DAY_PRESETS : DATE_TIME_PRESETS}
          onChange={write}
          label={label}
          disabled={disabled}
          invalid={invalid}
        />
      )}
    </div>
  );
}

/** The value as one of the three date shapes, or `null` while it is blank. */
function readDateValue(value: FilterValue): DateTimeFilterValue | null {
  if (value && typeof value === 'object' && !Array.isArray(value)) {
    const shape = (value as { type?: unknown }).type;
    if (shape === 'absolute' || shape === 'relative' || shape === 'preset')
      return value as unknown as DateTimeFilterValue;
  }
  return null;
}

/**
 * What a blank leaf's controls stand at. It is drawn, never stored — the
 * leaf keeps whatever it holds, which for a blank one is nothing.
 *
 * `absolute` has no bound, so both ends read the pick placeholder. Seeding it
 * with the clock put "from this moment on" on screen under a dashed, blank
 * pill: the kernel refused to compile it, so applying changed no row, while
 * the condition said it had narrowed the list from now.
 */
function blankDateValue(shape: DateShape): DateTimeFilterValue {
  if (shape === 'relative') return { type: 'relative', amount: 7, unit: 'day' };
  if (shape === 'preset')
    return { type: 'preset', preset: 'today' satisfies DateTimePreset };
  return { type: 'absolute', from: '' };
}

/**
 * What choosing a shape writes. A window and a period are one answer each —
 * "the last 7 days", "today" — and saying them is the whole condition; a
 * calendar date is not chosen yet, so `absolute` blanks the leaf and waits.
 */
function shapeDefault(shape: DateShape): FilterValue {
  return shape === 'absolute' ? null : writeValue(blankDateValue(shape));
}

/**
 * The days a window or a period names now, as a calendar value: its first
 * and its last day on the surface's clock and zone.
 */
function daysInForce(
  value: DateTimeFilterValue,
  display: { timeZone?: string; clock?: { now(): Date } },
): DateTimeFilterValue {
  const zone =
    display.timeZone ?? Intl.DateTimeFormat().resolvedOptions().timeZone;
  const { from, to } = resolveDateTimeRange(
    value,
    display.clock?.now() ?? new Date(),
    zone,
  );
  const day = (instant: string) => zonedDay(new Date(instant).getTime(), zone);
  return { type: 'absolute', from: day(from), to: day(to ?? from) };
}
