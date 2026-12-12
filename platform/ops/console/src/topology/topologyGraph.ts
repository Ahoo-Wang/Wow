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

import type { TopologyContext, TopologyState } from "@/generated/index.ts";

export interface TopoRoute {
  method: string;
  path: string;
}

export interface TopoCommand {
  name: string;
  creation: string;
  produces: string[] | null;
  routes: TopoRoute[];
  mounted: boolean;
  transformsTo: string[] | null;
  description: string | null;
  system: boolean;
  internal: boolean;
}

export interface TopoEvent {
  name: string;
  revision: number;
  description: string | null;
}

export interface TopoAggregate {
  name: string;
  description: string | null;
  commands: TopoCommand[];
  events: TopoEvent[];
  queries: string[];
  schedules: string[];
  ownership: string;
}

export interface TopoSource {
  context: string | null;
  aggregates: string[];
  events: string[];
}

export interface TopoJob {
  name: string;
  cron: string;
  timeZone: string;
  scope: string;
}

export type ProcessorKind = "saga" | "projection" | "reactor";

export interface TopoSubscription {
  name: string;
  kind: ProcessorKind;
  processor: string;
  fn: string;
  source: TopoSource;
  derives: string[];
  calls: string[];
  schedules: string[];
  rejected: string[] | null;
  committed: string[] | null;
  job: TopoJob | null;
}

export interface TopoPublished {
  aggregate: string;
  topic: string;
  includeState: boolean;
}

export interface TopologyRecord {
  service: string;
  version: string | null;
  syncedAt: string | null;
  name: string;
  description: string | null;
  aggregates: TopoAggregate[];
  subscriptions: TopoSubscription[];
  published: TopoPublished[];
  placeholder?: boolean;
  localImport?: boolean;
}

export type CrossProtocol = "event" | "derive" | "call" | "schedule" | "receipt";

export interface CrossContextLink {
  id: string;
  protocol: CrossProtocol;
  receiptKind?: "committed" | "rejected";
  fromContext: string;
  fromDetail: string;
  toContext: string;
  toDetail: string;
  processorKind: ProcessorKind;
  items: string[];
  sourceAggregates?: string[];
  targetAggregate?: string;
  subscriptionName: string;
  processor: string;
  fn: string;
}

export interface GroupedCrossLink {
  id: string;
  fromContext: string;
  toContext: string;
  protocol: CrossProtocol;
  links: CrossContextLink[];
}

export interface ProcessorGroup {
  name: string;
  kind: ProcessorKind;
  context: string;
  handlers: TopoSubscription[];
}

export interface TopologyFilters {
  saga: boolean;
  projection: boolean;
  reactor: boolean;
  event: boolean;
  derive: boolean;
  call: boolean;
  receipt: boolean;
  schedule: boolean;
  systemCmds: boolean;
}

export const DEFAULT_FILTERS: TopologyFilters = {
  saga: true,
  projection: true,
  reactor: true,
  event: true,
  derive: true,
  call: true,
  receipt: true,
  schedule: true,
  systemCmds: false,
};

export interface ParsedRef {
  context: string | null;
  aggregate: string | null;
  name: string;
}

export function parseFullRef(fullName: string): ParsedRef {
  if (!fullName || fullName.startsWith("wow.") || fullName.startsWith("#/")) {
    return { context: null, aggregate: null, name: fullName };
  }
  const parts = fullName.split(".");
  if (parts.length >= 3) {
    return {
      context: parts[0],
      aggregate: parts[1],
      name: parts.slice(2).join("."),
    };
  }
  return { context: null, aggregate: null, name: fullName };
}

function normalizeKind(kind: string | undefined): ProcessorKind {
  const lower = (kind ?? "saga").toLowerCase();
  if (lower === "projection") return "projection";
  if (lower === "reactor") return "reactor";
  return "saga";
}

function normalizeContext(ctx: TopologyContext): Omit<
  TopologyRecord,
  "service" | "version" | "syncedAt"
> {
  return {
    name: ctx.name,
    description: ctx.description ?? null,
    aggregates: (ctx.aggregates ?? []).map((a) => ({
      name: a.name,
      description: a.description ?? null,
      commands: (a.commands ?? []).map((c) => ({
        name: c.name,
        creation: (c.creation ?? "none").toLowerCase(),
        produces: c.produces ?? null,
        routes: (c.routes ?? []).map((r) => ({ method: r.method, path: r.path })),
        mounted: Boolean(c.mounted),
        transformsTo: c.transformsTo ?? null,
        description: c.description ?? null,
        system: Boolean(c.system),
        internal: Boolean(c.internal),
      })),
      events: (a.events ?? []).map((e) => ({
        name: e.name,
        revision: e.revision ?? 1,
        description: e.description ?? null,
      })),
      queries: [...(a.queries ?? [])],
      schedules: [...(a.schedules ?? [])],
      ownership: (a.ownership ?? "owner").toLowerCase(),
    })),
    subscriptions: (ctx.subscriptions ?? []).map((s) => ({
      name: s.name || `${s.processor}.${s.function}`,
      kind: normalizeKind(s.kind),
      processor: s.processor,
      fn: s.function,
      source: {
        context: s.source?.context ?? null,
        aggregates: [...(s.source?.aggregates ?? [])],
        events: [...(s.source?.events ?? [])],
      },
      derives: [...(s.derives ?? [])],
      calls: [...(s.calls ?? [])],
      schedules: [...(s.schedules ?? [])],
      rejected: s.rejected ? [...s.rejected] : null,
      committed: s.committed ? [...s.committed] : null,
      job: s.job
        ? {
            name: s.job.name,
            cron: s.job.cron,
            timeZone: s.job.timeZone ?? "UTC",
            scope: (s.job.scope ?? "system").toLowerCase(),
          }
        : null,
    })),
    published: (ctx.published ?? []).map((p) => ({
      aggregate: p.aggregate,
      topic: p.topic,
      includeState: p.includeState ?? true,
    })),
  };
}

