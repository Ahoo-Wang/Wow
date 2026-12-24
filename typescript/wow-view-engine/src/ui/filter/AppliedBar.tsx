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

import { useEffect, useRef } from 'react';
import { cn } from 'cn';
import { XIcon } from 'lucide-react';
import { filterIndexes, type FilterSummaryItem } from '../../filter/index.js';
import type { FilterEditorController } from '../../react/index.js';
import { summaryText } from '../kit/summary.js';
import { IconButton } from '../kit/IconButton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { TEXT_UI } from '../kit/layout.js';
import { WrappingBadge } from '../kit/variants.js';
import { FOCUS_CARD } from '../kit/frames.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { fell } from './conditionFocus.js';

/**
 * Props of `AppliedBar`.
 * @experimental
 */
export interface AppliedBarProps {
  filter: FilterEditorController;
  /**
   * Whether a question has been put to the source — a result came back, one
   * is on its way, or the last one failed (`hasAsked`). `filter.applied`
   * describes the conditions it was put under, so an empty list means either
   * "no condition" or "nothing asked yet" and the bar cannot tell the two
   * apart on its own. The workbench knows — it holds the state — and says so
   * here, which keeps the bar off the runtime.
   */
  asked: boolean;
  disabled?: boolean;
  /**
   * Nothing here may be taken out of force. The ✕ is not rendered at all
   * rather than rendered disabled: an embedded view shows what somebody
   * already decided, and a control that is only ever grey offers a narrowing
   * the reader will never be given.
   */
  readOnly?: boolean;
  /**
   * The view the rows belong to, which names the band as a landmark:
   * 「正在显示：〈视图〉」. A page may hold two embeds, and two regions of
   * one name are one place a reader hears twice (axe `landmark-unique`).
   * Left out — the workbench, one view to a page — the band is 「正在显示」.
   */
  title?: string;
  className?: string;
}

/**
 * The conditions the rows below were fetched under.
 *
 * It is deliberately not the editor's draft: applying starts a query, and
 * until that query answers the draft has already moved on. A bar that
 * followed the draft would describe rows that are not on screen yet, which is
 * worse than describing none.
 *
 * For a record or an analysis view only. A dashboard draws none: its filters
 * run as they are changed, so its filter bar already says what is in force.
 * @experimental
 */
