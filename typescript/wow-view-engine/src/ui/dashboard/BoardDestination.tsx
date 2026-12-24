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
import {
  boardValueSources,
  filtersOf,
  mappedValues,
  tabsOf,
  valueSourceKey,
  type MappingSources,
  type PressableGroup,
} from '../../dashboard/index.js';
import type {
  DashboardValueSource,
  DashboardField,
} from '../../model/index.js';
import type {
  DashboardController,
  DashboardPanelView,
} from '../../react/index.js';
import type { DestinationDashboard } from '../../runtime/index.js';
import { AlertTitle } from '../components/alert.js';
import { Button } from '../components/button.js';
import {
  Field,
  FieldContent,
  FieldDescription,
  FieldError,
  FieldGroup,
  FieldLabel,
  FieldLegend,
  FieldSet,
} from '../components/field.js';
import {
  Select,
  SelectGroup,
  SelectItem,
  SelectLabel,
  SelectTrigger,
  SelectValue,
} from '../components/select.js';
import { Skeleton } from '../components/skeleton.js';
import { LineAlert } from '../kit/alerts.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { SelectContent } from '../kit/popups.js';

/** The board a click opens, as 「点击时…」 has read it. */
export type BoardRead =
  | { status: 'none' }
  | { status: 'loading' }
  | { status: 'unreadable' }
  | { status: 'ready'; board: DestinationDashboard };

/**
 * The board `instanceId` names, read when 「点击时…」 opens on it or the
 * author picks it — never when the board holding the panel opens.
 * The read goes through the board's references, so it also re-judges the
 * click against it.
 */
export function useDestinationBoard(
  dashboard: DashboardController,
  instanceId: string,
): BoardRead {
  const [read, setRead] = useState<{
    id: string;
    board: DestinationDashboard | null;
  } | null>(null);
  const { destinationDashboard } = dashboard;
  useEffect(() => {
    if (instanceId === '') return;
    let live = true;
    void destinationDashboard(instanceId).then(board => {
      if (live) setRead({ id: instanceId, board });
    });
    return () => {
      live = false;
    };
  }, [destinationDashboard, instanceId]);
  if (instanceId === '') return { status: 'none' };
  if (read?.id !== instanceId) return { status: 'loading' };
  return read.board
    ? { status: 'ready', board: read.board }
    : { status: 'unreadable' };
}

/** A select's value back into its source; `''` (「不带」) is none. */
function sourceOfKey(key: string): DashboardValueSource | null {
  const at = key.indexOf(':');
  if (at < 0) return null;
  const name = key.slice(at + 1);
  return key.startsWith('dimension:') ? { dimension: name } : { filter: name };
}

/**
 * 「另一块仪表盘」 under 「去另一个视图、仪表盘或页面」: the board
 * picked, and its filters one per row, each taking 「不带」, 「这一组的〈维度〉」
 * — a dimension of this panel whose field fits the filter — or 「这块板的
 * 〈筛选〉」 — a filter of this board's of the same type. A mapping that no
 * longer holds is said once above the rows and dropped on 完成. Each row is
 * a labelled select, so the keyboard and a screen reader reach every one of
 * them in order.
 */
