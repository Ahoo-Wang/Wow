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

import { cn } from 'cn';
import {
  CheckIcon,
  ChevronsUpDownIcon,
  DatabaseIcon,
  RefreshCwIcon,
  SearchIcon,
  XIcon,
} from 'lucide-react';
import { useId, useMemo, useState, type KeyboardEvent } from 'react';
import type { DataViewDefinition, ViewDefinition } from '../../model/index.js';
import type { DatasetResource } from '../../runtime/datasetResources.js';
import type { ViewEngine } from '../../runtime/index.js';
import { Badge } from '../components/badge.js';
import { Button } from '../components/button.js';
import {
  InputGroup,
  InputGroupAddon,
  InputGroupButton,
  InputGroupInput,
} from '../components/input-group.js';
import { Popover, PopoverTrigger } from '../components/popover.js';
import { Separator } from '../components/separator.js';
import { isComposingKey } from '../kit/composing.js';
import {
  useViewMessages,
  type MessageFormatters,
  type Say,
} from '../kit/MessagesProvider.js';
import { PopoverContent } from '../kit/popups.js';

/** Resolves the registered data definition for a dataset id, when available. */
export function datasetDefinitionOf(
  engine: ViewEngine | undefined,
  datasetId: string,
): DataViewDefinition | undefined {
  const found = engine?.definitions.get(datasetId);
  return found?.kind === 'data' ? found : undefined;
}

/** Human-facing dataset title with zero developer `(context.dataset)` jargon. */
export function datasetDisplayTitle(
  dataset: DatasetResource,
  say: Say,
  definition?: ViewDefinition,
): string {
  const fromDefinition = definition?.title?.trim();
  if (fromDefinition) return say(fromDefinition);
  const fromEntry = dataset.entry.title?.trim();
  if (fromEntry) return say(fromEntry);
  return dataset.entry.dataset;
}

/** Total count of masked columns (direct + join masks) declared on a dataset. */
export function datasetMaskedCount(
  definition: DataViewDefinition | undefined,
): number {
  const access = definition?.access;
  if (!access) return 0;
  const columns = new Set<string>(access.maskedColumns ?? []);
  for (const joinMask of access.joinMasks ?? []) {
    for (const column of joinMask.columns) {
      columns.add(column);
    }
  }
  return columns.size;
}

/** Search haystack combining human title, description, tags (localized when mapped), and metric labels. */
export function datasetSearchText(
  dataset: DatasetResource,
  say: Say,
  definition: DataViewDefinition | undefined,
  tagLabels?: Readonly<Record<string, string>>,
  hiddenTags?: ReadonlySet<string>,
): string {
  const visibleTags = (dataset.entry.tags ?? []).filter(
    tag => !hiddenTags?.has(tag),
  );
  const parts = [
    datasetDisplayTitle(dataset, say, definition),
    dataset.entry.description ?? '',
    ...visibleTags,
    ...visibleTags.map(tag => tagLabels?.[tag]?.trim() ?? ''),
    ...(definition?.metrics?.map(metric => say(metric.title ?? metric.name)) ??
      []),
  ];
  return parts.join(' ').toLowerCase();
}

export interface DatasetSwitcherProps {
  datasets: readonly DatasetResource[];
  value: string | null;
  engine?: ViewEngine;
  loading?: boolean;
  tagLabels?: Readonly<Record<string, string>>;
  hiddenTags?: readonly string[];
  onSelect(datasetId: string): void;
  onRefresh?(): void;
}

interface SwitcherGroup {
  label: string | null;
  items: readonly DatasetResource[];
}

