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

import { useState } from 'react';
import { NumberField as NumberFieldPrimitive } from '@base-ui/react';
import {
  isFiniteNumber,
  isNumberValue,
  type NumberValue,
} from '../../../filter/index.js';
import {
  doubleHolds,
  isExactNumberText,
  type FieldDefinition,
} from '../../../model/index.js';
import { useViewMessages } from '../../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../../kit/ViewSurface.js';
import { PillInput, type ControlChromeProps } from '../../kit/pills.js';
import { ValueChips } from './chips.js';
import { RangeRow, type ValueProps } from './shared.js';

/**
 * A number field, on Base UI's `NumberField`.
 *
 * It used to be `<Input type="number">` with a draft record of its own, so
 * that a half-typed number could stay half typed and an emptied field could
 * say `null` rather than `Number('') === 0`. That is exactly the primitive's
 * problem, solved: it keeps the text and the number apart, refuses characters
 * that could never be part of a number, reports the parsed number as it is
 * typed and `null` once the field is empty, formats on blur in the surface's
 * locale, and carries the `inputmode`, `aria-roledescription` and arrow-key
 * stepping a number field owes (D16) — the role description in the
 * surface's words, where the primitive's own is English. The box itself is the vendored `Input`,
 * rendered through the primitive so it looks like every other field here.
 *
 * Chromeless by default, because a condition pill is the field around it
 * (D12). The analysis editor's row limit is the same control standing on
 * its own, and asks for the registry's box with `chrome="box"`.
 */
export function NumberInput({
  value,
  onNumber,
  label,
  disabled,
  invalid,
  chrome,
  className,
  placeholder,
  describedBy,
  id,
  required,
}: ControlChromeProps & {
  /** The number in force, if there is one. */
  value: unknown;
  /** Called only when the text parses; `null` once the field is empty. */
  onNumber(value: number | null): void;
  label: string;
  disabled?: boolean;
  invalid?: boolean;
  className?: string;
  /**
   * What an empty box stands for, where it stands for something: the row
   * limit's blank is the N a view starts at, not a value still to be set.
   */
  placeholder?: string;
  /** The id of the sentence that says why the box is refused. */
  describedBy?: string;
  /** The input's id, where a visible `FieldLabel` points at it. */
  id?: string;
  /** Said to a reader: the form cannot go without it. */
  required?: boolean;
}) {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  return (
    <NumberFieldPrimitive.Root
      id={id}
      value={numberOrBlank(value)}
      onValueChange={next => onNumber(next)}
      locale={locale}
      disabled={disabled}
      // The primitive's root is a wrapper with nothing of its own to draw,
      // and the field's box is the input, so the width a caller asks for is
      // the input's and the wrapper stays out of the layout.
      className="fve:contents"
    >
      <NumberFieldPrimitive.Input
        aria-roledescription={messages.label('label.filter.number-field')}
        render={
          <PillInput
            aria-label={label}
            aria-invalid={invalid}
            aria-required={required}
            aria-describedby={describedBy}
            chrome={chrome}
            className={className}
          />
        }
        // A condition with no value yet is a normal editing state rather
        // than a mistake, so the box says what is missing.
        placeholder={placeholder ?? messages.label('label.filter.not-set')}
      />
    </NumberFieldPrimitive.Root>
  );
}

/** One number, the two ends of a range, or a list of as many as are wanted. */
export function NumberValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  range,
  multiple,
  control,
  exactNumbers,
}: ValueProps & {
  range: boolean;
  multiple: boolean;
  /** That the source reads the field exactly (`EditorDescriptor.exactNumbers`). */
  exactNumbers?: FieldDefinition['exactNumbers'];
}) {
  // A list and a range are two different shapes and used to share one pair
  // of boxes, which capped `IN` at the two ends a range has.
  if (multiple)
    return (
      <NumberListValue
        value={value}
        onChange={onChange}
        label={label}
        disabled={disabled}
        invalid={invalid}
        exactNumbers={exactNumbers}
      />
    );

  if (range)
    return (
      <NumberRangeValue
        value={value}
        onChange={onChange}
        label={label}
        disabled={disabled}
        invalid={invalid}
        exactNumbers={exactNumbers}
      />
    );

  return (
    <FieldNumberInput
      exactNumbers={exactNumbers}
      label={label}
      disabled={disabled}
      invalid={invalid}
      value={value}
      onNumber={onChange}
      {...(control?.id ? { id: control.id } : {})}
      {...(control?.describedBy ? { describedBy: control.describedBy } : {})}
      {...(control?.required ? { required: true } : {})}
    />
  );
}