/** Converts active `ops.topology` snapshots into normalized topology records. */
export function fromSnapshots(
  snapshots: readonly { aggregateId: string; state: TopologyState }[],
): TopologyRecord[] {
  return snapshots
    .filter((snap) => snap.state.status !== "removed" && snap.state.context?.name)
    .map((snap) => ({
      service: snap.state.service,
      version: snap.state.version ?? null,
      syncedAt: snap.state.syncedAt ?? null,
      ...normalizeContext(snap.state.context),
    }))
    .sort((a, b) => a.name.localeCompare(b.name));
}

/** Parses a Wow 10 `manifest.json` (or `baseline.json`) into local preview records. */
export function parseManifestJson(raw: unknown): TopologyRecord[] {
  if (!raw || typeof raw !== "object") return [];
  const doc = raw as Record<string, unknown>;
  const serviceInfo = doc.service as { name?: string; version?: string } | undefined;
  const serviceName = serviceInfo?.name ?? "local-manifest";
  const version = serviceInfo?.version ?? null;
  const contexts = Array.isArray(doc.contexts) ? doc.contexts : [];

  const records: TopologyRecord[] = [];
  for (const item of contexts) {
    if (!item || typeof item !== "object") continue;
    const c = item as Record<string, unknown>;
    if (typeof c.name !== "string" || !c.name) continue;
    const rawAggs = Array.isArray(c.aggregates) ? c.aggregates : [];
    const rawSubs = Array.isArray(c.subscriptions) ? c.subscriptions : [];
    const rawPubs = Array.isArray(c.published) ? c.published : [];

    const normalized: TopologyContext = {
      name: c.name,
      description: typeof c.description === "string" ? c.description : null,
      aggregates: rawAggs.map((aItem) => {
        const a = aItem as Record<string, unknown>;
        const queries = Array.isArray(a.queries)
          ? a.queries.map((q) =>
              typeof q === "string"
                ? q
                : ((q as { model?: string }).model ?? ""),
            )
          : [];
        return {
          name: String(a.name ?? ""),
          description: typeof a.description === "string" ? a.description : null,
          commands: Array.isArray(a.commands)
            ? (a.commands as TopologyContext["aggregates"] extends (infer A)[] | undefined
                ? A extends { commands?: infer C }
                  ? C
                  : never
                : never)
            : [],
          events: Array.isArray(a.events)
            ? (a.events as TopologyContext["aggregates"] extends (infer A)[] | undefined
                ? A extends { events?: infer E }
                  ? E
                  : never
                : never)
            : [],
          queries: queries.filter(Boolean),
          schedules: Array.isArray(a.schedules) ? (a.schedules as string[]) : null,
          ownership: typeof a.ownership === "string" ? a.ownership : "owner",
        };
      }),
      subscriptions: rawSubs.map((sItem) => {
        const s = sItem as Record<string, unknown>;
        const fnObj = s.function as { processor?: string; name?: string } | undefined;
        const name = String(s.name ?? "");
        const processor =
          typeof s.processor === "string"
            ? s.processor
            : (fnObj?.processor ?? name.split(".")[0] ?? name);
        const fn =
          typeof s.function === "string"
            ? s.function
            : (fnObj?.name ?? name.split(".").slice(1).join(".") ?? name);
        return {
          name,
          kind: String(s.kind ?? "saga"),
          processor,
          function: fn,
          source: (s.source as { context?: string; aggregates?: string[]; events?: string[] }) ?? {},
          derives: Array.isArray(s.derives) ? (s.derives as string[]) : null,
          calls: Array.isArray(s.calls) ? (s.calls as string[]) : null,
          schedules: Array.isArray(s.schedules) ? (s.schedules as string[]) : null,
          rejected: Array.isArray(s.rejected) ? (s.rejected as string[]) : null,
          committed: Array.isArray(s.committed) ? (s.committed as string[]) : null,
          job: (s.job as { name: string; cron: string; timeZone?: string; scope?: string } | null) ?? null,
        };
      }),
      published: rawPubs.map((pItem) => {
        const p = pItem as Record<string, unknown>;
        return {
          aggregate: String(p.aggregate ?? ""),
          topic: String(p.topic ?? ""),
          includeState: p.includeState !== false,
        };
      }),
    };

    records.push({
      service: serviceName,
      version,
      syncedAt: null,
      localImport: true,
      ...normalizeContext(normalized),
    });
  }
  return records;
}

export function groupProcessors(record: TopologyRecord): ProcessorGroup[] {
  const map = new Map<string, ProcessorGroup>();
  for (const s of record.subscriptions) {
    const existing = map.get(s.processor);
    if (existing) {
      existing.handlers.push(s);
    } else {
      map.set(s.processor, {
        name: s.processor,
        kind: s.kind,
        context: record.name,
        handlers: [s],
      });
    }
  }
  return Array.from(map.values());
}

export function isProcessorVisible(
  kind: ProcessorKind,
  filters: TopologyFilters,
): boolean {
  if (kind === "saga") return filters.saga;
  if (kind === "projection") return filters.projection;
  return filters.reactor;
}

export function isProtocolVisible(
  protocol: CrossProtocol,
  filters: TopologyFilters,
): boolean {
  if (protocol === "event") return filters.event;
  if (protocol === "derive") return filters.derive;
  if (protocol === "call") return filters.call;
  if (protocol === "receipt") return filters.receipt;
  return filters.schedule;
}