function groupByTopic(
  datasets: readonly DatasetResource[],
  query: string,
  tagLabels?: Readonly<Record<string, string>>,
  hiddenTags?: ReadonlySet<string>,
): readonly SwitcherGroup[] {
  if (query.trim().length > 0) return [{ label: null, items: datasets }];
  const buckets = new Map<string, DatasetResource[]>();
  const ungrouped: DatasetResource[] = [];
  for (const dataset of datasets) {
    const primaryTag = (dataset.entry.tags ?? []).find(
      tag => !hiddenTags?.has(tag),
    );
    if (primaryTag) {
      const label = tagLabels?.[primaryTag]?.trim() || primaryTag;
      const existing = buckets.get(label) ?? [];
      existing.push(dataset);
      buckets.set(label, existing);
    } else {
      ungrouped.push(dataset);
    }
  }
  if (buckets.size < 2) return [{ label: null, items: datasets }];
  const groups: SwitcherGroup[] = [...buckets.entries()].map(
    ([label, items]) => ({ label, items }),
  );
  if (ungrouped.length > 0) groups.push({ label: null, items: ungrouped });
  return groups;
}

/**
 * Searchable popover dataset switcher for `DatasetWorkbench`: displays clean
 * business titles, descriptions, topic badges, and metric counts with a
 * dedicated non-overlapping checkmark slot.
 */
export function DatasetSwitcher({
  datasets,
  value,
  engine,
  loading = false,
  tagLabels,
  hiddenTags,
  onSelect,
  onRefresh,
}: DatasetSwitcherProps) {
  const messages = useViewMessages();
  const listId = useId();
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const [highlightedIndex, setHighlightedIndex] = useState(-1);

  const hiddenTagSet = useMemo(() => new Set(hiddenTags ?? []), [hiddenTags]);
  const activeDataset = datasets.find(item => item.id === value) ?? null;
  const activeTitle = activeDataset
    ? datasetDisplayTitle(
        activeDataset,
        messages.say,
        datasetDefinitionOf(engine, activeDataset.id),
      )
    : messages.label('label.dataset.switcher');

  const filtered = useMemo(() => {
    const normalized = query.trim().toLowerCase();
    if (!normalized) return datasets;
    return datasets.filter(dataset =>
      datasetSearchText(
        dataset,
        messages.say,
        datasetDefinitionOf(engine, dataset.id),
        tagLabels,
        hiddenTagSet,
      ).includes(normalized),
    );
  }, [datasets, engine, hiddenTagSet, messages.say, query, tagLabels]);

  const groups = useMemo(
    () => groupByTopic(filtered, query, tagLabels, hiddenTagSet),
    [filtered, hiddenTagSet, query, tagLabels],
  );
  const flatItems = useMemo(
    () => groups.flatMap(group => group.items),
    [groups],
  );
  const showSearch = datasets.length > 3;
  const optionId = (index: number) => `${listId}-option-${index}`;
  const activeDescendant =
    highlightedIndex >= 0 && highlightedIndex < flatItems.length
      ? optionId(highlightedIndex)
      : undefined;

  const selectAndClose = (datasetId: string) => {
    onSelect(datasetId);
    setOpen(false);
    setQuery('');
    setHighlightedIndex(-1);
  };

  const handleOpenChange = (nextOpen: boolean) => {
    setOpen(nextOpen);
    if (!nextOpen) {
      setQuery('');
      setHighlightedIndex(-1);
    }
  };

  const handlePopoverKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (isComposingKey(event) || flatItems.length === 0) return;
    const next = nextHighlight(event.key, highlightedIndex, flatItems.length);
    if (next !== null) {
      event.preventDefault();
      setHighlightedIndex(next);
      return;
    }
    if (event.key !== 'Enter' || highlightedIndex < 0) return;
    const element = event.target instanceof HTMLElement ? event.target : null;
    if (
      !element?.matches('[data-slot="dataset-switcher-search"]') &&
      element?.closest('[data-dataset-option]') === null
    )
      return;
    const target = flatItems[highlightedIndex];
    if (target) {
      event.preventDefault();
      selectAndClose(target.id);
    }
  };

  return (
    <Popover open={open} onOpenChange={handleOpenChange}>
      <PopoverTrigger
        render={
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={datasets.length === 0}
            aria-label={`${messages.label('label.dataset.picker')} ${activeTitle}`}
            data-slot="dataset-switcher-trigger"
            className="fve:max-w-72 fve:justify-between fve:gap-2"
          />
        }
      >
        <DatabaseIcon data-icon="inline-start" aria-hidden="true" />
        <span className="fve:min-w-0 fve:truncate fve:font-medium">
          {activeTitle}
        </span>
        <ChevronsUpDownIcon data-icon="inline-end" aria-hidden="true" />
      </PopoverTrigger>
      <PopoverContent
        align="start"
        sideOffset={6}
        aria-label={messages.label('label.dataset.switcher')}
        data-slot="dataset-switcher-popover"
        onKeyDown={handlePopoverKeyDown}
        className="fve:w-96 fve:max-w-[calc(100vw-2rem)] fve:gap-0 fve:p-0"
      >
        {showSearch && (
          <div className="fve:border-b fve:p-2">
            <InputGroup>
              <InputGroupAddon align="inline-start">
                <SearchIcon aria-hidden="true" />
              </InputGroupAddon>
              <InputGroupInput
                type="search"
                value={query}
                onChange={event => {
                  setQuery(event.target.value);
                  setHighlightedIndex(0);
                }}
                placeholder={messages.label('label.dataset.search')}
                aria-label={messages.label('label.dataset.search')}
                aria-controls={listId}
                aria-activedescendant={activeDescendant}
                data-slot="dataset-switcher-search"
              />
              {query.length > 0 && (
                <InputGroupAddon align="inline-end">
                  <InputGroupButton
                    size="icon-xs"
                    aria-label={messages.label('label.filter.clear')}
                    onClick={() => {
                      setQuery('');
                      setHighlightedIndex(-1);
                    }}
                  >
                    <XIcon aria-hidden="true" />
                  </InputGroupButton>
                </InputGroupAddon>
              )}
            </InputGroup>
          </div>
        )}

        <div
          id={listId}
          role="listbox"
          aria-label={messages.label('label.dataset.switcher')}
          aria-activedescendant={activeDescendant}
          className="fve:relative fve:flex fve:max-h-80 fve:flex-col fve:gap-1 fve:overflow-y-auto fve:p-1.5"
        >
          <SwitcherList
            groups={groups}
            flatItems={flatItems}
            value={value}
            highlightedIndex={highlightedIndex}
            optionId={optionId}
            engine={engine}
            tagLabels={tagLabels}
            hiddenTagSet={hiddenTagSet}
            messages={messages}
            onHover={setHighlightedIndex}
            onSelect={selectAndClose}
          />
        </div>

        <Separator />
        <div className="fve:flex fve:items-center fve:justify-between fve:gap-2 fve:px-3 fve:py-1.5">
          <span className="fve:text-xs fve:text-muted-foreground">
            {messages.label('label.dataset.plaza.total', {
              count: datasets.length,
            })}
          </span>
          {onRefresh && (
            <Button
              type="button"
              variant="ghost"
              size="xs"
              disabled={loading}
              onClick={onRefresh}
            >
              <RefreshCwIcon data-icon="inline-start" aria-hidden="true" />
              {messages.label('label.dataset.refresh')}
            </Button>
          )}
        </div>
      </PopoverContent>
    </Popover>
  );
}

