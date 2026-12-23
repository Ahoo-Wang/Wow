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
import { XIcon } from 'lucide-react';
import { Combobox as ComboboxPrimitive } from '@base-ui/react';
import type { FieldOption } from '../../../model/index.js';
import {
  isReferenceFilterValue,
  type ReferenceItem,
} from '../../../filter/index.js';
import type { OptionSource } from '../../../runtime/index.js';
import { Button } from '../../components/button.js';
import {
  Combobox,
  ComboboxChip,
  ComboboxEmpty,
  ComboboxInput,
  ComboboxItem,
  ComboboxList,
  ComboboxValue,
  useComboboxAnchor,
} from '../../components/combobox.js';
import { useViewMessages } from '../../kit/MessagesProvider.js';
import type { DisplayContext } from '../../../runtime/reading/display.js';
import { useSurfaceDisplay } from '../../kit/ViewSurface.js';
import { ComboboxContent } from '../../kit/popups.js';
import { PillChips, PillChipsInput } from '../../kit/pills.js';
import { useCandidates } from './candidates.js';
import type { ValueProps } from './shared.js';
import { TextValue } from './text.js';

/**
 * A value the host looks up rather than the kind declaring it.
 *
 * Three ways in, by what the host wired: the whole list at once (`options`),
 * a searchable source (`source`, from `optionSource`), or neither — then
 * the field is typed, since nothing is lost by typing an id that is already
 * valid. The value keeps whatever shape it arrived in: a `reference` kind's
 * `{ items: [{ id, label }] }`, where the label rides with the id so a saved
 * view reopens without asking the source again, or a plain id list for a
 * host kind that stores only ids.
 */
export function RemoteValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  multiple,
  options,
  source,
  remote,
}: ValueProps & {
  multiple: boolean;
  options?: FieldOption[];
  source?: OptionSource | null;
  /** The remote the ids are named by (`EditorDescriptor.remote`). */
  remote?: string;
}) {
  if (!options && !source)
    return (
      <TextValue
        value={value}
        onChange={onChange}
        label={label}
        disabled={disabled}
        invalid={invalid}
        multiple={multiple}
      />
    );
  return (
    <CandidateValue
      value={value}
      onChange={onChange}
      label={label}
      disabled={disabled}
      invalid={invalid}
      multiple={multiple}
      options={options}
      source={source ?? null}
      remote={remote}
    />
  );
}

/** One candidate as the control holds it: the reference kind's own shape. */
const toItem = (option: FieldOption): ReferenceItem => ({
  id: option.value,
  label: option.label,
});

const sameItem = (a: ReferenceItem, b: ReferenceItem) => a.id === b.id;

/** The ids a plain (non-reference) value holds. */
function idsOf(value: unknown): (string | number)[] {
  const list = Array.isArray(value) ? value : [value];
  return list.filter(
    (entry): entry is string | number =>
      typeof entry === 'string' || typeof entry === 'number',
  );
}

/**
 * The surface's name for a reference id, read through the whole `display`
 * context so the React Compiler invalidates callers whenever `ViewSurface`
 * issues a new context for a label-cache version bump (#8207).
 */
function displayLabel(
  display: DisplayContext,
  remote: string | undefined,
  id: string | number,
): string {
  return remote !== undefined && display.labels
    ? display.labels.text(remote, id)
    : String(id);
}