/** Derives all cross-context collaborations across every loaded context. */
export function buildCrossContextLinks(
  records: readonly TopologyRecord[],
): CrossContextLink[] {
  const links: CrossContextLink[] = [];
  for (const ctx of records) {
    for (const sub of ctx.subscriptions) {
      if (sub.source.context && sub.source.context !== ctx.name) {
        links.push({
          id: `evt:${sub.source.context}->${ctx.name}:${sub.name}`,
          protocol: "event",
          fromContext: sub.source.context,
          fromDetail: `${sub.source.aggregates.join(",") || "*"} (${sub.source.events.join(", ") || "*"})`,
          toContext: ctx.name,
          toDetail: `${sub.processor}.${sub.fn}`,
          processorKind: sub.kind,
          items: sub.source.events.length ? sub.source.events : ["*"],
          sourceAggregates: sub.source.aggregates,
          subscriptionName: sub.name,
          processor: sub.processor,
          fn: sub.fn,
        });
      }
      for (const cmd of sub.derives) {
        const ref = parseFullRef(cmd);
        if (ref.context && ref.context !== ctx.name) {
          links.push({
            id: `drv:${ctx.name}->${ref.context}:${sub.name}:${cmd}`,
            protocol: "derive",
            fromContext: ctx.name,
            fromDetail: `${sub.processor}.${sub.fn}`,
            toContext: ref.context,
            toDetail: `${ref.aggregate}.${ref.name}`,
            processorKind: sub.kind,
            items: [ref.name],
            targetAggregate: ref.aggregate ?? undefined,
            subscriptionName: sub.name,
            processor: sub.processor,
            fn: sub.fn,
          });
        }
      }
      for (const cmd of sub.calls) {
        const ref = parseFullRef(cmd);
        if (ref.context && ref.context !== ctx.name) {
          links.push({
            id: `call:${ctx.name}->${ref.context}:${sub.name}:${cmd}`,
            protocol: "call",
            fromContext: ctx.name,
            fromDetail: `${sub.processor}.${sub.fn}`,
            toContext: ref.context,
            toDetail: `${ref.aggregate}.${ref.name}`,
            processorKind: sub.kind,
            items: [ref.name],
            targetAggregate: ref.aggregate ?? undefined,
            subscriptionName: sub.name,
            processor: sub.processor,
            fn: sub.fn,
          });
        }
      }
      for (const cmd of sub.schedules) {
        const ref = parseFullRef(cmd);
        if (ref.context && ref.context !== ctx.name) {
          links.push({
            id: `sch:${ctx.name}->${ref.context}:${sub.name}:${cmd}`,
            protocol: "schedule",
            fromContext: ctx.name,
            fromDetail: `${sub.processor}.${sub.fn}`,
            toContext: ref.context,
            toDetail: `${ref.aggregate}.${ref.name}`,
            processorKind: sub.kind,
            items: [ref.name],
            targetAggregate: ref.aggregate ?? undefined,
            subscriptionName: sub.name,
            processor: sub.processor,
            fn: sub.fn,
          });
        }
      }
      for (const cmd of sub.committed ?? []) {
        const ref = parseFullRef(cmd);
        if (ref.context && ref.context !== ctx.name) {
          links.push({
            id: `rcpt-ok:${ref.context}->${ctx.name}:${sub.name}:${cmd}`,
            protocol: "receipt",
            receiptKind: "committed",
            fromContext: ref.context,
            fromDetail: `${ref.aggregate}.${ref.name} (committed)`,
            toContext: ctx.name,
            toDetail: `${sub.processor}.${sub.fn}`,
            processorKind: sub.kind,
            items: [ref.name],
            targetAggregate: ref.aggregate ?? undefined,
            subscriptionName: sub.name,
            processor: sub.processor,
            fn: sub.fn,
          });
        }
      }
      for (const cmd of sub.rejected ?? []) {
        const ref = parseFullRef(cmd);
        if (ref.context && ref.context !== ctx.name) {
          links.push({
            id: `rcpt-rej:${ref.context}->${ctx.name}:${sub.name}:${cmd}`,
            protocol: "receipt",
            receiptKind: "rejected",
            fromContext: ref.context,
            fromDetail: `${ref.aggregate}.${ref.name} (rejected)`,
            toContext: ctx.name,
            toDetail: `${sub.processor}.${sub.fn}`,
            processorKind: sub.kind,
            items: [ref.name],
            targetAggregate: ref.aggregate ?? undefined,
            subscriptionName: sub.name,
            processor: sub.processor,
            fn: sub.fn,
          });
        }
      }
    }
  }
  return links;
}

/** Appends placeholder records for peer contexts referenced in links but not synced to Ops yet. */
export function withPlaceholderContexts(
  records: readonly TopologyRecord[],
  links: readonly CrossContextLink[],
): TopologyRecord[] {
  const known = new Set(records.map((r) => r.name));
  const missing = new Set<string>();
  for (const link of links) {
    if (!known.has(link.fromContext)) missing.add(link.fromContext);
    if (!known.has(link.toContext)) missing.add(link.toContext);
  }
  if (missing.size === 0) return [...records];
  const placeholders: TopologyRecord[] = Array.from(missing)
    .sort()
    .map((name) => ({
      service: "external",
      version: null,
      syncedAt: null,
      name,
      description: null,
      aggregates: [],
      subscriptions: [],
      published: [],
      placeholder: true,
    }));
  return [...records, ...placeholders];
}

export function groupCrossLinks(
  links: readonly CrossContextLink[],
): GroupedCrossLink[] {
  const map = new Map<string, GroupedCrossLink>();
  for (const link of links) {
    const id = `${link.fromContext}__${link.toContext}__${link.protocol}`;
    const existing = map.get(id);
    if (existing) {
      existing.links.push(link);
    } else {
      map.set(id, {
        id,
        fromContext: link.fromContext,
        toContext: link.toContext,
        protocol: link.protocol,
        links: [link],
      });
    }
  }
  return Array.from(map.values());
}

export interface L1Position {
  x: number;
  y: number;
  w: number;
  h: number;
}

export interface L1BoxRect {
  x: number;
  y: number;
  w: number;
  h: number;
}

