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

import type {
  FieldKindId,
  FieldOption,
  FilterValue,
} from '../../model/index.js';
import type { EditorDescriptor } from '../../filter/index.js';
import { UnsupportedValue } from './inputs/unsupported.js';
import { DateValue } from './inputs/date.js';
import { DurationValue } from './inputs/duration.js';
import { NumberValue } from './inputs/number.js';
import type {
  OptionSource,
  ValueCandidateSource,
} from '../../runtime/index.js';
import { RemoteValue } from './inputs/remote.js';
import { BooleanValue, DeletionValue, OptionValue } from './inputs/select.js';
import { SuggestedValue } from './inputs/suggested.js';
import { TextValue } from './inputs/text.js';
import type { ControlAria } from './inputs/shared.js';
import { useMemo } from 'react';
import { useSay } from '../kit/MessagesProvider.js';

/**
 * A number field that lets a half-typed number stay half typed. Lives with
 * the number input; re-exported here because the analysis editor uses it for
 * its own limits and having rows, which are numbers without being filter
 * values.
 */
export { FieldNumberInput, NumberInput } from './inputs/number.js';

export interface FilterValueEditorProps {
  /** What the field's kind says this operator needs. */
  editor: EditorDescriptor;
  /**
   * The kind that produced the descriptor. Only the fallback reads it, to
   * name the kind in the sentence saying why nothing here can be edited.
   */
  kind: FieldKindId;
  value: FilterValue;
  onChange(value: FilterValue): void;
  label: string;
  disabled?: boolean;
  /**
   * Whether the condition this value belongs to has been refused, which the
   * controls carry as `aria-invalid`: the pill's own `data-invalid` is a
   * border, and a border is not something a screen reader reads out.
   */
  invalid?: boolean;
  /**
   * Whether the value is never blank — a board's starred filter, whose
   * default comes back the moment it is emptied. A control that passes
   * through nothing on its way to a new answer (a date turned into a
   * calendar date not yet picked) then keeps the value in force until the
   * new one is given, rather than having its step undone under it.
   */
  required?: boolean;
  /** Every candidate of a `remote` editor at once, where a host holds the whole list. */
  options?: FieldOption[];
  /**
   * The searchable source behind a `remote` editor, from the runtime. With
   * neither this nor `options`, the value is typed.
   */
  source?: OptionSource | null;
  /**
   * The field's own values, counted from the data, behind a `text` editor
   * (`FilterTreeController.valueCandidates`). With it the text is typed or
   * picked from them; without it, typed.
   */
  candidates?: ValueCandidateSource | null;
  /**
   * What an empty typed box says instead of 「未设置」 — a board's search
   * filter says 「搜索…」, since an empty search is not a missing value but
   * the invitation to type one.
   */
  placeholder?: string;
  /**
   * The times a `duration` editor's gap may run from (N3): the other time
   * fields beside the condition's own, from the pill that holds it.
   */
  times?: readonly { value: string; label: string }[];
  /**
   * Which edge of an absolute date a single-bound control reads and edits:
   * `'end'` for `LTE` so a stored two-bound value shows its `to`, `'start'`
   * otherwise (#10842).
   */
  edge?: 'start' | 'end';
  /**
   * A date held to one day (`DashboardField.oneDay`): one calendar day, or
   * one of the days by name that have come.
   */
  oneDay?: boolean;
  /**
   * The words for a date that holds nothing, offered as a choice of its
   * own where the value may be blank — a board's optional date filter.
   */
  blank?: string;
  /** Told whether a date control asks for a day its value does not hold. */
  onAwaiting?: (awaiting: boolean) => void;
  /**
   * A form's word on its control (`ControlAria`): a visible label's id, a
   * hint, a value it cannot go without. A text, a number, a yes/no and a
   * list of options carry it — the controls a declared action's form draws.
   */
  control?: ControlAria;
}

