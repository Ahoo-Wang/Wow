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

import type { ReactNode } from 'react';
import { Combobox as ComboboxPrimitive } from '@base-ui/react';
import { XIcon } from 'lucide-react';
import type { FilterValue } from '../../../model/index.js';
import { Button } from '../../components/button.js';
import { ComboboxChip } from '../../components/combobox.js';
import {
  Select,
  SelectGroup,
  SelectItem,
  SelectValue,
} from '../../components/select.js';
import { IconTooltip } from '../../kit/IconButton.js';
import { SelectContent } from '../../kit/popups.js';
import { useSay, useViewMessages } from '../../kit/MessagesProvider.js';
import { PillSelectTrigger, type ControlChromeProps } from '../../kit/pills.js';

/** What every value control is given: the value in force, and where to put it. */
export interface ValueProps {
  value: FilterValue;
  onChange(value: FilterValue): void;
  label: string;
  disabled?: boolean;
  /**
   * Whether the condition holding this value is refused.
   *
   * The pill draws itself invalid from its own `data-invalid`, which is a
   * border and nothing else: a reader who never sees the border hears a
   * perfectly ordinary control. Every control a value is typed or picked in
   * carries the mark, because the value is one answer however many boxes it
   * takes to say — a range is refused for being inverted, not for either end.
   */
  invalid?: boolean;
  /** What a form outside a condition says of the control; see `ControlAria`. */
  control?: ControlAria;
}

/**
 * What a form that is not a condition — a declared action's — says of a
 * control besides its name: the id a visible label points at, the hint it
 * is described by, and that it must be filled.
 */
export interface ControlAria {
  /** The control's id, for a visible `<label htmlFor>` to point at. */
  id?: string;
  /** Ids of the hints the control is described by (`aria-describedby`). */
  describedBy?: string;
  /** It must be filled (`aria-required`). */
  required?: boolean;
}

/**
 * One of a short, fixed list of answers.
 *
 * Inside a condition pill, which is where all but one of these stand, the
 * pill is the field and the select draws no chrome of its own (D12). The
 * one outside is the group block's and/or, which has nothing around it to
 * be that edge and asks for it back with `chrome="box"`.
 */
export function ChoiceValue({
  label,
  disabled,
  invalid,
  value,
  items,
  placeholder,
  chrome,
  control,
  onChange,
}: ControlChromeProps & {
  label: string;
  disabled?: boolean;
  invalid?: boolean;
  control?: ControlAria;
  /** `null` shows the placeholder: nothing has been chosen yet. */
  value: string | null;
  items: { label: string; value: string }[];
  placeholder?: string;
  onChange(value: string): void;
}) {
  // A choice may be a definition's words: said where it is shown.
  const say = useSay();
  const shown = items.map(item => ({ ...item, label: say(item.label) }));
  // The select and the list it opens go by one name.
  const name = say(label);
  return (
    <Select
      items={shown}
      value={value}
      disabled={disabled}
      onValueChange={next => onChange(String(next))}
    >
      <PillSelectTrigger
        id={control?.id}
        aria-label={name}
        aria-invalid={invalid}
        aria-required={control?.required}
        aria-describedby={control?.describedBy}
        size="sm"
        chrome={chrome}
        className="fve:max-w-full fve:min-w-0"
      >
        <SelectValue placeholder={placeholder} />
      </PillSelectTrigger>
      <SelectContent
        alignItemWithTrigger={false}
        align="start"
        aria-label={name}
      >
        <SelectGroup>
          {shown.map(item => (
            <SelectItem key={item.value} value={item.value}>
              {item.label}
            </SelectItem>
          ))}
        </SelectGroup>
      </SelectContent>
    </Select>
  );
}

/**
 * The two ends of a range, with the word that joins them between.
 *
 * Two boxes side by side are two answers; a range is one, and nothing on the
 * row said so — «金额 介于 100 ———— 5,000» read as two numbers the user had
 * been asked for separately. The separator is the same one the applied bar
 * prints between the ends of a range (`label.filter.range-join`), so the
 * condition is punctuated the same way wherever it is read. It is
 * `aria-hidden`: each box is already named for the end it holds
 * (`label.filter.range-from` / `range-to`), and a reader that also spoke the
 * tilde would hear punctuation in the middle of a form.
 *
 * Both ends are `flex-1` against it, so they share whatever the pill has left
 * and neither is the one that gives.
 */
export function RangeRow({ from, to }: { from: ReactNode; to: ReactNode }) {
  const messages = useViewMessages();
  return (
    <div className="fve:flex fve:min-w-0 fve:items-center fve:gap-2">
      {from}
      <span
        aria-hidden="true"
        className="fve:text-muted-foreground fve:shrink-0"
      >
        {messages.label('label.filter.range-join')}
      </span>
      {to}
    </div>
  );
}

/** Only scalars are shown as text; an object value has its own editor. */
export function scalarText(value: unknown): string {
  switch (typeof value) {
    case 'string':
      return value;
    case 'number':
    case 'boolean':
    case 'bigint':
      return value.toString();
    default:
      return '';
  }
}

/**
 * The list is as wide as its longest value, at least as wide as the box it
 * drops from and at most a readable line: a condition's value box is
 * narrow, and a list held to its width cut every processor name to its
 * first three letters.
 */
export const VALUE_LIST =
  'fve:w-max fve:min-w-(--anchor-width) fve:max-w-[min(28rem,var(--available-width))]';

/**
 * A picked value in a multi-value combobox, with a remove button named after
 * it and said on hover like every icon button here (D12).
 */
export function ValueChip({ label }: { label: string }) {
  const messages = useViewMessages();
  return (
    <ComboboxChip
      aria-label={label}
      className="fve:max-w-full"
      showRemove={false}
    >
      <span className="fve:min-w-0 fve:truncate">{label}</span>
      {/* The registry's chip draws its ✕ with no name; the primitive's own
          remove part, named after the value and said on hover like every icon
          button here (D12). */}
      <IconTooltip
        label={messages.label('label.filter.remove-value', { value: label })}
        render={
          <ComboboxPrimitive.ChipRemove
            data-slot="combobox-chip-remove"
            className="fve:-ml-1 fve:opacity-50 fve:hover:opacity-100"
            render={<Button variant="ghost" size="icon-xs" />}
          />
        }
      >
        <XIcon className="fve:pointer-events-none" />
      </IconTooltip>
    </ComboboxChip>
  );
}
