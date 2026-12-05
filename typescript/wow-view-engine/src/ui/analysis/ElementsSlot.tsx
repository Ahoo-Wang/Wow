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
import { ChevronRightIcon, FunnelIcon, PlusIcon, XIcon } from 'lucide-react';
import { countLeaves, describeFilter } from '../../filter/index.js';
import type { AnalysisElement, FieldOption } from '../../model/index.js';
import type { AnalysisEditorController } from '../../react/index.js';
import { cn } from 'cn';
import { Button } from '../components/button.js';
import { useLanding } from '../kit/focus.js';
import { IconButton } from '../kit/IconButton.js';
import { TEXT_UI } from '../kit/layout.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { AddButton } from '../kit/variants.js';
import { EditorCard, EditorSlot } from '../kit/frames.js';
import { useListFocus, type ListFocus } from './listFocus.js';
import { TermTip } from './TermTip.js';
import { ConditionLine, ConditionsBlock } from './MetricCondition.js';

/**
 * The expansion row: the chain of arrays the analysis
 * counts inside, outermost first — 订单 → 明细项 → 批次 — one card a level,
 * each with its own gate on the entries it lets through. It is the tray's
 * first row, because it decides which fields every row after it may name.
 *
 * The chain is the one the capability declares, so the add button offers
 * the next step and nothing else, and says it by the array's name —
 * 「+ 商品」, a chevron leading to it — rather than a label for the idea; a
 * level taken out takes every level inside it. The row's end says what is
 * being counted, and says it louder once something is expanded, because
 * then it is no longer the record. The row exists only where the capability
 * declares a chain.
 */
export function ElementsSlot({
  analysis,
  disabled,
  optionsFor,
}: {
  analysis: AnalysisEditorController;
  disabled?: boolean;
  optionsFor?(remote: string): FieldOption[] | undefined;
}) {
  const messages = useViewMessages();
  const next = analysis.expandable;
  // A level collapsed takes every level inside it, so what is left at that
  // index is the level before it — and that is where the keyboard lands
  // (`listFocus.ts`), or on 「再展开」 when the chain is gone entirely.
  const focus = useListFocus({
    list: ROW,
    item: CARD,
    add: '[data-slot="expand-into"]',
  });
  // A step to the chain's last level takes 「展开 商品」 with it, and the
  // keyboard on it fell to `<body>` (the second-round review): it lands on
  // the card that press made, the one thing on screen the press was about.
  // A step with a level still after it keeps the button, and the keyboard.
  const land = useLanding();
  const title = messages.label('label.analysis.slot.elements');
  const expanded = analysis.elements.length > 0;
  const unit = analysis.unit ?? messages.label('label.analysis.records');
  return (
    <EditorSlot
      name="elements"
      title={title}
      tip={
        <TermTip
          label={messages.label('label.analysis.tip-of', { term: title })}
          tip={messages.label('label.analysis.tip.elements', {
            name: messages.say(expanded || !next ? unit : next.label),
          })}
        />
      }
      end={
        <span
          data-slot="counting-unit"
          data-emphasis={expanded ? 'strong' : undefined}
          className={cn(
            expanded
              ? 'fve:text-foreground fve:font-medium'
              : 'fve:text-muted-foreground',
            TEXT_UI,
          )}
        >
          {messages.label('label.analysis.unit', { name: messages.say(unit) })}
        </span>
      }
    >
      <div className="fve:flex fve:flex-wrap fve:items-center fve:gap-2">
        {analysis.elements.map((element, index) => (
          <ElementCard
            key={element.path}
            analysis={analysis}
            element={element}
            index={index}
            focus={focus}
            disabled={disabled}
            optionsFor={optionsFor}
          />
        ))}
        {next && expanded && (
          <ChevronRightIcon
            aria-hidden
            className="fve:text-muted-foreground fve:size-4"
          />
        )}
        {next && (
          // Named by what it does — 「展开 商品」 — and showing the array's
          // name alone: the row's term already says 展开.
          <AddButton
            data-slot="expand-into"
            disabled={disabled}
            aria-label={messages.label('label.analysis.expand-into', {
              name: messages.say(next.label),
            })}
            onClick={event => {
              const row = event.currentTarget.closest(ROW);
              land(() => {
                const cards = row?.querySelectorAll(CARD);
                return cards?.[cards.length - 1];
              });
              analysis.expand(next.path);
            }}
          >
            <PlusIcon data-icon="inline-start" />
            {messages.say(next.label)}
          </AddButton>
        )}
      </div>
    </EditorSlot>
  );
}

