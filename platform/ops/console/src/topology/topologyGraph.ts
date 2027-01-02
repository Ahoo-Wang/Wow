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
  Graph,
  layout as dagreLayout,
  type EdgeLabel,
  type GraphLabel,
  type NodeLabel,
  type Point as DagrePoint,
} from "@dagrejs/dagre";
import type { TopologyContext, TopologyState } from "@/generated/index.ts";
import {
  parseFullRef,
  subscriptionCommands,
  UNNAMED_CONTEXT,
  type ParsedRef,
  type ReceiptKind,
} from "./topologyCommands.ts";

export { parseFullRef } from "./topologyCommands.ts";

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
  receiptKind?: ReceiptKind;
  fromContext: string;
  fromDetail: string;
  toContext: string;
  toDetail: string;
  /** Undefined for aggregate-origin schedules, which belong to no processor layer. */
  processorKind?: ProcessorKind;
  sourceAggregate?: string;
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

/** How many layers shown by default are switched off; system commands are hidden by default, so they do not count. */
export function layersOff(filters: TopologyFilters): number {
  return (Object.keys(DEFAULT_FILTERS) as (keyof TopologyFilters)[]).filter(
    (layer) => DEFAULT_FILTERS[layer] && !filters[layer],
  ).length;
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
          }
        : null,
    })),
    published: (ctx.published ?? []).map((p) => ({
      aggregate: p.aggregate,
      topic: p.topic,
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
          job: (s.job as { name: string; cron: string; timeZone?: string } | null) ?? null,
        };
      }),
      published: rawPubs.map((pItem) => {
        const p = pItem as Record<string, unknown>;
        return {
          aggregate: String(p.aggregate ?? ""),
          topic: String(p.topic ?? ""),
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
  kind: ProcessorKind | undefined,
  filters: TopologyFilters,
): boolean {
  if (!kind) return true;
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

/** A count of what the layers show, with the whole beside it while they hide some of it. */
export function shownOf(shown: number, total: number): string {
  return shown === total ? String(total) : `${shown}/${total}`;
}

const LINK_ID_PREFIX = {
  derive: "drv",
  call: "call",
  schedule: "sch",
  committed: "rcpt-ok",
  rejected: "rcpt-rej",
} as const;

/** The command at one end of a link of `ctx`; null where `ctx` decides it itself, or nothing says which context does. */
function commandElsewhere(ctx: TopologyRecord, full: string, ref: ParsedRef) {
  if (!ref.context || ref.context === ctx.name) return null;
  return {
    context: ref.context,
    detail: ref.aggregate ? `${ref.aggregate}.${ref.name}` : full,
    link: { items: [ref.name], targetAggregate: ref.aggregate ?? undefined },
  };
}

/** Derives all cross-context collaborations across every loaded context. */
export function buildCrossContextLinks(
  records: readonly TopologyRecord[],
): CrossContextLink[] {
  const links: CrossContextLink[] = [];
  for (const ctx of records) {
    for (const sub of ctx.subscriptions) {
      const handler = `${sub.processor}.${sub.fn}`;
      const handledBy = {
        processorKind: sub.kind,
        subscriptionName: sub.name,
        processor: sub.processor,
        fn: sub.fn,
      };
      const { context, aggregates, events } = sub.source;
      if (context && context !== ctx.name) {
        links.push({
          ...handledBy,
          id: `evt:${context}->${ctx.name}:${sub.name}`,
          protocol: "event",
          fromContext: context,
          fromDetail: `${aggregates.join(",") || "*"} (${events.join(", ") || "*"})`,
          toContext: ctx.name,
          toDetail: handler,
          items: events.length ? events : ["*"],
          sourceAggregates: aggregates,
        });
      }
      for (const { protocol, receiptKind, full, ref } of subscriptionCommands(
        ctx,
        sub,
      )) {
        const command = commandElsewhere(ctx, full, ref);
        if (!command) continue;
        // A receipt runs from the command's context back to this one; what the handler sends runs the other way.
        const [fromContext, toContext] = receiptKind
          ? [command.context, ctx.name]
          : [ctx.name, command.context];
        links.push({
          ...handledBy,
          ...command.link,
          id: `${LINK_ID_PREFIX[receiptKind ?? (protocol as "derive" | "call" | "schedule")]}:${fromContext}->${toContext}:${sub.name}:${full}`,
          protocol,
          receiptKind,
          fromContext,
          fromDetail: receiptKind ? `${command.detail} (${receiptKind})` : handler,
          toContext,
          toDetail: receiptKind ? handler : command.detail,
        });
      }
    }
    for (const agg of ctx.aggregates) {
      for (const full of agg.schedules) {
        const command = commandElsewhere(ctx, full, parseFullRef(full));
        if (!command) continue;
        links.push({
          ...command.link,
          id: `asch:${ctx.name}->${command.context}:${agg.name}:${full}`,
          protocol: "schedule",
          fromContext: ctx.name,
          fromDetail: agg.name,
          toContext: command.context,
          toDetail: command.detail,
          sourceAggregate: agg.name,
          subscriptionName: "",
          processor: agg.name,
          fn: "",
        });
      }
    }
  }
  return links;
}

/** Appends placeholder records for what links refer to and no record is of: contexts not synced yet, and `UNNAMED_CONTEXT`. */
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
      service: name === UNNAMED_CONTEXT ? "" : "external",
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

export interface L1EdgeGeometry {
  d: string;
  mx: number;
  my: number;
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

export interface L1Layout {
  positions: Record<string, L1Position>;
  edges: Record<string, L1EdgeGeometry>;
  width: number;
  height: number;
}

/** Converts Dagre's routed polyline waypoints into a smooth SVG curve and label anchor. */
function routeEdgePoints(
  points: readonly DagrePoint[],
  labelX?: number,
  labelY?: number,
): L1EdgeGeometry {
  if (points.length === 0) return { d: "", mx: 0, my: 0 };
  if (points.length === 1) {
    return {
      d: `M ${points[0].x} ${points[0].y}`,
      mx: points[0].x,
      my: points[0].y,
    };
  }
  const parts = [`M ${points[0].x} ${points[0].y}`];
  if (points.length === 2) {
    parts.push(`L ${points[1].x} ${points[1].y}`);
  } else {
    for (let i = 1; i < points.length - 2; i++) {
      const curr = points[i];
      const next = points[i + 1];
      parts.push(
        `Q ${curr.x} ${curr.y}, ${(curr.x + next.x) / 2} ${(curr.y + next.y) / 2}`,
      );
    }
    const ctrl = points[points.length - 2];
    const end = points[points.length - 1];
    parts.push(`Q ${ctrl.x} ${ctrl.y}, ${end.x} ${end.y}`);
  }
  const mid = points[Math.floor(points.length / 2)];
  return {
    d: parts.join(" "),
    mx: labelX !== undefined && Number.isFinite(labelX) ? labelX : mid.x,
    my: labelY !== undefined && Number.isFinite(labelY) ? labelY : mid.y,
  };
}

/** Computes a left-to-right layered graph layout and routed edge paths via Dagre. */
export function layoutL1(
  records: readonly TopologyRecord[],
  grouped: readonly GroupedCrossLink[],
  measuredHeights?: Readonly<Record<string, number>>,
): L1Layout {
  if (records.length === 0) {
    return { positions: {}, edges: {}, width: 720, height: 420 };
  }

  const dense = records.length > 6;
  const colWidth = dense ? 264 : 300;
  const graph = new Graph<GraphLabel, NodeLabel, EdgeLabel>({
    multigraph: true,
  });
  graph.setGraph({
    rankdir: "LR",
    acyclicer: "greedy",
    ranksep: dense ? 96 : 140,
    nodesep: dense ? 20 : 28,
    edgesep: dense ? 20 : 28,
    marginx: dense ? 24 : 36,
    marginy: dense ? 18 : 32,
  });
  graph.setDefaultEdgeLabel(() => ({}));

  const known = new Set<string>();
  for (const rec of records) {
    known.add(rec.name);
    const measured = measuredHeights?.[rec.name];
    const h =
      measured && measured > 0 ? measured : estimateL1CardHeight(rec, dense);
    graph.setNode(rec.name, { width: colWidth, height: h });
  }

  for (const g of grouped) {
    if (g.fromContext === g.toContext) continue;
    if (!known.has(g.fromContext) || !known.has(g.toContext)) continue;
    graph.setEdge(
      g.fromContext,
      g.toContext,
      {
        width: 110,
        height: 24,
        labelpos: "c",
        weight: g.protocol === "receipt" ? 1 : 2,
      },
      g.id,
    );
  }

  dagreLayout(graph);

  const positions: Record<string, L1Position> = {};
  for (const rec of records) {
    const node = graph.node(rec.name);
    if (!node || node.x === undefined || node.y === undefined) continue;
    positions[rec.name] = {
      x: Math.round(node.x - node.width / 2),
      y: Math.round(node.y - node.height / 2),
      w: node.width,
      h: node.height,
    };
  }

  const edges: Record<string, L1EdgeGeometry> = {};
  for (const g of grouped) {
    if (g.fromContext === g.toContext) continue;
    if (!known.has(g.fromContext) || !known.has(g.toContext)) continue;
    const edge = graph.edge(g.fromContext, g.toContext, g.id);
    if (edge?.points && edge.points.length >= 2) {
      edges[g.id] = routeEdgePoints(edge.points, edge.x, edge.y);
    }
  }

  const rawWidth = graph.graph().width;
  const rawHeight = graph.graph().height;
  return {
    positions,
    edges,
    width: Math.max(720, rawWidth && Number.isFinite(rawWidth) ? Math.ceil(rawWidth) : 0),
    height: Math.max(420, rawHeight && Number.isFinite(rawHeight) ? Math.ceil(rawHeight) : 0),
  };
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
  protocol: CrossProtocol;
  receiptKind?: ReceiptKind;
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
  receiptKind?: ReceiptKind;
  loop?: "top" | "bottom";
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
  /** What switched-off layers hide of this context: processors, and links in and out. */
  hidden: { procs: number; inbound: number; outbound: number };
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

const HANDLER_EDGE_PREFIX = {
  derive: "pc",
  call: "pcall",
  schedule: "psch",
} as const;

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
  const allProcs = groupProcessors(ctx);
  const procs = allProcs.filter((p) => isProcessorVisible(p.kind, filters));
  const hidden = {
    procs: allProcs.length - procs.length,
    inbound: 0,
    outbound: 0,
  };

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

  /** The aggregate's own node, if this context has it. */
  const aggregateNode = (aggregate: string | null | undefined): string[] =>
    aggregates.some((a) => a.agg.name === aggregate) ? [`agg:${aggregate}`] : [];

  // A receipt leaves the command decided here; one with no node of its own (a hidden system command) its aggregate.
  const commandNodes = (
    aggregate: string | null | undefined,
    name: string,
  ): string[] => {
    const id = `cmd:${aggregate}.${name}`;
    return commands.some((c) => c.id === id) ? [id] : aggregateNode(aggregate);
  };

  /** A command reference as `aggregate.Command` where this context decides it, else null. */
  const decidedHere = (full: string): string | null => {
    const ref = parseFullRef(full);
    return ref.context === contextName && ref.aggregate
      ? `${ref.aggregate}.${ref.name}`
      : null;
  };

  /**
   * The nodes a subscription to this context's events leaves, by aggregate: each event it names, or for a wildcard the
   * aggregate's trunk once instead of a fan from every event. An aggregate without any of the events named has none.
   */
  const eventSources = (
    aggregateNames: readonly string[] | undefined,
    eventNames: readonly string[],
  ) => {
    const wildcard =
      eventNames.length === 0 ||
      (eventNames.length === 1 && eventNames[0] === "*");
    const sources = (
      aggregateNames?.length ? aggregateNames : ctx.aggregates.map((a) => a.name)
    ).map((aggregate) => ({
      aggregate,
      nodes: wildcard
        ? aggregateNode(aggregate)
        : events
            .filter(
              (e) => e.aggName === aggregate && eventNames.includes(e.evt.name),
            )
            .map((e) => e.id),
    }));
    return { wildcard, sources };
  };

  const inbound: L2BoundaryItem[] = [];
  const outbound: L2BoundaryItem[] = [];

  for (const l of crossLinks) {
    if (
      !isProcessorVisible(l.processorKind, filters) ||
      !isProtocolVisible(l.protocol, filters)
    ) {
      if (l.toContext === contextName) hidden.inbound += 1;
      if (l.fromContext === contextName) hidden.outbound += 1;
      continue;
    }

    const at = { protocol: l.protocol, receiptKind: l.receiptKind, link: l };
    const handler = `${l.processor}.${l.fn}()`;

    if (l.toContext === contextName) {
      const item = { ...at, peerContext: l.fromContext };
      if (l.protocol === "event") {
        inbound.push({
          ...item,
          id: `in-evt:${l.id}`,
          primaryText: l.items.join(", "),
          secondaryText: `${l.sourceAggregates?.join(",") || "*"} → ${handler}`,
          targetNodeId: `hdl:${l.subscriptionName}`,
        });
      } else if (l.protocol === "receipt") {
        inbound.push({
          ...item,
          id: `in-rcpt:${l.id}`,
          primaryText: l.items[0] ?? "",
          secondaryText: handler,
          targetNodeId: `hdl:${l.subscriptionName}`,
        });
      } else {
        inbound.push({
          ...item,
          id: `in-cmd:${l.id}`,
          primaryText: l.items[0] ?? "",
          secondaryText: l.fn ? `${l.processor}.${l.fn}` : l.processor,
          targetNodeId: `cmd:${l.targetAggregate}.${l.items[0]}`,
        });
      }
    }

    if (l.fromContext === contextName) {
      const item = { ...at, peerContext: l.toContext };
      if (l.protocol === "event") {
        const { wildcard, sources } = eventSources(l.sourceAggregates, l.items);
        // Unlike a handler of this context, a peer's subscriber keeps an edge when none of its events is found here:
        // from the aggregate it names, or from the first it names when this context has none of them.
        const sourceNodeIds = new Set(
          sources.flatMap(({ aggregate, nodes }) =>
            nodes.length > 0 ? nodes : aggregateNode(aggregate),
          ),
        );
        if (sourceNodeIds.size === 0 && sources[0]?.aggregate)
          sourceNodeIds.add(`agg:${sources[0].aggregate}`);
        outbound.push({
          ...item,
          id: `out-evt:${l.id}`,
          primaryText: l.processor,
          secondaryText: `${l.fn}() ← ${l.items.join(", ")}`,
          sourceNodeIds: Array.from(sourceNodeIds),
          wildcard,
        });
      } else if (l.protocol === "receipt") {
        outbound.push({
          ...item,
          id: `out-rcpt:${l.id}`,
          primaryText: l.items[0],
          secondaryText: `→ ${handler}`,
          sourceNodeIds: commandNodes(l.targetAggregate, l.items[0]),
        });
      } else {
        outbound.push({
          ...item,
          id: `out-cmd:${l.id}`,
          primaryText: l.items[0] ?? "",
          secondaryText: `${l.sourceAggregate ?? handler}${l.targetAggregate ? ` → ${l.targetAggregate}` : ""}`,
          sourceNodeIds: [
            l.sourceAggregate
              ? `agg:${l.sourceAggregate}`
              : `hdl:${l.subscriptionName}`,
          ],
        });
      }
    }
  }

  const edges: L2Edge[] = [];

  for (const c of commands) {
    if (c.cmd.mounted && c.cmd.transformsTo) {
      for (const full of c.cmd.transformsTo) {
        const target = decidedHere(full);
        if (!target) continue;
        edges.push({
          id: `m:${c.id}->${target}`,
          from: c.id,
          to: `cmd:${target}`,
          kind: "transform",
        });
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
      for (const full of a.agg.schedules) {
        const target = decidedHere(full);
        if (!target) continue;
        edges.push({
          id: `asch:${a.id}->${target}`,
          from: a.id,
          to: `cmd:${target}`,
          kind: "schedule",
          loop: "bottom",
        });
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
        const { wildcard, sources } = eventSources(
          h.source.aggregates,
          h.source.events,
        );
        for (const from of sources.flatMap(({ nodes }) => nodes)) {
          edges.push({
            id: `ep:${from}${wildcard ? ".*" : ""}->${hdlId}`,
            from,
            to: hdlId,
            kind: "event",
            ...(wildcard ? { wildcard } : {}),
          });
        }
      }
      for (const { protocol, receiptKind, ref } of subscriptionCommands(ctx, h)) {
        if (ref.context !== contextName || !isProtocolVisible(protocol, filters))
          continue;
        if (protocol === "receipt") {
          for (const from of commandNodes(ref.aggregate, ref.name)) {
            edges.push({
              id: `rcpt:${receiptKind}:${ref.aggregate}.${ref.name}->${hdlId}`,
              from,
              to: hdlId,
              kind: protocol,
              receiptKind,
            });
          }
          continue;
        }
        const target = `${ref.aggregate}.${ref.name}`;
        edges.push({
          id: `${HANDLER_EDGE_PREFIX[protocol]}:${hdlId}->${target}`,
          from: hdlId,
          to: `cmd:${target}`,
          kind: protocol,
          loop: "top",
        });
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
        receiptKind: item.receiptKind,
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
    hidden,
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
