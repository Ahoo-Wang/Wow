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
import { DatabaseIcon, RefreshCwIcon, SearchIcon } from 'lucide-react';
import { useCallback, useMemo, useState, type ReactNode } from 'react';
import { useEngine } from '../react/engineContext.js';
import type { DatasetsState } from '../react/useDatasets.js';
import type { DatasetResource } from '../runtime/datasetResources.js';
import type { ViewEngine } from '../runtime/index.js';
import { Alert, AlertDescription } from './components/alert.js';
import { Badge } from './components/badge.js';
import { Button } from './components/button.js';
import {
  Empty,
  EmptyContent,
  EmptyDescription,
  EmptyHeader,
  EmptyMedia,
  EmptyTitle,
} from './components/empty.js';
import { Spinner } from './components/spinner.js';
import { StartingWords, useViewMessages } from './kit/MessagesProvider.js';
import type { ViewMessages } from './kit/messages.js';
import type { ViewDensity, ViewPreset } from './kit/presets.js';
import { ViewSurface, type ColorMode } from './kit/ViewSurface.js';
import type { FveToken } from './theme/tokens.js';
import { DatasetFieldGuide } from './workbench/DatasetFieldGuide.js';
import {
  DatasetPlazaCard,
  DatasetPlazaSkeleton,
  DatasetPlazaToolbar,
} from './workbench/DatasetPlazaCard.js';
import {
  datasetDefinitionOf,
  datasetSearchText,
} from './workbench/DatasetSwitcher.js';

const DEFAULT_FAVORITES_KEY = 'fve.dataset.favorites';

/**
 * Props of {@link DatasetPlaza}: a business-friendly catalog of datasets ready to explore.
 * @experimental
 */
export interface DatasetPlazaProps {
  /** Datasets served, as `useDatasets` reads them. */
  datasets: DatasetsState;
  /** Optional engine used to read registered definitions (metrics, access, fields). Falls back to `ViewHost`'s engine. */
  engine?: ViewEngine;
  /** Called when the user selects a dataset card to explore. */
  onSelect(datasetId: string): void;
  /** Controlled favorite dataset ids. When omitted, favorites persist locally under `favoritesStorageKey`. */
  favorites?: readonly string[];
  /** Called when the user stars or unstars a dataset card. */
  onToggleFavorite?(datasetId: string): void;
  /** `localStorage` key used for uncontrolled favorites persistence (`'fve.dataset.favorites'` by default). */
  favoritesStorageKey?: string;
  /** Optional custom heading title overriding the localized Data Plaza heading. */
  title?: string;
  /** Optional custom subtitle overriding the localized Data Plaza subtitle. */
  subtitle?: string;
  /**
   * Optional human-readable display labels for dataset tags (topic pills and
   * card badges), keyed by raw tag name (for example `{ crm: '客户关系' }`).
   */
  tagLabels?: Readonly<Record<string, string>>;
  /**
   * Optional raw tag names hidden from Data Plaza topic pills and card badges
   * (for example a catch-all routing tag like `'insights'`).
   */
  hiddenTags?: readonly string[];
  /** Optional extra footer action rendered beside the primary explore button on each card. */
  renderCardAction?(dataset: DatasetResource): ReactNode;
  colorMode?: ColorMode;
  preset?: ViewPreset;
  density?: ViewDensity;
  tokens?: Partial<Record<FveToken, string>>;
  messages?: ViewMessages;
  locale?: string;
  className?: string;
}

function readStoredFavorites(key: string): string[] {
  if (typeof window === 'undefined') return [];
  try {
    const raw = window.localStorage.getItem(key);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    return Array.isArray(parsed)
      ? parsed.filter((item): item is string => typeof item === 'string')
      : [];
  } catch {
    return [];
  }
}

function writeStoredFavorites(key: string, values: readonly string[]): void {
  if (typeof window === 'undefined') return;
  try {
    window.localStorage.setItem(key, JSON.stringify(values));
  } catch {
    // Ignore restricted/quota storage environments gracefully.
  }
}

/**
 * First-class Data Plaza component: business-friendly dataset discovery grid
 * with topic filtering, keyword search, favorite starring, semantic metric
 * chips, access-scope notices, and a plain-language field guide drawer.
 * @experimental
 */
export function DatasetPlaza(input: DatasetPlazaProps) {
  const hostedEngine = useEngine(input.engine);
  return (
    <StartingWords engine={hostedEngine}>
      <DatasetPlazaSurface {...input} engine={hostedEngine} />
    </StartingWords>
  );
}

