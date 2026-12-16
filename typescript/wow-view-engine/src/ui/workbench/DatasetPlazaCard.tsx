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

import {
  ArrowRightIcon,
  BookOpenIcon,
  SearchIcon,
  ShieldCheckIcon,
  StarIcon,
  XIcon,
} from 'lucide-react';
import type { ReactNode } from 'react';
import type { DataViewDefinition } from '../../model/index.js';
import type { DatasetResource } from '../../runtime/datasetResources.js';
import { Badge } from '../components/badge.js';
import { Button } from '../components/button.js';
import {
  Card,
  CardAction,
  CardContent,
  CardDescription,
  CardFooter,
  CardHeader,
  CardTitle,
} from '../components/card.js';
import {
  InputGroup,
  InputGroupAddon,
  InputGroupButton,
  InputGroupInput,
} from '../components/input-group.js';
import { Skeleton } from '../components/skeleton.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import { datasetDisplayTitle, datasetMaskedCount } from './DatasetSwitcher.js';

/** Topic pills, favorites toggle, and search input bar for `DatasetPlaza`. */
export function DatasetPlazaToolbar({
  topics,
  selectedTopic,
  onSelectTopic,
  favoritesOnly,
  onToggleFavoritesOnly,
  query,
  onQueryChange,
  labelForTag,
  messages,
}: {
  topics: readonly [string, number][];
  selectedTopic: string | null;
  onSelectTopic(topic: string | null): void;
  favoritesOnly: boolean;
  onToggleFavoritesOnly(): void;
  query: string;
  onQueryChange(value: string): void;
  labelForTag(tag: string): string;
  messages: MessageFormatters;
}) {
  return (
    <div className="fve:flex fve:flex-col fve:gap-3 fve:sm:flex-row fve:sm:items-center fve:sm:justify-between">
      <div
        role="group"
        aria-label={messages.label('label.dataset.plaza.all-topics')}
        className="fve:flex fve:flex-wrap fve:items-center fve:gap-1.5"
      >
        {topics.length > 0 && (
          <>
            <Button
              type="button"
              size="sm"
              variant={selectedTopic === null ? 'default' : 'outline'}
              aria-pressed={selectedTopic === null}
              onClick={() => onSelectTopic(null)}
            >
              {messages.label('label.dataset.plaza.all-topics')}
            </Button>
            {topics.map(([topic, count]) => (
              <Button
                key={topic}
                type="button"
                size="sm"
                variant={selectedTopic === topic ? 'default' : 'outline'}
                aria-pressed={selectedTopic === topic}
                onClick={() =>
                  onSelectTopic(selectedTopic === topic ? null : topic)
                }
              >
                {labelForTag(topic)} ({count})
              </Button>
            ))}
          </>
        )}
        <Button
          type="button"
          size="sm"
          variant={favoritesOnly ? 'default' : 'outline'}
          aria-pressed={favoritesOnly}
          onClick={onToggleFavoritesOnly}
        >
          <StarIcon
            data-icon="inline-start"
            fill={favoritesOnly ? 'currentColor' : 'none'}
            aria-hidden="true"
          />
          {messages.label('label.dataset.plaza.favorites')}
        </Button>
      </div>

      <InputGroup className="fve:w-full fve:sm:w-72">
        <InputGroupAddon align="inline-start">
          <SearchIcon aria-hidden="true" />
        </InputGroupAddon>
        <InputGroupInput
          type="search"
          value={query}
          onChange={event => onQueryChange(event.target.value)}
          placeholder={messages.label('label.dataset.search')}
          aria-label={messages.label('label.dataset.search')}
          data-slot="dataset-plaza-search"
        />
        {query.length > 0 && (
          <InputGroupAddon align="inline-end">
            <InputGroupButton
              size="icon-xs"
              aria-label={messages.label('label.filter.clear')}
              onClick={() => onQueryChange('')}
            >
              <XIcon aria-hidden="true" />
            </InputGroupButton>
          </InputGroupAddon>
        )}
      </InputGroup>
    </div>
  );
}

