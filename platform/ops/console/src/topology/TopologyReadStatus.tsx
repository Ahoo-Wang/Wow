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
  Alert,
  AlertDescription,
  AlertTitle,
} from "@ahoo-wang/wow-console-kit/ui";
import type { TopologyRecord } from "./topologyGraph.ts";
import type { TopologyFreshness } from "./topologyService.ts";
import { placeholderWords, type TopologyWords } from "./topologyWords.ts";

function failureLabel(code: string, words: TopologyWords): string {
  // A code of a newer ops service has no words here: it is said as it is.
  const labels: Readonly<Record<string, string>> = words.failureLabels;
  return labels[code] ?? code;
}

export function TopologyStatusBanners({
  errors,
  cutAt,
  freshness,
  words,
}: {
  errors: readonly { title: string; detail: string }[];
  cutAt: number | null;
  freshness: TopologyFreshness;
  words: TopologyWords;
}) {
  return (
    <>
      {errors.map((entry, index) => (
        <div key={`${entry.title}:${index}`} className="shrink-0 px-4 pt-3">
          <Alert variant="destructive">
            <AlertTitle>{entry.title}</AlertTitle>
            <AlertDescription>{entry.detail}</AlertDescription>
          </Alert>
        </div>
      ))}

      {cutAt !== null ? (
        <div className="shrink-0 px-4 pt-3" data-testid="topology-cut">
          <Alert>
            <AlertDescription>
              {words.cutNotice.replace("{count}", String(cutAt))}
            </AlertDescription>
          </Alert>
        </div>
      ) : null}

      {freshness.snapshot !== undefined && freshness.snapshot !== "current" ? (
        <div
          className="shrink-0 px-4 pt-3"
          data-testid="topology-snapshot-freshness"
        >
          <Alert>
            <AlertDescription>
              {words.snapshotFreshness[freshness.snapshot]}
            </AlertDescription>
          </Alert>
        </div>
      ) : null}

      {freshness.failingReads.length > 0 ? (
        <div className="shrink-0 px-4 pt-3" data-testid="topology-failing-reads">
          <Alert variant="destructive">
            <AlertDescription>
              {words.failingReadsBanner.replace(
                "{contexts}",
                freshness.failingReads
                  .map((r) => `${r.context} (${failureLabel(r.failure!, words)})`)
                  .join(", "),
              )}
            </AlertDescription>
          </Alert>
        </div>
      ) : freshness.readsUnavailable ? (
        <div
          className="shrink-0 px-4 pt-3"
          data-testid="topology-reads-unavailable"
        >
          <Alert>
            <AlertDescription>{words.freshnessUnavailable}</AlertDescription>
          </Alert>
        </div>
      ) : null}
    </>
  );
}

function formatFreshness(
  ctxName: string,
  freshness: TopologyFreshness,
  words: TopologyWords,
): string {
  if (freshness.readsUnavailable) return words.freshnessUnavailable;
  const read = freshness.readByContext?.get(ctxName);
  if (!read) return words.freshnessNotListed;
  const formatted =
    read.lastReadAt !== null ? new Date(read.lastReadAt).toISOString() : null;
  if (read.failure) {
    const reason = failureLabel(read.failure, words);
    return formatted
      ? `${words.freshnessFailed} (${reason}) · ${formatted}`
      : `${words.freshnessFailed} (${reason})`;
  }
  return formatted ?? words.freshnessUnknown;
}

export function TopologyContextMeta({
  ctx,
  freshness,
  words,
}: {
  ctx: TopologyRecord;
  freshness: TopologyFreshness;
  words: TopologyWords;
}) {
  const showFreshness =
    !ctx.placeholder &&
    (freshness.readByContext !== null || freshness.readsUnavailable);
  const failed = Boolean(freshness.readByContext?.get(ctx.name)?.failure);
  return (
    <>
      {ctx.placeholder ? (
        <p className="text-muted-foreground">
          {placeholderWords(ctx.name, words)}
        </p>
      ) : null}
      {ctx.description ? (
        <p className="leading-relaxed text-muted-foreground">
          {ctx.description}
        </p>
      ) : null}
      {ctx.version ? (
        <div className="font-mono text-xs text-muted-foreground">
          {words.versionLabel}: {ctx.version}
        </div>
      ) : null}
      {showFreshness ? (
        <div
          data-testid="topology-freshness"
          className={`font-mono text-xs ${
            failed ? "text-destructive" : "text-muted-foreground"
          }`}
        >
          {words.lastReadLabel}: {formatFreshness(ctx.name, freshness, words)}
        </div>
      ) : null}
    </>
  );
}

export function TopologyL1CardHeader({
  ctx,
  compactCards,
  freshness,
  words,
  onDrill,
}: {
  ctx: TopologyRecord;
  compactCards: boolean;
  freshness: TopologyFreshness;
  words: TopologyWords;
  onDrill: (contextName: string) => void;
}) {
  const readState = !ctx.placeholder
    ? freshness.readByContext?.get(ctx.name)
    : undefined;
  const badge =
    ctx.placeholder ||
    (freshness.readByContext === null && !freshness.readsUnavailable)
      ? null
      : freshness.readsUnavailable
        ? { label: words.readUnknownShort, failed: false }
        : !readState
          ? { label: words.notListedShort, failed: false }
          : readState.failure
            ? { label: words.readFailedShort, failed: true }
            : readState.lastReadAt === null
              ? { label: words.readUnknownShort, failed: false }
              : null;

  return (
    <div
      className={`flex items-start justify-between gap-2 border-b border-border ${
        compactCards ? "px-2.5 py-2" : "px-3.5 py-2.5"
      }`}
    >
      <div className="min-w-0">
        <div className="flex items-center gap-1.5">
          <div title={ctx.name} className="truncate font-mono text-sm font-bold">
            {ctx.name}
          </div>
          {badge ? (
            <span
              data-testid={`topology-card-status-${ctx.name}`}
              className={`shrink-0 rounded px-1.5 py-0.5 text-[10px] font-medium ${
                badge.failed
                  ? "bg-destructive/15 text-destructive"
                  : "bg-muted text-muted-foreground"
              }`}
            >
              {badge.label}
            </span>
          ) : null}
        </div>
        <div
          title={ctx.placeholder ? placeholderWords(ctx.name, words) : ctx.service}
          className="mt-0.5 truncate text-xs text-muted-foreground"
        >
          {ctx.placeholder ? placeholderWords(ctx.name, words) : ctx.service}
        </div>
      </div>
      {!ctx.placeholder ? (
        <button
          type="button"
          onClick={(e) => {
            e.stopPropagation();
            onDrill(ctx.name);
          }}
          className="shrink-0 rounded-md bg-secondary px-2 py-1 text-xs font-medium text-secondary-foreground transition-colors hover:bg-primary hover:text-primary-foreground"
        >
          {words.expandInside}
        </button>
      ) : null}
    </div>
  );
}
