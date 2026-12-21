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

import { useRef, useState, useSyncExternalStore } from 'react';
import { useViewMessages } from '../../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../../kit/ViewSurface.js';
import { PillInput } from '../../kit/pills.js';
import type { NumberBoxProps } from './number.js';
import {
  decimalDigits,
  decimalMarkOf,
  digitsOf,
  exactValueOf,
  groupMarkOf,
  integerDigits,
  withoutGrouping,
} from './numberText.js';

/** What a digits box takes: an integer's digits, or a decimal's (#9959). */
export type DigitsGrammar = 'integer' | 'decimal';

/**
 * The box's text read as digits, ASCII with the decimal mark written `.`,
 * or `undefined` for text the box refuses. `decimal` is the surface
 * language's decimal mark, on a decimal box alone.
 */
export function readDigits(
  text: string,
  decimal: string | undefined,
): string | undefined {
  return decimal === undefined
    ? integerDigits(text)
    : decimalDigits(text, decimal);
}

/**
 * A value as the box shows it: every digit, no exponent, the decimal mark
 * the surface language's.
 */
export function shownDigits(value: unknown, decimal: string | undefined) {
  const digits = digitsOf(value);
  return decimal === undefined ? digits : digits.replace('.', decimal);
}

/** Digits that are no number yet: a minus alone, a mark with nothing after. */
const DRAFT = /^-?(?:\d*\.)?$/;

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
 * The digits box of a field the source reads exactly (#9015, #9959). On an
 * integer field it holds an integer's digits and nothing else
 * (`integerDigits`): an optional leading minus and decimal digits of any
 * script. On a decimal field it holds a decimal's (`decimalDigits`): the
 * same, with at most one decimal mark, the surface language's. A value a
 * double holds is given as the `number`, one it cannot hold as its exact
 * text, which the source writes as the number it spells. A key that would
 * make it anything else is refused, and the box keeps its text exactly as
 * it was; a paste has its white space and the surface language's group
 * mark left out first, and is refused whole if anything else is left. A
 * minus alone, or a decimal mark with no digit after it, keeps the value
 * in force, an empty box is no value, as the number field has them. An
 * input method's text is read once composed, by the same rule. It neither
 * steps nor groups, and shows a value from outside in ASCII digits. The
 * text being typed belongs to the value it was typed over, as `ValueChips`
 * keeps its entry: a value replaced from outside shows itself.
 */
export function DigitsInput({
  grammar,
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
}: NumberBoxProps & { grammar: DigitsGrammar }) {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const decimal = grammar === 'decimal' ? decimalMarkOf(locale) : undefined;
  // On the server there is no device to ask, so the first paint says nothing.
  const onIOS = useSyncExternalStore(noChange, iOS, () => false);
  const [draft, setDraft] = useState<{ text: string; over: unknown } | null>(
    null,
  );
  const text =
    draft !== null && Object.is(draft.over, value)
      ? draft.text
      : shownDigits(value, decimal);
  // What the box holds after an edit, read: refused (`false`) when it is no
  // digits of the box's grammar, and the box keeps the text it had.
  const take = (raw: string, pasted = false): boolean => {
    const shown = pasted
      ? withoutGrouping(raw, groupMarkOf(locale), decimal)
      : raw;
    const digits = readDigits(shown, decimal);
    if (digits === undefined) return false;
    const next = exactValueOf(digits);
    if (next === undefined) {
      // A minus alone, or a mark still to be followed, is no number yet:
      // the value in force stays.
      if (!DRAFT.test(digits)) return false;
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
      inputMode={onIOS ? 'text' : grammar === 'decimal' ? 'decimal' : 'numeric'}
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
        // Composed text that is no digits of the box is refused as a key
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