/**
 * One value control, chosen by the descriptor the field kind produced.
 *
 * The kind decides the shape of a value and the editor it implies; this
 * component only renders that decision, which is why a custom kind needs no
 * change here beyond a renderer for a shape it invents.
 *
 * This switch is the one place that knows `EditorDescriptor.input` is a
 * closed union — every control behind it takes plain props and knows nothing
 * of the descriptor. That is the seam a per-kind renderer registry would be
 * cut along (docs/design/extension.md); until there is one, a kind picks one
 * of the members, and a shape outside the union has no control at all. It
 * used to fall through to a plain text input, which was the one answer the
 * extension point promises not to give: a kind that invented a value shape
 * had it quietly overwritten with a string by an editor that did not
 * understand it. The fallback now reads the value out and says nothing can
 * edit it, and admission refuses the condition for the same reason
 * (`filter.kind.unknown-editor`), so Apply does not run it either.
 */
export function FilterValueEditor(props: FilterValueEditorProps) {
  // The field's name and its options' labels are a definition's words: said
  // here, where every control below shows them (D2). What a control gives
  // back is a value, never a label.
  const say = useSay();
  const { label, options } = props;
  const shown = useMemo(
    () => options?.map(option => ({ ...option, label: say(option.label) })),
    [options, say],
  );
  return (
    <FilterValueControl
      {...props}
      label={say(label)}
      {...(shown ? { options: shown } : {})}
    />
  );
}

function FilterValueControl({
  editor,
  kind,
  value,
  onChange,
  label,
  disabled,
  invalid,
  required,
  options,
  source,
  candidates,
  placeholder,
  times,
  edge,
  oneDay,
  blank,
  onAwaiting,
  control,
}: FilterValueEditorProps) {
  switch (editor.input) {
    case 'none':
      return null;

    case 'number':
      return (
        <NumberValue
          value={value}
          onChange={onChange}
          label={label}
          disabled={disabled}
          invalid={invalid}
          range={editor.range === true}
          multiple={editor.multiple === true}
          control={control}
          {...(editor.exactNumbers
            ? { exactNumbers: editor.exactNumbers }
            : {})}
        />
      );

    case 'boolean':
      return (
        <BooleanValue
          value={value}
          onChange={onChange}
          label={label}
          disabled={disabled}
          invalid={invalid}
          control={control}
          {...(editor.options ? { options: editor.options } : {})}
        />
      );

    case 'deletion':
      return (
        <DeletionValue
          value={value}
          onChange={onChange}
          label={label}
          disabled={disabled}
          invalid={invalid}
        />
      );

    case 'select':
      return (
        <OptionValue
          label={label}
          disabled={disabled}
          invalid={invalid}
          value={value}
          multiple={editor.multiple === true}
          options={editor.options ?? []}
          control={control}
          onChange={onChange}
        />
      );

    case 'remote':
      return (
        <RemoteValue
          label={label}
          disabled={disabled}
          invalid={invalid}
          value={value}
          multiple={editor.multiple === true}
          options={options}
          source={source}
          remote={editor.remote}
          onChange={onChange}
        />
      );

    case 'date':
    case 'dateRange':
    case 'relativeDate':
      return (
        <DateValue
          value={value}
          onChange={onChange}
          label={label}
          disabled={disabled}
          invalid={invalid}
          range={editor.input === 'dateRange' || editor.range === true}
          withTime={editor.withTime === true}
          edge={edge}
          required={required}
          oneDay={oneDay}
          blank={blank}
          onAwaiting={onAwaiting}
        />
      );

    case 'text':
      if (candidates)
        return (
          <SuggestedValue
            value={value}
            onChange={onChange}
            label={label}
            disabled={disabled}
            invalid={invalid}
            multiple={editor.multiple === true}
            source={candidates}
          />
        );
      return (
        <TextValue
          value={value}
          onChange={onChange}
          label={label}
          disabled={disabled}
          invalid={invalid}
          multiple={editor.multiple === true}
          placeholder={placeholder}
          control={control}
        />
      );

    case 'duration':
      return (
        <DurationValue
          value={value}
          onChange={onChange}
          label={label}
          disabled={disabled}
          invalid={invalid}
          times={times ?? []}
        />
      );

    case 'predicate':
      // A condition, not a value: `ConditionPill` draws it as a block over
      // the same group editor the outer filter uses, and never reaches this
      // switch with one. There is no value control to give it here, which is
      // why this is `null` and not the fallback below — the shape is
      // supported, just not by a value editor.
      return null;

    default:
      // Unreachable through the union, and reachable at runtime: the
      // descriptor comes from a kind an application wrote. See above.
      return <UnsupportedValue kind={kind} value={value} />;
  }
}
