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

import { memo, useState } from "react";
import { Link } from "react-router";
import { Button } from "@ahoo-wang/wow-console-kit/ui";
import { PARKED_PATH } from "@/views/bindings.ts";
import {
  groupProcessors,
  type CrossContextLink,
  type TopologyRecord,
} from "./topologyGraph.ts";
import type { TopologyContextRead } from "./topologyService.ts";
import type { TopologyWords } from "./topologyWords.ts";
import type { TopologySelection } from "./types.ts";

interface Props {
  level: "L1" | "L2";
  activeContext: string | null;
  records: readonly TopologyRecord[];
  crossLinks: readonly CrossContextLink[];
  /** Latest per-context Manifest read freshness (omitted for local imported preview). */
  readByContext?: ReadonlyMap<string, TopologyContextRead> | null;
  /** True when the freshness endpoint could not be read. */
  readsUnavailable?: boolean;
  /** Set when the estate was read cut: what the counts are the first of (#9105). */
  ofFirst?: string | null;
  selection: TopologySelection | null;
  canRemove: boolean;
  removing: boolean;
  words: TopologyWords;
  onDrill: (contextName: string) => void;
  onRemoveContext: (contextName: string, reason?: string) => Promise<void> | void;
  onCloseMobile?: () => void;
}

const INSPECTOR_CROSS_PREVIEW = 30;