export interface L1EdgeGeometry {
  d: string;
  mx: number;
  my: number;
  sameColumn: boolean;
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  cx1: number;
  cy1: number;
  cx2: number;
  cy2: number;
}

export const L1_MAX_AGG_PREVIEW = 5;
export const L1_MAX_PROC_PREVIEW = 6;
export const L1_DENSE_AGG_PREVIEW = 2;
export const L1_DENSE_PROC_PREVIEW = 3;

/** Estimates an L1 context card height from its previewed aggregates and processors so stacked cards do not overlap. */
export function estimateL1CardHeight(rec: TopologyRecord, dense = false): number {
  if (rec.placeholder) return 68;
  const maxAgg = dense ? L1_DENSE_AGG_PREVIEW : L1_MAX_AGG_PREVIEW;
  const maxProc = dense ? L1_DENSE_PROC_PREVIEW : L1_MAX_PROC_PREVIEW;
  const headerH = dense ? 52 : 64;
  const aggHeaderH = 20;
  const shownAggs = Math.min(rec.aggregates.length, maxAgg);
  const aggOverflowH = rec.aggregates.length > maxAgg ? 20 : 0;
  const aggRowsH = Math.max(1, shownAggs) * (dense ? 26 : 32) + aggOverflowH;
  const procCount = groupProcessors(rec).length;
  const shownProcs = Math.min(procCount, maxProc);
  const procOverflow = procCount > maxProc ? 1 : 0;
  const procH =
    procCount > 0 ? 20 + Math.ceil((shownProcs + procOverflow) / 2) * (dense ? 24 : 30) : 20;
  return headerH + (dense ? 14 : 20) + aggHeaderH + aggRowsH + 8 + procH + 12;
}

function splitBalancedColumns(
  items: readonly TopologyRecord[],
  maxPerCol: number,
): TopologyRecord[][] {
  if (items.length === 0) return [];
  if (items.length <= maxPerCol) return [[...items]];
  const colCount = Math.ceil(items.length / maxPerCol);
  const cols: TopologyRecord[][] = Array.from({ length: colCount }, () => []);
  const perCol = Math.ceil(items.length / colCount);
  items.forEach((item, idx) => {
    cols[Math.min(colCount - 1, Math.floor(idx / perCol))].push(item);
  });
  return cols.filter((c) => c.length > 0);
}

/** Computes a balanced widescreen multi-column left-to-right layout for small and large bounded context graphs. */
export function layoutL1(
  records: readonly TopologyRecord[],
  grouped: readonly GroupedCrossLink[],
  measuredHeights?: Readonly<Record<string, number>>,
): { positions: Record<string, L1Position>; width: number; height: number } {
  const inDegree = new Map<string, number>();
  const outDegree = new Map<string, number>();
  const adj = new Map<string, Set<string>>();

  for (const r of records) {
    inDegree.set(r.name, 0);
    outDegree.set(r.name, 0);
    adj.set(r.name, new Set());
  }

  for (const g of grouped) {
    if (g.protocol === "receipt") continue;
    if (g.fromContext === g.toContext) continue;
    if (!adj.get(g.fromContext)?.has(g.toContext)) {
      adj.get(g.fromContext)?.add(g.toContext);
      outDegree.set(g.fromContext, (outDegree.get(g.fromContext) ?? 0) + 1);
      inDegree.set(g.toContext, (inDegree.get(g.toContext) ?? 0) + 1);
    }
  }

  // Assign directional tiers: pure sources/isolated left, hubs middle, sinks right
  const sources: TopologyRecord[] = [];
  const hubs: TopologyRecord[] = [];
  const sinks: TopologyRecord[] = [];
  for (const r of records) {
    const incoming = inDegree.get(r.name) ?? 0;
    const outgoing = outDegree.get(r.name) ?? 0;
    if (incoming === 0 && outgoing > 0) {
      sources.push(r);
    } else if (incoming > 0 && outgoing > 0) {
      hubs.push(r);
    } else if (incoming > 0 && outgoing === 0) {
      sinks.push(r);
    } else {
      sources.push(r);
    }
  }

  // Order hubs by net outbound flow so upstream-heavy hubs sit further left than downstream-heavy hubs.
  hubs.sort((a, b) => {
    const netA = (outDegree.get(a.name) ?? 0) - (inDegree.get(a.name) ?? 0);
    const netB = (outDegree.get(b.name) ?? 0) - (inDegree.get(b.name) ?? 0);
    if (netA !== netB) return netB - netA;
    const degA = (outDegree.get(a.name) ?? 0) + (inDegree.get(a.name) ?? 0);
    const degB = (outDegree.get(b.name) ?? 0) + (inDegree.get(b.name) ?? 0);
    if (degA !== degB) return degB - degA;
    return a.name.localeCompare(b.name);
  });

  // Prefer a widescreen 3-to-4-row layout for large graphs so everything fits in a single screen with minimal vertical scroll.
  const dense = records.length > 6;
  const maxPerCol = !dense ? 6 : records.length <= 12 ? 3 : 4;
  const nonEmpty: TopologyRecord[][] = [
    ...splitBalancedColumns(sources, maxPerCol),
    ...splitBalancedColumns(hubs, maxPerCol),
    ...splitBalancedColumns(sinks, maxPerCol),
  ];

  const colWidth = dense ? 264 : 300;
  const colGap = dense ? 110 : 170;
  const rowGap = dense ? 16 : 24;
  const padX = dense ? 24 : 36;
  const padY = dense ? 18 : 32;

  const colIndexOf = new Map<string, number>();
  const cardHeightOf = new Map<string, number>();
  const colHeights = nonEmpty.map((col, colIdx) => {
    let sum = 0;
    col.forEach((rec, rowIdx) => {
      colIndexOf.set(rec.name, colIdx);
      const measured = measuredHeights?.[rec.name];
      const h = measured && measured > 0 ? measured : estimateL1CardHeight(rec, dense);
      cardHeightOf.set(rec.name, h);
      sum += h + (rowIdx > 0 ? rowGap : 0);
    });
    return sum;
  });

  const maxColHeight = colHeights.reduce((m, h) => Math.max(m, h), 0);
  const totalHeight = Math.max(420, padY * 2 + maxColHeight);

  const positions: Record<string, L1Position> = {};
  nonEmpty.forEach((col, colIdx) => {
    const x = padX + colIdx * (colWidth + colGap);
    const colH = colHeights[colIdx];
    const centeredOffset = Math.min(80, Math.max(0, Math.round((totalHeight - colH) / 2) - padY));
    let curY = padY + centeredOffset;
    col.forEach((rec) => {
      const h = cardHeightOf.get(rec.name) ?? estimateL1CardHeight(rec, dense);
      positions[rec.name] = { x, y: curY, w: colWidth, h };
      curY += h + rowGap;
    });
  });

  const lastColIdx = nonEmpty.length - 1;
  const hasSameColInLast =
    lastColIdx >= 0 &&
    grouped.some(
      (g) =>
        g.fromContext !== g.toContext &&
        colIndexOf.get(g.fromContext) === lastColIdx &&
        colIndexOf.get(g.toContext) === lastColIdx,
    );
  const padRight = hasSameColInLast ? (dense ? 140 : 200) : padX;

  const width = Math.max(
    720,
    padX +
      padRight +
      nonEmpty.length * colWidth +
      Math.max(0, nonEmpty.length - 1) * colGap,
  );
  return { positions, width, height: totalHeight };
}

