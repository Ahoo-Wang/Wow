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
  type RefObject,
} from 'react';
import { NumberField as NumberFieldPrimitive } from '@base-ui/react';
import { XIcon } from 'lucide-react';
import { cn } from 'cn';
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
import {
  InputGroup,
  InputGroupAddon,
  InputGroupInput,
} from '../../components/input-group.js';
import { IconButton } from '../../kit/IconButton.js';
import { useViewMessages } from '../../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../../kit/ViewSurface.js';
import {
  controlChromeVariants,
  PillInput,
  type ControlChromeProps,
} from '../../kit/pills.js';
import { ValueChips } from './chips.js';
import {
  digitsOf,
  groupMarkOf,
  integerDigits,
  integerOf,
  parseNumber,
  withoutGrouping,
} from './numberText.js';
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
  /** The input element, for a caller that moves the focus to it. */
  inputRef?: RefObject<HTMLInputElement | null>;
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
 * 2^53 is the real case and grouping is noise — takes an integer's digits
 * (`DigitsInput`). Any other field, one read exactly as decimals included,
 * is the number field, as ever. On a field read exactly a value its box
 * cannot show as it is — a text a double cannot hold — is shown as it is,
 * read-only, until it is cleared (`HeldNumber`); on one that is not, the
 * number field shows the number the text is sent as.
 */
export function FieldNumberInput({
  exactNumbers,
  ...props
}: NumberBoxProps & { exactNumbers?: FieldDefinition['exactNumbers'] }) {
  const integer = exactNumbers === 'integer';
  const held = integer
    ? integerDigits(digitsOf(props.value)) === undefined
    : exactNumbers === 'decimal' &&
      isExactNumberText(props.value) &&
      !doubleHolds(props.value);
  // A held value cleared: the box that takes its place takes the focus.
  const box = useRef<HTMLInputElement | null>(null);
  const refocus = useRef(false);
  useEffect(() => {
    if (held || !refocus.current) return;
    refocus.current = false;
    box.current?.focus();
  });
  if (held)
    return (
      <HeldNumber
        {...props}
        onNumber={next => {
          refocus.current = true;
          props.onNumber(next);
        }}
      />
    );
  return integer ? (
    <DigitsInput {...props} inputRef={box} />
  ) : (
    <NumberInput {...props} inputRef={box} />
  );
}

/**
 * A value the field's box cannot show as it is — a text a double cannot
 * hold in the number field, a fraction in an integer's digits box — shown
 * as it is, read-only: never a rounded number while the condition holds
 * another. Cleared, by its × or by Delete or Backspace, the field's box
 * takes its place and the focus.
 */
function HeldNumber({
  value,
  onNumber,
  label,
  disabled,
  invalid,
  chrome,
  className,
  describedBy,
  id,
  required,
}: NumberBoxProps) {
  const messages = useViewMessages();
  const text = digitsOf(value);
  const clear = () => onNumber(null);
  return (
    <InputGroup
      data-slot="held-number"
      data-disabled={disabled || undefined}
      className={cn(controlChromeVariants({ chrome }), className)}
    >
      <InputGroupInput
        id={id}
        readOnly
        value={text}
        aria-label={label}
        aria-invalid={invalid}
        aria-required={required}
        aria-describedby={describedBy}
        disabled={disabled}
        onKeyDown={event => {
          if (event.key === 'Backspace' || event.key === 'Delete') {
            event.preventDefault();
            clear();
          }
        }}
      />
      <InputGroupAddon align="inline-end">
        <IconButton
          type="button"
          variant="ghost"
          size="icon-xs"
          disabled={disabled}
          label={messages.label('label.filter.remove-value', { value: text })}
          onClick={clear}
        >
          <XIcon />
        </IconButton>
      </InputGroupAddon>
    </InputGroup>
  );
}

const noChange = () => () => {};

/** Whether this is an iPhone or iPad, whose number keypad has no minus. */
function iOS(): boolean {
  if (typeof navigator === 'undefined') return false;
  return (
    /iP(hone|ad|od)/.test(navigator.userAgent) ||
    (navigator.userAgent.includes('Macintosh') && navigator.maxTouchPoints > 1)
  );
}

/**
 * The digits box of an integer field the source reads exactly (#9015). It
 * holds an integer's digits and nothing else (`integerDigits`): an
 * optional leading minus and decimal digits of any script. A value a
 * double holds is given as the `number`, one it cannot hold as its exact
 * text, which the source writes as the number it spells. A key that would
 * make it anything else is refused, and the box keeps its text exactly as
 * it was; a paste has its white space and the surface language's group
 * mark left out first, and is refused whole if anything else is left. A
 * minus alone keeps the value in force, an empty box is no value, as the
 * number field has them. An input method's text is read once composed, by
 * the same rule. It neither steps nor groups, and shows a value from
 * outside in ASCII digits. The text being typed belongs to the value it was
 * typed over, as `ValueChips` keeps its entry: a value replaced from
 * outside shows itself.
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
  inputRef,
}: NumberBoxProps) {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  // On the server there is no device to ask, so the first paint says nothing.
  const onIOS = useSyncExternalStore(noChange, iOS, () => false);
  const [draft, setDraft] = useState<{ text: string; over: unknown } | null>(
    null,
  );
  const text =
    draft !== null && Object.is(draft.over, value)
      ? draft.text
      : digitsOf(value);
  // What the box holds after an edit, read: refused (`false`) when it is no
  // integer's digits, and the box keeps the text it had.
  const take = (raw: string, pasted = false): boolean => {
    const shown = pasted ? withoutGrouping(raw, groupMarkOf(locale)) : raw;
    const digits = integerDigits(shown);
    if (digits === undefined) return false;
    const next = integerOf(digits);
    if (next === undefined) {
      // A minus alone is no number yet: the value in force stays.
      if (digits !== '-') return false;
      setDraft({ text: shown, over: value });
      return true;
    }
    setDraft({ text: shown, over: next });
    if (!Object.is(next, value)) onNumber(next);
    return true;
  };
  // An input method's text not yet composed, and what the box held before.
  const composing = useRef<{ text: string; over: unknown } | null>(null);
  return (
    <PillInput
      ref={inputRef}
      id={id}
      type="text"
      // The number keypad of an iPhone has no minus, so there a negative
      // number is typed on the text keyboard, as the number field does.
      inputMode={onIOS ? 'text' : 'numeric'}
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
      onBlur={event => {
        // Left before the composition ended: what was composed is typed.
        if (composing.current !== null) {
          composing.current = null;
          take(event.currentTarget.value);
        }
        setDraft(null);
      }}
      onCompositionStart={() => {
        composing.current = { text, over: value };
      }}
      onCompositionEnd={event => {
        const before = composing.current;
        composing.current = null;
        // Composed text that is no integer's digits is refused as a key
        // is: the box holds what it held before the composition.
        if (!take(event.currentTarget.value)) setDraft(before);
      }}
      onChange={event => {
        const raw = event.currentTarget.value;
        const { inputType, isComposing } = event.nativeEvent as InputEvent;
        // An input method's text is read once it is composed: half of it
        // may be no number yet, and refusing it would undo the composition.
        if (isComposing || composing.current !== null) {
          setDraft({ text: raw, over: value });
          return;
        }
        take(
          raw,
          inputType === 'insertFromPaste' || inputType === 'insertFromDrop',
        );
      }}
    />
  );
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
      // A number's text a double holds is that number, so a key `'42'` a
      // press handed over and a typed 42 are one value, not two chips.
      values={(Array.isArray(value) ? value : [])
        .filter(isNumberValue)
        .map(heldNumber)}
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
