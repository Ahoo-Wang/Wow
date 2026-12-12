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

import {
  useEffect,
  useRef,
  useState,
  useSyncExternalStore,
  type ClipboardEvent,
  type RefObject,
} from 'react';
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
  inputRef,
  onPasteCapture,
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
  /** The input element, for a caller that reads the text being typed. */
  inputRef?: RefObject<HTMLInputElement | null>;
  /** Told of a paste before the field reads it. */
  onPasteCapture?: (event: ClipboardEvent<HTMLDivElement>) => void;
}) {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  return (
    <NumberFieldPrimitive.Root
      id={id}
      value={numberOrBlank(value)}
      onValueChange={next => onNumber(next)}
      locale={locale}
      {...(onPasteCapture ? { onPasteCapture } : {})}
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
            ref={inputRef}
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
 * a text a double cannot hold — one that arrived so, or one typed or pasted
 * past what a double holds, the moment it is — and for as long as it is
 * being edited there: a value typed back into a double's range would
 * otherwise swap the box under the caret. What the number field holds is
 * read as the digits box reads it (`readTyped`), in the surface's
 * language, so its grouping and decimal mark are its own. A paste is read
 * before the number field takes it, whole with what the box already holds.
 * The digits box takes the focus, the caret at the end, only from a number
 * field that had it. A number past ±(2^53 − 1), which Base UI clamps to
 * that bound, goes to the digits box too, as typed; the number field keeps
 * Base UI's bounds, whose Home and End jump to them.
 */
function ExactDecimalInput(props: NumberBoxProps) {
  const [editing, setEditing] = useState<'idle' | 'focused' | 'typed'>('idle');
  const field = useRef<HTMLInputElement | null>(null);
  const { locale } = useSurfaceDisplay();
  const { value, onNumber } = props;
  // What the number field cannot give back as typed: a text a double cannot
  // hold, or a number past ±(2^53 − 1), which Base UI clamps to that bound.
  const exact = (text: string): NumberValue | undefined => {
    const read = readTyped(text, separatorsOf(locale));
    const next = numberOfDigits(
      read === undefined ? undefined : finished(read),
    );
    if (typeof next === 'string') return next;
    return typeof next === 'number' && Math.abs(next) > Number.MAX_SAFE_INTEGER
      ? next
      : undefined;
  };
  const toDigits = (next: NumberValue) => {
    setEditing(field.current === document.activeElement ? 'typed' : 'idle');
    onNumber(next);
  };
  if (editing !== 'idle' || pastNumberField(value))
    return (
      <DigitsInput
        {...props}
        takeFocus={editing === 'typed'}
        onFocus={() => setEditing(edit => (edit === 'idle' ? 'focused' : edit))}
        onBlur={() => setEditing('idle')}
      />
    );
  return (
    <NumberInput
      {...props}
      inputRef={field}
      onPasteCapture={event => {
        const input = field.current;
        if (!input) return;
        const start = input.selectionStart ?? input.value.length;
        const end = input.selectionEnd ?? start;
        const whole =
          input.value.slice(0, start) +
          event.clipboardData.getData('text/plain') +
          input.value.slice(end);
        const text = exact(whole);
        if (text === undefined) return;
        event.preventDefault();
        event.stopPropagation();
        toDigits(text);
      }}
      onNumber={next => {
        // The number field hands a double; the text it holds says whether
        // that double is what was typed.
        const text = exact(field.current?.value ?? '');
        if (text !== undefined) toDigits(text);
        else onNumber(next);
      }}
    />
  );
}

/**
 * Whether a value is one the number field cannot show as it is: a text a
 * double cannot hold, or a number past ±(2^53 − 1), which it clamps.
 */
function pastNumberField(value: unknown): boolean {
  if (isExactNumberText(value)) return !doubleHolds(value);
  return isFiniteNumber(value) && Math.abs(value) > Number.MAX_SAFE_INTEGER;
}

const noChange = () => () => {};

/** Whether this is an iPhone or iPad, whose decimal keypad has no minus. */
function iOS(): boolean {
  if (typeof navigator === 'undefined') return false;
  return (
    /iP(hone|ad|od)/.test(navigator.userAgent) ||
    (navigator.userAgent.includes('Macintosh') && navigator.maxTouchPoints > 1)
  );
}

/** What a number's text is while it is typed: digits, a sign, one point. */
const TYPING = /^-?\d*(?:\.\d*)?$/;

/** The marks a language groups digits and writes a fraction with. */
interface Separators {
  group: string;
  decimal: string;
}

/** The surface language's group and decimal marks, as Intl writes a number. */
function separatorsOf(locale: string | undefined): Separators {
  const parts = new Intl.NumberFormat(locale).formatToParts(12345.6);
  return {
    group: parts.find(part => part.type === 'group')?.value ?? ',',
    decimal: parts.find(part => part.type === 'decimal')?.value ?? '.',
  };
}

/**
 * Typed or pasted text as a number's text, read in the surface's language
 * the way Base UI's number field reads it (`number-field/utils/parse`), so
 * the two boxes take the same text alike:
 * - bidi and other format marks left out (the mark Intl writes before a
 *   negative in Hebrew, Arabic or Persian);
 * - every minus sign and dash a minus, every plus sign a plus, a sign at
 *   either end;
 * - the language's group mark left out — any space where it is a space,
 *   either apostrophe where it is one — and white space with it;
 * - its decimal mark, the full-width point and the Arabic decimal
 *   separator the point; the full-width comma and the Arabic thousands
 *   separator left out;
 * - full-width, Arabic-Indic, Persian, Devanagari, Bengali and Thai digits
 *   and Han numerals as digits;
 * - only the last point a decimal point.
 *
 * `1,234.5` in English and `1.234,5` in German are both `1234.5`; `１．５`
 * is `1.5` anywhere. A percent sign, a unit or an exponent is not taken:
 * a filter value is a number. `undefined` for text that cannot become a
 * number. It is only read: the box shows what was typed.
 */
function readTyped(
  raw: string,
  { group, decimal }: Separators,
): string | undefined {
  let negative = false;
  const sign = (_: string, mark: string) => {
    if (mark === '-') negative = true;
    return '';
  };
  const signed = raw
    .replace(/\p{Cf}/gu, '')
    .trim()
    .replace(/[-\u2212\uFF0D\u2012\u2013\u2014\uFE63]/gu, '-')
    .replace(/[+\uFF0B\uFE62]/gu, '+')
    .replace(/([+-])\s*$/, sign)
    .replace(/^\s*([+-])/, sign);
  const groups = /\p{Zs}/u.test(group)
    ? /\p{Zs}/gu
    : group === "'" || group === '\u2019'
      ? /['\u2019]/g
      : new RegExp(group.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'g');
  let text = latinDigits(signed)
    .replace(groups, '')
    .replace(/\s/g, '')
    .split(decimal)
    .join('.')
    .replace(/[\uFF0E\u066B]/g, '.')
    .replace(/[\uFF0C\u066C]/g, '');
  const last = text.lastIndexOf('.');
  if (last !== -1)
    text = `${text.slice(0, last).replace(/\./g, '')}.${text.slice(last + 1)}`;
  const point = `${negative ? '-' : ''}${text}`;
  return TYPING.test(point) ? point : undefined;
}

/**
 * The first code point of each run of ten decimal digits a surface may
 * type in besides ASCII: full-width (an IME's), Arabic-Indic and its
 * Persian form, Devanagari, Bengali and Thai.
 */
const DIGIT_ZEROS = [0xff10, 0x0660, 0x06f0, 0x0966, 0x09e6, 0x0e50];

/** Han numerals in digit order, both zeros first, as Base UI reads them. */
const HAN_NUMERALS = '零〇一二三四五六七八九';

/** `text` with the digits of `DIGIT_ZEROS` and Han numerals written as ASCII digits. */
function latinDigits(text: string): string {
  return text
    .replace(/\p{Nd}/gu, digit => {
      const code = digit.codePointAt(0)!;
      const zero = DIGIT_ZEROS.find(
        first => code >= first && code < first + 10,
      );
      return zero === undefined ? digit : String(code - zero);
    })
    .replace(/[零〇一二三四五六七八九]/g, numeral =>
      String(Math.max(HAN_NUMERALS.indexOf(numeral) - 1, 0)),
    );
}

/**
 * A box that keeps a number's digits as typed (#9015): a value a double
 * holds is given as the `number`, one it cannot hold as its exact text,
 * which the source writes as the number it spells. It reads what is typed
 * in the surface's language (`readTyped`) and shows it as it was typed;
 * a value from outside is shown in its digits with the language's decimal
 * mark and no grouping. Text that cannot become a number is refused, as
 * the number field refuses a letter, and half a number keeps the value in
 * force until it is one. It neither steps nor groups. The text being typed
 * belongs to the value it was typed over, as `ValueChips` keeps its entry:
 * a value replaced from outside shows itself.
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
  takeFocus,
}: NumberBoxProps & {
  onFocus?: () => void;
  onBlur?: () => void;
  /** Take the focus, the caret at the end, when it is first drawn. */
  takeFocus?: boolean;
}) {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const separators = separatorsOf(locale);
  // On the server there is no device to ask, so the first paint says nothing.
  const onIOS = useSyncExternalStore(noChange, iOS, () => false);
  const box = useRef<HTMLInputElement | null>(null);
  const [draft, setDraft] = useState<{ text: string; over: unknown } | null>(
    null,
  );
  const text =
    draft !== null && Object.is(draft.over, value)
      ? draft.text
      : digitsOf(value, separators.decimal);
  // What is typed, read: refused whole when it cannot become a number (the
  // box keeps what it held), else the number it is or would be finished as.
  const take = (raw: string) => {
    const read = readTyped(raw, separators);
    if (read === undefined) return;
    // A sign alone reads as nothing, but nothing was not typed.
    if (read === '' && raw.trim() !== '') {
      setDraft({ text: raw, over: value });
      return;
    }
    // Half a number — a sign, a point at either end — stays typed, and is
    // the number it would be finished as: `12.` is 12, `.5` is 0.5; a sign
    // or a point alone keeps the value in force.
    const next = numberOfDigits(finished(read));
    if (next === undefined) {
      setDraft({ text: raw, over: value });
      return;
    }
    setDraft({ text: raw, over: next });
    if (!Object.is(next, value)) onNumber(next);
  };
  useEffect(() => {
    const input = box.current;
    if (!takeFocus || !input) return;
    input.focus();
    input.setSelectionRange(input.value.length, input.value.length);
    // Only as it is first drawn: a later render keeps the caret where it is.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  return (
    <PillInput
      ref={box}
      id={id}
      type="text"
      // The decimal keypad of an iPhone has no minus, so there a negative
      // number is typed on the text keyboard, as the number field does.
      inputMode={onIOS ? 'text' : 'decimal'}
      autoComplete="off"
      autoCorrect="off"
      spellCheck={false}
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
      onCompositionEnd={event => take(event.currentTarget.value)}
      onChange={event => {
        const raw = event.currentTarget.value;
        // An input method's text is read once it is composed: half of it
        // may be no number yet, and refusing it would undo the composition.
        if ((event.nativeEvent as InputEvent).isComposing) {
          setDraft({ text: raw, over: value });
          return;
        }
        take(raw);
      }}
    />
  );
}

/**
 * Half a number as the number it would be finished as; `undefined` for a
 * sign or a point alone, which is not one yet.
 */
function finished(read: string): string | undefined {
  if (read === '-' || read === '.' || read === '-.') return undefined;
  return read.replace(/^(-?)\./, '$10.').replace(/\.$/, '');
}

/** A number as the digits box shows it: every digit, the language's decimal mark. */
function digitsOf(value: unknown, decimal: string): string {
  const text = isExactNumberText(value)
    ? value
    : isFiniteNumber(value)
      ? plainDigits(String(value))
      : '';
  return decimal === '.' ? text : text.replace('.', decimal);
}

/**
 * A number as `String` writes it, without an exponent: `1e+21` is
 * `1000000000000000000000`, `1.5e-7` is `0.00000015`, so the box can edit
 * what it shows.
 */
function plainDigits(text: string): string {
  const match = /^(-?)(\d+)(?:\.(\d+))?e([+-]\d+)$/.exec(text);
  if (!match) return text;
  const [, sign = '', whole = '', fraction = '', power = '0'] = match;
  const digits = `${whole}${fraction}`;
  const point = whole.length + Number(power);
  if (point <= 0) return `${sign}0.${'0'.repeat(-point)}${digits}`;
  if (point >= digits.length)
    return `${sign}${digits}${'0'.repeat(point - digits.length)}`;
  return `${sign}${digits.slice(0, point)}.${digits.slice(point)}`;
}

/**
 * What a number's text is: `null` for nothing, the `number` a double holds
 * exactly, else the exact text; `undefined` while it is half a number or
 * none at all.
 */
function numberOfDigits(
  typed: string | undefined,
): NumberValue | null | undefined {
  if (typed === undefined) return undefined;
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
  const { locale } = useSurfaceDisplay();
  const exact = exactNumbers === 'integer' || exactNumbers === 'decimal';
  return (
    <ValueChips<NumberValue>
      value={value}
      // A number's text a double holds is that number, so a key `'42'` a
      // press handed over and a typed 42 are one value, not two chips.
      values={(Array.isArray(value) ? value : [])
        .filter(isNumberValue)
        .map(heldNumber)}
      onChange={onChange}
      label={label}
      disabled={disabled}
      invalid={invalid}
      parse={text => parseNumber(text, exact, locale)}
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
export function parseNumber(
  text: string,
  exact = false,
  locale?: string,
): NumberValue | null {
  const trimmed = text.trim();
  if (trimmed.length === 0) return null;
  if (exact) {
    // Read as the boxes read it, in the surface's language; a value a
    // double cannot hold keeps its digits, any other is read as before.
    const read = readTyped(trimmed, separatorsOf(locale));
    const digits = numberOfDigits(
      read === undefined ? undefined : finished(read),
    );
    if (typeof digits === 'string') return digits;
  }
  const parsed = Number(trimmed);
  return Number.isFinite(parsed) ? parsed : null;
}

/** A number's text a double holds as that number; anything else as it is. */
function heldNumber(value: NumberValue): NumberValue {
  return isExactNumberText(value) && doubleHolds(value) ? Number(value) : value;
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
