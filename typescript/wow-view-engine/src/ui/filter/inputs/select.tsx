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

import type { FieldOption } from '../../../model/index.js';
import {
  Select,
  SelectGroup,
  SelectItem,
  SelectValue,
} from '../../components/select.js';
import { SelectContent } from '../../kit/popups.js';
import { DELETION_STATES, isDeletionState } from '../../../filter/index.js';
import { deletionLabel } from '../../kit/summary.js';
import { useSay, useViewMessages } from '../../kit/MessagesProvider.js';
import { PillSelectTrigger } from '../../kit/pills.js';
import { ChoiceValue, scalarText, type ValueProps } from './shared.js';

/**
 * Yes or no, and neither.
 *
 * A blank leaf used to show "False", so a row the user had only just added
 * read as a condition already narrowing the list — and picking False, which
 * is what it looked like they had, changed nothing and fired no event. It
 * says `Not set` like every other blank value, rather than a word of its own.
 */
export function BooleanValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  control,
  options,
}: ValueProps & {
  /** The field's words for its answers (`'true'`, `'false'`), where it has them. */
  options?: readonly FieldOption[];
}) {
  const messages = useViewMessages();
  const say = useSay();
  const named = (
    answer: 'true' | 'false',
    key: 'label.boolean.true' | 'label.boolean.false',
  ) => {
    const own = options?.find(option => option.value === answer)?.label;
    return own === undefined ? messages.label(key) : say(own);
  };
  return (
    <ChoiceValue
      label={label}
      disabled={disabled}
      invalid={invalid}
      control={control}
      value={typeof value === 'boolean' ? String(value) : null}
      placeholder={messages.label('label.filter.not-set')}
      items={[
        { label: named('true', 'label.boolean.true'), value: 'true' },
        { label: named('false', 'label.boolean.false'), value: 'false' },
      ]}
      onChange={next => onChange(next === 'true')}
    />
  );
}

/**
 * Which records a soft-deleting source shows: the three readings of Wow's
 * `DELETION` filter, worded by the catalogue. Blank is the source's own
 * default, not deleted, which the applied bar says on its own (D17-2).
 */
export function DeletionValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
}: ValueProps) {
  const messages = useViewMessages();
  return (
    <ChoiceValue
      label={label}
      disabled={disabled}
      invalid={invalid}
      value={isDeletionState(value) ? value : null}
      placeholder={messages.label('label.filter.not-set')}
      items={DELETION_STATES.map(state => ({
        label: messages.label(deletionLabel(state)),
        value: state,
      }))}
      onChange={next => onChange(next)}
    />
  );
}

/**
 * One or several of a declared list of options. The option's own value is
 * what is stored: the control speaks in text, and the text is mapped back.
 */
export function OptionValue({
  label,
  disabled,
  invalid,
  value,
  multiple,
  options,
  control,
  onChange,
}: ValueProps & { multiple: boolean; options: readonly FieldOption[] }) {
  const messages = useViewMessages();
  const items = options.map(option => ({
    label: messages.say(option.label),
    value: String(option.value),
  }));
  const byText = new Map(options.map(option => [String(option.value), option]));
  // Preserve the stored type (e.g. a number) for values no longer listed in
  // `options` so selecting another option never rewrites them as strings.
  const storedByText = new Map<string, string | number>();
  for (const entry of Array.isArray(value) ? value : [value]) {
    if (typeof entry === 'string' || typeof entry === 'number') {
      const text = String(entry);
      if (!storedByText.has(text)) storedByText.set(text, entry);
    }
  }
  const labelOf = new Map(items.map(item => [item.value, item.label]));
  const notSet = messages.label('label.filter.not-set');
  // Several chosen read as the applied chip under the editor reads them,
  // joined as the catalogue joins a list (「待发货、部分发货」): the library's
  // own join is an ASCII 「, 」 whatever the language (second review R2-78).
  const chosenText = (chosen: unknown) => {
    const texts = (Array.isArray(chosen) ? chosen : [chosen])
      .filter((entry): entry is string => typeof entry === 'string')
      .map(entry => labelOf.get(entry) ?? entry);
    return texts.length === 0
      ? notSet
      : texts.join(messages.label('label.filter.join'));
  };
  const selected = (Array.isArray(value) ? value : [value])
    .map(scalarText)
    .filter(entry => entry.length > 0);

  return (
    <Select
      items={items}
      multiple={multiple}
      disabled={disabled}
      value={multiple ? selected : (selected[0] ?? null)}
      onValueChange={next => {
        const chosen = (Array.isArray(next) ? next : [next])
          .filter((entry): entry is string => typeof entry === 'string')
          .map(
            entry =>
              byText.get(entry)?.value ?? storedByText.get(entry) ?? entry,
          );
        onChange(multiple ? chosen : (chosen[0] ?? null));
      }}
    >
      {/* Fills the room the pill has left and gives it all back when there
          is none. The registry's trigger is `w-fit`, and this used to ask
          for `min-w-40` on top of it: 160px is a floor a flex item reports
          upwards whatever its container's width is, so the select grew out
          of the pill's own border and under the ✕ beside it — 37px of it at
          1280 and 104px at 420, where the chevron was no longer the element
          at its own coordinates. `w-full min-w-0` says the same thing the
          other way round: as wide as there is room for, and the chosen value
          is clamped by the registry's own `*:data-[slot=select-value]:line-clamp-1`
          rather than by the pill. */}
      <PillSelectTrigger
        id={control?.id}
        aria-label={label}
        aria-invalid={invalid}
        aria-required={control?.required}
        aria-describedby={control?.describedBy}
        size="sm"
        className="fve:w-full fve:min-w-0"
      >
        {/*
         * The placeholder belongs to the value, not to the root: `Select`
         * takes no such prop, so passing it there left a blank enum as an
         * empty `data-placeholder` span — a box saying nothing, beside a
         * text and a number field that both said `Not set`.
         */}
        <SelectValue placeholder={notSet}>{chosenText}</SelectValue>
      </PillSelectTrigger>
      <SelectContent
        alignItemWithTrigger={false}
        align="start"
        aria-label={label}
      >
        <SelectGroup>
          {items.map(item => (
            <SelectItem key={item.value} value={item.value}>
              {item.label}
            </SelectItem>
          ))}
        </SelectGroup>
      </SelectContent>
    </Select>
  );
}