function nextHighlight(
  key: string,
  current: number,
  count: number,
): number | null {
  if (key === 'ArrowDown') return current < 0 ? 0 : (current + 1) % count;
  if (key === 'ArrowUp') return current <= 0 ? count - 1 : current - 1;
  if (key === 'Home') return 0;
  if (key === 'End') return count - 1;
  return null;
}

function SwitcherList({
  groups,
  flatItems,
  value,
  highlightedIndex,
  optionId,
  engine,
  tagLabels,
  hiddenTagSet,
  messages,
  onHover,
  onSelect,
}: {
  groups: readonly SwitcherGroup[];
  flatItems: readonly DatasetResource[];
  value: string | null;
  highlightedIndex: number;
  optionId(index: number): string;
  engine?: ViewEngine;
  tagLabels?: Readonly<Record<string, string>>;
  hiddenTagSet: ReadonlySet<string>;
  messages: MessageFormatters;
  onHover(index: number): void;
  onSelect(datasetId: string): void;
}) {
  if (flatItems.length === 0) {
    return (
      <div className="fve:flex fve:flex-col fve:items-center fve:gap-1 fve:px-3 fve:py-6 fve:text-center">
        <span className="fve:text-sm fve:font-medium">
          {messages.label('label.dataset.no-match')}
        </span>
        <span className="fve:text-xs fve:text-muted-foreground">
          {messages.label('label.dataset.no-match-hint')}
        </span>
      </div>
    );
  }
  return (
    <>
      {groups.map((group, groupIndex) => (
        <div
          key={group.label ?? `group-${groupIndex}`}
          className="fve:flex fve:flex-col fve:gap-0.5"
        >
          {group.label && (
            <div className="fve:px-2.5 fve:pt-1.5 fve:pb-0.5 fve:text-xs fve:font-medium fve:text-muted-foreground">
              {group.label}
            </div>
          )}
          {group.items.map(dataset => {
            const flatIndex = flatItems.indexOf(dataset);
            return (
              <SwitcherOption
                key={dataset.id}
                id={optionId(flatIndex)}
                dataset={dataset}
                definition={datasetDefinitionOf(engine, dataset.id)}
                active={dataset.id === value}
                highlighted={flatIndex === highlightedIndex}
                tagLabels={tagLabels}
                hiddenTagSet={hiddenTagSet}
                messages={messages}
                onHover={() => onHover(flatIndex)}
                onSelect={() => onSelect(dataset.id)}
              />
            );
          })}
        </div>
      ))}
    </>
  );
}

