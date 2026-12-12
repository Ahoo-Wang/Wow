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

import { XIcon } from 'lucide-react';
import {
  FILTER_GROUP_OPERATORS,
  isFilterGroupOperator,
  type FieldOption,
  type FilterGroup,
} from '../../model/index.js';
import {
  conditions,
  isFilterGroup,
  isFilterLeaf,
  type FilterPath,
} from '../../filter/index.js';
import type { FilterTreeController } from '../../react/index.js';
import { IconButton } from '../kit/IconButton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { AddEntry } from './AddEntry.js';
import { ChoiceValue } from './inputs/shared.js';
import { GROUP_OPERATOR_LABEL } from './groupOperators.js';
import { ConditionPill } from './ConditionPill.js';
import { useConditionFocus } from './conditionFocus.js';
import { PendingDot, PENDING_AT_CORNER } from '../kit/PendingDot.js';

/** One group as a framed block: its operator, its children, room to add. */
export function GroupBlock({
  filter,
  group,
  path,
  disabled,
  optionsFor,
  scope,
  isPending,
  pick,
}: {
  filter: FilterTreeController;
  group: FilterGroup;
  path: FilterPath;
  disabled?: boolean;
  optionsFor?: (remote: string) => FieldOption[] | undefined;
  /** Opens this group's field list when it changes (`FieldChecklist`). */
  pick?: number;
  /**
   * Whether the node at a path has been edited since the last apply. Only
   * the editor bound to a view has an applied tree to compare against; a
   * predicate's editor writes into a leaf and has none, so it passes none.
   */
  isPending?: (path: FilterPath) => boolean;
  /**
   * What this group is a group of, for the controls' accessible names. A
   * predicate renders a second root group on the same screen as the view's
   * own, and two controls called "Group operator" are two controls a screen
   * reader cannot tell apart.
   */
  scope?: string;
}) {
  const nested = path.length > 0;
  const messages = useViewMessages();
  const pending = isPending?.(path) === true;
  const focus = useConditionFocus();

  return (
    <div
      data-slot="filter-group"
      role="group"
      aria-label={messages.label(GROUP_OPERATOR_LABEL[group.op])}
      data-pending={pending || undefined}
      className="fve:border-border fve:relative fve:flex fve:flex-col fve:gap-2 fve:rounded-md fve:border fve:p-2"
    >
      {pending && <PendingDot named className={PENDING_AT_CORNER} />}
      <div className="fve:flex fve:items-center fve:gap-1">
        {/* One at a time rather than three abreast: the operator is a
            sentence about the conditions below it ("All conditions"), and a
            row of three shouted all three of them at a reader who only
            needed to know which one was in force. Every operator is on
            offer wherever a group is — the kernel admits all three in every
            position — so none of them is ever shown as refused. */}
        <ChoiceValue
          // The one choice on this panel that is not inside a pill: the
          // group's own header has nothing around it to be the field's
          // edge, so this select keeps the registry's.
          chrome="box"
          value={group.op}
          items={FILTER_GROUP_OPERATORS.map(op => ({
            value: op,
            label: messages.label(GROUP_OPERATOR_LABEL[op]),
          }))}
          disabled={disabled}
          onChange={next => {
            if (isFilterGroupOperator(next)) filter.updateGroup(path, next);
          }}
          label={within(
            scope,
            nested
              ? `${messages.label('label.filter.group-operator')} ${path.join('.')}`
              : messages.label('label.filter.group-operator'),
          )}
        />

        {nested && (
          <IconButton
            label={messages.label('label.filter.remove-group')}
            variant="ghost"
            size="icon-sm"
            disabled={disabled}
            onClick={event => {
              focus.removing(event.currentTarget);
              filter.remove(path);
            }}
          >
            <XIcon />
          </IconButton>
        )}
      </div>

      <ConditionStrip
        filter={filter}
        group={group}
        path={path}
        disabled={disabled}
        optionsFor={optionsFor}
        scope={scope}
        isPending={isPending}
      />

      <div className="fve:flex fve:flex-wrap fve:items-center fve:gap-1">
        {/* It says what it adds, 「添加条件」, whatever group it is in: the
            box it sits in already says which group, and a metric's name
            put in front of the text (「金额的总和 在这个分组里添加」) read as
            one garbled sentence (2026-09-23 audit). Whose conditions they
            are stays in the accessible name, where two such buttons on one
            screen have to be told apart. */}
        <AddEntry
          filter={filter}
          parent={path}
          disabled={disabled}
          groups
          label={messages.label('label.filter.add-condition')}
          {...(pick === undefined ? {} : { pick })}
          {...(scope
            ? {
                name: within(
                  scope,
                  messages.label('label.filter.add-condition'),
                ),
              }
            : {})}
        />
      </div>
    </div>
  );
}