function DatasetPlazaSurface({
  datasets: served,
  engine,
  onSelect,
  favorites: controlledFavorites,
  onToggleFavorite,
  favoritesStorageKey = DEFAULT_FAVORITES_KEY,
  title,
  subtitle,
  tagLabels,
  hiddenTags,
  renderCardAction,
  colorMode,
  preset,
  density,
  tokens,
  messages: ownMessages,
  locale,
  className,
}: DatasetPlazaProps) {
  const { datasets, error, refresh } = served;
  const loading = served.status === 'loading';
  const messages = useViewMessages(ownMessages, locale);

  const [query, setQuery] = useState('');
  const [selectedTopic, setSelectedTopic] = useState<string | null>(null);
  const [favoritesOnly, setFavoritesOnly] = useState(false);
  const [guideId, setGuideId] = useState<string | null>(null);
  const [storedFavorites, setStoredFavorites] = useState<string[]>(() =>
    controlledFavorites === undefined
      ? readStoredFavorites(favoritesStorageKey)
      : [],
  );

  const favoriteSet = useMemo(
    () => new Set(controlledFavorites ?? storedFavorites),
    [controlledFavorites, storedFavorites],
  );

  const toggleFavorite = useCallback(
    (datasetId: string) => {
      if (onToggleFavorite) {
        onToggleFavorite(datasetId);
        return;
      }
      setStoredFavorites(current => {
        const next = current.includes(datasetId)
          ? current.filter(id => id !== datasetId)
          : [...current, datasetId];
        writeStoredFavorites(favoritesStorageKey, next);
        return next;
      });
    },
    [favoritesStorageKey, onToggleFavorite],
  );

  const hiddenTagSet = useMemo(() => new Set(hiddenTags ?? []), [hiddenTags]);
  const labelForTag = useCallback(
    (tag: string) => tagLabels?.[tag]?.trim() || tag,
    [tagLabels],
  );

  const topics = useMemo(() => {
    const counts = new Map<string, number>();
    for (const dataset of datasets) {
      for (const tag of dataset.entry.tags ?? []) {
        if (hiddenTagSet.has(tag)) continue;
        counts.set(tag, (counts.get(tag) ?? 0) + 1);
      }
    }
    return [...counts.entries()];
  }, [datasets, hiddenTagSet]);

  const filtered = useMemo(() => {
    const normalized = query.trim().toLowerCase();
    return datasets.filter(dataset => {
      if (favoritesOnly && !favoriteSet.has(dataset.id)) return false;
      if (selectedTopic && !(dataset.entry.tags ?? []).includes(selectedTopic))
        return false;
      if (!normalized) return true;
      return datasetSearchText(
        dataset,
        messages.say,
        datasetDefinitionOf(engine, dataset.id),
        tagLabels,
        hiddenTagSet,
      ).includes(normalized);
    });
  }, [
    datasets,
    engine,
    favoriteSet,
    favoritesOnly,
    hiddenTagSet,
    messages.say,
    query,
    selectedTopic,
    tagLabels,
  ]);

  const guideDataset = guideId
    ? (datasets.find(item => item.id === guideId) ?? null)
    : null;
  const hasFilters =
    query.trim().length > 0 || selectedTopic !== null || favoritesOnly;
  const resetFilters = () => {
    setQuery('');
    setSelectedTopic(null);
    setFavoritesOnly(false);
  };

  return (
    <ViewSurface
      engine={engine}
      colorMode={colorMode}
      preset={preset}
      density={density}
      tokens={tokens}
      messages={ownMessages}
      locale={locale}
      className={cn(
        'fve:relative fve:flex fve:min-h-0 fve:flex-1 fve:flex-col fve:gap-5 fve:overflow-y-auto fve:p-4 fve:sm:p-6',
        className,
      )}
    >
      <div
        data-slot="dataset-plaza"
        className="fve:flex fve:min-h-0 fve:flex-1 fve:flex-col fve:gap-5"
      >
        <DatasetPlazaHeader
          title={title}
          subtitle={subtitle}
          count={datasets.length}
          loading={loading}
          onRefresh={refresh}
          messages={messages}
        />

        {error && (
          <Alert variant="destructive" data-slot="dataset-failed">
            <AlertDescription>{messages.issue(error)}</AlertDescription>
          </Alert>
        )}

        {datasets.length > 0 && (
          <DatasetPlazaToolbar
            topics={topics}
            selectedTopic={selectedTopic}
            onSelectTopic={setSelectedTopic}
            favoritesOnly={favoritesOnly}
            onToggleFavoritesOnly={() => setFavoritesOnly(prev => !prev)}
            query={query}
            onQueryChange={setQuery}
            labelForTag={labelForTag}
            messages={messages}
          />
        )}

        <DatasetPlazaBody
          loading={loading}
          error={error}
          datasets={datasets}
          filtered={filtered}
          hasFilters={hasFilters}
          favoriteSet={favoriteSet}
          labelForTag={labelForTag}
          hiddenTagSet={hiddenTagSet}
          engine={engine}
          messages={messages}
          onResetFilters={resetFilters}
          onToggleFavorite={toggleFavorite}
          onOpenGuide={setGuideId}
          onSelect={onSelect}
          renderCardAction={renderCardAction}
        />

        <DatasetFieldGuide
          dataset={guideDataset}
          definition={
            guideDataset
              ? datasetDefinitionOf(engine, guideDataset.id)
              : undefined
          }
          onOpenChange={nextOpen => {
            if (!nextOpen) setGuideId(null);
          }}
          onExplore={onSelect}
        />
      </div>
    </ViewSurface>
  );
}