/** Routes an L1 cross-context edge; same-column edges loop on the right side with staggered lanes instead of cutting across cards. */
export function computeL1EdgePath(
  from: L1BoxRect,
  to: L1BoxRect,
  idx: number,
  bucketLength: number,
  sameColLane: number = idx,
): L1EdgeGeometry {
  const sameColumn = Math.abs(from.x - to.x) < 1;
  const centerOffset = idx - (bucketLength - 1) / 2;

  if (sameColumn) {
    const x1 = from.x + from.w;
    const x2 = to.x + to.w;
    const clampY = (box: L1BoxRect, y: number) =>
      Math.min(box.y + box.h - 14, Math.max(box.y + 14, y));
    const laneSlot = sameColLane % 7;
    const y1 = clampY(from, from.y + from.h * 0.5 + centerOffset * 14);
    const y2 = clampY(to, to.y + to.h * 0.5 + centerOffset * 14);
    const bulge = 46 + laneSlot * 18;
    const yShift = centerOffset * 28;
    const cx1 = x1 + bulge;
    const cy1 = y1 + yShift;
    const cx2 = x2 + bulge;
    const cy2 = y2 + yShift;
    const d = `M ${x1} ${y1} C ${cx1} ${cy1}, ${cx2} ${cy2}, ${x2} ${y2}`;
    const mx = 0.125 * x1 + 0.375 * cx1 + 0.375 * cx2 + 0.125 * x2;
    const my = 0.125 * y1 + 0.375 * cy1 + 0.375 * cy2 + 0.125 * y2;
    return { d, mx, my, sameColumn: true, x1, y1, x2, y2, cx1, cy1, cx2, cy2 };
  }

  const goingRight = to.x + to.w / 2 >= from.x + from.w / 2;
  const spread = centerOffset * 38;

  const x1 = goingRight ? from.x + from.w : from.x;
  const y1 = from.y + from.h * 0.5 + spread * 0.4;
  const x2 = goingRight ? to.x : to.x + to.w;
  const y2 = to.y + to.h * 0.5 + spread * 0.4;

  const dx = Math.abs(x2 - x1);
  const ctrl = Math.max(56, Math.min(220, dx * 0.42));
  const cx1 = goingRight ? x1 + ctrl : x1 - ctrl;
  const cy1 = y1 + spread * 0.85;
  const cx2 = goingRight ? x2 - ctrl : x2 + ctrl;
  const cy2 = y2 + spread * 0.85;

  const d = `M ${x1} ${y1} C ${cx1} ${cy1}, ${cx2} ${cy2}, ${x2} ${y2}`;
  const mx = 0.125 * x1 + 0.375 * cx1 + 0.375 * cx2 + 0.125 * x2;
  const my = 0.125 * y1 + 0.375 * cy1 + 0.375 * cy2 + 0.125 * y2;
  return { d, mx, my, sameColumn: false, x1, y1, x2, y2, cx1, cy1, cx2, cy2 };
}

export interface L2CommandNode {
  id: string;
  aggName: string;
  cmd: TopoCommand;
}

export interface L2AggregateNode {
  id: string;
  agg: TopoAggregate;
  published: boolean;
  topic: string | null;
}

export interface L2EventNode {
  id: string;
  aggName: string;
  evt: TopoEvent;
  published: boolean;
}

export interface L2BoundaryItem {
  id: string;
  direction: "inbound" | "outbound";
  kind:
    | "peerCommand"
    | "peerEvent"
    | "peerReceipt"
    | "peerCommandOut"
    | "peerSubscriber";
  protocol: CrossProtocol;
  receiptKind?: "committed" | "rejected";
  peerContext: string;
  primaryText: string;
  secondaryText: string;
  targetNodeId?: string;
  sourceNodeIds?: string[];
  wildcard?: boolean;
  link: CrossContextLink;
}

export interface L2BoundaryGroup {
  id: string;
  direction: "inbound" | "outbound";
  peerContext: string;
  items: L2BoundaryItem[];
}

export interface L2Edge {
  id: string;
  from: string;
  to: string;
  kind: "produces" | "transform" | "event" | "derive" | "call" | "receipt" | "schedule";
  receiptKind?: "committed" | "rejected";
  loop?: "top" | "bottom";
  handler?: string;
  wildcard?: boolean;
}