function CandidateValue({
  value,
  onChange,
  label,
  disabled,
  invalid,
  multiple,
  options,
  source,
  remote,
}: ValueProps & {
  multiple: boolean;
  options?: FieldOption[];
  source: OptionSource | null;
  remote?: string;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const anchor = useComboboxAnchor();
  const [query, setQuery] = useState('');
  const [open, setOpen] = useState(false);
  // A host that handed over the whole list is not searched: the list is
  // filtered where it is, by label, and the source is left alone.
  const { state, more, retry } = useCandidates(
    options ? null : source,
    query,
    open,
  );

  const reference = isReferenceFilterValue(value);
  const listed: ReferenceItem[] = (options ?? state.items).map(toItem);
  // An id the candidates do not hold reads as the engine's name for it,
  // its id until that is known.
  const labelOf = (id: string | number): string =>
    listed.find(item => item.id === id)?.label ??
    displayLabel(display, remote, id);
  // A stored label that is only its id is no name: it is looked up too.
  const selected: ReferenceItem[] = reference
    ? value.items.map(item =>
        item.label === String(item.id)
          ? { id: item.id, label: labelOf(item.id) }
          : item,
      )
    : idsOf(value).map(id => ({ id, label: labelOf(id) }));

  // The value keeps its shape: labels travel with a reference, ids alone
  // with anything else.
  const write = (next: ReferenceItem[]) => {
    if (reference)
      onChange({
        items: next.map(item => ({ id: item.id, label: item.label })),
      });
    else if (multiple) onChange(next.map(item => item.id));
    else onChange(next[0]?.id ?? null);
  };

  const status =
    state.status === 'loading' && !state.loadingMore
      ? messages.label('label.filter.candidates-loading')
      : null;
  const footer = (
    <>
      {status !== null && (
        <div
          role="status"
          data-slot="candidate-status"
          className="fve:text-muted-foreground fve:px-2 fve:py-1.5 fve:text-xs"
        >
          {status}
        </div>
      )}
      {state.status === 'failed' && (
        <div
          role="alert"
          data-slot="candidate-status"
          data-failed=""
          className="fve:text-destructive fve:flex fve:items-center fve:justify-between fve:gap-2 fve:px-2 fve:py-1.5 fve:text-xs"
        >
          <span>{messages.label('label.filter.candidates-failed')}</span>
          <Button type="button" variant="ghost" size="xs" onClick={retry}>
            {messages.label('label.filter.candidates-retry')}
          </Button>
        </div>
      )}
      {state.status === 'success' && state.nextCursor !== null && (
        <div className="fve:px-1 fve:py-1">
          <Button
            type="button"
            variant="ghost"
            size="xs"
            className="fve:w-full"
            disabled={state.loadingMore}
            onClick={more}
          >
            {messages.label('label.filter.more-candidates')}
          </Button>
        </div>
      )}
    </>
  );
  // «No match» is an answer, not a pause: it is said once a page has come
  // back empty, never while one is on its way or after one failed.
  const empty = (options !== undefined || state.status === 'success') && (
    <ComboboxEmpty>{messages.label('label.filter.no-candidate')}</ComboboxEmpty>
  );
  // Named as the value box is: a listbox with no name is one axe refuses,
  // and a reader landing in it would not know what it lists.
  const list = (
    <ComboboxList aria-label={label}>
      {(item: ReferenceItem) => (
        <ComboboxItem key={String(item.id)} value={item}>
          {item.label}
        </ComboboxItem>
      )}
    </ComboboxList>
  );

  if (!multiple)
    return (
      <Combobox
        items={listed}
        value={selected[0] ?? null}
        onValueChange={next => write(next ? [next] : [])}
        open={open}
        onOpenChange={setOpen}
        onInputValueChange={setQuery}
        filter={options ? undefined : null}
        itemToStringLabel={(item: ReferenceItem) => item.label}
        isItemEqualToValue={sameItem}
        disabled={disabled}
      >
        <ComboboxInput
          aria-label={label}
          aria-invalid={invalid}
          placeholder={messages.label('label.filter.search-candidates')}
          className="fve:w-full"
        />
        <ComboboxContent className={VALUE_LIST}>
          {empty}
          {list}
          {footer}
        </ComboboxContent>
      </Combobox>
    );

  return (
    <Combobox
      multiple
      items={listed}
      value={selected}
      onValueChange={write}
      open={open}
      onOpenChange={setOpen}
      onInputValueChange={setQuery}
      filter={options ? undefined : null}
      itemToStringLabel={(item: ReferenceItem) => item.label}
      isItemEqualToValue={sameItem}
      disabled={disabled}
    >
      <PillChips ref={anchor} aria-invalid={invalid} data-slot="filter-chips">
        <ComboboxValue>
          {(items: ReferenceItem[]) => (
            <>
              {items.map(item => (
                <ComboboxChip
                  key={String(item.id)}
                  className="fve:max-w-full"
                  showRemove={false}
                >
                  <span className="fve:min-w-0 fve:truncate">{item.label}</span>
                  <ComboboxPrimitive.ChipRemove
                    render={<Button variant="ghost" size="icon-xs" />}
                    aria-label={messages.label('label.filter.remove-value', {
                      value: item.label,
                    })}
                    className="fve:-ml-1 fve:opacity-50 fve:hover:opacity-100"
                    data-slot="combobox-chip-remove"
                  >
                    <XIcon className="fve:pointer-events-none" />
                  </ComboboxPrimitive.ChipRemove>
                </ComboboxChip>
              ))}
              <PillChipsInput
                aria-label={label}
                placeholder={
                  items.length === 0
                    ? messages.label('label.filter.search-candidates')
                    : undefined
                }
              />
            </>
          )}
        </ComboboxValue>
      </PillChips>
      <ComboboxContent anchor={anchor} className={VALUE_LIST}>
        {empty}
        {list}
        {footer}
      </ComboboxContent>
    </Combobox>
  );
}

/**
 * The list is as wide as its longest value, at least as wide as the box it
 * drops from and at most a readable line: a condition's value box is
 * narrow, and a list held to its width cut every processor name to its
 * first three letters.
 */
const VALUE_LIST =
  'fve:w-max fve:min-w-(--anchor-width) fve:max-w-[min(28rem,var(--available-width))]';
