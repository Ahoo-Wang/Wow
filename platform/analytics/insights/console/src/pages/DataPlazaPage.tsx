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
  Code2Icon,
  RefreshCwIcon,
  SearchIcon,
  ShieldCheckIcon,
  StarIcon,
  XIcon,
} from "lucide-react";
import { useMemo, useState } from "react";
import { Link } from "react-router";
import { useInsights, type DatasetCardMeta } from "@/app/insightsStore.ts";
import { useI18n } from "@/i18nContext.ts";
import { useFavoriteDatasets } from "@/lib/favorites.ts";

function maskedFieldSet(card: DatasetCardMeta): ReadonlySet<string> {
  const access = card.definition?.access;
  if (!access) return new Set();
  const masked = new Set<string>(access.maskedColumns ?? []);
  for (const joinMask of access.joinMasks ?? []) {
    for (const column of joinMask.columns) {
      masked.add(column);
    }
  }
  return masked;
}

export function DataPlazaPage() {
  const { messages } = useI18n();
  const { datasetCards, datasetsState, refresh } = useInsights();
  const { favorites, toggleFavorite } = useFavoriteDatasets();

  const [query, setQuery] = useState("");
  const [selectedTopic, setSelectedTopic] = useState<string | null>(null);
  const [favoritesOnly, setFavoritesOnly] = useState(false);
  const [guideCard, setGuideCard] = useState<DatasetCardMeta | null>(null);

  const topics = useMemo(() => {
    const counts = new Map<string, number>();
    for (const card of datasetCards) {
      for (const tag of card.tags) {
        counts.set(tag, (counts.get(tag) ?? 0) + 1);
      }
    }
    return [...counts.entries()].sort((a, b) => a[0].localeCompare(b[0]));
  }, [datasetCards]);

  const filteredCards = useMemo(() => {
    const normalized = query.trim().toLowerCase();
    return datasetCards.filter((card) => {
      if (favoritesOnly && !favorites.has(card.id)) return false;
      if (selectedTopic && !card.tags.includes(selectedTopic)) return false;
      if (!normalized) return true;
      const haystack = [
        card.title,
        card.description ?? "",
        card.id,
        ...card.tags,
      ]
        .join(" ")
        .toLowerCase();
      return haystack.includes(normalized);
    });
  }, [datasetCards, favorites, favoritesOnly, query, selectedTopic]);

  const loading = datasetsState.status === "loading" && datasetCards.length === 0;

  return (
    <div className="flex flex-1 flex-col gap-5">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <h1 className="text-2xl font-semibold tracking-tight">
            {messages.plaza.heading}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            {messages.plaza.subtitle}
          </p>
        </div>

        <button
          type="button"
          onClick={refresh}
          className="inline-flex h-9 items-center gap-1.5 self-start rounded-md border border-border bg-card px-3 text-sm font-medium text-foreground transition-colors hover:bg-muted sm:self-auto"
        >
          <RefreshCwIcon
            className={[
              "h-4 w-4",
              datasetsState.status === "loading" ? "animate-spin" : "",
            ].join(" ")}
            aria-hidden="true"
          />
          <span>{messages.plaza.refresh}</span>
        </button>
      </div>

      <div className="flex flex-col gap-3 rounded-xl border border-border bg-card p-4 shadow-xs">
        <div className="flex flex-col gap-2.5 sm:flex-row sm:items-center">
          <div className="relative flex-1">
            <SearchIcon
              className="pointer-events-none absolute top-1/2 left-3 h-4 w-4 -translate-y-1/2 text-muted-foreground"
              aria-hidden="true"
            />
            <input
              type="search"
              value={query}
              onChange={(event) => setQuery(event.target.value)}
              placeholder={messages.plaza.searchPlaceholder}
              aria-label={messages.plaza.searchPlaceholder}
              className="h-9 w-full rounded-md border border-input bg-background pr-3 pl-9 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
            />
          </div>

          <button
            type="button"
            aria-pressed={favoritesOnly}
            onClick={() => setFavoritesOnly((prev) => !prev)}
            className={[
              "inline-flex h-9 items-center gap-1.5 rounded-md border px-3 text-sm font-medium transition-colors",
              favoritesOnly
                ? "border-primary bg-primary text-primary-foreground"
                : "border-border bg-background text-foreground hover:bg-muted",
            ].join(" ")}
          >
            <StarIcon
              className="h-4 w-4"
              fill={favoritesOnly ? "currentColor" : "none"}
              aria-hidden="true"
            />
            <span>{messages.plaza.favoritesOnly}</span>
          </button>
        </div>

        {topics.length > 0 && (
          <div
            role="group"
            aria-label={messages.plaza.allTopics}
            className="flex flex-wrap items-center gap-1.5"
          >
            <button
              type="button"
              onClick={() => setSelectedTopic(null)}
              className={[
                "rounded-full px-3 py-1 text-xs font-medium transition-colors",
                selectedTopic === null
                  ? "bg-primary text-primary-foreground"
                  : "bg-secondary text-secondary-foreground hover:bg-muted",
              ].join(" ")}
            >
              {messages.plaza.allTopics} ({datasetCards.length})
            </button>
            {topics.map(([topic, count]) => (
              <button
                key={topic}
                type="button"
                onClick={() =>
                  setSelectedTopic((current) =>
                    current === topic ? null : topic,
                  )
                }
                className={[
                  "rounded-full px-3 py-1 text-xs font-medium transition-colors",
                  selectedTopic === topic
                    ? "bg-primary text-primary-foreground"
                    : "bg-secondary text-secondary-foreground hover:bg-muted",
                ].join(" ")}
              >
                {topic} ({count})
              </button>
            ))}
          </div>
        )}
      </div>

      {datasetsState.status === "error" && (
        <div
          role="alert"
          className="flex flex-col gap-2 rounded-xl border border-destructive/40 bg-destructive/5 p-4 sm:flex-row sm:items-center sm:justify-between"
        >
          <div>
            <div className="text-sm font-medium text-destructive">
              {messages.plaza.errorTitle}
            </div>
            {typeof datasetsState.error?.params?.detail === "string" && (
              <p className="mt-0.5 text-xs text-muted-foreground">
                {datasetsState.error.params.detail}
              </p>
            )}
          </div>
          <button
            type="button"
            onClick={refresh}
            className="inline-flex h-8 items-center rounded-md border border-border bg-card px-3 text-xs font-medium text-foreground hover:bg-muted"
          >
            {messages.plaza.retry}
          </button>
        </div>
      )}

      {loading ? (
        <div className="rounded-xl border border-border bg-card p-10 text-center text-sm text-muted-foreground">
          {messages.plaza.loading}
        </div>
      ) : datasetCards.length === 0 ? (
        <div className="rounded-xl border border-dashed border-border bg-card p-10 text-center">
          <div className="text-base font-medium">{messages.plaza.emptyTitle}</div>
          <p className="mx-auto mt-1.5 max-w-md text-sm text-muted-foreground">
            {messages.plaza.emptyBody}
          </p>
        </div>
      ) : filteredCards.length === 0 ? (
        <div className="rounded-xl border border-dashed border-border bg-card p-10 text-center">
          <div className="text-base font-medium">
            {messages.plaza.noMatchTitle}
          </div>
          <p className="mx-auto mt-1.5 max-w-md text-sm text-muted-foreground">
            {messages.plaza.noMatchBody}
          </p>
        </div>
      ) : (
        <>
          <div className="text-xs text-muted-foreground">
            {messages.plaza.countSummary(
              filteredCards.length,
              datasetCards.length,
            )}
          </div>
          <div className="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3">
            {filteredCards.map((card) => {
              const isFavorite = favorites.has(card.id);
              const metrics = card.definition?.metrics ?? [];
              const access = card.definition?.access;
              const hasMasked = maskedFieldSet(card).size > 0;
              return (
                <article
                  key={card.id}
                  data-dataset-id={card.id}
                  className="flex flex-col justify-between rounded-xl border border-border bg-card p-4 shadow-xs transition-shadow hover:shadow-sm"
                >
                  <div>
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0">
                        <h2 className="truncate text-base font-semibold">
                          {card.title}
                        </h2>
                        <div className="mt-1 flex flex-wrap gap-1">
                          {card.tags.map((tag) => (
                            <span
                              key={tag}
                              className="rounded-md bg-secondary px-2 py-0.5 text-[11px] font-medium text-secondary-foreground"
                            >
                              {tag}
                            </span>
                          ))}
                        </div>
                      </div>
                      <button
                        type="button"
                        onClick={() => toggleFavorite(card.id)}
                        aria-label={
                          isFavorite
                            ? messages.plaza.favoriteRemove
                            : messages.plaza.favoriteAdd
                        }
                        aria-pressed={isFavorite}
                        className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-muted hover:text-foreground"
                      >
                        <StarIcon
                          className="h-4 w-4"
                          fill={isFavorite ? "currentColor" : "none"}
                          aria-hidden="true"
                        />
                      </button>
                    </div>

                    {card.description && (
                      <p className="mt-2.5 line-clamp-2 text-sm text-muted-foreground">
                        {card.description}
                      </p>
                    )}

                    {(access?.scoped || hasMasked) && (
                      <div className="mt-3 flex flex-wrap items-center gap-1.5">
                        {access?.scoped && (
                          <span className="inline-flex items-center gap-1 rounded-full bg-accent px-2 py-0.5 text-[11px] font-medium text-accent-foreground">
                            <ShieldCheckIcon
                              className="h-3 w-3"
                              aria-hidden="true"
                            />
                            {messages.plaza.scopedBadge}
                          </span>
                        )}
                        {hasMasked && (
                          <span className="inline-flex items-center gap-1 rounded-full bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
                            {messages.plaza.maskedBadge}
                          </span>
                        )}
                      </div>
                    )}

                    {metrics.length > 0 && (
                      <div className="mt-3 border-t border-border pt-2.5">
                        <div className="text-[11px] font-medium text-muted-foreground">
                          {messages.plaza.metricsLabel}
                        </div>
                        <div className="mt-1.5 flex flex-wrap gap-1.5">
                          {metrics.slice(0, 4).map((metric) => (
                            <span
                              key={metric.name}
                              title={metric.description}
                              className="rounded-md border border-border bg-background px-2 py-0.5 text-xs text-foreground"
                            >
                              {metric.title ?? metric.name}
                            </span>
                          ))}
                        </div>
                      </div>
                    )}
                  </div>

                  <div className="mt-4 flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
                    <button
                      type="button"
                      onClick={() => setGuideCard(card)}
                      className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-xs font-medium text-muted-foreground transition-colors hover:bg-muted hover:text-foreground"
                    >
                      <BookOpenIcon className="h-3.5 w-3.5" aria-hidden="true" />
                      <span>{messages.plaza.guideAction}</span>
                    </button>

                    <div className="flex items-center gap-1.5">
                      <Link
                        to={`/embed?dataset=${encodeURIComponent(card.id)}`}
                        className="inline-flex h-8 items-center gap-1 rounded-md border border-border bg-background px-2.5 text-xs font-medium text-foreground no-underline transition-colors hover:bg-muted"
                      >
                        <Code2Icon className="h-3.5 w-3.5" aria-hidden="true" />
                        <span>{messages.plaza.embedAction}</span>
                      </Link>
                      <Link
                        to={`/explore?dataset=${encodeURIComponent(card.id)}`}
                        className="inline-flex h-8 items-center gap-1 rounded-md bg-primary px-3 text-xs font-medium text-primary-foreground no-underline transition-opacity hover:opacity-90"
                      >
                        <span>{messages.plaza.exploreAction}</span>
                        <ArrowRightIcon
                          className="h-3.5 w-3.5"
                          aria-hidden="true"
                        />
                      </Link>
                    </div>
                  </div>
                </article>
              );
            })}
          </div>
        </>
      )}

      {guideCard && (
        <div
          role="dialog"
          aria-modal="true"
          aria-labelledby="field-guide-title"
          className="fixed inset-0 z-50 flex justify-end bg-black/40"
          onClick={() => setGuideCard(null)}
        >
          <div
            className="flex h-full w-full max-w-md flex-col bg-card shadow-xl"
            onClick={(event) => event.stopPropagation()}
          >
            <div className="flex items-center justify-between border-b border-border px-5 py-4">
              <div>
                <div className="text-xs font-medium text-muted-foreground">
                  {messages.plaza.guideTitle}
                </div>
                <h2
                  id="field-guide-title"
                  className="text-base font-semibold text-foreground"
                >
                  {guideCard.title}
                </h2>
              </div>
              <button
                type="button"
                onClick={() => setGuideCard(null)}
                aria-label={messages.plaza.guideClose}
                className="inline-flex h-8 w-8 items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground"
              >
                <XIcon className="h-4 w-4" aria-hidden="true" />
              </button>
            </div>

            <div className="flex-1 space-y-5 overflow-y-auto px-5 py-4">
              {guideCard.description && (
                <section>
                  <h3 className="text-xs font-semibold text-muted-foreground">
                    {messages.plaza.guideSummaryLabel}
                  </h3>
                  <p className="mt-1 text-sm text-foreground">
                    {guideCard.description}
                  </p>
                </section>
              )}

              {(guideCard.definition?.metrics?.length ?? 0) > 0 && (
                <section>
                  <h3 className="text-xs font-semibold text-muted-foreground">
                    {messages.plaza.metricsLabel}
                  </h3>
                  <ul className="mt-2 space-y-2">
                    {guideCard.definition?.metrics?.map((metric) => (
                      <li
                        key={metric.name}
                        className="rounded-lg border border-border bg-background p-2.5"
                      >
                        <div className="text-sm font-medium">
                          {metric.title ?? metric.name}
                        </div>
                        {metric.description && (
                          <div className="mt-0.5 text-xs text-muted-foreground">
                            {metric.description}
                          </div>
                        )}
                      </li>
                    ))}
                  </ul>
                </section>
              )}

              <section>
                <h3 className="text-xs font-semibold text-muted-foreground">
                  {messages.plaza.guideColumnsLabel}
                </h3>
                {guideCard.definition?.fields.length ? (
                  <ul className="mt-2 divide-y divide-border rounded-lg border border-border bg-background">
                    {guideCard.definition.fields.map((field) => {
                      const isMasked = maskedFieldSet(guideCard).has(field.name);
                      return (
                        <li
                          key={field.name}
                          className="flex items-center justify-between gap-2 px-3 py-2 text-sm"
                        >
                          <div className="min-w-0">
                            <div className="truncate font-medium">
                              {field.label || field.name}
                            </div>
                            {isMasked && (
                              <div className="text-xs text-muted-foreground">
                                {messages.plaza.guideSensitiveNote}
                              </div>
                            )}
                          </div>
                          <span className="shrink-0 rounded bg-secondary px-1.5 py-0.5 text-[11px] text-secondary-foreground">
                            {field.kind}
                          </span>
                        </li>
                      );
                    })}
                  </ul>
                ) : (
                  <p className="mt-1.5 text-xs text-muted-foreground">
                    {messages.plaza.guideEmptyFields}
                  </p>
                )}
              </section>
            </div>

            <div className="flex items-center justify-end gap-2 border-t border-border px-5 py-3">
              <button
                type="button"
                onClick={() => setGuideCard(null)}
                className="h-8 rounded-md border border-border bg-background px-3 text-xs font-medium text-foreground hover:bg-muted"
              >
                {messages.plaza.guideClose}
              </button>
              <Link
                to={`/explore?dataset=${encodeURIComponent(guideCard.id)}`}
                onClick={() => setGuideCard(null)}
                className="inline-flex h-8 items-center gap-1 rounded-md bg-primary px-3 text-xs font-medium text-primary-foreground no-underline hover:opacity-90"
              >
                <span>{messages.plaza.exploreAction}</span>
                <ArrowRightIcon className="h-3.5 w-3.5" aria-hidden="true" />
              </Link>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