export interface L2Model {
  ctx: TopologyRecord;
  commands: L2CommandNode[];
  aggregates: L2AggregateNode[];
  events: L2EventNode[];
  procs: ProcessorGroup[];
  inbound: L2BoundaryItem[];
  outbound: L2BoundaryItem[];
  inboundGroups: L2BoundaryGroup[];
  outboundGroups: L2BoundaryGroup[];
  edges: L2Edge[];
}

function groupBoundaryByPeer(
  items: readonly L2BoundaryItem[],
  direction: "inbound" | "outbound",
): L2BoundaryGroup[] {
  const map = new Map<string, L2BoundaryItem[]>();
  for (const item of items) {
    const list = map.get(item.peerContext);
    if (list) list.push(item);
    else map.set(item.peerContext, [item]);
  }
  const prefix = direction === "inbound" ? "in-grp" : "out-grp";
  return Array.from(map.entries()).map(([peerContext, list]) => ({
    id: `${prefix}:${peerContext}`,
    direction,
    peerContext,
    items: list,
  }));
}

/** Builds the complete L2 Context Inside graph model for one bounded context. */
export function buildL2Model(
  records: readonly TopologyRecord[],
  crossLinks: readonly CrossContextLink[],
  contextName: string,
  filters: TopologyFilters,
): L2Model | null {
  const ctx = records.find((r) => r.name === contextName);
  if (!ctx) return null;

  const publishedMap = new Map(ctx.published.map((p) => [p.aggregate, p.topic]));
  const procs = groupProcessors(ctx).filter((p) =>
    isProcessorVisible(p.kind, filters),
  );

  const commands: L2CommandNode[] = [];
  const aggregates: L2AggregateNode[] = [];
  const events: L2EventNode[] = [];

  for (const agg of ctx.aggregates) {
    aggregates.push({
      id: `agg:${agg.name}`,
      agg,
      published: publishedMap.has(agg.name),
      topic: publishedMap.get(agg.name) ?? null,
    });
    for (const cmd of agg.commands) {
      if (cmd.system && !filters.systemCmds) continue;
      commands.push({ id: `cmd:${agg.name}.${cmd.name}`, aggName: agg.name, cmd });
    }
    for (const evt of agg.events) {
      events.push({
        id: `evt:${agg.name}.${evt.name}`,
        aggName: agg.name,
        evt,
        published: publishedMap.has(agg.name),
      });
    }
  }

  const inbound: L2BoundaryItem[] = [];
  const outbound: L2BoundaryItem[] = [];

  for (const l of crossLinks) {
    if (!isProcessorVisible(l.processorKind, filters)) continue;
    if (!isProtocolVisible(l.protocol, filters)) continue;

    if (l.toContext === contextName) {
      if (l.protocol === "derive" || l.protocol === "call" || l.protocol === "schedule") {
        inbound.push({
          id: `in-cmd:${l.id}`,
          direction: "inbound",
          kind: "peerCommand",
          protocol: l.protocol,
          peerContext: l.fromContext,
          primaryText: l.items[0] ?? "",
          secondaryText: `${l.processor}.${l.fn}`,
          targetNodeId: `cmd:${l.targetAggregate}.${l.items[0]}`,
          link: l,
        });
      } else if (l.protocol === "event") {
        inbound.push({
          id: `in-evt:${l.id}`,
          direction: "inbound",
          kind: "peerEvent",
          protocol: "event",
          peerContext: l.fromContext,
          primaryText: l.items.join(", "),
          secondaryText: `${l.sourceAggregates?.join(",") || "*"} → ${l.processor}.${l.fn}()`,
          targetNodeId: `hdl:${l.subscriptionName}`,
          link: l,
        });
      } else if (l.protocol === "receipt") {
        inbound.push({
          id: `in-rcpt:${l.id}`,
          direction: "inbound",
          kind: "peerReceipt",
          protocol: "receipt",
          receiptKind: l.receiptKind,
          peerContext: l.fromContext,
          primaryText: l.items[0] ?? "",
          secondaryText: `${l.processor}.${l.fn}()`,
          targetNodeId: `hdl:${l.subscriptionName}`,
          link: l,
        });
      }
    }

    if (l.fromContext === contextName) {
      if (l.protocol === "derive" || l.protocol === "call" || l.protocol === "schedule") {
        outbound.push({
          id: `out-cmd:${l.id}`,
          direction: "outbound",
          kind: "peerCommandOut",
          protocol: l.protocol,
          peerContext: l.toContext,
          primaryText: l.items[0] ?? "",
          secondaryText: `${l.processor}.${l.fn}() → ${l.targetAggregate ?? ""}`,
          sourceNodeIds: [`hdl:${l.subscriptionName}`],
          link: l,
        });
      } else if (l.protocol === "event") {
        const targetAggs = l.sourceAggregates?.length
          ? l.sourceAggregates
          : ctx.aggregates.map((a) => a.name);
        const isWildcard =
          l.items.length === 0 || (l.items.length === 1 && l.items[0] === "*");
        const sourceSet = new Set<string>();
        for (const aName of targetAggs) {
          if (isWildcard) {
            // Wildcard subscriptions connect once from the aggregate trunk instead of fanning from every event.
            if (aggregates.some((a) => a.agg.name === aName)) {
              sourceSet.add(`agg:${aName}`);
            }
          } else {
            const aggEvts = events.filter((e) => e.aggName === aName);
            const matched = aggEvts.filter((e) => l.items.includes(e.evt.name));
            if (matched.length > 0) {
              for (const ev of matched) sourceSet.add(ev.id);
            } else if (aggregates.some((a) => a.agg.name === aName)) {
              sourceSet.add(`agg:${aName}`);
            }
          }
        }
        if (sourceSet.size === 0 && targetAggs[0]) {
          sourceSet.add(`agg:${targetAggs[0]}`);
        }
        outbound.push({
          id: `out-evt:${l.id}`,
          direction: "outbound",
          kind: "peerSubscriber",
          protocol: "event",
          peerContext: l.toContext,
          primaryText: l.processor,
          secondaryText: `${l.fn}() ← ${l.items.join(", ")}`,
          sourceNodeIds: Array.from(sourceSet),
          wildcard: isWildcard,
          link: l,
        });
      }
    }
  }

  const edges: L2Edge[] = [];

  for (const c of commands) {
    if (c.cmd.mounted && c.cmd.transformsTo) {
      for (const targetFull of c.cmd.transformsTo) {
        const ref = parseFullRef(targetFull);
        if (ref.context === contextName && ref.aggregate) {
          edges.push({
            id: `m:${c.id}->${ref.aggregate}.${ref.name}`,
            from: c.id,
            to: `cmd:${ref.aggregate}.${ref.name}`,
            kind: "transform",
          });
        }
      }
    }
    if (c.cmd.produces) {
      for (const eName of c.cmd.produces) {
        if (events.some((e) => e.id === `evt:${c.aggName}.${eName}`)) {
          edges.push({
            id: `ce:${c.id}->${c.aggName}.${eName}`,
            from: c.id,
            to: `evt:${c.aggName}.${eName}`,
            kind: "produces",
          });
        }
      }
    }
  }

  if (filters.schedule) {
    for (const a of aggregates) {
      for (const sc of a.agg.schedules) {
        const ref = parseFullRef(sc);
        if (ref.context === contextName && ref.aggregate) {
          edges.push({
            id: `asch:${a.id}->${ref.aggregate}.${ref.name}`,
            from: a.id,
            to: `cmd:${ref.aggregate}.${ref.name}`,
            kind: "schedule",
            loop: "bottom",
          });
        }
      }
    }
  }

  for (const p of procs) {
    for (const h of p.handlers) {
      const hdlId = `hdl:${h.name}`;
      if (
        filters.event &&
        h.source.context === contextName &&
        !h.source.aggregates.includes("schedule")
      ) {
        const targetAggs = h.source.aggregates.length
          ? h.source.aggregates
          : ctx.aggregates.map((a) => a.name);
        const isWildcard =
          h.source.events.length === 0 ||
          (h.source.events.length === 1 && h.source.events[0] === "*");
        for (const aName of targetAggs) {
          if (isWildcard) {
            if (aggregates.some((a) => a.agg.name === aName)) {
              edges.push({
                id: `ep:agg:${aName}.*->${hdlId}`,
                from: `agg:${aName}`,
                to: hdlId,
                kind: "event",
                handler: h.fn,
                wildcard: true,
              });
            }
          } else {
            const aggEvts = events.filter((e) => e.aggName === aName);
            const matched = aggEvts.filter((e) =>
              h.source.events.includes(e.evt.name),
            );
            for (const ev of matched) {
              edges.push({
                id: `ep:${ev.id}->${hdlId}`,
                from: ev.id,
                to: hdlId,
                kind: "event",
                handler: h.fn,
              });
            }
          }
        }
      }
      if (filters.derive) {
        for (const cmdFull of h.derives) {
          const ref = parseFullRef(cmdFull);
          if (ref.context === contextName && ref.aggregate) {
            edges.push({
              id: `pc:${hdlId}->${ref.aggregate}.${ref.name}`,
              from: hdlId,
              to: `cmd:${ref.aggregate}.${ref.name}`,
              kind: "derive",
              loop: "top",
              handler: h.fn,
            });
          }
        }
      }
      if (filters.call) {
        for (const cmdFull of h.calls) {
          const ref = parseFullRef(cmdFull);
          if (ref.context === contextName && ref.aggregate) {
            edges.push({
              id: `pcall:${hdlId}->${ref.aggregate}.${ref.name}`,
              from: hdlId,
              to: `cmd:${ref.aggregate}.${ref.name}`,
              kind: "call",
              loop: "top",
              handler: h.fn,
            });
          }
        }
      }
      if (filters.schedule) {
        for (const cmdFull of h.schedules) {
          const ref = parseFullRef(cmdFull);
          if (ref.context === contextName && ref.aggregate) {
            edges.push({
              id: `psch:${hdlId}->${ref.aggregate}.${ref.name}`,
              from: hdlId,
              to: `cmd:${ref.aggregate}.${ref.name}`,
              kind: "schedule",
              loop: "top",
              handler: h.fn,
            });
          }
        }
      }
    }
  }

  for (const item of inbound) {
    if (item.targetNodeId) {
      edges.push({
        id: `in-e:${item.id}`,
        from: item.id,
        to: item.targetNodeId,
        kind: item.protocol,
        receiptKind: item.receiptKind,
      });
    }
  }
  for (const item of outbound) {
    for (const sourceNodeId of item.sourceNodeIds ?? []) {
      edges.push({
        id: `out-e:${sourceNodeId}->${item.id}`,
        from: sourceNodeId,
        to: item.id,
        kind: item.protocol,
        wildcard: item.wildcard,
      });
    }
  }

  return {
    ctx,
    commands,
    aggregates,
    events,
    procs,
    inbound,
    outbound,
    inboundGroups: groupBoundaryByPeer(inbound, "inbound"),
    outboundGroups: groupBoundaryByPeer(outbound, "outbound"),
    edges,
  };
}

