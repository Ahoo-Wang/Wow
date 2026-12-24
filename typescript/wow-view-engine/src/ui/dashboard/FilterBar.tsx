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

import { BOARD_INSET } from './gridBlocks.js';
import { useCallback, useId, useRef, useState, type ReactNode } from 'react';
import { InfoIcon, RotateCcwIcon, XIcon } from 'lucide-react';
import {
  filterControlValue,
  filterEditor,
  filterStoredValue,
  filtersOnTab,
} from '../../dashboard/index.js';
import type { FilterSummaryItem } from '../../filter/index.js';
import type {
  DashboardField,
  DashboardFilters,
  FilterValue,
  Issue,
} from '../../model/index.js';
import { filterTypeOf, sameJson } from '../../model/index.js';
import type { DashboardController } from '../../react/index.js';
import { Badge } from '../components/badge.js';
import { Button } from '../components/button.js';
import { FilterValueEditor } from '../filter/FilterValueEditor.js';
import { IconButton, IconTooltip } from '../kit/IconButton.js';
import { panelNames } from './DashboardPanelCard.js';
import { cn } from '../lib/utils.js';
import {
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { ControlFrame } from '../kit/frames.js';
import {
  filterModeOf,
  holdsGrouping,
  type DashboardFilterModes,
} from './filterModes.js';
import {
  useFilterOrder,
  type FilterCarry,
  type FilterOrder,
} from './FilterOrder.js';
import {
  CHIP,
  FixedScope,
  LockedChip,
  LockedReading,
} from './FilterReadings.js';
import { FilterSheet } from './FilterSheet.js';
import { GroupingControl } from './GroupingControl.js';
import {
  addFilterOf,
  boardOf,
  chipOf,
  chipsOf,
  undoOf,
  valueOf,
} from './landing.js';
import { useLanding } from '../kit/focus.js';

interface FilterBarProps {
  dashboard: DashboardController;
  /**
   * While the board is built: each filter's settings, and the grouping's
   * removal, beside it (`FilterSettings`); left out, the bar is read.
   */
  settings?(field: DashboardField): ReactNode;
  /** While the board is built: taking the time grouping off. */
  onRemoveGrouping?(): void;
  /**
   * While the board is built: taking the board's fixed scope out whole
   * (D23 Q16); left out, it is read with a lock.
   */
  onRemoveFixed?(): void;
  /** Where 「添加筛选」 stands while the board is built. */
  add?: ReactNode;
  /**
   * How an embedding page offers each filter (`DashboardFilterMode`): a
   * locked one is drawn as what it holds, without a control; a hidden one
   * not at all. Every filter is adjustable when left out.
   */
  modes?: DashboardFilterModes;
  /**
   * While the board is built: the filters put in another order, by a handle
   * on each chip (`useFilterOrder`); left out, the order is read. Never with
   * `modes`: a board is built in the workbench alone, whose bar holds every
   * filter (D36).
   */
  order?: FilterOrder;
  /**
   * The board's fixed scope in force (D26 Q31): at the head of the row, as
   * 「固定范围」 — read-only to a reader (D27), removable whole while the
   * board is built (`onRemoveFixed`).
   */
  fixed?: readonly FilterSummaryItem[] | undefined;
  /**
   * The one-column reading (below `md`): the bar is one button that opens
   * every filter in a sheet from the bottom edge, what the reader cannot
   * change read beside it (D26 Q38, `FilterSheet`).
   */
  narrow?: boolean;
  /**
   * A control of the surface's own at the row's end, after 「清空」 — an
   * embed's 「铺满屏幕」 when it has no first row to stand in (D10): beside
   * the filters rather than a row of its own. It is not a filter, so it
   * stands outside the bar's region, on the same row.
   */
  trailing?: ReactNode;
}

/**
 * Whether the bar draws anything (`FilterBar`): a filter the page did not
 * hide, the time grouping, 「添加筛选」 while the board is built, or the
 * fixed scope. A host of `FilterBar.trailing` asks it first, since an empty
 * bar is no row to stand in.
 */
export function drawsFilterBar({
  dashboard,
  modes,
  fixed = NO_FIXED,
  add,
}: Pick<FilterBarProps, 'dashboard' | 'modes' | 'fixed' | 'add'>): boolean {
  return (
    shownFields(dashboard, modes).length > 0 ||
    shownGrouping(dashboard, modes) !== null ||
    Boolean(add) ||
    fixed.length > 0
  );
}

/** The filters on the bar: what the page hid is not. */
function shownFields(
  dashboard: DashboardController,
  modes: DashboardFilterModes | undefined,
) {
  return dashboard.filterFields.filter(
    field => filterModeOf(modes, field.name) !== 'hidden',
  );
}

/** The time grouping on the bar, unless the page hid it. */
function shownGrouping(
  dashboard: DashboardController,
  modes: DashboardFilterModes | undefined,
) {
  return (modes?.grouping ?? 'adjustable') === 'hidden'
    ? null
    : dashboard.timeGrouping;
}

/**
 * The filter bar: one chip a filter, its value edited with the
 * condition editor's own controls and the values the data holds
 * (`filterEditor`, `FilterValueEditor`), the time grouping as one
 * 「按日｜周｜月」, and 「清空」. What a filter holds is the reader's and runs
 * on its own a moment later (`DashboardController.setFilterValue`); a
 * required filter is starred and never empty — its ✕ goes back to the
 * default. A filter that reaches no panel on the tab on screen is drawn a
 * step quieter, and says why on hover and focus.
 */
export function FilterBar({
  dashboard,
  settings,
  onRemoveGrouping,
  onRemoveFixed,
  add,
  modes,
  order,
  fixed = NO_FIXED,
  narrow = false,
  trailing,
}: FilterBarProps) {
  const messages = useViewMessages();
  // What the page hid is not on the bar; what it locked is, as a reading.
  const fields = shownFields(dashboard, modes);
  const sortable = useFilterOrder(fields, order);
  // A press that takes its own control away lands the keyboard on the next
  // sensible one (U-02); the board is read as the press happens, since the
  // bar itself may be gone by the time the keyboard lands.
  const bar = useRef<HTMLDivElement>(null);
  const land = useLanding();
  const groupingMode = modes?.grouping ?? 'adjustable';
  const grouping = shownGrouping(dashboard, modes);
  if (!drawsFilterBar({ dashboard, modes, fixed, add })) return null;

  const onTab = dashboard.panels.filter(panel => panel.tab === dashboard.tab);
  const reaching = filtersOnTab(onTab, dashboard.tab);
  const grouped = onTab.some(panel => panel.grouping === 'taken');
  const { filters } = dashboard;
  const cleared = sameJson(filters, startOf(dashboard, modes));
  // 「清空」 is for what the reader holds: a bar of locked filters alone has
  // nothing it could clear.
  const clearable =
    fields.some(field => filterModeOf(modes, field.name) === 'adjustable') ||
    (grouping !== null && groupingMode === 'adjustable');
  // The panel a value was pressed on, by the name the board calls it
  // (D22 I, 「来自「北区订单」」).
  const names = panelNames(dashboard.panels, messages);

  const scope = fixed.length > 0 && (
    <FixedScope
      items={fixed}
      onRemove={
        onRemoveFixed &&
        (from => {
          // The chip goes with its ✕: on to 「撤销」, which brings it back,
          // as a panel removed lands there.
          const board = boardOf(from);
          onRemoveFixed();
          land(
            () =>
              undoOf(board) ?? valueOf(chipsOf(board)[0]) ?? addFilterOf(board),
          );
        })
      }
    />
  );
  const items = (
    <>
      {sortable.wrap(
        fields.map((field, index) =>
          sortable.carry(field, index, carry =>
            filterModeOf(modes, field.name) === 'locked' ? (
              <LockedChip
                key={field.name}
                field={field}
                dashboard={dashboard}
              />
            ) : (
              <FilterChip
                key={field.name}
                field={field}
                dashboard={dashboard}
                idle={!reaching.has(field.name)}
                pressedOn={names.get(filters.from?.[field.name] ?? '')}
                settings={settings?.(field)}
                carry={carry}
                // The ✕ goes with the value: back to the value's control.
                onCleared={() => {
                  const board = bar.current;
                  land(() => valueOf(chipOf(board, field.name)));
                }}
              />
            ),
          ),
        ),
      )}
      {grouping && groupingMode === 'locked' && (
        <LockedReading
          slot="dashboard-grouping"
          label={messages.label('label.filters.grouping')}
          reading={messages.label(
            `label.date-unit.${filters.unit ?? grouping.default}`,
          )}
        />
      )}
      {grouping && groupingMode === 'adjustable' && (
        <GroupingControl
          units={grouping.units}
          unit={filters.unit ?? grouping.default}
          idle={!grouped}
          onChange={unit => dashboard.setGroupingUnit(unit)}
          onRemove={
            onRemoveGrouping &&
            (() => {
              const board = boardOf(bar.current);
              onRemoveGrouping();
              land(() => addFilterOf(board));
            })
          }
        />
      )}
      {add}
      {clearable && (
        <Button
          data-slot="dashboard-filters-clear"
          variant="ghost"
          size="sm"
          className="fve:ml-auto fve:shrink-0"
          disabled={cleared}
          onClick={() => {
            const board = bar.current;
            dashboard.clearFilters();
            // Disabled by its own press: on to the first value the reader
            // can set again, or the time grouping.
            land(
              () =>
                valueOf(
                  chipsOf(board).find(chip => !('locked' in chip.dataset)),
                ) ?? board?.querySelector('[data-slot="dashboard-grouping"]'),
            );
          }}
        >
          {messages.label('label.filters.clear')}
        </Button>
      )}
    </>
  );

  const drawn = narrow ? (
    <FilterSheet
      listRef={bar}
      count={
        fields.filter(
          field =>
            filterModeOf(modes, field.name) === 'adjustable' &&
            filters.values[field.name] !== undefined,
        ).length
      }
      // Only for something to change: what the reader holds, or — while
      // the board is built — every filter's settings.
      opens={
        clearable ||
        Boolean(add) ||
        (settings !== undefined && fields.length > 0)
      }
      held={
        <>
          {scope}
          {fields.map(
            field =>
              filterModeOf(modes, field.name) === 'locked' && (
                <LockedChip
                  key={field.name}
                  field={field}
                  dashboard={dashboard}
                  beside
                />
              ),
          )}
        </>
      }
    >
      {items}
    </FilterSheet>
  ) : (
    <div
      ref={bar}
      data-slot="dashboard-filter-bar"
      role="region"
      aria-label={messages.label('label.filters.bar')}
      className="fve:flex fve:flex-wrap fve:items-center fve:gap-2"
      // In line with the panels when it is the row itself (`BOARD_INSET`).
      style={trailing ? undefined : { paddingInline: BOARD_INSET }}
    >
      {scope}
      {items}
    </div>
  );
  // On a narrow board the bar is one button that opens the sheet; it stands
  // in line with the panels as the bar does (`BOARD_INSET`) — it sat at the
  // board's edge (2026-09-27 review).
  if (!trailing)
    return narrow ? (
      <div
        data-slot="dashboard-filter-row"
        style={{ paddingInline: BOARD_INSET }}
      >
        {drawn}
      </div>
    ) : (
      drawn
    );
  // The bar takes the row and wraps inside it; the control keeps the end
  // of its first line, after 「清空」, at every width. Beside chips it stands
  // in a chip's frame — its padding and a clear edge around a control of the
  // same step — so it is centred on their line whatever the theme's heights;
  // beside the one-column bar's button, a control of its own step, it needs
  // none.
  return (
    <div
      data-slot="dashboard-filter-row"
      className="fve:flex fve:items-start fve:gap-2"
      // In line with the panels (`BOARD_INSET`).
      style={{ paddingInline: BOARD_INSET }}
    >
      <div className="fve:min-w-0 fve:flex-1">{drawn}</div>
      <div
        className={cn(
          'fve:flex fve:shrink-0 fve:items-center fve:gap-2',
          !narrow && 'fve:border fve:border-transparent fve:py-0.5',
        )}
      >
        {trailing}
      </div>
    </div>
  );
}

const NO_FIXED: readonly FilterSummaryItem[] = [];

/**
 * What a search filter's empty box says, on the bar and in its settings:
 * 「搜索…」, the invitation to type, rather than 「未设置」 — an empty search
 * is the box's normal state, not a value missing. Nothing for a filter of
 * another type.
 */
export function searchPlaceholder(
  field: DashboardField,
  messages: MessageFormatters,
): string | undefined {
  return filterTypeOf(field.kind) === 'search'
    ? messages.label('label.filters.search-placeholder')
    : undefined;
}

/**
 * What 「清空」 comes back to (`DashboardRuntime.clearFilters`): every
 * required filter at its default, the time grouping at its own — and what
 * the page holds as it stands.
 */
function startOf(
  dashboard: DashboardController,
  modes: DashboardFilterModes | undefined,
): DashboardFilters {
  const { filters } = dashboard;
  const values: Record<string, FilterValue> = {};
  for (const field of dashboard.filterFields) {
    const held = filterModeOf(modes, field.name) !== 'adjustable';
    const start = held
      ? filters.values[field.name]
      : field.required
        ? field.default
        : undefined;
    if (start !== undefined) values[field.name] = start;
  }
  const grouping = dashboard.timeGrouping;
  if (!grouping) return { values };
  return {
    values,
    unit: holdsGrouping(modes)
      ? (filters.unit ?? grouping.default)
      : grouping.default,
  };
}

/** One filter: its name, its value, and the way back to nothing. */
function FilterChip({
  field,
  dashboard,
  idle,
  pressedOn,
  settings,
  carry,
  onCleared,
}: {
  field: DashboardField;
  dashboard: DashboardController;
  idle: boolean;
  /** Told once its ✕ took the value away, and the ✕ with it. */
  onCleared(): void;
  /** The panel whose press set the value, by its name on the board. */
  pressedOn?: string;
  settings?: ReactNode;
  /** While the board is built: the handle it is carried by. */
  carry?: FilterCarry;
}) {
  const messages = useViewMessages();
  const label = messages.say(field.label);
  const kinds = dashboard.kinds;
  const value = dashboard.filters.values[field.name];
  const set = value !== undefined;
  const atDefault = field.required === true && sameJson(value, field.default);
  const { setAwaiting } = dashboard;
  const name = field.name;
  const [issues, setIssues] = useState<Issue[]>([]);
  const reasonId = useId();
  const invalid = issues.length > 0;
  const onAwaiting = useCallback(
    (awaiting: boolean) => setAwaiting(name, awaiting),
    [setAwaiting, name],
  );
  const applyValue = (next: FilterValue | null) =>
    setIssues(dashboard.setFilterValue(field.name, next));
  return (
    <ControlFrame
      ref={carry?.ref}
      data-slot="dashboard-filter"
      data-filter={field.name}
      data-idle={idle || undefined}
      data-required={field.required || undefined}
      data-dragging={carry?.dragging || undefined}
      data-invalid={invalid || undefined}
      role="group"
      // The star is drawn, and said as a word: 「创建时间（必填）」.
      aria-label={
        field.required
          ? `${label} ${messages.label('label.filters.required')}`
          : label
      }
      aria-describedby={invalid ? reasonId : undefined}
      // Quieter, not fainter (`ControlFrame`): a dashed edge on the page's
      // ground, the words at their own contrast.
      className={cn(
        CHIP,
        invalid && 'fve:flex-wrap',
        carry ? 'fve:pl-0.5' : 'fve:pl-2',
      )}
    >
      {carry?.handle}
      <span
        aria-hidden="true"
        className="fve:text-muted-foreground fve:shrink-0 fve:whitespace-nowrap"
      >
        {label}
        {field.required && <span className="fve:text-destructive">*</span>}
      </span>
      {kinds && (
        <div data-slot="filter-value" className="fve:min-w-28">
          <FilterValueEditor
            editor={filterEditor(
              field,
              value,
              kinds,
              dashboard.filterChoices(field.name),
            )}
            kind={field.kind}
            label={label}
            value={filterControlValue(field, value)}
            invalid={invalid}
            required={field.required}
            oneDay={field.oneDay === true}
            blank={messages.label('label.filters.date-own')}
            onAwaiting={onAwaiting}
            onChange={next => applyValue(filterStoredValue(field, next, kinds))}
            options={field.options}
            source={field.remote ? dashboard.filterOptions(field.remote) : null}
            candidates={dashboard.filterCandidates(field.name)}
            placeholder={searchPlaceholder(field, messages)}
          />
        </div>
      )}
      {pressedOn !== undefined && (
        <Badge
          data-slot="dashboard-filter-from"
          variant="secondary"
          className="fve:shrink-0"
        >
          {messages.label('label.click.from', { panel: pressedOn })}
        </Badge>
      )}
      {idle && (
        <IconTooltip
          label={messages.label('label.filters.idle', { filter: field.label })}
          render={
            <Button
              data-slot="dashboard-filter-idle"
              variant="ghost"
              size="icon-xs"
            />
          }
        >
          <InfoIcon />
        </IconTooltip>
      )}
      {set && !atDefault && (
        <IconButton
          data-slot="dashboard-filter-clear"
          label={messages.label(
            field.required
              ? 'label.filters.back-to-default'
              : 'label.filters.clear-one',
            { filter: field.label },
          )}
          variant="ghost"
          size="icon-xs"
          onClick={() => {
            applyValue(null);
            onCleared();
          }}
        >
          {field.required ? <RotateCcwIcon /> : <XIcon />}
        </IconButton>
      )}
      {settings}
      {invalid && (
        <p
          id={reasonId}
          data-slot="dashboard-filter-reason"
          className="fve:text-destructive fve:basis-full fve:pb-0.5 fve:text-xs"
        >
          {issues.map(found => messages.issue(found)).join(' ')}
        </p>
      )}
    </ControlFrame>
  );
}
