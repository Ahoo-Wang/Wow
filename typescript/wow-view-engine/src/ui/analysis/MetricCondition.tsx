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

import { useEffect, useState } from 'react';
import { FunnelIcon, XIcon } from 'lucide-react';
import { countLeaves, type FilterSummaryItem } from '../../filter/index.js';
import type {
  AnalysisMetric,
  FieldDefinition,
  FieldOption,
  FilterTree,
  Issue,
  IssuePath,
} from '../../model/index.js';
import { AggregationMetricTypes } from '../../model/index.js';
import type { AnalysisEditorController } from '../../react/index.js';
import { treeController } from '../../react/filterTree.js';
import { cn } from 'cn';
import { Button } from '../components/button.js';
import { GroupBlock } from '../filter/GroupBlock.js';
import { IconButton } from '../kit/IconButton.js';
import { TEXT_UI } from '../kit/layout.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { onlyWhereText } from '../kit/summary.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';

/** The findings under one place in the config, addressed against the tree there. */
function issuesAt(issues: readonly Issue[], at: IssuePath): Issue[] {
  return issues.flatMap(found =>
    at.every((step, index) => found.path[index] === step)
      ? [{ ...found, path: found.path.slice(at.length) }]
      : [],
  );
}

/**
 * The way into a metric's own conditions: the funnel on the
 * card, pressed while the block under it is open and lit while the metric
 * carries a condition, so a number's scope is never hidden behind an icon
 * alone. A derived metric has none — the protocol gives it no filter.
 */
export function ConditionButton({
  label,
  open,
  held,
  disabled,
  onToggle,
}: {
  /** The button's name: whose conditions it opens. */
  label: string;
  open: boolean;
  /** Whether the metric carries a condition already. */
  held: boolean;
  disabled?: boolean;
  onToggle(): void;
}) {
  return (
    <IconButton
      label={label}
      variant={held ? 'secondary' : 'ghost'}
      size="icon-xs"
      data-slot="metric-condition-toggle"
      data-held={held || undefined}
      aria-pressed={open}
      disabled={disabled}
      onClick={onToggle}
    >
      <FunnelIcon />
    </IconButton>
  );
}

/**
 * The sentence a conditioned metric wears at rest — 「只算 状态 是 已付款」
 * — so the reading of the number is on the card, not behind the funnel.
 *
 * `onName` is there when the condition has no one value to name the metric
 * by (D20 显示名): its name is 「金额的总和 · 有条件」 until the analyst
 * gives it one, and a name that says only "there is a condition" is asked to
 * be replaced right where the condition is said, not left to a menu.
 */
