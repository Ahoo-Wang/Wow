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

import { useLayoutEffect, useMemo, useRef, useState } from "react";
import {
  computeL1EdgePath,
  groupCrossLinks,
  groupProcessors,
  isProcessorVisible,
  isProtocolVisible,
  layoutL1,
  type CrossContextLink,
  type CrossProtocol,
  type GroupedCrossLink,
  type L1BoxRect,
  type TopologyFilters,
  type TopologyRecord,
} from "./topologyGraph.ts";
import type { TopologyWords } from "./topologyWords.ts";
import type { TopologySelection } from "./types.ts";

interface Props {
  records: readonly TopologyRecord[];
  crossLinks: readonly CrossContextLink[];
  filters: TopologyFilters;
  zoom: number;
  selection: TopologySelection | null;
  words: TopologyWords;
  onSelect: (sel: TopologySelection | null) => void;
  onDrill: (contextName: string) => void;
}

interface RenderedEdge {
  group: GroupedCrossLink;
  d: string;
  mx: number;
  my: number;
  label: string;
  pillW: number;
  color: string;
  width: number;
  dash: string;
  marker: string;
}

const EDGE_STYLE: Record<
  CrossProtocol,
  { color: string; width: number; dash: string; marker: string; icon: string }
> = {
  call: {
    color: "var(--chart-5)",
    width: 2.6,
    dash: "",
    marker: "url(#l1-arr-call)",
    icon: "⚡",
  },
  derive: {
    color: "var(--chart-1)",
    width: 2.1,
    dash: "",
    marker: "url(#l1-arr-derive)",
    icon: "➤",
  },
  schedule: {
    color: "var(--chart-5)",
    width: 1.9,
    dash: "4 4",
    marker: "url(#l1-arr-call)",
    icon: "⏱",
  },
  event: {
    color: "var(--chart-4)",
    width: 2.1,
    dash: "",
    marker: "url(#l1-arr-event)",
    icon: "◉",
  },
  receipt: {
    color: "var(--destructive)",
    width: 1.8,
    dash: "6 6",
    marker: "url(#l1-arr-receipt)",
    icon: "↩",
  },
};