/** The props of a number box, whichever one the field takes. */
type NumberBoxProps = Omit<Parameters<typeof NumberInput>[0], 'onNumber'> & {
  onNumber(value: NumberValue | null): void;
};

/**
 * The box a number of this field is typed in (#9015). A field the source
 * reads exactly as whole numbers — an id, a counter, where a value past
 * 2^53 is the real case and grouping is noise — takes the digits as typed
 * (`DigitsInput`). One read exactly as decimals — money, mostly, whose
 * values a double holds — keeps the number field and its stepping, and
 * takes the digits box only while it holds a value a double cannot, so
 * such a value is shown and edited as it is. Any other field: the number
 * field, as ever.
 */
function FieldNumberInput({
  exactNumbers,
  ...props
}: NumberBoxProps & { exactNumbers?: FieldDefinition['exactNumbers'] }) {
  if (exactNumbers === 'integer') return <DigitsInput {...props} />;
  if (exactNumbers === 'decimal') return <ExactDecimalInput {...props} />;
  return <NumberInput {...props} />;
}

/**
 * A decimal's box: the number field, but the digits box while the value is
 * a text a double cannot hold, and for as long as it is being edited there
 * — a value typed back into a double's range would otherwise swap the box
 * under the caret.
 */
function ExactDecimalInput(props: NumberBoxProps) {
  const [editing, setEditing] = useState(false);
  if (editing || isExactNumberText(props.value))
    return (
      <DigitsInput
        {...props}
        onFocus={() => setEditing(true)}
        onBlur={() => setEditing(false)}
      />
    );
  return <NumberInput {...props} />;
}

/** What may stand in the digits box while a number is typed: digits, a sign, one point. */
const TYPING = /^-?\d*(?:\.\d*)?$/;

/**
 * A box that keeps a number's digits as typed (#9015): a value a double
 * holds is given as the `number`, one it cannot hold as its exact text,
 * which the source writes as the number it spells. It takes only what can
 * become a number — digits, a leading minus, one point — so a paste with
 * grouping in it is refused, as the number field refuses it; it neither
 * steps nor groups. The text being typed belongs to the value it was typed
 * over, as `ValueChips` keeps its entry: a value replaced from outside
 * shows itself.
 */
function DigitsInput({
  value,
  onNumber,
  label,
  disabled,
  invalid,
  chrome,
  className,
  placeholder,
  describedBy,
  id,
  required,
  onFocus,
  onBlur,
}: NumberBoxProps & { onFocus?: () => void; onBlur?: () => void }) {
  const messages = useViewMessages();
  const [draft, setDraft] = useState<{ text: string; over: unknown } | null>(
    null,
  );
  const text =
    draft !== null && Object.is(draft.over, value)
      ? draft.text
      : digitsOf(value);
  return (
    <PillInput
      id={id}
      type="text"
      inputMode="decimal"
      autoComplete="off"
      aria-roledescription={messages.label('label.filter.number-field')}
      aria-label={label}
      aria-invalid={invalid}
      aria-required={required}
      aria-describedby={describedBy}
      chrome={chrome}
      className={className}
      disabled={disabled}
      placeholder={placeholder ?? messages.label('label.filter.not-set')}
      value={text}
      onFocus={onFocus}
      onBlur={() => {
        setDraft(null);
        onBlur?.();
      }}
      onChange={event => {
        const typed = event.currentTarget.value.trim();
        if (!TYPING.test(typed)) return;
        const next = numberOfDigits(typed);
        if (next === undefined) {
          // Half a number — a sign, a trailing point — stays typed.
          setDraft({ text: typed, over: value });
          return;
        }
        setDraft({ text: typed, over: next });
        onNumber(next);
      }}
    />
  );
}

