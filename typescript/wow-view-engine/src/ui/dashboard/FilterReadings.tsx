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

import { LockIcon, XIcon } from 'lucide-react';
import { filterCondition } from '../../dashboard/index.js';
import { describeFilter, type FilterSummaryItem } from '../../filter/index.js';
import { namedReferences } from '../../react/referenceNames.js';
import type {
  DashboardField,
  FilterLeaf,
  FilterTree,
} from '../../model/index.js';
import type { DashboardController } from '../../react/index.js';
import { Button } from '../components/button.js';
import { IconButton, IconTooltip } from '../kit/IconButton.js';
import { cn } from '../lib/utils.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { summaryText } from '../kit/summary.js';
import type { DisplayContext } from '../../runtime/reading/display.js';
import { ControlFrame } from '../kit/frames.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';

/*
 * What the filter bar holds that the reader reads and does not change:
 * the board's fixed scope, a filter the page locked, the time grouping the
 * page locked — each one chip, said as the applied band says a condition,
 * with the reason it stays beside it.
 */

/** How a chip lays out its name, its control and its buttons in its frame. */
export const CHIP =
  'fve:flex fve:min-w-0 fve:shrink-0 fve:items-center fve:gap-1 fve:py-0.5 fve:pr-0.5 fve:text-sm';

/**
 * The board's fixed scope: the condition a board saved
 * before its filters could not hold, in force on every panel. Read-only and
 * said as 「固定范围」, the way a locked filter says the page holds it: the
 * board keeps it, and no reader takes it out. While the board is built its
 * author takes it out whole (D23 Q16): a ✕ where the lock was.
 */
export function FixedScope({
  items,
  onRemove,
}: {
  items: readonly FilterSummaryItem[];
  /** While the board is built: taking it out, pressed from `from`. */
  onRemove?: ((from: HTMLElement) => void) | undefined;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const label = messages.label('label.filters.fixed');
  return (
    <ControlFrame
      data-slot="dashboard-fixed-scope"
      role="group"
      aria-label={label}
      className={cn(CHIP, 'fve:pl-2')}
    >
      <span className="fve:text-muted-foreground fve:shrink-0 fve:whitespace-nowrap">
        {label}
      </span>
      {items.map(item => (
        <span
          key={item.path.join('.')}
          data-slot="filter-reading"
          data-unresolved={item.unresolved || undefined}
          className="fve:min-w-0 fve:truncate"
        >
          {summaryText(item, messages, display)}
        </span>
      ))}
      {onRemove ? (
        <IconButton
          data-slot="dashboard-fixed-scope-remove"
          label={messages.label('label.filters.fixed-remove')}
          variant="ghost"
          size="icon-xs"
          onClick={event => onRemove(event.currentTarget)}
        >
          <XIcon />
        </IconButton>
      ) : (
        <IconTooltip
          label={messages.label('label.filters.fixed-note')}
          render={
            <Button
              data-slot="dashboard-fixed-scope-note"
              variant="ghost"
              size="icon-xs"
            />
          }
        >
          <LockIcon />
        </IconTooltip>
      )}
    </ControlFrame>
  );
}

/**
 * One locked condition as a tree, a reference value stored as its bare id
 * by the name the engine holds for it.
 */
function heldTree(
  leaf: FilterLeaf,
  field: DashboardField,
  display: DisplayContext,
): FilterTree {
  const tree: FilterTree = { op: 'and', children: [leaf] };
  return display.labels ? namedReferences(tree, [field], display.labels) : tree;
}

/**
 * A filter the page locked (`DashboardFilterMode`): what it holds, said as
 * the applied band says a condition — 「客户 是 明远商贸」 — with a lock,
 * and no control: the page fixed it, and the reader reads it. Only an
 * embed locks a filter, and an embed never builds its board (D36), so a
 * locked chip is never carried and has no settings beside it.
 */
export function LockedChip({
  field,
  dashboard,
  beside = false,
}: {
  field: DashboardField;
  dashboard: DashboardController;
  /**
   * Read beside the narrow bar's button rather than on the bar: the same
   * reading, under a slot of its own so the bar's chips stay the bar's.
   */
  beside?: boolean;
}) {
  const messages = useViewMessages();
  const display = useSurfaceDisplay();
  const kinds = dashboard.kinds;
  const leaf =
    kinds &&
    filterCondition(field, dashboard.filters.values[field.name], kinds);
  const [item] =
    leaf && kinds
      ? describeFilter([field], heldTree(leaf, field, display), kinds)
      : [];
  const reading = item
    ? summaryText({ ...item, label: undefined }, messages, display)
    : messages.label('label.embed.any');
  return (
    <LockedReading
      slot={beside ? 'dashboard-filter-held' : 'dashboard-filter'}
      name={field.name}
      label={field.label}
      reading={reading}
    />
  );
}

/** One reading the page fixed: its name, what it holds, and the lock. */
export function LockedReading({
  slot,
  name,
  label,
  reading,
}: {
  slot: string;
  name?: string;
  label: string;
  reading: string;
}) {
  const messages = useViewMessages();
  const locked = messages.label('label.embed.locked');
  return (
    <ControlFrame
      data-slot={slot}
      data-filter={name}
      data-locked=""
      role="group"
      // 「客户（由页面设定）」: the lock is said, not only drawn.
      aria-label={messages.label('label.embed.locked-name', {
        filter: label,
      })}
      className={cn(CHIP, 'fve:pl-2')}
    >
      <span className="fve:text-muted-foreground fve:shrink-0 fve:whitespace-nowrap">
        {messages.say(label)}
      </span>
      <span data-slot="filter-reading" className="fve:min-w-0 fve:truncate">
        {reading}
      </span>
      <IconTooltip
        label={locked}
        render={
          <Button
            data-slot="dashboard-filter-locked"
            variant="ghost"
            size="icon-xs"
          />
        }
      >
        <LockIcon />
      </IconTooltip>
    </ControlFrame>
  );
}
