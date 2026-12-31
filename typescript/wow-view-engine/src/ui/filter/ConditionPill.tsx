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

import { useId } from 'react';
import { EqualNotIcon, XIcon } from 'lucide-react';
import { cn } from 'cn';
import {
  FilterOperators,
  type FieldOption,
  type FilterLeaf,
  type FilterOperatorName,
} from '../../model/index.js';
import {
  filterIndexes,
  isBlankLeafValue,
  type FieldKind,
  type FilterPath,
} from '../../filter/index.js';
import { holdsTime } from '../../filter/kinds/duration.js';
import type { FilterTreeController } from '../../react/index.js';
import { IconButton, IconTooltip } from '../kit/IconButton.js';
import { Badge } from '../components/badge.js';
import { Toggle } from '../components/toggle.js';
import {
  Select,
  SelectGroup,
  SelectItem,
  SelectValue,
} from '../components/select.js';
import { Tooltip, TooltipTrigger } from '../components/tooltip.js';
import { SelectContent, TooltipContent } from '../kit/popups.js';
import {
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { FilterValueEditor } from './FilterValueEditor.js';
import { TEXT_UI } from '../kit/layout.js';
import { PendingDot, PENDING_AT_CORNER } from '../kit/PendingDot.js';
import { PillSelectTrigger } from '../kit/pills.js';
import { rawValueText, UnsupportedValue } from './inputs/unsupported.js';
import type { GroupBlock } from './GroupBlock.js';
import { NestedPredicate } from './NestedPredicate.js';
import { useConditionFocus } from './conditionFocus.js';
import { recordIssueNamer } from '../record/issueNames.js';

/**
 * The pill's own frame, shared by the editable condition and the read-only
 * one, so a condition nothing can edit is still recognisably a condition and
 * sits in the same track as its neighbours. The gap is 2px and not 4: at the
 * track's floor (`ConditionStrip`) a negated condition with the longest
 * operator has about 3px to spare, and 2px more between its parts would put
 * its answer on a second line.
 */
const PILL_FRAME = cn(
  'fve:border-border fve:bg-muted/40 fve:data-[blank]:border-dashed fve:data-[invalid]:border-destructive fve:data-[warning]:border-warning fve:@[39.375rem]:data-[wide]:col-span-2 fve:relative fve:flex fve:min-w-0 fve:flex-wrap fve:items-center fve:gap-0.5 fve:rounded-md fve:border fve:py-0.5 fve:pr-0.5 fve:pl-1.5',
  TEXT_UI,
);

/**
 * One condition: a field, an operator and whatever value editor the kind
 * implies, as one inline pill. Blank — a field chosen and nothing said yet —
 * it is dashed; wrong, it is marked invalid. A condition that holds a tree
 * is a block instead: its header is the same field and operator, its body
 * the group it holds.
 *
 * A condition whose kind the registry does not know is drawn read-only. The
 * picker cannot produce one (`fieldsFor`), so it only ever arrives from a
 * stored config whose definition has since changed, and the only two things
 * the user can do with it are read it and take it out — which is exactly
 * what the read-only pill offers.
 */
export function ConditionPill({
  filter,
  leaf,
  path,
  disabled,
  optionsFor,
  isPending,
  negatable,
  negated,
  Group,
}: {
  filter: FilterTreeController;
  leaf: FilterLeaf;
  path: FilterPath;
  disabled?: boolean;
  optionsFor?: (remote: string) => FieldOption[] | undefined;
  isPending?: (path: FilterPath) => boolean;
  /**
   * Whether the pill offers its negation switch (D18-7). Simple mode's
   * strip does; advanced mode has the group operator for the same thing,
   * and a switch beside a "None of" header would say it twice.
   */
  negatable?: boolean;
  /**
   * True when this condition is held as "not this". The pill says so and
   * offers to undo it; what the tree stores it as is the kernel's, and
   * `path` is this condition's path either way — `remove` takes out the
   * whole of it without this component knowing there is a wrapper.
   */
  negated?: boolean;
  /**
   * What a condition that holds a tree draws that tree with: `GroupBlock`,
   * handed down by the group that draws this pill. A group draws its pills
   * and such a pill draws a group, so one of the two has to be told the
   * other rather than import it — a circle of imports inside a folder is
   * what the architecture suite refuses (R2-94).
   */
  Group: typeof GroupBlock;
}) {
  const messages = useViewMessages();
  const focus = useConditionFocus();
  const pending = isPending?.(path) === true;
  const field = filter.fields.find(entry => entry.name === leaf.field);
  const label = messages.say(field?.label ?? leaf.field);
  const kind = field && filter.kinds?.get(field.kind);
  // The operator the condition holds, among the ones offered or not: a
  // saved condition whose operator the source no longer supports showed the
  // protocol's word in the select, 「CONTAIN…」, because the select knew no
  // label for a value it did not list (second review R1-P1-5). It is listed
  // now, in its own word and not to be chosen again.
  const offered = filter.operatorsFor(leaf.field);
  const refusedOperator = !offered.includes(leaf.operator);
  const operators = [
    ...offered,
    ...(refusedOperator ? [leaf.operator] : []),
  ].map(operator => ({
    label: operatorLabel(messages, operator, kind),
    value: operator,
  }));
  const reasonId = useId();
  const editor = filter.editorFor(path);
  // A field the definition still declares, of a kind the registry does not
  // know. A field the definition has dropped is a different finding
  // (`filter.field.unknown`) with a different fix — this one names a kind
  // that could be registered.
  const unregistered = field !== undefined && kind === undefined;
  const blank =
    field !== undefined &&
    kind !== undefined &&
    filter.kinds !== undefined &&
    isBlankLeafValue(leaf.value, leaf.operator, field, kind, filter.kinds);
  // `validateFilter` addresses a node as ['children', 0, 'children', 1, …];
  // its numeric segments are exactly this leaf's path.
  // An error marks the pill invalid; a warning marks it, in the theme's
  // warning colour, without saying it is wrong — the condition still runs.
  const own = filter.issues.filter(found =>
    samePath(filterIndexes(found.path), path),
  );
  const invalid = own.some(found => found.severity === 'error');
  const warned = !invalid && own.some(found => found.severity === 'warning');
  // Which control is wrong, and not only which pill. `data-invalid` below
  // is a border, and a border is nothing a screen reader reads: a reader
  // tabbing into a refused condition heard an ordinary select and an
  // ordinary box. The code says which one it is about — an operator the
  // kind does not support is the select's, a value rule is the value
  // editor's, and a field the definition has dropped is the whole
  // condition's, so both carry it: there is no control for the field, whose
  // name is the word at the front of the pill.
  const errors = own.filter(found => found.severity === 'error');
  const invalidOperator = errors.some(
    found => !found.code.startsWith('filter.value.'),
  );
  const invalidValue = errors.some(
    found => !found.code.startsWith('filter.operator.'),
  );
  const holdsTree = editor?.input === 'predicate';
  // Several controls side by side — a range's two ends, a duration's four, a
  // date's shape and what that shape asks for — need two cells' room; below
  // two columns (`39.375rem` = 2 × 19.5rem + 0.375rem gap) there is only the
  // one. The input decides, never the value: a relative date whose amount is
  // being retyped holds nothing for a moment, and the pill must not change
  // width under the reader's hands. A list of numbers is one control: its
  // values wrap in the one cell, which costs less than the row a second cell
  // takes from its neighbours.
  const wide =
    editor?.range === true ||
    editor?.input === 'date' ||
    editor?.input === 'dateRange' ||
    editor?.input === 'relativeDate' ||
    editor?.input === 'duration';

  // The select and the list it opens go by one name.
  const operatorName = messages.label('label.filter.operator-of', {
    field: label,
  });
  const operatorSelect = (
    <Select
      items={operators}
      value={leaf.operator}
      disabled={disabled}
      onValueChange={value => {
        if (typeof value === 'string')
          filter.updateLeaf(path, { operator: value });
      }}
    >
      {/* One border per condition (D12): the pill is the field, so the
          select inside it draws none of its own. The variant carries that,
          not a `className` of colours — `ui/kit/variants.tsx`. */}
      <PillSelectTrigger
        aria-label={operatorName}
        aria-invalid={invalidOperator || undefined}
        size="sm"
        // The height is set under the registry's own `size=sm` condition: a
        // bare `h-6` loses to it. The text and the gap to the chevron are
        // what `filter-operator-sizer` measures below.
        className={cn(
          'fve:w-full fve:gap-0.5 fve:px-1 fve:data-[size=sm]:h-6',
          TEXT_UI,
        )}
      >
        <SelectValue />
      </PillSelectTrigger>
      <SelectContent
        alignItemWithTrigger={false}
        align="start"
        aria-label={operatorName}
      >
        <SelectGroup>
          {operators.map(operator => (
            <SelectItem
              key={operator.value}
              value={operator.value}
              disabled={refusedOperator && operator.value === leaf.operator}
            >
              {operator.label}
            </SelectItem>
          ))}
        </SelectGroup>
      </SelectContent>
    </Select>
  );

  // As wide as the operator chosen, and no wider: sized to the longest one
  // on offer, a word of two characters held the room of eight, and a third
  // column of conditions did not fit. So the value beside it moves when the
  // reader changes the operator. The label is laid, unseen and
  // unheard, in the select's own grid cell and sets the column, so that no
  // word is cut mid-glyph (second review R2-78); the padding is the
  // trigger's, its gap and its chevron's.
  const operatorControl = (
    <div data-slot="filter-operator" className="fve:grid fve:shrink-0">
      <div className="fve:col-start-1 fve:row-start-1 fve:min-w-12">
        {operatorSelect}
      </div>
      <span
        aria-hidden
        data-slot="filter-operator-sizer"
        className={cn(
          'fve:invisible fve:col-start-1 fve:row-start-1 fve:h-0 fve:overflow-hidden fve:pr-6 fve:pl-1 fve:whitespace-nowrap',
          TEXT_UI,
        )}
      >
        {operatorLabel(messages, leaf.operator, kind)}
      </span>
    </div>
  );

  // Both trailing buttons are 24px square, the least a target may be (WCAG
  // 2.5.8).
  const remove = (
    <IconButton
      label={messages.label('label.filter.remove-of', { field: label })}
      variant="ghost"
      size="icon-xs"
      disabled={disabled}
      onClick={event => {
        focus.removing(event.currentTarget);
        filter.remove(path);
      }}
    >
      <XIcon />
    </IconButton>
  );

  // The switch sits with the ✕ at the end, so a condition that is not
  // negated reads as the plain sentence it is; once pressed, the word joins
  // the sentence in front of the operator — "Created *not* between …" — and
  // the switch stays pressed to say where it is undone. The two are one
  // state: `data-negated` on the pill is what a test and a stylesheet read.
  const negate = negatable && (
    <IconTooltip
      label={messages.label('label.filter.negate-of', { field: label })}
      render={
        <Toggle
          data-slot="filter-negate"
          size="sm"
          className="fve:size-6 fve:min-w-6 fve:px-0"
          pressed={negated === true}
          disabled={disabled}
          onPressedChange={() => filter.negate(path)}
        />
      }
    >
      <EqualNotIcon />
    </IconTooltip>
  );
  const negatedWord = negated && (
    <Badge
      data-slot="filter-negated"
      variant="secondary"
      className="fve:shrink-0 fve:px-1"
    >
      {messages.label('label.filter.negated')}
    </Badge>
  );

  // The field's name is as wide as it is, up to 4rem, and the one word on
  // this row that truncates past it. The whole of it is one hover away — a
  // `Tooltip` rather than the native `title` this used to be (D16), because
  // the ellipsis is just as final for a keyboard and a touch user, who never
  // get `title` at all.
  const name = (
    <Tooltip>
      <TooltipTrigger
        render={
          <span className="fve:max-w-16 fve:shrink-0 fve:truncate fve:font-medium" />
        }
      >
        {label}
      </TooltipTrigger>
      <TooltipContent>{label}</TooltipContent>
    </Tooltip>
  );

  if (unregistered)
    return (
      <div
        data-slot="filter-condition"
        data-path={path.join('.')}
        data-unsupported=""
        role="group"
        aria-label={messages.label('label.filter.condition-of', {
          field: label,
        })}
        // Refused, in the tone every refused condition wears: `validateFilter`
        // reports `filter.kind.unregistered` for this very leaf, so the border
        // is not a second opinion but the same one. It is set here rather than
        // read from `invalid` because the pill must look refused even where
        // this editor was handed no issues at all — a host rendering the tree
        // without a runtime still has no editor for the kind.
        data-invalid=""
        data-pending={pending || undefined}
        data-negated={negated || undefined}
        className={PILL_FRAME}
      >
        {pending && <PendingDot named className={PENDING_AT_CORNER} />}
        {name}
        {negatedWord}
        {/* The operator as the word the dropdown would have shown, not as a
            dropdown: the kind is what declares which operators a field
            offers, and without it there is no list to choose from. An empty
            select was the old answer, and it read as a choice the user had
            failed to make. */}
        <span className="fve:w-24 fve:shrink-0 fve:truncate">
          {operatorLabel(messages, leaf.operator, kind)}
        </span>
        <UnsupportedValue
          kind={field.kind}
          value={leaf.value}
          className="fve:min-w-24 fve:flex-1"
        />
        {remove}
      </div>
    );

  if (holdsTree)
    return (
      <div
        data-slot="filter-element"
        data-path={path.join('.')}
        role="group"
        aria-label={messages.label('label.filter.condition-of', {
          field: label,
        })}
        data-invalid={invalid || undefined}
        data-warning={warned || undefined}
        data-blank={blank || undefined}
        data-pending={pending || undefined}
        data-negated={negated || undefined}
        className="fve:border-border fve:bg-muted/30 fve:data-[blank]:border-dashed fve:data-[invalid]:border-destructive fve:data-[warning]:border-warning fve:relative fve:col-span-full fve:flex fve:flex-col fve:gap-1.5 fve:rounded-md fve:border fve:px-2 fve:py-1.5"
      >
        {pending && <PendingDot named className={PENDING_AT_CORNER} />}
        <div className={cn('fve:flex fve:items-center fve:gap-1', TEXT_UI)}>
          <span className="fve:shrink-0 fve:font-medium fve:whitespace-nowrap">
            {label}
          </span>
          {negatedWord}
          {operatorControl}
          {negate}
          {remove}
        </div>
        <NestedPredicate
          filter={filter}
          leaf={leaf}
          path={path}
          disabled={disabled}
          optionsFor={optionsFor}
          Group={Group}
        />
      </div>
    );

  return (
    <div
      data-slot="filter-condition"
      data-path={path.join('.')}
      role="group"
      aria-label={messages.label('label.filter.condition-of', {
        field: label,
      })}
      data-invalid={invalid || undefined}
      data-warning={warned || undefined}
      data-blank={blank || undefined}
      data-wide={wide || undefined}
      data-pending={pending || undefined}
      data-negated={negated || undefined}
      aria-describedby={errors.length > 0 ? reasonId : undefined}
      // `flex-wrap`: the answer (the value with its negation and its ✕) takes
      // a line of its own where the strip is too narrow to hold the whole
      // sentence on one, and a wide pill's always below two columns — see
      // the basis and the definite floor on `filter-answer` below, and what
      // fits in one track on `ConditionStrip`.
      className={PILL_FRAME}
    >
      {pending && <PendingDot named className={PENDING_AT_CORNER} />}
      {name}
      {negatedWord}
      {operatorControl}
      {/* One border per condition (D12): the pill is the field, so the
          value control inside it draws none of its own — like the operator
          select beside it — and shows focus by the ring alone. That used to
          be written here, as `[&_[data-slot=input]]:…` reaching two levels
          down into whichever vendored components the editor happened to
          render; it is each control's own variant now (`ui/kit/variants.tsx`),
          so a registry rename cannot silently give the pill its borders
          back. */}
      {/* Value, negation and ✕ wrap as one. The definite floor (clamped to
          100%) lives here rather than on `filter-value` so child `min-content`
          never inflates wrapping while `filter-value` (`min-w-0 flex-1`) still
          shrinks cleanly. Below two columns a wide pill's answer takes
          `basis-full` directly, whatever the field name's width. */}
      <div
        data-slot="filter-answer"
        className={cn(
          // `grow shrink` with a basis of its own, not `flex-1`: that
          // shorthand sets the basis too, and the order of the style sheet
          // would decide which of the two holds.
          'fve:flex fve:grow fve:shrink fve:items-center fve:gap-0.5',
          wide ? 'fve:basis-full fve:@[39.375rem]:basis-0' : 'fve:basis-0',
          answerFloor(negatable, editor?.input === 'none', wide),
        )}
      >
        <div data-slot="filter-value" className="fve:min-w-0 fve:flex-1">
          {/* `field` is defined wherever `editor` is — the descriptor comes
            from its kind — and is named so the fallback can say which kind
            asked for an input nobody wrote. When the definition dropped the
            field altogether, keep the stored value readable inside the pill. */}
          {editor && field ? (
            <FilterValueEditor
              editor={editor}
              kind={field.kind}
              value={leaf.value}
              edge={leaf.operator === FilterOperators.LTE ? 'end' : undefined}
              // The field's title, as the other three names on this row use:
              // an identifier on screen is a word the interface never says
              // anywhere else.
              label={messages.label('label.filter.value-of', {
                field: label,
              })}
              disabled={disabled}
              invalid={invalidValue || undefined}
              options={editor.remote ? optionsFor?.(editor.remote) : undefined}
              source={
                editor.remote
                  ? (filter.optionSource?.(editor.remote) ?? null)
                  : null
              }
              candidates={filter.valueCandidates?.(path) ?? null}
              // A time since another moment picks the earlier one among the
              // other times beside it (N3).
              times={
                editor.input === 'duration'
                  ? filter.fields
                      .filter(
                        entry => entry.name !== field.name && holdsTime(entry),
                      )
                      .map(entry => ({
                        value: entry.name,
                        label: messages.say(entry.label),
                      }))
                  : undefined
              }
              onChange={value => filter.updateLeaf(path, { value })}
            />
          ) : (
            !field &&
            rawValueText(leaf.value) !== '' && (
              <span
                data-slot="filter-unknown-value"
                className="fve:text-muted-foreground fve:block fve:truncate fve:px-1"
              >
                {rawValueText(leaf.value)}
              </span>
            )
          )}
        </div>
        {negate}
        {remove}
      </div>
      {/* Why the border is red, in words, on a line of its own under the
          sentence: the border alone was the whole of it, and a reader had
          to find the strip above to learn what was wrong here (second
          review R1-P1-5). The group names it too, for a screen reader. */}
      {errors.length > 0 && (
        <p
          id={reasonId}
          data-slot="filter-condition-reason"
          className="fve:text-destructive fve:basis-full fve:pb-0.5 fve:text-xs"
        >
          {errors
            .map(found =>
              messages.issue(recordIssueNamer(filter.fields, messages)(found)),
            )
            .join(' ')}
        </p>
      )}
    </div>
  );
}

/**
 * One operator as a word.
 *
 * The catalogue names every `FilterOperator`; the derived spelling is the
 * fallback for one a host's own kind offers, as it is in the summary bar. It
 * is a last resort and not a style: `OWNER_ID` derives to `owner id`, which
 * is the enum with a space in it. The select and the read-only reading below
 * share it, so a condition nothing can edit still says the same word it would
 * have said in the dropdown.
 */
function operatorLabel(
  messages: MessageFormatters,
  operator: FilterOperatorName,
  kind?: FieldKind,
): string {
  // The relation the kind says the operator means, in the word the applied
  // bar says it in (`FieldKind.relations`).
  const relation = kind?.relations?.[operator];
  if (relation) return messages.label(`label.relation.${relation}` as const);
  return messages.label(
    `label.operator.${operator}`,
    undefined,
    operator.split('_').join(' ').toLowerCase(),
  );
}

/**
 * Definite wrap floor for `[data-slot="filter-answer"]`: value floor (0 /
 * 3.75rem / 11.25rem) plus trailing buttons (`negate` + `✕` or `✕` alone,
 * 1.5rem each) and gaps, clamped to `100%`. Decides single-cell wrapping and
 * wide wrapping at >= `39.375rem`; below `39.375rem`, wide answers wrap via
 * `basis-full` so short field names cannot leave date spans cut on phones.
 */
function answerFloor(
  negatable: boolean | undefined,
  noValue: boolean,
  wide: boolean,
): string {
  if (noValue)
    return negatable
      ? 'fve:min-w-[min(3.5rem,100%)]'
      : 'fve:min-w-[min(1.75rem,100%)]';
  if (wide)
    return negatable
      ? 'fve:min-w-[min(14.5rem,100%)]'
      : 'fve:min-w-[min(13rem,100%)]';
  return negatable
    ? 'fve:min-w-[min(7rem,100%)]'
    : 'fve:min-w-[min(5.5rem,100%)]';
}

function samePath(a: FilterPath, b: FilterPath): boolean {
  return (
    a.length === b.length && a.every((segment, index) => segment === b[index])
  );
}