/**
 * A group's conditions in one strip: a grid of equal columns, as many as
 * fit, so the pills line up and their fields, operators and values fall
 * under one another. A nested group, and a condition that holds a tree,
 * takes a whole line of its own, since it holds conditions of its own.
 */
export function ConditionStrip({
  filter,
  group,
  path,
  disabled,
  optionsFor,
  scope,
  isPending,
  negatable,
}: {
  filter: FilterTreeController;
  group: FilterGroup;
  path: FilterPath;
  disabled?: boolean;
  optionsFor?: (remote: string) => FieldOption[] | undefined;
  scope?: string;
  isPending?: (path: FilterPath) => boolean;
  /**
   * Simple mode's strip: every pill offers its negation switch, and a
   * condition alone in a `nor` group is drawn as that pill, pressed, rather
   * than as the group it is stored as. Advanced mode leaves this off and
   * shows the group — the tree as it is, with the operator to change it.
   */
  negatable?: boolean;
}) {
  if (group.children.length === 0) return null;
  // Which children simple mode draws as a pressed pill rather than as the
  // group they are stored as, by the kernel's reading and at the paths it
  // gives: the strip knows that a negated condition is one pill, not where
  // its leaf sits. Advanced mode asks for none of them and draws the tree.
  const negated = new Map(
    (negatable ? conditions(group, path) : [])
      .filter(condition => condition.negated)
      .map(condition => [condition.index, condition] as const),
  );
  return (
    <div
      data-slot="filter-conditions"
      // 27rem is the width one condition's sentence needs on one line across
      // every built-in kind in English and Chinese, negated conditions
      // included: the name (4rem), the optional negation badge (~2rem), the
      // operator sizer (6–9rem for the longest operator a kind offers, e.g.
      // 「不含其中任何一个」 or `does not exist`), the value at its floor
      // (6rem), the negation switch and the ✕ (1.75rem each), gaps, pill
      // chrome, and cross-platform font headroom. `min(27rem,100%)` rather
      // than `27rem`: a bare floor is one the track keeps even when the band
      // is narrower than it, so at a phone's width every column was pinned to
      // it and the pills hung past the editor band they are in. Clamped to
      // the band, the column is the floor where there is room for it and the
      // band's own width where there is not. `ConditionPill`'s `data-wide`
      // span-2 breakpoint (`54.375rem` = 2 × 27rem + 0.375rem gap) matches
      // this track so a wide pill never creates an implicit second column.
      className="fve:@container fve:grid fve:grid-cols-[repeat(auto-fill,minmax(min(27rem,100%),1fr))] fve:gap-1.5"
    >
      {group.children.map((child, index) => {
        const pressed = negated.get(index);
        // The same reading of a node admission and the walk use: a leaf
        // carrying a stray `children` of the wrong shape is still a leaf,
        // and an entry that is neither is drawn by nobody.
        return pressed ? (
          <ConditionPill
            key={`${pressed.leaf.field}-${index}`}
            filter={filter}
            leaf={pressed.leaf}
            path={pressed.path}
            disabled={disabled}
            optionsFor={optionsFor}
            isPending={isPending}
            negatable
            negated
            Group={GroupBlock}
          />
        ) : isFilterGroup(child) ? (
          <div key={index} className="fve:col-span-full">
            <GroupBlock
              filter={filter}
              group={child}
              path={[...path, index]}
              disabled={disabled}
              optionsFor={optionsFor}
              scope={scope}
              isPending={isPending}
            />
          </div>
        ) : isFilterLeaf(child) ? (
          <ConditionPill
            key={`${child.field}-${index}`}
            filter={filter}
            leaf={child}
            path={[...path, index]}
            disabled={disabled}
            optionsFor={optionsFor}
            isPending={isPending}
            negatable={negatable}
            Group={GroupBlock}
          />
        ) : null;
      })}
    </div>
  );
}

/**
 * One control's accessible name, told apart by what it belongs to.
 *
 * A predicate renders a second root group on the same screen as the view's
 * own, so without this two controls would answer to "Group operator" and a
 * screen reader could not say which filter either one edits.
 */
function within(scope: string | undefined, name: string): string {
  return scope ? `${scope} ${name}` : name;
}