/** Skeleton card grid rendered while the initial dataset directory loads. */
export function DatasetPlazaSkeleton() {
  return (
    <div
      data-slot="dataset-plaza-loading"
      aria-busy="true"
      className="fve:grid fve:grid-cols-1 fve:gap-4 fve:md:grid-cols-2 fve:xl:grid-cols-3"
    >
      {[0, 1, 2].map(index => (
        <Card key={index}>
          <CardHeader>
            <Skeleton className="fve:h-5 fve:w-40" />
            <Skeleton className="fve:h-4 fve:w-full" />
          </CardHeader>
          <CardContent>
            <Skeleton className="fve:h-6 fve:w-3/4" />
          </CardContent>
          <CardFooter className="fve:justify-between">
            <Skeleton className="fve:h-7 fve:w-20" />
            <Skeleton className="fve:h-8 fve:w-24" />
          </CardFooter>
        </Card>
      ))}
    </div>
  );
}

/** One business-friendly dataset card in `DatasetPlaza`. */
export function DatasetPlazaCard({
  dataset,
  definition,
  starred,
  labelForTag,
  hiddenTagSet,
  messages,
  onToggleFavorite,
  onOpenGuide,
  onSelect,
  extraAction,
}: {
  dataset: DatasetResource;
  definition: DataViewDefinition | undefined;
  starred: boolean;
  labelForTag(tag: string): string;
  hiddenTagSet: ReadonlySet<string>;
  messages: MessageFormatters;
  onToggleFavorite(): void;
  onOpenGuide(): void;
  onSelect(): void;
  extraAction?: ReactNode;
}) {
  const title = datasetDisplayTitle(dataset, messages.say, definition);
  const description = dataset.entry.description?.trim();
  const tags = (dataset.entry.tags ?? []).filter(tag => !hiddenTagSet.has(tag));
  const metrics = definition?.metrics ?? [];
  const scoped = definition?.access?.scoped === true;
  const maskedCount = datasetMaskedCount(definition);

  return (
    <Card
      data-slot="dataset-plaza-card"
      data-dataset-id={dataset.id}
      className="fve:justify-between fve:transition-all fve:hover:shadow-sm fve:hover:ring-primary/40"
    >
      <CardHeader>
        <div className="fve:flex fve:min-w-0 fve:flex-col fve:gap-1.5">
          <CardTitle className="fve:truncate">{title}</CardTitle>
          {(tags.length > 0 || scoped || maskedCount > 0) && (
            <div className="fve:flex fve:flex-wrap fve:items-center fve:gap-1.5">
              {tags.map(tag => (
                <Badge key={tag} variant="secondary">
                  {labelForTag(tag)}
                </Badge>
              ))}
              {scoped && (
                <Badge variant="outline">
                  <ShieldCheckIcon
                    data-icon="inline-start"
                    aria-hidden="true"
                  />
                  {messages.label('label.dataset.plaza.scoped')}
                </Badge>
              )}
              {maskedCount > 0 && (
                <Badge variant="outline">
                  {messages.label('label.dataset.plaza.masked')}
                </Badge>
              )}
            </div>
          )}
        </div>
        <CardAction>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-pressed={starred}
            aria-label={messages.label(
              starred
                ? 'label.dataset.plaza.favorite-remove'
                : 'label.dataset.plaza.favorite-add',
              { title },
            )}
            className={starred ? 'fve:text-primary' : undefined}
            onClick={onToggleFavorite}
          >
            <StarIcon
              fill={starred ? 'currentColor' : 'none'}
              aria-hidden="true"
            />
          </Button>
        </CardAction>
        {description && (
          <CardDescription className="fve:line-clamp-2">
            {description}
          </CardDescription>
        )}
      </CardHeader>

      {metrics.length > 0 && (
        <CardContent className="fve:flex fve:flex-col fve:gap-1.5">
          <span className="fve:text-xs fve:text-muted-foreground">
            {messages.label('label.dataset.plaza.metrics')}
          </span>
          <div className="fve:flex fve:flex-wrap fve:gap-1.5">
            {metrics.slice(0, 4).map(metric => (
              <Badge
                key={metric.name}
                variant="outline"
                title={metric.description}
              >
                {messages.say(metric.title ?? metric.name)}
              </Badge>
            ))}
          </div>
        </CardContent>
      )}

      <CardFooter className="fve:justify-between fve:gap-2">
        <Button type="button" variant="ghost" size="sm" onClick={onOpenGuide}>
          <BookOpenIcon data-icon="inline-start" aria-hidden="true" />
          {messages.label('label.dataset.plaza.guide')}
        </Button>

        <div className="fve:flex fve:items-center fve:gap-1.5">
          {extraAction}
          <Button type="button" size="sm" onClick={onSelect}>
            {messages.label('label.dataset.plaza.explore')}
            <ArrowRightIcon data-icon="inline-end" aria-hidden="true" />
          </Button>
        </div>
      </CardFooter>
    </Card>
  );
}