export function AppliedBar({
  filter,
  asked,
  disabled,
  readOnly = false,
  title,
  className,
}: AppliedBarProps) {
  const messages = useViewMessages();
  // The badge is the most visible text of the result area, so it is built
  // from the parts each kind hands over rather than from the English line
  // beside them: the words come from the catalogue in force, the values from
  // the surface's own language and zone.
  const display = useSurfaceDisplay();
  const say = (item: FilterSummaryItem) => summaryText(item, messages, display);
  // The host's own conditions, which are in force beside the view's own but
  // belong to the page rather than to the view. They read as `scoped` on the
  // controller precisely because no path here addresses them.
  const { applied, scoped, implied } = filter;
  const bar = useRef<HTMLDivElement>(null);
  // Where the keyboard goes once a ✕ it pressed has taken its badge away
  // (review R1-P1-1). The badge leaves only when the query under the new
  // conditions answers — this bar is the result's conditions, not the
  // draft's — so the press says which badge is going, and every render
  // after it asks whether it has gone yet. Then the keyboard stands where
  // the badge was: the ✕ that took its place, the one before it, and the
  // bar itself when no condition of the view's own is left to take out.
  // Only a keyboard that really fell is moved.
  const going = useRef<{ key: string; at: number } | null>(null);
  useEffect(() => {
    const next = going.current;
    if (!next || applied.some(item => item.path.join('.') === next.key)) return;
    going.current = null;
    if (!fell() || !bar.current) return;
    const removes = [
      ...bar.current.querySelectorAll<HTMLElement>('[data-applied-unset]'),
    ];
    (removes[next.at] ?? removes[next.at - 1] ?? bar.current).focus();
  });
  // Nothing has been asked, so there is nothing to say it was asked under.
  if (!asked) return null;

  return (
    <div
      ref={bar}
      data-slot="applied-bar"
      role="region"
      // Where the keyboard lands when the last ✕ has taken its condition
      // out: the band still says what is in force (「全部记录」), and it is
      // the nearest thing to where the keyboard was. Not a Tab stop.
      tabIndex={-1}
      aria-label={
        title
          ? messages.label('label.applied.title-of', { view: title })
          : messages.label('label.applied.title')
      }
      className={cn(
        'fve:flex fve:flex-wrap fve:items-center fve:gap-1 fve:rounded-md',
        // Hold one chip row's height even with no conditions in force so
        // switching between unfiltered and filtered views does not shift the
        // result block underneath. Editable badges carry a 24px (`size-6`)
        // remove button inside a 6px border+padding wrapper (30px); read-only
        // badges carry none (16px text + 6px border+padding = 22px).
        readOnly ? 'fve:min-h-[1.375rem]' : 'fve:min-h-[1.875rem]',
        FOCUS_CARD,
        TEXT_UI,
        className,
      )}
    >
      <span className="fve:text-muted-foreground fve:shrink-0">
        {messages.label('label.applied.title')}
      </span>
      {/* "All records" answers for everything in force, so a scope counts:
          rows narrowed by the page are not all of them. */}
      {applied.length === 0 && scoped.length === 0 && implied.length === 0 && (
        <span className="fve:text-muted-foreground">
          {messages.label('label.applied.all')}
        </span>
      )}
      {applied.map((item, index) => (
        // A group reads out as one badge, its conditions joined by its own
        // operator, so the bar keeps the logic the tree has. Its remove
        // takes the condition out of force — the value goes back to
        // "nothing said yet" and the query runs again — while the field
        // stays in the editor for the next question. A read-out can be long,
        // so every badge in this bar is one that wraps inside it rather than
        // carrying the bar off the edge of the view.
        <WrappingBadge
          key={item.path.join('.')}
          // A condition whose field or kind the definition no longer
          // declares is named rather than hidden, and worn plainly: it is
          // still in force, and it is not something to go on building on.
          variant={item.unresolved ? 'outline' : 'secondary'}
          data-unresolved={item.unresolved || undefined}
        >
          {say(item)}
          {!readOnly && (
            // The ✕ inside a badge, in the one shape this surface has for
            // it: a ghost `icon-xs` button, which is what `UnsavedMark`
            // already puts in the badge beside the view's name. It used to
            // be a bare `<button>` carrying a hand-copied focus recipe —
            // the recipe was the vendored `Button`'s, so this is the
            // vendored `Button`. The name is the whole condition, so the
            // label that says what this removes is worth showing to a
            // pointer as well.
            <IconButton
              type="button"
              data-applied-unset=""
              label={messages.label('label.filter.unset-of', {
                condition: say(item),
              })}
              variant="ghost"
              size="icon-xs"
              disabled={disabled}
              // Dimmed until pointed at, but never while focused: a focus
              // outline at 60% is a focus outline that fails its own
              // contrast. The pull is the badge's right padding, so the
              // pill does not grow a second box round the button.
              className="fve:-mr-1.5 fve:opacity-60 fve:hover:opacity-100 fve:focus-visible:opacity-100"
              onClick={() => {
                going.current = { key: item.path.join('.'), at: index };
                // A segment is two conditions said as one badge, so its ✕
                // takes out the segment, not one edge of it — and nothing
                // else: what waits in the draft goes on waiting (`unset`).
                filter.unset((item.paths ?? [item.path]).map(filterIndexes));
              }}
            >
              {/* No size class: the button sizes what is inside it, and at
                  `icon-xs` that is the 3 every other badge icon wears. The
                  pill grows with it, from 20px to 24 — which is the point.
                  A ✕ drawn at the inline icon size was a 14px target, under
                  the 24px WCAG 2.5.8 asks of one, and this is the control
                  that takes a condition out of force. */}
              <XIcon />
            </IconButton>
          )}
        </WrappingBadge>
      ))}
      {/* After the editable ones, and worn differently: the page put these
          in force, and they are nobody's here to take out — so they carry
          no ✕ at all, and say whose they are rather than leaving the reader
          to wonder why one badge in the row cannot be removed. */}
      {scoped.map(item => (
        <WrappingBadge
          key={`scoped:${item.path.join('.')}`}
          variant="outline"
          data-scoped
          data-unresolved={item.unresolved || undefined}
        >
          {say(item)}
          <span className="fve:sr-only">
            {' '}
            {messages.label('label.applied.scoped')}
          </span>
        </WrappingBadge>
      ))}
      {/* Last, the readings nobody wrote and the source applies on its own —
          today, that a declared deletion dimension left blank shows the
          records that are not deleted (D17-2). Worn like the scope, with
          no ✕: it is not in the config to take out. Choosing otherwise is
          adding the field and answering it. */}
      {implied.map(item => (
        <WrappingBadge
          key={`implied:${item.field ?? ''}`}
          variant="outline"
          data-implied
        >
          {say(item)}
          <span className="fve:sr-only">
            {' '}
            {messages.label('label.applied.implied')}
          </span>
        </WrappingBadge>
      ))}
    </div>
  );
}