export function TopologyL1Canvas({
  records,
  crossLinks,
  filters,
  zoom,
  selection,
  words,
  onSelect,
  onDrill,
}: Props) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [renderedEdges, setRenderedEdges] = useState<RenderedEdge[]>([]);
  const [measuredHeights, setMeasuredHeights] = useState<Record<string, number>>({});

  const grouped = useMemo(() => {
    const visible = crossLinks.filter(
      (l) =>
        isProcessorVisible(l.processorKind, filters) &&
        isProtocolVisible(l.protocol, filters),
    );
    return groupCrossLinks(visible);
  }, [crossLinks, filters]);

  const layout = useMemo(
    () => layoutL1(records, grouped, measuredHeights),
    [records, grouped, measuredHeights],
  );

  const { activeCtxSet, activeEdgeSet } = useMemo(() => {
    if (selection?.type === "context") {
      if (!records.some((r) => r.name === selection.id)) {
        return { activeCtxSet: null, activeEdgeSet: null };
      }
      const ctxs = new Set<string>([selection.id]);
      const edges = new Set<string>();
      for (const g of grouped) {
        if (g.fromContext === selection.id || g.toContext === selection.id) {
          edges.add(g.id);
          ctxs.add(g.fromContext);
          ctxs.add(g.toContext);
        }
      }
      return { activeCtxSet: ctxs, activeEdgeSet: edges };
    }
    if (selection?.type === "l1Edge") {
      if (!grouped.some((g) => g.id === selection.id)) {
        return { activeCtxSet: null, activeEdgeSet: null };
      }
      return {
        activeCtxSet: new Set([selection.data.fromContext, selection.data.toContext]),
        activeEdgeSet: new Set([selection.id]),
      };
    }
    return { activeCtxSet: null, activeEdgeSet: null };
  }, [selection, grouped, records]);

  useLayoutEffect(() => {
    const container = containerRef.current;
    if (!container) return;

    const compute = () => {
      const boxes: Record<string, L1BoxRect> = {};
      const nextHeights: Record<string, number> = {};
      for (const r of records) {
        const el = container.querySelector<HTMLElement>(
          `[data-l1-ctx="${CSS.escape(r.name)}"]`,
        );
        const pos = layout.positions[r.name];
        if (!el || !pos) continue;
        const measuredH = el.offsetHeight;
        if (measuredH > 0) {
          nextHeights[r.name] = measuredH;
        }
        boxes[r.name] = {
          x: pos.x,
          y: pos.y,
          w: el.offsetWidth || pos.w,
          h: measuredH || pos.h,
        };
      }

      setMeasuredHeights((prev) => {
        const nextKeys = Object.keys(nextHeights);
        if (nextKeys.length === 0) return prev;
        const prevKeys = Object.keys(prev);
        if (
          prevKeys.length === nextKeys.length &&
          nextKeys.every((k) => Math.abs((prev[k] ?? 0) - nextHeights[k]) <= 1)
        ) {
          return prev;
        }
        return nextHeights;
      });

      const pairBuckets = new Map<string, GroupedCrossLink[]>();
      for (const g of grouped) {
        const key = [g.fromContext, g.toContext].sort().join("|");
        const list = pairBuckets.get(key) ?? [];
        list.push(g);
        pairBuckets.set(key, list);
      }

      const next: RenderedEdge[] = [];
      for (const bucket of pairBuckets.values()) {
        bucket.forEach((g, idx) => {
          const from = boxes[g.fromContext];
          const to = boxes[g.toContext];
          if (!from || !to) return;

          const geom = computeL1EdgePath(from, to, idx, bucket.length);
          const st = EDGE_STYLE[g.protocol];
          const items = g.links.flatMap((l) => l.items);
          const label =
            items.length === 1
              ? `${st.icon} ${items[0]}`
              : `${st.icon} ${items.length}`;
          const pillW = Math.max(76, label.length * 7.5 + 18);

          next.push({
            group: g,
            d: geom.d,
            mx: geom.mx,
            my: geom.my,
            label,
            pillW,
            color: st.color,
            width: st.width,
            dash: st.dash,
            marker: st.marker,
          });
        });
      }

      setRenderedEdges(next);
    };

    compute();

    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(() => compute());
    observer.observe(container);
    container.querySelectorAll<HTMLElement>("[data-l1-ctx]").forEach((el) => {
      observer.observe(el);
    });
    return () => observer.disconnect();
  }, [records, grouped, layout, filters, zoom]);

  return (
    <div
      style={{
        width: Math.ceil(layout.width * zoom),
        height: Math.ceil(layout.height * zoom),
      }}
      className="relative"
    >
      <div
        ref={containerRef}
        style={{
          width: layout.width,
          height: layout.height,
          transform: `scale(${zoom})`,
          transformOrigin: "0 0",
        }}
        className="relative"
        data-testid="topology-l1-canvas"
      >
      <svg
        width={layout.width}
        height={layout.height}
        className="pointer-events-none absolute inset-0 overflow-visible"
      >
        <defs>
          <marker
            id="l1-arr-call"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--chart-5)" />
          </marker>
          <marker
            id="l1-arr-derive"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--chart-1)" />
          </marker>
          <marker
            id="l1-arr-event"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--chart-4)" />
          </marker>
          <marker
            id="l1-arr-receipt"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--destructive)" />
          </marker>
        </defs>
        <g className="pointer-events-auto">
          {renderedEdges.map((edge) => {
            const isSelected =
              selection?.type === "l1Edge" && selection.id === edge.group.id;
            const isActive =
              isSelected ||
              (activeEdgeSet !== null && activeEdgeSet.has(edge.group.id));
            const isDimmed =
              activeEdgeSet !== null && !activeEdgeSet.has(edge.group.id);
            const flowState = `${isActive ? "topo-edge-flow-active" : ""} ${isDimmed ? "topo-edge-flow-paused" : ""}`;
            return (
              <g
                key={edge.group.id}
                className={`cursor-pointer ${isDimmed ? "topo-dimmed" : ""}`}
                onClick={(e) => {
                  e.stopPropagation();
                  onSelect({
                    type: "l1Edge",
                    id: edge.group.id,
                    data: edge.group,
                  });
                }}
              >
                <path d={edge.d} fill="none" stroke="transparent" strokeWidth={14} />
                {edge.dash ? (
                  <path
                    d={edge.d}
                    fill="none"
                    stroke={edge.color}
                    strokeWidth={isActive ? edge.width + 1 : edge.width}
                    strokeDasharray={edge.dash}
                    strokeLinecap="round"
                    markerEnd={edge.marker}
                    className={`topo-edge-dash-flow ${flowState}`}
                  />
                ) : (
                  <>
                    <path
                      d={edge.d}
                      fill="none"
                      stroke={edge.color}
                      strokeWidth={isActive ? edge.width + 0.8 : edge.width}
                      markerEnd={edge.marker}
                      className={`topo-edge-base ${isActive ? "topo-edge-base-active" : ""}`}
                    />
                    <path
                      d={edge.d}
                      fill="none"
                      stroke={edge.color}
                      strokeWidth={isActive ? edge.width + 1.2 : edge.width + 0.4}
                      strokeLinecap="round"
                      className={`topo-edge-flow pointer-events-none ${flowState}`}
                    />
                  </>
                )}
                <g transform={`translate(${edge.mx - edge.pillW / 2}, ${edge.my - 12})`}>
                  <rect
                    width={edge.pillW}
                    height={24}
                    rx={12}
                    fill="var(--card)"
                    stroke={isSelected ? "var(--primary)" : edge.color}
                    strokeWidth={isSelected ? 2 : 1.2}
                  />
                  <text
                    x={edge.pillW / 2}
                    y={16}
                    textAnchor="middle"
                    fill="var(--foreground)"
                    fontSize={12}
                    fontWeight={500}
                  >
                    {edge.label}
                  </text>
                </g>
              </g>
            );
          })}
        </g>
      </svg>

      {records.map((ctx) => {
        const pos = layout.positions[ctx.name];
        if (!pos) return null;
        const procs = groupProcessors(ctx).filter((p) =>
          isProcessorVisible(p.kind, filters),
        );
        const publishedSet = new Set(ctx.published.map((p) => p.aggregate));
        const isSelected =
          selection?.type === "context" && selection.id === ctx.name;
        const isDimmed = activeCtxSet !== null && !activeCtxSet.has(ctx.name);

        return (
          <div
            key={ctx.name}
            data-l1-ctx={ctx.name}
            style={{ left: pos.x, top: pos.y, width: pos.w }}
            onClick={(e) => {
              e.stopPropagation();
              onSelect({ type: "context", id: ctx.name, data: ctx });
            }}
            onDoubleClick={(e) => {
              e.stopPropagation();
              if (!ctx.placeholder) onDrill(ctx.name);
            }}
            className={`absolute cursor-pointer select-none rounded-xl border bg-card shadow-sm transition-all hover:border-primary ${
              ctx.placeholder ? "border-dashed topo-tint-external" : "border-border"
            } ${isSelected ? "topo-highlighted" : ""} ${isDimmed ? "topo-dimmed" : ""}`}
          >
            <div className="flex items-start justify-between gap-2 border-b border-border px-3.5 py-2.5">
              <div className="min-w-0">
                <div className="truncate font-mono text-sm font-bold">{ctx.name}</div>
                <div className="mt-0.5 truncate text-xs text-muted-foreground">
                  {ctx.placeholder ? words.placeholderContext : ctx.service}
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

            {!ctx.placeholder ? (
              <div className="space-y-2.5 p-3">
                <div>
                  <div className="mb-1 flex items-center justify-between text-xs font-medium text-muted-foreground">
                    <span>
                      {words.aggregates} ({ctx.aggregates.length})
                    </span>
                    {ctx.published.length > 0 ? (
                      <span className="text-xs text-[var(--chart-4)]">
                        ◉ {ctx.published.length} {words.published}
                      </span>
                    ) : null}
                  </div>
                  <div className="space-y-1">
                    {ctx.aggregates.map((agg) => {
                      const cmdCount = agg.commands.filter(
                        (c) => filters.systemCmds || !c.system,
                      ).length;
                      return (
                        <div
                          key={agg.name}
                          className="topo-tint-aggregate flex items-center gap-1.5 rounded-md border px-2 py-1 text-xs"
                        >
                          <span className="font-mono font-semibold">{agg.name}</span>
                          <span className="text-muted-foreground">
                            {cmdCount}C · {agg.events.length}E
                          </span>
                          {publishedSet.has(agg.name) ? (
                            <span
                              title={words.published}
                              className="topo-badge-event ml-auto rounded px-1.5 py-0.5 text-xs"
                            >
                              ◉
                            </span>
                          ) : null}
                        </div>
                      );
                    })}
                  </div>
                </div>

                {procs.length > 0 ? (
                  <div>
                    <div className="mb-1 text-xs font-medium text-muted-foreground">
                      {words.processors} ({procs.length})
                    </div>
                    <div className="flex flex-wrap gap-1">
                      {procs.map((p) => {
                        const tint =
                          p.kind === "saga"
                            ? "topo-tint-saga"
                            : p.kind === "projection"
                              ? "topo-tint-projection"
                              : "topo-tint-reactor";
                        const dot =
                          p.kind === "saga"
                            ? "bg-[var(--chart-5)]"
                            : p.kind === "projection"
                              ? "bg-[var(--chart-2)]"
                              : "bg-[var(--chart-4)]";
                        return (
                          <span
                            key={p.name}
                            className={`inline-flex items-center gap-1 rounded-md border px-2 py-0.5 font-mono text-xs ${tint}`}
                          >
                            <span className={`size-1.5 rounded-full ${dot}`} />
                            {p.name}
                          </span>
                        );
                      })}
                    </div>
                  </div>
                ) : (
                  <div className="text-xs italic text-muted-foreground">
                    {words.upstreamOnly}
                  </div>
                )}
              </div>
            ) : null}
          </div>
        );
      })}
      </div>
    </div>
  );
}