export function ConditionLine({
  items,
  onName,
  disabled,
}: {
  items: FilterSummaryItem[];
  onName?(): void;
  disabled?: boolean;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  if (items.length === 0) return null;
  const line = (
    <span
      data-slot="metric-condition-line"
      className={cn(
        'fve:text-muted-foreground fve:min-w-0 fve:truncate',
        // No say in how wide the card is (D71): the cards run along a row,
        // each as wide as its controls, and the sentence under them takes
        // that width — it used to count as if it stood beside them, and
        // every card with a condition doubled in width.
        !onName && 'fve:contain-inline-size fve:basis-full',
        TEXT_UI,
      )}
    >
      {onlyWhereText(items, messages, display)}
    </span>
  );
  if (!onName) return line;
  return (
    <div className="fve:contain-inline-size fve:flex fve:min-w-0 fve:basis-full fve:items-center fve:gap-2">
      {line}
      <Button
        variant="link"
        size="xs"
        data-slot="metric-name-it"
        disabled={disabled}
        onClick={onName}
      >
        {messages.label('label.analysis.name-it')}
      </Button>
    </div>
  );
}

/** The group a block opens on. */
const NO_CONDITION: FilterTree = { op: 'and', children: [] };

/**
 * Conditions edited in place under a card — a metric's, or an expansion
 * level's: the same group block the range is built of, over the fields the
 * card may name, writing straight back into the config. A condition
 * belongs to its card, so it grows there rather than in a dialog; a
 * condition left unfinished keeps the query from running and says so, as
 * the range's do.
 *
 * Both trees are optional, and an empty one is refused (#7918), so the
 * draft holds one only once it names something. Opening the block writes
 * nothing; a tree with no condition in it — the block as opened, a group
 * added and not filled in, the last condition taken out — is held here and
 * the draft holds none. One source at a time: the draft's tree while it
 * names a condition, else the one held here, else what the draft holds.
 * The held tree belongs to the card's metric or level as it stood when it
 * was last written (`owner`): an edit of that card's own, a revert or
 * another view gives the card another object, and the held tree goes. A
 * press that puts the draft in force or stores it settles the block first
 * (`openConditions.ts`): open and naming nothing, it writes the empty
 * group, and admission says why the draft does not run. Closing it over
 * no condition leaves none, the empty group a press wrote included: the
 * owner of the open state does that, however the block closes
 * (`MetricSlot`, `ElementCard`).
 */
export function ConditionsBlock({
  name,
  title,
  label,
  tree,
  owner,
  fields,
  issues,
  at,
  analysis,
  disabled,
  optionsFor,
  onChange,
  onClear,
  onClose,
}: {
  /** What the conditions belong to, for the controls' accessible names. */
  name: string;
  /** The block's heading. */
  title: string;
  /** The block's accessible name. */
  label: string;
  /** The draft's tree here; `undefined` when it holds none. */
  tree: FilterTree | undefined;
  /** The metric or level the tree belongs to, as the draft holds it. */
  owner: object;
  fields: readonly FieldDefinition[];
  /** The draft's findings; the ones under `at` address this tree. */
  issues: readonly Issue[];
  at: IssuePath;
  analysis: AnalysisEditorController;
  disabled?: boolean;
  optionsFor?(remote: string): FieldOption[] | undefined;
  /** Writes the tree into the draft; `undefined` leaves no condition. */
  onChange(tree: FilterTree | undefined): void;
  /** Takes the conditions away altogether. */
  onClear(): void;
  onClose(): void;
}) {
  const messages = useViewMessages();
  // The tree that names nothing yet, and the card it was held for; `null`
  // while the write that took it out of the draft has not landed, and the
  // card's next object is adopted on the render after.
  const [held, setHeld] = useState<{
    tree: FilterTree;
    owner: object | null;
  } | null>(null);
  if (held && held.owner !== owner)
    setHeld(held.owner === null ? { tree: held.tree, owner } : null);
  const named = tree !== undefined && countLeaves(tree) > 0;
  const shown = named
    ? tree
    : held && (held.owner === null || held.owner === owner)
      ? held.tree
      : (tree ?? NO_CONDITION);
  const write = (next: FilterTree) => {
    if (countLeaves(next) > 0) {
      setHeld(null);
      onChange(next);
    } else {
      setHeld({ tree: next, owner: null });
      onChange(undefined);
    }
  };
  // Open and naming nothing when the draft is put in force or stored: the
  // empty group, refused, whatever groups are held, so the block says why.
  const { openCondition } = analysis;
  useEffect(
    () =>
      openCondition(() => {
        if (tree !== undefined) return;
        setHeld(current => current && { tree: current.tree, owner: null });
        onChange({ op: 'and', children: [] });
      }),
    [openCondition, tree, onChange],
  );
  // Built on every render, as the nested predicate's is: a controller is a
  // plain object over the values in hand, and every action writes the next
  // tree back.
  const filter = treeController({
    tree: shown,
    fields,
    fieldGroups: analysis.fieldGroups,
    kinds: analysis.kinds,
    issues: issuesAt(issues, at),
    onChange: write,
    ...(analysis.optionSource ? { optionSource: analysis.optionSource } : {}),
  });
  return (
    <div
      data-slot="card-conditions"
      role="group"
      aria-label={label}
      className={cn('fve:flex fve:basis-full fve:flex-col fve:gap-2', TEXT_UI)}
    >
      <div className="fve:flex fve:items-center fve:gap-2">
        <span className="fve:text-muted-foreground fve:font-semibold">
          {title}
        </span>
        <Button
          variant="ghost"
          size="xs"
          className="fve:ml-auto"
          disabled={disabled}
          onClick={onClear}
        >
          {messages.label('label.analysis.condition-remove')}
        </Button>
        <IconButton
          label={messages.label('label.analysis.condition-close')}
          variant="ghost"
          size="icon-xs"
          onClick={onClose}
        >
          <XIcon />
        </IconButton>
      </div>
      <GroupBlock
        filter={filter}
        group={filter.tree}
        path={[]}
        disabled={disabled}
        optionsFor={optionsFor}
        scope={name}
      />
    </div>
  );
}

/** A metric's own conditions, over the scalar fields of the scope. */
export function ConditionBlock({
  analysis,
  metric,
  index,
  name,
  disabled,
  optionsFor,
  onClose,
}: {
  analysis: AnalysisEditorController;
  metric: AnalysisMetric;
  index: number;
  name: string;
  disabled?: boolean;
  optionsFor?(remote: string): FieldOption[] | undefined;
  onClose(): void;
}) {
  const messages = useViewMessages();
  if (metric.type === AggregationMetricTypes.DERIVED) return null;
  return (
    <ConditionsBlock
      name={name}
      title={messages.label('label.analysis.condition-title')}
      label={messages.label('label.analysis.condition-of', { name })}
      tree={metric.filter}
      owner={metric}
      fields={analysis.conditionFields}
      issues={analysis.issues}
      at={['metrics', index, 'filter']}
      analysis={analysis}
      disabled={disabled}
      optionsFor={optionsFor}
      onChange={next => analysis.setMetricFilter(index, next)}
      onClear={() => {
        analysis.setMetricFilter(index, undefined);
        onClose();
      }}
      onClose={onClose}
    />
  );
}