export function BoardDestination({
  panel,
  groups,
  own,
  read,
  values,
  onValues,
  tab,
  onTab,
  missing,
  hasFixed = false,
  onPick,
  ids,
}: {
  panel: DashboardPanelView;
  groups: readonly PressableGroup[];
  /** This board's filters, a source a mapping may take. */
  own: readonly DashboardField[];
  read: BoardRead;
  values: Readonly<Record<string, DashboardValueSource>>;
  onValues(values: Record<string, DashboardValueSource>): void;
  /** The tab it opens on (D39); `''` for where its reader last read it. */
  tab: string;
  onTab(tab: string): void;
  /** Whether 完成 was pressed without a board to open. */
  missing: boolean;
  /** Whether this dashboard carries a fixed scope that will not carry over (#10574). */
  hasFixed?: boolean;
  onPick(): void;
  ids: string;
}) {
  const messages = useViewMessages();
  const fields = panel.runtime?.fields ?? null;
  const timeZone = panel.runtime?.environment.timeZone;
  const picked = read.status !== 'none';
  return (
    <FieldGroup className="fve:gap-3" data-slot="click-board">
      <Field data-invalid={missing || undefined}>
        {read.status === 'ready' && (
          <span data-slot="click-board-title" className="fve:text-sm">
            {messages.say(read.board.title)}
          </span>
        )}
        <Button
          type="button"
          variant="outline"
          size="sm"
          className="fve:self-start"
          aria-invalid={missing || undefined}
          onClick={onPick}
        >
          {messages.label(
            picked ? 'label.click.board-change' : 'label.click.board-pick',
          )}
        </Button>
        {missing && (
          <FieldError>{messages.label('label.click.board-missing')}</FieldError>
        )}
      </Field>
      {hasFixed && (
        <LineAlert tone="info" frame="bare" data-slot="click-board-fixed">
          <AlertTitle>
            {messages.label('dashboard.click.board-fixed-not-carried')}
          </AlertTitle>
        </LineAlert>
      )}
      {read.status === 'loading' && (
        <div
          role="status"
          aria-label={messages.label('label.click.board-loading')}
          className="fve:flex fve:flex-col fve:gap-2"
        >
          <Skeleton className="fve:h-8 fve:w-full" />
          <Skeleton className="fve:h-8 fve:w-full" />
        </div>
      )}
      {read.status === 'unreadable' && (
        <LineAlert tone="error" frame="bare" data-slot="click-board-unreadable">
          <AlertTitle>
            {messages.label('label.click.board-unreadable')}
          </AlertTitle>
        </LineAlert>
      )}
      {read.status === 'ready' && (
        <BoardTabRow
          board={read.board}
          tab={tab}
          onTab={onTab}
          id={`${ids}-board-tab`}
        />
      )}
      {read.status === 'ready' && (
        <BoardFilters
          board={read.board}
          sources={{ groups, fields, own, timeZone }}
          values={values}
          onValues={onValues}
          ids={ids}
        />
      )}
    </FieldGroup>
  );
}

/**
 * Which tab the board opens on (D39): 「读者上次看的那页」 first — where it
 * opens when nothing is named — then each tab in the board's order. Only on
 * a board of two tabs or more; a tab the board no longer has reads as the
 * first choice, and 完成 lets it go.
 */
function BoardTabRow({
  board,
  tab,
  onTab,
  id,
}: {
  board: DestinationDashboard;
  tab: string;
  onTab(tab: string): void;
  id: string;
}) {
  const messages = useViewMessages();
  const tabs = tabsOf(board.config);
  if (tabs.length < 2) return null;
  const last = messages.label('label.click.board-tab-last');
  const items = [
    { value: '', label: last },
    ...tabs.map(entry => ({
      value: entry.id,
      label: messages.say(entry.title),
    })),
  ];
  return (
    <Field orientation="horizontal" data-slot="click-board-tab">
      <FieldLabel id={id}>{messages.label('label.click.board-tab')}</FieldLabel>
      <Select
        items={items}
        value={tabs.some(entry => entry.id === tab) ? tab : ''}
        onValueChange={next => {
          if (typeof next === 'string') onTab(next);
        }}
      >
        <SelectTrigger aria-labelledby={id} size="sm">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          <SelectGroup>
            {items.map(item => (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            ))}
          </SelectGroup>
        </SelectContent>
      </Select>
    </Field>
  );
}

