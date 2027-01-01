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
  QuickAnalysis,
  QuickTable,
} from "@ahoo-wang/wow-view-engine/ui/embed";
import { ArrowUpRightIcon, CheckIcon, CopyIcon } from "lucide-react";
import { useCallback, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router";
import { useInsights } from "@/app/insightsStore.ts";
import { MissingDatasets } from "@/app/MissingDatasets.tsx";
import { useI18n } from "@/i18nContext.ts";
import {
  generateEmbedSnippet,
  type EmbedMode,
} from "@/lib/embedSnippets.ts";

const EMBED_MODES: readonly {
  readonly id: EmbedMode;
  readonly key: "quickAnalysis" | "quickTable" | "viewHost" | "viewApp";
}[] = [
  { id: "quick-analysis", key: "quickAnalysis" },
  { id: "quick-table", key: "quickTable" },
  { id: "view-host", key: "viewHost" },
  { id: "view-app", key: "viewApp" },
];

const HEIGHT_PRESETS = [360, 480, 620] as const;

/** That the last read of the datasets failed, why, and a way to read them again; nothing when it did not. */
function DatasetsFailure() {
  const { messages } = useI18n();
  const { status, error, refresh } = useInsights().datasetsState;
  if (status !== "error") return null;
  const reason = error?.params?.reason;
  return (
    <div
      role="alert"
      className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-destructive/40 bg-card px-4 py-3 text-sm"
    >
      <div>
        <p className="font-medium text-destructive">
          {messages.embed.loadFailed}
        </p>
        {reason ? (
          <p className="mt-0.5 text-xs text-muted-foreground">
            {String(reason)}
          </p>
        ) : null}
      </div>
      <button
        type="button"
        onClick={refresh}
        className="inline-flex h-8 items-center rounded-md border border-border bg-background px-3 text-xs font-medium text-foreground transition-colors hover:bg-muted"
      >
        {messages.error.retry}
      </button>
    </div>
  );
}

export function EmbedCenterPage() {
  const { locale, messages, engineMessages } = useI18n();
  const { fetcher, datasetsState, datasetCards, rolePreset, colorMode } =
    useInsights();
  const [searchParams, setSearchParams] = useSearchParams();

  const requestedDataset = searchParams.get("dataset");
  const selectedCard = useMemo(
    () =>
      datasetCards.find((card) => card.id === requestedDataset) ??
      datasetCards[0] ??
      null,
    [datasetCards, requestedDataset],
  );

  const [mode, setMode] = useState<EmbedMode>("quick-analysis");
  const [height, setHeight] = useState<number>(480);
  const [interactive, setInteractive] = useState<boolean>(true);
  const [copied, setCopied] = useState<boolean>(false);

  const snippet = useMemo(() => {
    if (!selectedCard) return "";
    return generateEmbedSnippet({
      mode,
      datasetName: selectedCard.id,
      height,
      interactive,
      locale,
      rolePreset,
    });
  }, [selectedCard, mode, height, interactive, locale, rolePreset]);

  const handleSelectDataset = useCallback(
    (id: string) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.set("dataset", id);
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  const handleCopy = useCallback(async () => {
    if (!snippet) return;
    try {
      await navigator.clipboard.writeText(snippet);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      setCopied(false);
    }
  }, [snippet]);

  return (
    <div className="flex flex-1 flex-col gap-5">
      <div>
        <h1 className="text-2xl font-semibold tracking-tight">
          {messages.embed.heading}
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          {messages.embed.subtitle}
        </p>
      </div>

      <MissingDatasets />
      <DatasetsFailure />

      {!selectedCard ? (
        // A read that failed is said above, and says nothing of what there is.
        datasetsState.status === "error" ? null : (
          <div
            role={datasetsState.status === "loading" ? "status" : undefined}
            className="rounded-xl border border-dashed border-border bg-card p-10 text-center text-sm text-muted-foreground"
          >
            {datasetsState.status === "loading"
              ? messages.embed.loading
              : messages.embed.noDatasets}
          </div>
        )
      ) : (
        <div className="grid grid-cols-1 gap-5 lg:grid-cols-12">
          <section className="flex flex-col gap-4 rounded-xl border border-border bg-card p-4 shadow-xs lg:col-span-5">
            <div>
              <label
                htmlFor="embed-dataset-select"
                className="block text-xs font-semibold text-muted-foreground"
              >
                {messages.embed.datasetLabel}
              </label>
              <select
                id="embed-dataset-select"
                value={selectedCard.id}
                onChange={(event) => handleSelectDataset(event.target.value)}
                className="mt-1.5 h-9 w-full rounded-md border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              >
                {datasetCards.map((card) => (
                  <option key={card.id} value={card.id}>
                    {card.title}
                  </option>
                ))}
              </select>
            </div>

            <div>
              <div className="text-xs font-semibold text-muted-foreground">
                {messages.embed.modeLabel}
              </div>
              <div className="mt-1.5 grid grid-cols-1 gap-2 sm:grid-cols-2">
                {EMBED_MODES.map(({ id, key }) => {
                  const info = messages.embed.modes[key];
                  const active = mode === id;
                  return (
                    <button
                      key={id}
                      type="button"
                      onClick={() => setMode(id)}
                      aria-pressed={active}
                      className={[
                        "rounded-lg border p-2.5 text-left transition-colors",
                        active
                          ? "border-primary bg-accent text-accent-foreground"
                          : "border-border bg-background text-foreground hover:bg-muted",
                      ].join(" ")}
                    >
                      <div className="text-xs font-semibold">{info.label}</div>
                      <div className="mt-0.5 text-[11px] text-muted-foreground">
                        {info.desc}
                      </div>
                    </button>
                  );
                })}
              </div>
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div>
                <div className="text-xs font-semibold text-muted-foreground">
                  {messages.embed.heightLabel}
                </div>
                <div className="mt-1.5 flex items-center gap-1.5">
                  {HEIGHT_PRESETS.map((preset) => (
                    <button
                      key={preset}
                      type="button"
                      onClick={() => setHeight(preset)}
                      className={[
                        "h-8 flex-1 rounded-md border text-xs font-medium transition-colors",
                        height === preset
                          ? "border-primary bg-primary text-primary-foreground"
                          : "border-border bg-background text-foreground hover:bg-muted",
                      ].join(" ")}
                    >
                      {preset}px
                    </button>
                  ))}
                </div>
              </div>

              <div>
                <div className="text-xs font-semibold text-muted-foreground">
                  {messages.embed.interactionLabel}
                </div>
                <div className="mt-1.5 flex items-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => setInteractive(true)}
                    className={[
                      "h-8 flex-1 rounded-md border px-2 text-xs font-medium transition-colors",
                      interactive
                        ? "border-primary bg-primary text-primary-foreground"
                        : "border-border bg-background text-foreground hover:bg-muted",
                    ].join(" ")}
                  >
                    {messages.embed.interactionFull}
                  </button>
                  <button
                    type="button"
                    onClick={() => setInteractive(false)}
                    className={[
                      "h-8 rounded-md border px-2 text-xs font-medium transition-colors",
                      !interactive
                        ? "border-primary bg-primary text-primary-foreground"
                        : "border-border bg-background text-foreground hover:bg-muted",
                    ].join(" ")}
                  >
                    {messages.embed.interactionReadOnly}
                  </button>
                </div>
              </div>
            </div>

            <div className="flex flex-1 flex-col">
              <div className="flex items-center justify-between">
                <div className="text-xs font-semibold text-muted-foreground">
                  {messages.embed.codeTitle}
                </div>
                <button
                  type="button"
                  onClick={() => void handleCopy()}
                  className="inline-flex h-7 items-center gap-1 rounded-md border border-border bg-background px-2.5 text-xs font-medium text-foreground transition-colors hover:bg-muted"
                >
                  {copied ? (
                    <>
                      <CheckIcon className="h-3.5 w-3.5" aria-hidden="true" />
                      <span>{messages.embed.copied}</span>
                    </>
                  ) : (
                    <>
                      <CopyIcon className="h-3.5 w-3.5" aria-hidden="true" />
                      <span>{messages.embed.copyCode}</span>
                    </>
                  )}
                </button>
              </div>
              <pre className="mt-1.5 flex-1 overflow-x-auto rounded-lg border border-border bg-muted/60 p-3 font-mono text-xs leading-relaxed text-foreground">
                <code>{snippet}</code>
              </pre>
            </div>
          </section>

          <section className="flex flex-col rounded-xl border border-border bg-card p-4 shadow-xs lg:col-span-7">
            <div className="flex items-start justify-between gap-3 border-b border-border pb-3">
              <div>
                <h2 className="text-sm font-semibold">
                  {messages.embed.previewTitle}
                </h2>
                <p className="mt-0.5 text-xs text-muted-foreground">
                  {messages.embed.previewSubtitle}
                </p>
              </div>
              <Link
                to={`/explore?dataset=${encodeURIComponent(selectedCard.id)}`}
                className="inline-flex h-8 items-center gap-1 rounded-md border border-border bg-background px-2.5 text-xs font-medium text-foreground no-underline hover:bg-muted"
              >
                <span>{messages.embed.openInExplorer}</span>
                <ArrowUpRightIcon className="h-3.5 w-3.5" aria-hidden="true" />
              </Link>
            </div>

            <div
              className="mt-3 overflow-hidden rounded-lg border border-border bg-background"
              style={{ height }}
            >
              {mode === "quick-table" ? (
                <QuickTable
                  key={`${selectedCard.id}:table:${interactive ? "i" : "s"}`}
                  fetcher={fetcher}
                  dataset={selectedCard.id}
                  size="fill"
                  interaction={interactive ? "interactive" : "static"}
                  locale={locale}
                  messages={engineMessages}
                  colorMode={colorMode}
                />
              ) : (
                <QuickAnalysis
                  key={`${selectedCard.id}:analysis:${interactive ? "i" : "s"}`}
                  fetcher={fetcher}
                  dataset={selectedCard.id}
                  size="fill"
                  interaction={interactive ? "interactive" : "static"}
                  locale={locale}
                  messages={engineMessages}
                  colorMode={colorMode}
                />
              )}
            </div>
          </section>
        </div>
      )}
    </div>
  );
}