function DatasetPlazaHeader({
  title,
  subtitle,
  count,
  loading,
  onRefresh,
  messages,
}: {
  title?: string;
  subtitle?: string;
  count: number;
  loading: boolean;
  onRefresh(): void;
  messages: ReturnType<typeof useViewMessages>;
}) {
  return (
    <div className="fve:flex fve:flex-wrap fve:items-end fve:justify-between fve:gap-3">
      <div className="fve:flex fve:min-w-0 fve:flex-col fve:gap-1">
        <div className="fve:flex fve:flex-wrap fve:items-center fve:gap-2">
          <h2 className="fve:text-lg fve:font-semibold fve:tracking-tight">
            {title ?? messages.label('label.dataset.plaza.title')}
          </h2>
          {count > 0 && (
            <Badge variant="secondary">
              {messages.label('label.dataset.plaza.total', { count })}
            </Badge>
          )}
        </div>
        <p className="fve:text-sm fve:text-muted-foreground">
          {subtitle ?? messages.label('label.dataset.plaza.subtitle')}
        </p>
      </div>

      <Button
        type="button"
        variant="outline"
        size="sm"
        disabled={loading}
        onClick={onRefresh}
        aria-label={messages.label('label.dataset.refresh')}
      >
        {loading ? (
          <Spinner
            data-icon="inline-start"
            aria-label={messages.label('label.dataset.loading')}
          />
        ) : (
          <RefreshCwIcon data-icon="inline-start" aria-hidden="true" />
        )}
        {messages.label('label.dataset.refresh')}
      </Button>
    </div>
  );
}

function DatasetPlazaBody({
  loading,
  error,
  datasets,
  filtered,
  hasFilters,
  favoriteSet,
  labelForTag,
  hiddenTagSet,
  engine,
  messages,
  onResetFilters,
  onToggleFavorite,
  onOpenGuide,
  onSelect,
  renderCardAction,
}: {
  loading: boolean;
  error: DatasetsState['error'];
  datasets: readonly DatasetResource[];
  filtered: readonly DatasetResource[];
  hasFilters: boolean;
  favoriteSet: ReadonlySet<string>;
  labelForTag(tag: string): string;
  hiddenTagSet: ReadonlySet<string>;
  engine?: ViewEngine;
  messages: ReturnType<typeof useViewMessages>;
  onResetFilters(): void;
  onToggleFavorite(datasetId: string): void;
  onOpenGuide(datasetId: string): void;
  onSelect(datasetId: string): void;
  renderCardAction?(dataset: DatasetResource): ReactNode;
}) {
  if (loading && datasets.length === 0) return <DatasetPlazaSkeleton />;
  if (datasets.length === 0) {
    if (error) return null;
    return (
      <Empty data-slot="dataset-empty">
        <EmptyHeader>
          <EmptyMedia variant="icon">
            <DatabaseIcon aria-hidden="true" />
          </EmptyMedia>
          <EmptyTitle>{messages.label('label.dataset.none')}</EmptyTitle>
          <EmptyDescription>
            {messages.label('label.dataset.none-hint')}
          </EmptyDescription>
        </EmptyHeader>
      </Empty>
    );
  }
  if (filtered.length === 0) {
    return (
      <Empty data-slot="dataset-plaza-no-match">
        <EmptyHeader>
          <EmptyMedia variant="icon">
            <SearchIcon aria-hidden="true" />
          </EmptyMedia>
          <EmptyTitle>{messages.label('label.dataset.no-match')}</EmptyTitle>
          <EmptyDescription>
            {messages.label('label.dataset.no-match-hint')}
          </EmptyDescription>
        </EmptyHeader>
        {hasFilters && (
          <EmptyContent>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onResetFilters}
            >
              {messages.label('label.dataset.reset-filters')}
            </Button>
          </EmptyContent>
        )}
      </Empty>
    );
  }
  return (
    <div className="fve:flex fve:flex-col fve:gap-3">
      {hasFilters && (
        <div className="fve:text-xs fve:text-muted-foreground">
          {messages.label('label.dataset.plaza.count', {
            shown: filtered.length,
            total: datasets.length,
          })}
        </div>
      )}
      <div
        data-slot="dataset-plaza-grid"
        className="fve:grid fve:grid-cols-1 fve:gap-4 fve:md:grid-cols-2 fve:xl:grid-cols-3"
      >
        {filtered.map(dataset => (
          <DatasetPlazaCard
            key={dataset.id}
            dataset={dataset}
            definition={datasetDefinitionOf(engine, dataset.id)}
            starred={favoriteSet.has(dataset.id)}
            labelForTag={labelForTag}
            hiddenTagSet={hiddenTagSet}
            messages={messages}
            onToggleFavorite={() => onToggleFavorite(dataset.id)}
            onOpenGuide={() => onOpenGuide(dataset.id)}
            onSelect={() => onSelect(dataset.id)}
            extraAction={renderCardAction?.(dataset)}
          />
        ))}
      </div>
    </div>
  );
}