const ROW = '[data-slot="analysis-slot-elements"]';
const CARD = '[data-slot="element-card"]';

/**
 * One level of the chain: the array it expands, its gate, and the way out.
 * The arrow in front of every level but the first draws the chain.
 */
function ElementCard({
  analysis,
  element,
  index,
  focus,
  disabled,
  optionsFor,
}: {
  analysis: AnalysisEditorController;
  element: AnalysisElement;
  index: number;
  /** Where the keyboard goes when this level is the one collapsed. */
  focus: ListFocus;
  disabled?: boolean;
  optionsFor?(remote: string): FieldOption[] | undefined;
}) {
  const messages = useViewMessages();
  const [conditioning, setConditioning] = useState(false);
  const name = messages.say(analysis.elementLabel(index));
  const held = element.filter !== undefined;
  const fields = analysis.elementFields(index);
  const items =
    element.filter && analysis.kinds
      ? describeFilter(fields, element.filter, analysis.kinds)
      : [];
  // Opening writes nothing (#7918): the gate is in the draft once it names
  // a condition, and an open gate that names none is settled by the press
  // that runs or stores the draft (`ConditionsBlock`). Closing over no
  // condition, by the ✕ or this button, leaves none, the empty group such
  // a press wrote included.
  const close = () => {
    if (element.filter && countLeaves(element.filter) === 0)
      analysis.setElementFilter(index, undefined);
    setConditioning(false);
  };
  const toggle = () => (conditioning ? close() : setConditioning(true));
  return (
    <>
      {index > 0 && (
        <ChevronRightIcon
          aria-hidden
          className="fve:text-muted-foreground fve:size-4"
        />
      )}
      <EditorCard data-slot="element-card" data-path={element.path}>
        <span data-slot="card-name" className="fve:truncate fve:font-medium">
          {name}
        </span>
        {/* The gate says what it is for in words (D71), 「只算满足条件的
            明细项」, where a metric's is a bare funnel: a level's card holds
            nothing else to read, and the words are what the analyst looks
            for. Its name begins with them. One element whether a gate is
            held or not, so the keyboard stays on it as one is named. */}
        <Button
          variant={held ? 'secondary' : 'ghost'}
          size="xs"
          data-slot="metric-condition-toggle"
          data-held={held || undefined}
          aria-label={messages.label('label.analysis.element-condition-of', {
            name,
          })}
          aria-pressed={conditioning}
          disabled={disabled}
          onClick={toggle}
        >
          <FunnelIcon data-icon="inline-start" />
          {messages.label('label.analysis.element-condition')}
        </Button>
        <IconButton
          label={messages.label('label.analysis.collapse', { name })}
          variant="ghost"
          size="icon-xs"
          className="fve:ml-auto"
          disabled={disabled}
          onClick={event => {
            focus.removing(event, index);
            analysis.collapse(index);
          }}
        >
          <XIcon />
        </IconButton>
        {conditioning ? (
          <ConditionsBlock
            name={name}
            title={messages.label('label.analysis.element-condition-title')}
            label={messages.label('label.analysis.element-condition-of', {
              name,
            })}
            tree={element.filter}
            owner={element}
            fields={fields}
            issues={analysis.issues}
            at={['elements', index, 'filter']}
            analysis={analysis}
            disabled={disabled}
            optionsFor={optionsFor}
            onChange={tree => analysis.setElementFilter(index, tree)}
            onClear={() => {
              analysis.setElementFilter(index, undefined);
              setConditioning(false);
            }}
            onClose={close}
          />
        ) : (
          <ConditionLine items={items} />
        )}
      </EditorCard>
    </>
  );
}