/** Returns whether a given L2 node ID is currently visible in the built L2 model. */
export function hasL2Node(model: L2Model, nodeId: string): boolean {
  if (nodeId.startsWith("cmd:")) return model.commands.some((c) => c.id === nodeId);
  if (nodeId.startsWith("agg:")) return model.aggregates.some((a) => a.id === nodeId);
  if (nodeId.startsWith("evt:")) return model.events.some((e) => e.id === nodeId);
  if (nodeId.startsWith("proc:"))
    return model.procs.some((p) => `proc:${p.name}` === nodeId);
  if (nodeId.startsWith("hdl:"))
    return model.procs.some((p) =>
      p.handlers.some((h) => `hdl:${h.name}` === nodeId),
    );
  if (nodeId.startsWith("in-grp:"))
    return model.inboundGroups.some((g) => g.id === nodeId);
  if (nodeId.startsWith("out-grp:"))
    return model.outboundGroups.some((g) => g.id === nodeId);
  if (nodeId.startsWith("in-")) return model.inbound.some((i) => i.id === nodeId);
  if (nodeId.startsWith("out-")) return model.outbound.some((o) => o.id === nodeId);
  return false;
}

/** Computes exact upstream and downstream causal chain nodes and edges for a selected L2 node. */
export function computeL2CausalHighlight(
  model: L2Model,
  selectedId: string,
): { nodeSet: Set<string>; edgeSet: Set<string> } {
  const seeds = [selectedId];
  if (selectedId.startsWith("proc:")) {
    const pName = selectedId.slice(5);
    const p = model.procs.find((x) => x.name === pName);
    p?.handlers.forEach((h) => seeds.push(`hdl:${h.name}`));
  }
  if (selectedId.startsWith("agg:")) {
    const aName = selectedId.slice(4);
    model.commands.filter((c) => c.aggName === aName).forEach((c) => seeds.push(c.id));
    model.events.filter((e) => e.aggName === aName).forEach((e) => seeds.push(e.id));
  }
  if (selectedId.startsWith("in-grp:")) {
    const peer = selectedId.slice(7);
    model.inbound.filter((x) => x.peerContext === peer).forEach((x) => seeds.push(x.id));
  }
  if (selectedId.startsWith("out-grp:")) {
    const peer = selectedId.slice(8);
    model.outbound.filter((x) => x.peerContext === peer).forEach((x) => seeds.push(x.id));
  }

  const allowWildcard =
    !selectedId.startsWith("cmd:") && !selectedId.startsWith("evt:");

  const nodeSet = new Set(seeds);
  const edgeSet = new Set<string>();
  const forward = new Map<string, { node: string; edgeId: string }[]>();
  const backward = new Map<string, { node: string; edgeId: string }[]>();

  for (const e of model.edges) {
    if (e.wildcard && !allowWildcard) continue;
    const fList = forward.get(e.from) ?? [];
    fList.push({ node: e.to, edgeId: e.id });
    forward.set(e.from, fList);

    const bList = backward.get(e.to) ?? [];
    bList.push({ node: e.from, edgeId: e.id });
    backward.set(e.to, bList);
  }

  const traverse = (adj: Map<string, { node: string; edgeId: string }[]>) => {
    const queue = [...seeds];
    const visited = new Set(seeds);
    while (queue.length > 0) {
      const cur = queue.shift()!;
      for (const next of adj.get(cur) ?? []) {
        edgeSet.add(next.edgeId);
        nodeSet.add(next.node);
        if (!visited.has(next.node)) {
          visited.add(next.node);
          queue.push(next.node);
        }
      }
    }
  };

  traverse(forward);
  traverse(backward);

  // When a wildcard processor/handler or outbound subscriber reaches an aggregate trunk, include that aggregate's
  // commands and events so the full upstream domain flow stays illuminated.
  if (allowWildcard && !selectedId.startsWith("agg:")) {
    for (const a of model.aggregates) {
      if (nodeSet.has(a.id)) {
        const aName = a.agg.name;
        model.commands.filter((c) => c.aggName === aName).forEach((c) => nodeSet.add(c.id));
        model.events.filter((e) => e.aggName === aName).forEach((e) => nodeSet.add(e.id));
      }
    }
  }

  for (const p of model.procs) {
    if (p.handlers.some((h) => nodeSet.has(`hdl:${h.name}`))) {
      nodeSet.add(`proc:${p.name}`);
    }
  }
  for (const a of model.aggregates) {
    const aName = a.agg.name;
    if (
      model.commands.some((c) => c.aggName === aName && nodeSet.has(c.id)) ||
      model.events.some((e) => e.aggName === aName && nodeSet.has(e.id))
    ) {
      nodeSet.add(a.id);
    }
  }
  for (const item of model.inbound) {
    if (nodeSet.has(item.id)) nodeSet.add(`in-grp:${item.peerContext}`);
  }
  for (const item of model.outbound) {
    if (nodeSet.has(item.id)) nodeSet.add(`out-grp:${item.peerContext}`);
  }

  return { nodeSet, edgeSet };
}