function SwitcherOption({
  id,
  dataset,
  definition,
  active,
  highlighted,
  tagLabels,
  hiddenTagSet,
  messages,
  onHover,
  onSelect,
}: {
  id: string;
  dataset: DatasetResource;
  definition: DataViewDefinition | undefined;
  active: boolean;
  highlighted: boolean;
  tagLabels?: Readonly<Record<string, string>>;
  hiddenTagSet: ReadonlySet<string>;
  messages: MessageFormatters;
  onHover(): void;
  onSelect(): void;
}) {
  const title = datasetDisplayTitle(dataset, messages.say, definition);
  const description = dataset.entry.description?.trim();
  const tags = (dataset.entry.tags ?? []).filter(tag => !hiddenTagSet.has(tag));
  const metricCount = definition?.metrics?.length ?? 0;

  return (
    <button
      id={id}
      type="button"
      role="option"
      aria-selected={active}
      data-dataset-option={dataset.id}
      data-highlighted={highlighted ? 'true' : undefined}
      onMouseEnter={onHover}
      onFocus={onHover}
      onClick={onSelect}
      className={cn(
        'fve:flex fve:w-full fve:items-start fve:justify-between fve:gap-3 fve:rounded-md fve:px-2.5 fve:py-2 fve:text-left fve:text-sm fve:transition-colors fve:outline-none fve:focus-visible:ring-2 fve:focus-visible:ring-ring',
        active || highlighted
          ? 'fve:bg-accent fve:text-accent-foreground'
          : 'fve:hover:bg-muted',
      )}
    >
      <div className="fve:flex fve:min-w-0 fve:flex-1 fve:flex-col fve:gap-0.5">
        <span
          data-slot="dataset-option-title"
          className="fve:truncate fve:font-medium"
        >
          {title}
        </span>
        {description && (
          <span className="fve:line-clamp-1 fve:text-xs fve:text-muted-foreground">
            {description}
          </span>
        )}
        {(tags.length > 0 || metricCount > 0) && (
          <div className="fve:mt-0.5 fve:flex fve:flex-wrap fve:items-center fve:gap-1.5">
            {tags.slice(0, 2).map(tag => (
              <Badge key={tag} variant="secondary">
                {tagLabels?.[tag]?.trim() || tag}
              </Badge>
            ))}
            {metricCount > 0 && (
              <span className="fve:text-xs fve:text-muted-foreground">
                {messages.label('label.dataset.plaza.metric-count', {
                  count: metricCount,
                })}
              </span>
            )}
          </div>
        )}
      </div>
      <span
        data-slot="dataset-option-check"
        aria-hidden="true"
        className="fve:mt-0.5 fve:flex fve:size-4 fve:shrink-0 fve:items-center fve:justify-center"
      >
        {active && <CheckIcon className="fve:size-4" />}
      </span>
    </button>
  );
}