function BoardFilters({
  board,
  sources,
  values,
  onValues,
  ids,
}: {
  board: DestinationDashboard;
  sources: MappingSources;
  values: Readonly<Record<string, DashboardValueSource>>;
  onValues(values: Record<string, DashboardValueSource>): void;
  ids: string;
}) {
  const messages = useViewMessages();
  const filters = filtersOf(board.config);
  const { kept, stale } = mappedValues(board.config, values, sources);
  if (filters.length === 0)
    return (
      <p
        className="fve:text-muted-foreground fve:text-sm"
        data-slot="click-board-none"
      >
        {messages.label('label.click.board-no-filters')}
      </p>
    );
  const said = (source: DashboardValueSource) =>
    'dimension' in source
      ? messages.label('label.click.board-value', {
          dimension:
            sources.fields?.find(entry => entry.name === source.dimension)
              ?.label ?? source.dimension,
        })
      : messages.label('label.click.board-filter-value', {
          filter:
            sources.own.find(entry => entry.name === source.filter)?.label ??
            source.filter,
        });
  return (
    <FieldSet data-slot="click-board-values">
      <FieldLegend variant="label">
        {messages.label('label.click.board-values')}
      </FieldLegend>
      <FieldDescription>
        {messages.label('label.click.board-values-hint')}
      </FieldDescription>
      {stale.length > 0 && (
        <LineAlert tone="warning" frame="bare" data-slot="click-board-stale">
          <AlertTitle>
            {messages.label('label.click.board-stale', {
              filters: stale
                .map(name =>
                  messages.label('label.click.board-stale-name', {
                    filter: name,
                  }),
                )
                .join(messages.label('label.filter.join')),
            })}
          </AlertTitle>
        </LineAlert>
      )}
      <FieldGroup className="fve:gap-2">
        {filters.map(filter => {
          const kept1 = kept[filter.name];
          return (
            <BoardFilterRow
              key={filter.name}
              id={`${ids}-board-${filter.name}`}
              filter={filter}
              choices={boardValueSources(filter, sources)}
              value={kept1 ? valueSourceKey(kept1) : ''}
              said={said}
              onChange={key => {
                const next = { ...kept };
                const source = sourceOfKey(key);
                if (source) next[filter.name] = source;
                else delete next[filter.name];
                onValues(next);
              }}
            />
          );
        })}
      </FieldGroup>
    </FieldSet>
  );
}

/**
 * One of the board's filters: its name, and what a press gives it — one
 * select of three parts. 「不带」 comes first, alone: it is where every row
 * starts and the way back, so it stays at the top however many sources
 * follow. Then the group pressed, then this board's filters, each under its
 * own heading: what the press is about before what it happens under — the
 * group is why the author set a click at all, the board's filters the
 * context carried along.
 */
function BoardFilterRow({
  id,
  filter,
  choices,
  value,
  said,
  onChange,
}: {
  id: string;
  filter: DashboardField;
  choices: readonly DashboardValueSource[];
  value: string;
  said(source: DashboardValueSource): string;
  onChange(key: string): void;
}) {
  const messages = useViewMessages();
  const skip = { value: '', label: messages.label('label.click.board-skip') };
  const dimensions = choices.filter(choice => 'dimension' in choice);
  const filters = choices.filter(choice => 'filter' in choice);
  const items = [
    skip,
    ...choices.map(choice => ({
      value: valueSourceKey(choice),
      label: said(choice),
    })),
  ];
  const part = (heading: string, part: readonly DashboardValueSource[]) =>
    part.length > 0 && (
      <SelectGroup>
        <SelectLabel>{heading}</SelectLabel>
        {part.map(choice => (
          <SelectItem
            key={valueSourceKey(choice)}
            value={valueSourceKey(choice)}
          >
            {said(choice)}
          </SelectItem>
        ))}
      </SelectGroup>
    );
  return (
    <Field
      orientation="horizontal"
      data-slot="click-board-filter"
      data-filter={filter.name}
    >
      {/* No `data-disabled` on the row: it fades the name below contrast,
          and the name is still worth reading — only the select is off. */}
      <FieldContent className="fve:min-w-0">
        <FieldLabel id={id}>{messages.say(filter.label)}</FieldLabel>
        {choices.length === 0 && (
          <FieldDescription>
            {messages.label('label.click.board-no-source')}
          </FieldDescription>
        )}
      </FieldContent>
      <Select
        items={items}
        value={value}
        disabled={choices.length === 0}
        onValueChange={next => {
          if (typeof next === 'string') onChange(next);
        }}
      >
        <SelectTrigger aria-label={messages.say(filter.label)} size="sm">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          <SelectGroup>
            <SelectItem value="">{skip.label}</SelectItem>
          </SelectGroup>
          {part(messages.label('label.click.board-from-group'), dimensions)}
          {part(messages.label('label.click.board-from-board'), filters)}
        </SelectContent>
      </Select>
    </Field>
  );
}
