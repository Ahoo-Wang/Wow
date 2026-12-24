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

import { useId, useState } from 'react';
import { FieldError } from '../components/field.js';
import { Input } from '../components/input.js';
import { NumberInput } from '../filter/FilterValueEditor.js';

/**
 * Number input that keeps out-of-range values visible, marks them invalid,
 * and explains the rule (`LimitField` pattern, #9957). Clears automatically
 * whenever the committed draft value changes underneath (revert, view switch).
 */
export function BoundedNumberInput({
  label,
  className,
  disabled,
  value: committed,
  placeholder,
  valid,
  errorText,
  onCommit,
}: {
  label: string;
  className?: string;
  disabled?: boolean;
  value: number | undefined;
  placeholder?: string;
  valid(value: number | null): boolean;
  errorText: string;
  onCommit(value: number | null): void;
}) {
  const errorId = useId();
  const [typed, setTyped] = useState<{
    value: number | null;
    over: number | undefined;
  } | null>(null);
  const held = typed?.over === committed ? typed : null;
  const shown = held ? held.value : committed;
  const invalid =
    held !== null || (committed !== undefined && !valid(committed));
  return (
    <>
      <NumberInput
        label={label}
        chrome="box"
        className={className}
        disabled={disabled}
        invalid={invalid}
        describedBy={invalid ? errorId : undefined}
        value={shown ?? undefined}
        placeholder={placeholder}
        onNumber={next => {
          if (valid(next)) {
            setTyped(null);
            onCommit(next);
          } else {
            setTyped({ value: next, over: committed });
          }
        }}
      />
      {invalid && (
        <FieldError id={errorId} className="fve:basis-full">
          {errorText}
        </FieldError>
      )}
    </>
  );
}

/**
 * Controlled ISO currency code input synced to the committed draft code so
 * reverting the view updates the box and blurring does not write back (#9957).
 */
export function CurrencyCodeInput({
  label,
  placeholder,
  disabled,
  value: currency,
  onCommit,
}: {
  label: string;
  placeholder: string;
  disabled?: boolean;
  value: string | undefined;
  onCommit(code: string | undefined): void;
}) {
  const committed = currency ?? '';
  const [typed, setTyped] = useState<{ value: string; over: string } | null>(
    null,
  );
  const shown = typed?.over === committed ? typed.value : committed;
  return (
    <Input
      data-slot="derived-currency"
      aria-label={label}
      placeholder={placeholder}
      className="fve:h-7 fve:w-24 fve:uppercase"
      maxLength={3}
      disabled={disabled}
      value={shown}
      onChange={event =>
        setTyped({ value: event.currentTarget.value, over: committed })
      }
      onBlur={event => {
        const code = event.currentTarget.value.trim().toUpperCase();
        setTyped(null);
        if (code !== committed) onCommit(code || undefined);
      }}
    />
  );
}