/** A number as the digits box shows it: its text, every digit. */
function digitsOf(value: unknown): string {
  if (isExactNumberText(value)) return value;
  return isFiniteNumber(value) ? String(value) : '';
}

/**
 * What typed digits are: `null` for nothing, the `number` a double holds
 * exactly, else the exact text; `undefined` while they are half a number.
 */
function numberOfDigits(typed: string): NumberValue | null | undefined {
  if (typed.length === 0) return null;
  // `007` is the number 7: a JSON number has no leading zeros.
  const text = typed.replace(/^(-?)0+(?=\d)/, '$1');
  if (!isExactNumberText(text)) return undefined;
  return doubleHolds(text) ? Number(text) : text;
}

/** The two ends of a `BETWEEN`, either of which may still be blank. */
function NumberRangeValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  exactNumbers,
}: ValueProps & { exactNumbers?: FieldDefinition['exactNumbers'] }) {
  const messages = useViewMessages();
  const parts = Array.isArray(value) ? value : [];
  const ends = [endOf(parts[0]), endOf(parts[1])];
  const end = (index: 0 | 1) => (
    <FieldNumberInput
      exactNumbers={exactNumbers}
      label={messages.label(
        index === 0 ? 'label.filter.range-from' : 'label.filter.range-to',
        { field: label },
      )}
      disabled={disabled}
      invalid={invalid}
      value={ends[index]}
      // Neither end is the one that gives: they share the pill's room and
      // each shrinks to nothing rather than pushing the row wider.
      className="fve:min-w-0 fve:flex-1"
      onNumber={next => {
        const written = index === 0 ? [next, ends[1]] : [ends[0], next];
        // Two empty ends are the kind's blank value, not a range between
        // nothing and nothing.
        onChange(written.every(end => end === null) ? null : written);
      }}
    />
  );

  return <RangeRow from={end(0)} to={end(1)} />;
}

/** The values of an `IN` / `NOT_IN`: a list of numbers that grows. */
function NumberListValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  exactNumbers,
}: ValueProps & { exactNumbers?: FieldDefinition['exactNumbers'] }) {
  const messages = useViewMessages();
  const exact = exactNumbers === 'integer' || exactNumbers === 'decimal';
  return (
    <ValueChips<NumberValue>
      value={value}
      values={(Array.isArray(value) ? value : []).filter(isNumberValue)}
      onChange={onChange}
      label={label}
      disabled={disabled}
      invalid={invalid}
      parse={text => parseNumber(text, exact)}
      unparsable={messages.label('label.filter.not-a-number')}
      inputMode="decimal"
    />
  );
}

/**
 * The text as a number, or `null` while it is empty or not one yet. On a
 * field the source reads exactly a number's text a double cannot hold
 * keeps its digits (#9015); anything else is the `number` it reads as.
 */
export function parseNumber(text: string, exact = false): NumberValue | null {
  const trimmed = text.trim();
  if (trimmed.length === 0) return null;
  if (exact && isExactNumberText(trimmed) && !doubleHolds(trimmed))
    return trimmed;
  const parsed = Number(trimmed);
  return Number.isFinite(parsed) ? parsed : null;
}

/** One end of a range, as it is held: a number, a number's text, or nothing. */
function endOf(value: unknown): NumberValue | null {
  return isNumberValue(value) ? value : null;
}

/**
 * A number as the number field shows it, or nothing. A number's text —
 * a key a board press handed over — is the number it reads as.
 */
function numberOrBlank(value: unknown): number | null {
  if (isFiniteNumber(value)) return value;
  return isExactNumberText(value) ? Number(value) : null;
}