export interface SearchHit {
  kind: "context" | "aggregate" | "command" | "event" | ProcessorKind;
  label: string;
  sub: string;
  context: string;
  focusId: string | null;
}

export function buildSearchIndex(records: readonly TopologyRecord[]): SearchHit[] {
  const hits: SearchHit[] = [];
  for (const c of records) {
    hits.push({
      kind: "context",
      label: c.name,
      sub: c.service,
      context: c.name,
      focusId: null,
    });
    for (const a of c.aggregates) {
      hits.push({
        kind: "aggregate",
        label: a.name,
        sub: c.name,
        context: c.name,
        focusId: `agg:${a.name}`,
      });
      for (const cmd of a.commands) {
        if (cmd.system) continue;
        hits.push({
          kind: "command",
          label: cmd.name,
          sub: `${c.name}.${a.name}`,
          context: c.name,
          focusId: `cmd:${a.name}.${cmd.name}`,
        });
      }
      for (const evt of a.events) {
        hits.push({
          kind: "event",
          label: evt.name,
          sub: `${c.name}.${a.name}`,
          context: c.name,
          focusId: `evt:${a.name}.${evt.name}`,
        });
      }
    }
    for (const p of groupProcessors(c)) {
      hits.push({
        kind: p.kind,
        label: p.name,
        sub: c.name,
        context: c.name,
        focusId: `proc:${p.name}`,
      });
    }
  }
  return hits;
}