export const TopologyInspector = memo(function TopologyInspector({
  level,
  activeContext,
  records,
  crossLinks,
  readByContext = null,
  readsUnavailable = false,
  ofFirst = null,
  selection,
  canRemove,
  removing,
  words,
  onDrill,
  onRemoveContext,
  onCloseMobile,
}: Props) {
  const [confirmingRemoveFor, setConfirmingRemoveFor] = useState<string | null>(
    null,
  );
  const [removeReason, setRemoveReason] = useState("");
  const [showAllCrossLinks, setShowAllCrossLinks] = useState(false);
  const realRecords = records.filter((r) => !r.placeholder);
  const activeRecord = activeContext
    ? records.find((r) => r.name === activeContext) ?? null
    : null;

  let kicker = words.overviewKicker;
  let title = words.overviewTitle;
  let content: React.ReactNode = null;

  const renderContextSummary = (ctx: TopologyRecord) => {
    const procs = groupProcessors(ctx);
    const inbound = crossLinks.filter((l) => l.toContext === ctx.name);
    const outbound = crossLinks.filter((l) => l.fromContext === ctx.name);

    kicker = `${words.boundedContextKicker} · ${ctx.service}`;
    title = ctx.name;
    content = (
      <>
        {ctx.description ? (
          <p className="leading-relaxed text-muted-foreground">{ctx.description}</p>
        ) : null}
        {ctx.version ? (
          <div className="font-mono text-xs text-muted-foreground">
            {words.versionLabel}: {ctx.version}
          </div>
        ) : null}
        {!ctx.placeholder && (readByContext !== null || readsUnavailable) ? (
          <div
            data-testid="topology-freshness"
            className={`font-mono text-xs ${
              readByContext?.get(ctx.name)?.failure
                ? "text-destructive"
                : "text-muted-foreground"
            }`}
          >
            {words.lastReadLabel}:{" "}
            {(() => {
              if (readsUnavailable) return words.freshnessUnavailable;
              const read = readByContext?.get(ctx.name);
              if (!read) return words.freshnessNotListed;
              const formatted =
                read.lastReadAt !== null
                  ? new Date(read.lastReadAt).toISOString()
                  : null;
              if (read.failure) {
                return formatted
                  ? `${words.freshnessFailed} (${read.failure}) · ${formatted}`
                  : `${words.freshnessFailed} (${read.failure})`;
              }
              return formatted ?? words.freshnessUnknown;
            })()}
          </div>
        ) : null}
        {level === "L1" && !ctx.placeholder ? (
          <Button
            type="button"
            size="sm"
            className="w-full"
            onClick={() => onDrill(ctx.name)}
          >
            {words.expandInside}
          </Button>
        ) : null}

        <div className="space-y-1.5">
          <div className="font-semibold">{words.inventoryHeading}</div>
          <div className="space-y-2 rounded-lg border border-border bg-background p-2.5">
            <div>
              <span className="text-muted-foreground">{words.aggregates}: </span>
              <span className="font-mono">
                {ctx.aggregates.map((a) => a.name).join(", ") || "—"}
              </span>
            </div>
            <div>
              <span className="text-muted-foreground">{words.processors}: </span>
              <span className="font-mono">
                {procs.length
                  ? procs.map((p) => `${p.name} [${p.kind}]`).join(", ")
                  : "—"}
              </span>
            </div>
            <div>
              <span className="text-muted-foreground">{words.published}: </span>
              <span className="font-mono text-[var(--chart-4)]">
                {ctx.published.map((p) => p.topic).join(", ") || "—"}
              </span>
            </div>
          </div>
        </div>

        <div className="space-y-1.5">
          <div className="font-semibold">
            {words.crossHeading} ({inbound.length} {words.inboundShort} /{" "}
            {outbound.length} {words.outboundShort})
          </div>
          <div className="space-y-1.5">
            {inbound.map((l) => (
              <div
                key={l.id}
                className="break-words rounded border border-border bg-background px-2.5 py-1.5 font-mono"
              >
                <div>
                  ← <span className="font-semibold">{l.fromContext}</span>:{" "}
                  {l.items.join(", ")}{" "}
                  <span className="text-muted-foreground">({l.protocol})</span>
                </div>
                <div className="mt-0.5 text-muted-foreground">{l.toDetail}</div>
              </div>
            ))}
            {outbound.map((l) => (
              <div
                key={l.id}
                className="break-words rounded border border-border bg-background px-2.5 py-1.5 font-mono"
              >
                <div>
                  → <span className="font-semibold">{l.toContext}</span>:{" "}
                  {l.items.join(", ")}{" "}
                  <span className="text-muted-foreground">({l.protocol})</span>
                </div>
                <div className="mt-0.5 text-muted-foreground">{l.fromDetail}</div>
              </div>
            ))}
            {inbound.length === 0 && outbound.length === 0 ? (
              <div className="italic text-muted-foreground">—</div>
            ) : null}
          </div>
        </div>

        <div className="flex flex-col gap-2 pt-2">
          <Button
            variant="outline"
            size="sm"
            className="w-full"
            nativeButton={false}
            render={<Link to={PARKED_PATH} />}
          >
            {words.viewParked}
          </Button>
          {canRemove && !ctx.placeholder && !ctx.localImport ? (
            confirmingRemoveFor === ctx.name ? (
              <div className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/5 p-2.5">
                <div className="font-semibold text-destructive">
                  {words.removeConfirmTitle}
                </div>
                <p className="leading-relaxed text-muted-foreground">
                  {words.removeConfirmBody}
                </p>
                <label className="block space-y-1">
                  <span className="text-muted-foreground">
                    {words.removeReasonLabel}
                  </span>
                  <input
                    type="text"
                    value={removeReason}
                    disabled={removing}
                    placeholder={words.removeReasonPlaceholder}
                    onChange={(e) => setRemoveReason(e.target.value)}
                    className="w-full rounded-md border border-border bg-background px-2 py-1 text-xs focus:ring-2 focus:ring-primary focus:outline-none"
                  />
                </label>
                <div className="flex gap-2">
                  <Button
                    type="button"
                    variant="destructive"
                    size="sm"
                    className="flex-1"
                    disabled={removing}
                    onClick={() => {
                      const reason = removeReason.trim() || undefined;
                      void Promise.resolve(
                        onRemoveContext(ctx.name, reason),
                      ).then(() => {
                        setConfirmingRemoveFor(null);
                        setRemoveReason("");
                      });
                    }}
                  >
                    {removing ? words.removing : words.confirmRemove}
                  </Button>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    className="flex-1"
                    disabled={removing}
                    onClick={() => {
                      setConfirmingRemoveFor(null);
                      setRemoveReason("");
                    }}
                  >
                    {words.cancel}
                  </Button>
                </div>
              </div>
            ) : (
              <Button
                type="button"
                variant="destructive"
                size="sm"
                className="w-full"
                disabled={removing}
                onClick={() => {
                  setConfirmingRemoveFor(ctx.name);
                  setRemoveReason("");
                }}
              >
                {removing ? words.removing : words.removeContext}
              </Button>
            )
          ) : null}
        </div>
      </>
    );
  };

  if (!selection) {
    if (level === "L1") {
      const totalAggs = realRecords.reduce((s, c) => s + c.aggregates.length, 0);
      const totalCmds = realRecords.reduce(
        (s, c) =>
          s +
          c.aggregates.reduce(
            (a, ag) => a + ag.commands.filter((x) => !x.system).length,
            0,
          ),
        0,
      );
      const totalEvts = realRecords.reduce(
        (s, c) => s + c.aggregates.reduce((a, ag) => a + ag.events.length, 0),
        0,
      );
      const totalProcs = realRecords.flatMap(groupProcessors).length;

      content = (
        <>
          <div className="grid grid-cols-2 gap-2">
            <div className="rounded-lg border border-border bg-background p-2.5">
              <div className="text-muted-foreground">{words.contexts}</div>
              <div className="mt-0.5 font-mono text-lg font-bold">
                {realRecords.length}
              </div>
            </div>
            <div className="rounded-lg border border-border bg-background p-2.5">
              <div className="text-muted-foreground">{words.aggregates}</div>
              <div className="mt-0.5 font-mono text-lg font-bold">
                {totalAggs}
              </div>
            </div>
            <div className="rounded-lg border border-border bg-background p-2.5">
              <div className="text-muted-foreground">
                {words.commands} / {words.events}
              </div>
              <div className="mt-0.5 font-mono text-lg font-bold">
                {totalCmds} / {totalEvts}
              </div>
            </div>
            <div className="rounded-lg border border-border bg-background p-2.5">
              <div className="text-muted-foreground">{words.processors}</div>
              <div className="mt-0.5 font-mono text-lg font-bold">
                {totalProcs}
              </div>
            </div>
          </div>
          {ofFirst ? (
            <p className="text-muted-foreground" data-testid="inspector-of-first">
              {ofFirst}
            </p>
          ) : null}

          <div className="space-y-2">
            <div className="font-semibold">
              {words.crossSummary} ({crossLinks.length})
            </div>
            <div className="space-y-1.5">
              {(showAllCrossLinks
                ? crossLinks
                : crossLinks.slice(0, INSPECTOR_CROSS_PREVIEW)
              ).map((l) => (
                <div
                  key={l.id}
                  className="rounded-md border border-border bg-background px-2.5 py-2"
                >
                  <div className="flex items-center justify-between gap-1 font-mono font-medium">
                    <span className="truncate">
                      {l.fromContext} → {l.toContext}
                    </span>
                    <span className="text-muted-foreground">{l.protocol}</span>
                  </div>
                  <div className="mt-0.5 truncate font-mono text-muted-foreground">
                    {l.items.join(", ")}
                  </div>
                </div>
              ))}
              {crossLinks.length > INSPECTOR_CROSS_PREVIEW ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  className="w-full"
                  onClick={() => setShowAllCrossLinks((v) => !v)}
                >
                  {showAllCrossLinks
                    ? words.showLess
                    : `${words.showAll} (${crossLinks.length})`}
                </Button>
              ) : null}
            </div>
          </div>
        </>
      );
    } else if (activeRecord) {
      renderContextSummary(activeRecord);
    }
  } else if (selection.type === "context") {
    renderContextSummary(selection.data);
  } else if (selection.type === "l1Edge") {
    const g = selection.data;
    const canDrillFrom = records.some(
      (r) => r.name === g.fromContext && !r.placeholder,
    );
    const canDrillTo = records.some(
      (r) => r.name === g.toContext && !r.placeholder,
    );
    kicker = words.contractKicker;
    title = `${g.fromContext} → ${g.toContext}`;
    content = (
      <>
        <div className="space-y-2">
          <div className="font-semibold">
            {words.contractDetails} ({g.links.length})
          </div>
          {g.links.map((l) => (
            <div
              key={l.id}
              className="space-y-1 break-words rounded-lg border border-border bg-background p-2.5 font-mono"
            >
              <div className="break-all text-muted-foreground">
                {l.fromContext} ·{" "}
                <span className="font-semibold text-foreground">{l.fromDetail}</span>
              </div>
              <div className="border-l-2 border-primary pl-2 break-words font-semibold text-primary">
                {l.items.join(", ")} ({l.protocol})
              </div>
              <div className="break-all text-muted-foreground">
                → {l.toContext} ·{" "}
                <span className="font-semibold text-foreground">{l.toDetail}</span>
              </div>
            </div>
          ))}
        </div>
        <div className="flex gap-2 pt-2">
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="flex-1 font-mono"
            disabled={!canDrillFrom}
            title={!canDrillFrom ? words.placeholderContext : undefined}
            onClick={() => {
              if (canDrillFrom) onDrill(g.fromContext);
            }}
          >
            {g.fromContext} →
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="flex-1 font-mono"
            disabled={!canDrillTo}
            title={!canDrillTo ? words.placeholderContext : undefined}
            onClick={() => {
              if (canDrillTo) onDrill(g.toContext);
            }}
          >
            {g.toContext} →
          </Button>
        </div>
      </>
    );
  } else if (selection.type === "command") {
    const { aggName, cmd } = selection.data;
    kicker = `${selection.context}.${aggName} · ${words.commandKicker}`;
    title = cmd.name;
    content = (
      <>
        {cmd.description ? (
          <p className="leading-relaxed text-muted-foreground">{cmd.description}</p>
        ) : null}
        <div className="flex flex-wrap gap-1.5">
          {cmd.creation !== "none" ? (
            <span className="topo-badge-projection rounded px-2 py-0.5">
              {words.creationLabel}: {cmd.creation}
            </span>
          ) : null}
          {cmd.internal ? (
            <span className="rounded bg-secondary px-2 py-0.5">
              🔒 @InternalCommand
            </span>
          ) : null}
          {cmd.mounted ? (
            <span className="topo-badge-reactor rounded px-2 py-0.5">
              ↪ @MountedCommand
            </span>
          ) : null}
          {cmd.system ? (
            <span className="rounded bg-secondary px-2 py-0.5">
              {words.systemBadge}
            </span>
          ) : null}
        </div>
        {cmd.routes.length > 0 ? (
          <div className="space-y-1 rounded-lg border border-border bg-background p-2.5">
            <div className="text-muted-foreground">{words.httpRoutesHeading}</div>
            {cmd.routes.map((r) => (
              <code key={`${r.method}:${r.path}`} className="block break-all font-mono">
                {r.method} {r.path}
              </code>
            ))}
          </div>
        ) : null}
        {cmd.mounted && cmd.transformsTo ? (
          <div className="space-y-1.5">
            <div className="font-semibold">{words.transformsToHeading}</div>
            {cmd.transformsTo.map((x) => (
              <div
                key={x}
                className="topo-tint-command rounded border px-2.5 py-1.5 font-mono"
              >
                {x}
              </div>
            ))}
          </div>
        ) : (
          <div className="space-y-1.5">
            <div className="font-semibold">{words.producesHeading}</div>
            {cmd.produces && cmd.produces.length > 0 ? (
              cmd.produces.map((e) => (
                <div
                  key={e}
                  className="topo-tint-event rounded border px-2.5 py-1.5 font-mono"
                >
                  {e}
                </div>
              ))
            ) : (
              <div className="italic text-muted-foreground">
                {words.producesUndeclared}
              </div>
            )}
          </div>
        )}
      </>
    );
  } else if (selection.type === "aggregate") {
    const { agg, published, topic } = selection.data;
    kicker = `${selection.context} · ${words.aggregateKicker}`;
    title = agg.name;
    content = (
      <>
        {agg.description ? (
          <p className="leading-relaxed text-muted-foreground">{agg.description}</p>
        ) : null}
        <div className="space-y-1.5 rounded-lg border border-border bg-background p-2.5">
          <div className="flex justify-between">
            <span className="text-muted-foreground">{words.queryModelsLabel}</span>
            <span className="font-mono">{agg.queries.join(", ") || "—"}</span>
          </div>
          <div className="flex justify-between">
            <span className="text-muted-foreground">{words.published}</span>
            <span className="font-mono">{published ? words.yes : words.no}</span>
          </div>
          {topic ? (
            <div className="break-all border-t border-border pt-1 font-mono text-muted-foreground">
              {topic}
            </div>
          ) : null}
        </div>
        {agg.schedules.length > 0 ? (
          <div className="space-y-1">
            <div className="font-semibold">{words.selfSchedule}</div>
            {agg.schedules.map((s) => (
              <div
                key={s}
                className="topo-tint-saga rounded border px-2.5 py-1.5 font-mono"
              >
                ⏱ {s}
              </div>
            ))}
          </div>
        ) : null}
      </>
    );
  } else if (selection.type === "event") {
    const { aggName, evt, published } = selection.data;
    kicker = `${selection.context}.${aggName} · ${words.eventKicker}`;
    title = evt.name;
    const ownerCtx = records.find((r) => r.name === selection.context);
    const producers =
      ownerCtx?.aggregates
        .find((a) => a.name === aggName)
        ?.commands.filter((c) => c.produces?.includes(evt.name)) ?? [];
    const subscribers = records.flatMap((c) =>
      c.subscriptions
        .filter(
          (s) =>
            s.source.context === selection.context &&
            (s.source.aggregates.length === 0 ||
              s.source.aggregates.includes(aggName)) &&
            (s.source.events.length === 0 || s.source.events.includes(evt.name)),
        )
        .map((sub) => ({ context: c.name, sub })),
    );

    content = (
      <>
        {evt.description ? (
          <p className="leading-relaxed text-muted-foreground">{evt.description}</p>
        ) : null}
        <div className="flex gap-2">
          <span className="rounded bg-secondary px-2 py-0.5 font-mono">
            {words.revisionLabel}: {evt.revision}
          </span>
          {published ? (
            <span className="topo-badge-event rounded px-2 py-0.5">
              ◉ {words.published}
            </span>
          ) : null}
        </div>
        <div className="space-y-1.5">
          <div className="font-semibold">{words.producedByHeading}</div>
          {producers.length > 0 ? (
            producers.map((c) => (
              <div
                key={c.name}
                className="topo-tint-command rounded border px-2.5 py-1.5 font-mono"
              >
                {c.name}
              </div>
            ))
          ) : (
            <div className="text-muted-foreground">—</div>
          )}
        </div>
        <div className="space-y-1.5">
          <div className="font-semibold">
            {words.subscribedByHeading} ({subscribers.length})
          </div>
          {subscribers.length > 0 ? (
            subscribers.map((x) => (
              <div
                key={`${x.context}:${x.sub.name}`}
                className="rounded border border-border bg-background px-2.5 py-1.5 font-mono"
              >
                <span className="text-muted-foreground">{x.context} · </span>
                {x.sub.processor}.{x.sub.fn}{" "}
                <span className="uppercase text-primary">[{x.sub.kind}]</span>
              </div>
            ))
          ) : (
            <div className="italic text-muted-foreground">{words.noSubscribers}</div>
          )}
        </div>
      </>
    );
  } else if (selection.type === "processor") {
    const p = selection.data;
    kicker = `${selection.context} · ${p.kind.toUpperCase()}`;
    title = p.name;
    content = (
      <>
        <div className="space-y-2.5">
          <div className="font-semibold">
            {words.handlersHeading} ({p.handlers.length})
          </div>
          {p.handlers.map((h) => (
            <div
              key={h.name}
              className="space-y-1.5 rounded-lg border border-border bg-background p-2.5 font-mono"
            >
              <div className="font-semibold">{h.fn}()</div>
              {h.job ? (
                <div className="text-[var(--chart-5)]">
                  ⏱ @OnSchedule({h.job.name} · {h.job.cron} {h.job.timeZone})
                </div>
              ) : null}
              {h.source.context && !h.job ? (
                <div>
                  <span className="text-muted-foreground">OnEvent: </span>
                  {h.source.context}.{h.source.aggregates.join(",") || "*"} [
                  {h.source.events.join(", ") || "*"}]
                </div>
              ) : null}
              {h.committed ? (
                <div className="text-[var(--chart-2)]">
                  ✓ @OnCommitted: {h.committed.join(", ") || "*"}
                </div>
              ) : null}
              {h.rejected ? (
                <div className="text-destructive">
                  ✕ @OnRejected: {h.rejected.join(", ") || "*"}
                </div>
              ) : null}
              {h.derives.length > 0 ? (
                <div className="text-[var(--chart-1)]">
                  ➤ derives: {h.derives.join(", ")}
                </div>
              ) : null}
              {h.calls.length > 0 ? (
                <div className="text-[var(--chart-5)]">
                  ⚡ calls: {h.calls.join(", ")}
                </div>
              ) : null}
              {h.schedules.length > 0 ? (
                <div className="text-[var(--chart-5)]">
                  ⏱ schedules: {h.schedules.join(", ")}
                </div>
              ) : null}
            </div>
          ))}
        </div>
        <Button
          variant="outline"
          size="sm"
          className="w-full"
          nativeButton={false}
          render={<Link to={PARKED_PATH} />}
        >
          {words.viewParked}
        </Button>
      </>
    );
  } else if (selection.type === "handler") {
    const { processor: p, handler: h } = selection.data;
    kicker = `${selection.context} · ${p.kind.toUpperCase()} · ${words.handlerKicker}`;
    title = `${p.name}.${h.fn}()`;
    content = (
      <>
        <div className="space-y-2 rounded-lg border border-border bg-background p-3 font-mono">
          {h.job ? (
            <div className="text-[var(--chart-5)]">
              ⏱ @OnSchedule({h.job.name} · {h.job.cron} {h.job.timeZone})
            </div>
          ) : null}
          {h.source.context && !h.job ? (
            <div>
              <span className="text-muted-foreground">OnEvent: </span>
              {h.source.context}.{h.source.aggregates.join(",") || "*"} [
              {h.source.events.join(", ") || "*"}]
            </div>
          ) : null}
          {h.committed ? (
            <div className="text-[var(--chart-2)]">
              ✓ @OnCommitted: {h.committed.join(", ") || "*"}
            </div>
          ) : null}
          {h.rejected ? (
            <div className="text-destructive">
              ✕ @OnRejected: {h.rejected.join(", ") || "*"}
            </div>
          ) : null}
          {h.derives.length > 0 ? (
            <div className="text-[var(--chart-1)]">
              ➤ derives: {h.derives.join(", ")}
            </div>
          ) : null}
          {h.calls.length > 0 ? (
            <div className="text-[var(--chart-5)]">
              ⚡ calls: {h.calls.join(", ")}
            </div>
          ) : null}
          {h.schedules.length > 0 ? (
            <div className="text-[var(--chart-5)]">
              ⏱ schedules: {h.schedules.join(", ")}
            </div>
          ) : null}
          {h.derives.length === 0 &&
          h.calls.length === 0 &&
          h.schedules.length === 0 ? (
            <div className="font-sans italic text-muted-foreground">
              {words.noOutgoingCommands}
            </div>
          ) : null}
        </div>
        <Button
          variant="outline"
          size="sm"
          className="w-full"
          nativeButton={false}
          render={<Link to={PARKED_PATH} />}
        >
          {words.viewParked}
        </Button>
      </>
    );
  } else if (
    selection.type === "inboundGroup" ||
    selection.type === "outboundGroup"
  ) {
    const grp = selection.data;
    kicker =
      selection.type === "inboundGroup" ? words.inboundTitle : words.outboundTitle;
    title = grp.peerContext;
    const canJump = records.some(
      (r) => r.name === grp.peerContext && !r.placeholder,
    );
    content = (
      <>
        <div className="space-y-2">
          <div className="font-semibold">
            {words.peerContractsHeading} ({grp.items.length})
          </div>
          {grp.items.map((it) => (
            <div
              key={it.id}
              className="space-y-1 break-words rounded-lg border border-border bg-background p-2.5 font-mono"
            >
              <div className="break-all text-muted-foreground">
                {it.link.fromContext} · {it.link.fromDetail}
              </div>
              <div className="break-words font-semibold text-primary">
                → {it.link.items.join(", ")}{" "}
                <span className="font-normal text-muted-foreground">
                  ({it.link.protocol})
                </span>
              </div>
              <div className="break-all text-muted-foreground">
                → {it.link.toContext} · {it.link.toDetail}
              </div>
            </div>
          ))}
        </div>
        {canJump ? (
          <Button
            type="button"
            size="sm"
            className="w-full"
            onClick={() => onDrill(grp.peerContext)}
          >
            {words.jumpPeer} ({grp.peerContext}) →
          </Button>
        ) : null}
      </>
    );
  } else {
    const item = selection.data;
    kicker =
      selection.type === "inbound" ? words.inboundTitle : words.outboundTitle;
    title = item.peerContext;
    const canJump = records.some(
      (r) => r.name === item.peerContext && !r.placeholder,
    );
    content = (
      <>
        <div className="space-y-1.5 break-words rounded-lg border border-border bg-background p-3 font-mono">
          <div className="break-all text-muted-foreground">
            {item.link.fromContext} · {item.link.fromDetail}
          </div>
          <div className="break-words font-semibold text-primary">
            → {item.link.items.join(", ")} ({item.link.protocol})
          </div>
          <div className="break-all text-muted-foreground">
            → {item.link.toContext} · {item.link.toDetail}
          </div>
        </div>
        {canJump ? (
          <Button
            type="button"
            size="sm"
            className="w-full"
            onClick={() => onDrill(item.peerContext)}
          >
            {words.jumpPeer} ({item.peerContext}) →
          </Button>
        ) : null}
      </>
    );
  }

  return (
    <div className="flex h-full flex-col overflow-hidden">
      <div className="flex shrink-0 items-center justify-between gap-2 border-b border-border px-4 py-3">
        <div className="min-w-0">
          <div className="truncate text-xs font-medium uppercase tracking-wide text-muted-foreground">
            {kicker}
          </div>
          <h2 className="break-words text-sm font-semibold">{title}</h2>
        </div>
        {onCloseMobile ? (
          <button
            type="button"
            aria-label={words.closeInspector}
            onClick={onCloseMobile}
            className="rounded border border-border px-2 py-1 text-xs lg:hidden"
          >
            ✕
          </button>
        ) : null}
      </div>
      <div className="flex-1 space-y-4 overflow-y-auto p-4 text-xs">
        {content}
      </div>
    </div>
  );
});
