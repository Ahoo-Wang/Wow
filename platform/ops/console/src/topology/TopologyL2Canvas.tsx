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

import { memo, useLayoutEffect, useMemo, useRef, useState } from "react";
import {
  computeL2CausalHighlight,
  hasL2Node,
  parseFullRef,
  type L2BoundaryItem,
  type L2Model,
  type TopologyRecord,
} from "./topologyGraph.ts";
import type { TopologyWords } from "./topologyWords.ts";
import type { TopologySelection } from "./types.ts";

interface Props {
  model: L2Model;
  records: readonly TopologyRecord[];
  zoom: number;
  selection: TopologySelection | null;
  collapsedAggs: ReadonlySet<string>;
  collapsedProcs?: ReadonlySet<string>;
  words: TopologyWords;
  onSelect: (sel: TopologySelection | null) => void;
  onToggleCollapseAgg: (key: string) => void;
  onToggleCollapseProc?: (key: string) => void;
  onToggleAllAggs?: (collapse: boolean) => void;
  onToggleAllProcs?: (collapse: boolean) => void;
  onJumpPeer: (contextName: string) => void;
  onLayoutChange?: (size: { w: number; h: number }) => void;
}

interface NodeRect {
  left: number;
  right: number;
  top: number;
  bottom: number;
  cx: number;
  cy: number;
}

interface EdgeGeometry {
  id: string;
  d: string;
  color: string;
  baseWidth: number;
  activeWidth: number;
  dash: string;
  marker: string;
  produces: boolean;
}

function laneCoord(min: number, max: number, index: number, slots: number): number {
  if (max <= min) return (min + max) / 2;
  const slot = index % slots;
  return min + ((slot + 0.5) / slots) * (max - min);
}

function protocolBadge(item: L2BoundaryItem, words: TopologyWords) {
  if (item.protocol === "call") {
    return (
      <span className="topo-badge-saga shrink-0 rounded px-1.5 py-0.5 text-xs">
        ⚡ {words.syncCall}
      </span>
    );
  }
  if (item.protocol === "event") {
    return (
      <span className="topo-badge-event shrink-0 rounded px-1.5 py-0.5 text-xs">
        ◉ {words.eventStream}
      </span>
    );
  }
  if (item.protocol === "receipt") {
    return (
      <span
        className={`shrink-0 rounded px-1.5 py-0.5 text-xs ${
          item.receiptKind === "committed"
            ? "topo-badge-projection"
            : "topo-badge-error"
        }`}
      >
        ↩{" "}
        {item.receiptKind === "committed"
          ? words.receiptCommitted
          : words.receiptRejected}
      </span>
    );
  }
  if (item.protocol === "schedule") {
    return (
      <span className="topo-badge-saga shrink-0 rounded px-1.5 py-0.5 text-xs">
        ⏱ {words.protoSchedule}
      </span>
    );
  }
  return (
    <span className="topo-badge-command shrink-0 rounded px-1.5 py-0.5 text-xs">
      ➤ {words.asyncDerive}
    </span>
  );
}

export const TopologyL2Canvas = memo(function TopologyL2Canvas({
  model,
  records,
  zoom,
  selection,
  collapsedAggs,
  collapsedProcs,
  words,
  onSelect,
  onToggleCollapseAgg,
  onToggleCollapseProc,
  onToggleAllAggs,
  onToggleAllProcs,
  onJumpPeer,
  onLayoutChange,
}: Props) {
  const containerRef = useRef<HTMLDivElement>(null);
  const inboundColRef = useRef<HTMLDivElement>(null);
  const frameRef = useRef<HTMLDivElement>(null);
  const aggColRef = useRef<HTMLDivElement>(null);
  const procColRef = useRef<HTMLDivElement>(null);
  const outboundColRef = useRef<HTMLDivElement>(null);
  const zoomRef = useRef(zoom);
  useLayoutEffect(() => {
    zoomRef.current = zoom;
  }, [zoom]);
  const [svgSize, setSvgSize] = useState({ w: 1200, h: 640 });
  const [edgeGeometries, setEdgeGeometries] = useState<EdgeGeometry[]>([]);

  const rawSelectedNodeId =
    selection && "l2NodeId" in selection ? selection.l2NodeId : null;
  const selectedNodeId =
    rawSelectedNodeId && hasL2Node(model, rawSelectedNodeId)
      ? rawSelectedNodeId
      : null;

  const highlight = useMemo(
    () => (selectedNodeId ? computeL2CausalHighlight(model, selectedNodeId) : null),
    [model, selectedNodeId],
  );

  const clsFor = (id: string) => {
    const sel = selectedNodeId === id ? "topo-highlighted" : "";
    const dim = highlight && !highlight.nodeSet.has(id) ? "topo-dimmed" : "";
    return `${sel} ${dim}`;
  };

  useLayoutEffect(() => {
    const container = containerRef.current;
    if (!container) return;

    const compute = () => {
      const cRect = container.getBoundingClientRect();
      const scale = zoomRef.current || 1;
      const toRel = (el: HTMLElement | null): NodeRect | null => {
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return {
          left: (r.left - cRect.left) / scale,
          right: (r.right - cRect.left) / scale,
          top: (r.top - cRect.top) / scale,
          bottom: (r.bottom - cRect.top) / scale,
          cx: (r.left + r.right - 2 * cRect.left) / (2 * scale),
          cy: (r.top + r.bottom - 2 * cRect.top) / (2 * scale),
        };
      };

      const inboundColBox = toRel(inboundColRef.current);
      const frameBox = toRel(frameRef.current);
      const aggColBox = toRel(aggColRef.current);
      const procColBox = toRel(procColRef.current);
      const outboundColBox = toRel(outboundColRef.current);

      const rectMap = new Map<string, NodeRect>();
      container.querySelectorAll<HTMLElement>("[data-l2-node]").forEach((el) => {
        const id = el.dataset.l2Node;
        const rect = toRel(el);
        if (id && rect) rectMap.set(id, rect);
      });

      const handlerToProc = new Map<string, string>();
      for (const p of model.procs) {
        for (const h of p.handlers) {
          handlerToProc.set(`hdl:${h.name}`, `proc:${p.name}`);
        }
      }

      const resolveRect = (nodeId: string): NodeRect | null => {
        const direct = rectMap.get(nodeId);
        if (direct) return direct;
        if (nodeId.startsWith("cmd:") || nodeId.startsWith("evt:")) {
          const aggName = nodeId.slice(4).split(".")[0];
          return rectMap.get(`agg:${aggName}`) ?? null;
        }
        if (nodeId.startsWith("hdl:")) {
          const procId = handlerToProc.get(nodeId);
          return procId ? (rectMap.get(procId) ?? null) : null;
        }
        return null;
      };

      const frameTop = frameBox ? frameBox.top : 96;
      const frameBottom = frameBox ? frameBox.bottom : 500;
      const inGutterMin = inboundColBox ? inboundColBox.right + 10 : 256;
      const inGutterMax = frameBox ? frameBox.left - 10 : 300;
      const innerLeftMin = frameBox ? frameBox.left + 8 : 318;
      const innerLeftMax = aggColBox ? aggColBox.left - 8 : 344;
      const midGutterMin = aggColBox ? aggColBox.right + 12 : 840;
      const midGutterMax = procColBox ? procColBox.left - 12 : 900;
      const outGutterMin = frameBox ? frameBox.right + 10 : 1210;
      const outGutterMax = outboundColBox ? outboundColBox.left - 10 : 1254;
      const innerTopMin = aggColBox ? aggColBox.top - 16 : frameTop + 72;
      const innerTopMax = aggColBox ? aggColBox.top - 4 : frameTop + 84;

      let innerLoopIdx = 0;
      let topBusIdx = 0;
      let bottomBusIdx = 0;
      const next: EdgeGeometry[] = [];

      for (const e of model.edges) {
        const a = resolveRect(e.from);
        const b = resolveRect(e.to);
        if (!a || !b || a === b) continue;

        let color = "var(--chart-1)";
        let baseWidth = 1.5;
        let activeWidth = 2.5;
        let dash = "";
        let marker = "url(#l2-arr-cmd)";

        if (e.kind === "produces") {
          color = "var(--chart-3)";
          baseWidth = 1.5;
          activeWidth = 2.4;
          marker = "url(#l2-arr-evt)";
        } else if (e.kind === "event") {
          color = "var(--chart-4)";
          marker = "url(#l2-arr-evt)";
          if (e.wildcard) dash = "6 4";
        } else if (e.kind === "call") {
          color = "var(--chart-5)";
          baseWidth = 2.2;
          activeWidth = 3.0;
          marker = "url(#l2-arr-call)";
        } else if (e.kind === "receipt") {
          color =
            e.receiptKind === "committed"
              ? "var(--chart-2)"
              : "var(--destructive)";
          dash = "6 6";
          marker =
            e.receiptKind === "committed"
              ? "url(#l2-arr-rcpt-ok)"
              : "url(#l2-arr-rcpt-rej)";
        } else if (e.kind === "schedule") {
          color = "var(--chart-5)";
          dash = "4 4";
          marker = "url(#l2-arr-call)";
        } else if (e.kind === "transform") {
          color = "var(--chart-4)";
          dash = "5 3";
          marker = "url(#l2-arr-trans)";
        }

        let d: string;
        const r = 8;

        if (e.kind === "transform") {
          const x = a.left;
          const xOut = x - 18;
          d = `M ${x} ${a.cy} C ${xOut} ${a.cy}, ${xOut} ${b.cy}, ${x} ${b.cy}`;
        } else if (e.loop === "top") {
          // Route intra-context Processor -> Command strictly inside the Bounded Context frame gutters.
          const xMid = laneCoord(midGutterMin, midGutterMax, innerLoopIdx, 5);
          const yInner = laneCoord(innerTopMin, innerTopMax, innerLoopIdx, 4);
          const xInnerLeft = laneCoord(innerLeftMin, innerLeftMax, innerLoopIdx, 5);
          innerLoopIdx++;
          d = `M ${a.left} ${a.cy} L ${xMid + r} ${a.cy} Q ${xMid} ${a.cy} ${xMid} ${a.cy - r} L ${xMid} ${yInner + r} Q ${xMid} ${yInner} ${xMid - r} ${yInner} L ${xInnerLeft + r} ${yInner} Q ${xInnerLeft} ${yInner} ${xInnerLeft} ${yInner + r} L ${xInnerLeft} ${b.cy - r} Q ${xInnerLeft} ${b.cy} ${xInnerLeft + r} ${b.cy} L ${b.left} ${b.cy}`;
        } else if (e.loop === "bottom") {
          const xInnerLeft = laneCoord(innerLeftMin, innerLeftMax, bottomBusIdx, 5);
          const yBus = frameBottom + 14 + (bottomBusIdx % 5) * 9;
          bottomBusIdx++;
          d = `M ${a.cx} ${a.bottom} L ${a.cx} ${yBus - r} Q ${a.cx} ${yBus} ${a.cx - r} ${yBus} L ${xInnerLeft + r} ${yBus} Q ${xInnerLeft} ${yBus} ${xInnerLeft} ${yBus - r} L ${xInnerLeft} ${b.cy + r} Q ${xInnerLeft} ${b.cy} ${xInnerLeft + r} ${b.cy} L ${b.left} ${b.cy}`;
        } else if (e.from.startsWith("in-evt:") || e.from.startsWith("in-rcpt:")) {
          const yBus = Math.max(12, frameTop - 14 - (topBusIdx % 6) * 9);
          const xStart = laneCoord(inGutterMin, inGutterMax, topBusIdx, 5);
          const xDrop = laneCoord(midGutterMin, midGutterMax, topBusIdx, 5);
          topBusIdx++;
          d = `M ${a.right} ${a.cy} L ${xStart - r} ${a.cy} Q ${xStart} ${a.cy} ${xStart} ${a.cy - r} L ${xStart} ${yBus + r} Q ${xStart} ${yBus} ${xStart + r} ${yBus} L ${xDrop - r} ${yBus} Q ${xDrop} ${yBus} ${xDrop} ${yBus + r} L ${xDrop} ${b.cy - r} Q ${xDrop} ${b.cy} ${xDrop + r} ${b.cy} L ${b.left} ${b.cy}`;
        } else if (
          (e.from.startsWith("evt:") || e.from.startsWith("agg:")) &&
          e.to.startsWith("out-evt:")
        ) {
          const yBus = frameBottom + 14 + (bottomBusIdx % 6) * 9;
          const xDown = laneCoord(midGutterMin, midGutterMax, bottomBusIdx, 5);
          const xRise = laneCoord(outGutterMin, outGutterMax, bottomBusIdx, 5);
          const yStart = e.from.startsWith("agg:") ? Math.min(a.bottom - 12, a.top + 22) : a.cy;
          bottomBusIdx++;
          d = `M ${a.right} ${yStart} L ${xDown - r} ${yStart} Q ${xDown} ${yStart} ${xDown} ${yStart + r} L ${xDown} ${yBus - r} Q ${xDown} ${yBus} ${xDown + r} ${yBus} L ${xRise - r} ${yBus} Q ${xRise} ${yBus} ${xRise} ${yBus - r} L ${xRise} ${b.cy + r} Q ${xRise} ${b.cy} ${xRise + r} ${b.cy} L ${b.left} ${b.cy}`;
        } else {
          const x1 = a.right;
          const y1 =
            e.wildcard && e.from.startsWith("agg:")
              ? Math.min(a.bottom - 12, a.top + 22)
              : a.cy;
          const x2 = b.left;
          const y2 = b.cy;
          const dx = Math.max(20, Math.abs(x2 - x1) * 0.46);
          d = `M ${x1} ${y1} C ${x1 + dx} ${y1}, ${x2 - dx} ${y2}, ${x2} ${y2}`;
        }

        next.push({
          id: e.id,
          d,
          color,
          baseWidth,
          activeWidth,
          dash,
          marker,
          produces: e.kind === "produces",
        });
      }

      const nextW = Math.max(container.scrollWidth, container.offsetWidth) || 1200;
      const nextH = Math.max(container.scrollHeight, container.offsetHeight) || 640;
      setSvgSize((prev) =>
        prev.w === nextW && prev.h === nextH ? prev : { w: nextW, h: nextH },
      );
      setEdgeGeometries(next);
      onLayoutChange?.({ w: nextW, h: nextH });
    };

    compute();

    if (typeof ResizeObserver === "undefined") return;
    let rafId: number | null = null;
    const scheduleCompute = () => {
      if (rafId !== null) return;
      rafId = requestAnimationFrame(() => {
        rafId = null;
        compute();
      });
    };
    const observer = new ResizeObserver(scheduleCompute);
    observer.observe(container);
    if (frameRef.current) observer.observe(frameRef.current);
    return () => {
      if (rafId !== null) cancelAnimationFrame(rafId);
      observer.disconnect();
    };
  }, [model, collapsedAggs, collapsedProcs, onLayoutChange]);

  const dense = edgeGeometries.length > 24;

  const knownContexts = useMemo(
    () => new Set(records.filter((r) => !r.placeholder).map((r) => r.name)),
    [records],
  );

  return (
    <div
      style={{
        width: Math.ceil(svgSize.w * zoom),
        height: Math.ceil(svgSize.h * zoom),
      }}
      className="relative"
    >
      <div
        ref={containerRef}
        style={{ transform: `scale(${zoom})`, transformOrigin: "0 0" }}
        className="relative inline-block w-max px-2 pt-12 pb-8"
        data-testid="topology-l2-canvas"
      >
      <svg
        width={svgSize.w}
        height={svgSize.h}
        className="pointer-events-none absolute inset-0 z-10 overflow-visible"
      >
        <defs>
          <marker
            id="l2-arr-cmd"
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
            id="l2-arr-evt"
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
            id="l2-arr-call"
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
            id="l2-arr-rcpt-ok"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--chart-2)" />
          </marker>
          <marker
            id="l2-arr-rcpt-rej"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--destructive)" />
          </marker>
          <marker
            id="l2-arr-trans"
            viewBox="0 0 10 10"
            refX="8"
            refY="5"
            markerWidth="6"
            markerHeight="6"
            orient="auto-start-reverse"
          >
            <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="var(--chart-4)" />
          </marker>
        </defs>
        <g>
          {edgeGeometries.map((edge) => {
            const active = highlight ? highlight.edgeSet.has(edge.id) : false;
            const dimmed = Boolean(highlight && !active);
            const width = active ? edge.activeWidth : edge.baseWidth;
            const animateFlow = (!dense || active) && !dimmed;
            const flowState = `${active ? "topo-edge-flow-active" : ""} ${dimmed ? "topo-edge-flow-paused" : ""}`;
            const groupCls = dimmed
              ? "topo-dimmed-edge"
              : dense && !highlight && !edge.produces
                ? "topo-edge-dense"
                : undefined;
            return (
              <g key={edge.id} className={groupCls}>
                {edge.dash ? (
                  <path
                    d={edge.d}
                    fill="none"
                    stroke={edge.color}
                    strokeWidth={width}
                    strokeDasharray={edge.dash}
                    strokeLinecap="round"
                    markerEnd={edge.marker}
                    className={
                      animateFlow ? `topo-edge-dash-flow ${flowState}` : undefined
                    }
                  />
                ) : (
                  <>
                    <path
                      d={edge.d}
                      fill="none"
                      stroke={edge.color}
                      strokeWidth={width}
                      markerEnd={edge.marker}
                      className={`topo-edge-base ${active ? "topo-edge-base-active" : ""}`}
                    />
                    {animateFlow ? (
                      <path
                        d={edge.d}
                        fill="none"
                        stroke={edge.color}
                        strokeWidth={active ? width + 0.6 : width + 0.3}
                        strokeLinecap="round"
                        className={`topo-edge-flow ${flowState}`}
                      />
                    ) : null}
                  </>
                )}
              </g>
            );
          })}
        </g>
      </svg>

      <div className="relative flex items-start gap-16">
        {/* LEFT OUTSIDE: INBOUND GROUPED BY PEER CONTEXT */}
        <div ref={inboundColRef} className="relative z-20 w-64 shrink-0 space-y-2.5 pt-10">
          <div>
            <div className="text-xs font-semibold text-foreground">
              {words.inboundTitle}
            </div>
            <div className="text-xs text-muted-foreground">{words.inboundSub}</div>
          </div>
          {model.inboundGroups.length > 0 ? (
            <div className="space-y-2.5">
              {model.inboundGroups.map((grp) => (
                <div
                  key={grp.id}
                  data-l2-node={grp.id}
                  onClick={(e) => {
                    e.stopPropagation();
                    onSelect({
                      type: "inboundGroup",
                      id: grp.id,
                      l2NodeId: grp.id,
                      context: model.ctx.name,
                      data: grp,
                    });
                  }}
                  className={`topo-tint-external cursor-pointer space-y-2 rounded-xl border border-dashed p-2.5 transition-all hover:border-primary ${clsFor(grp.id)}`}
                >
                  <div className="flex items-center justify-between gap-2 border-b border-border pb-1.5">
                    <span className="truncate font-mono text-xs font-bold">
                      {grp.peerContext}
                    </span>
                    {knownContexts.has(grp.peerContext) ? (
                      <button
                        type="button"
                        title={words.jumpPeer}
                        onClick={(e) => {
                          e.stopPropagation();
                          onJumpPeer(grp.peerContext);
                        }}
                        className="shrink-0 rounded bg-secondary px-1.5 py-0.5 text-xs font-medium text-secondary-foreground hover:bg-primary hover:text-primary-foreground"
                      >
                        →
                      </button>
                    ) : null}
                  </div>
                  <div className="space-y-1.5">
                    {grp.items.map((item) => (
                      <div
                        key={item.id}
                        data-l2-node={item.id}
                        onClick={(e) => {
                          e.stopPropagation();
                          onSelect({
                            type: "inbound",
                            id: item.id,
                            l2NodeId: item.id,
                            context: model.ctx.name,
                            data: item,
                          });
                        }}
                        className={`cursor-pointer rounded-md border border-border bg-card/90 px-2.5 py-1.5 transition-all hover:border-primary ${clsFor(item.id)}`}
                      >
                        <div className="flex items-center justify-between gap-1.5">
                          <span
                            title={item.primaryText}
                            className="truncate font-mono text-xs font-semibold"
                          >
                            {item.primaryText}
                          </span>
                          {protocolBadge(item, words)}
                        </div>
                        <div
                          title={item.secondaryText}
                          className="mt-0.5 truncate font-mono text-xs text-muted-foreground"
                        >
                          {item.secondaryText}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              ))}
            </div>
          ) : (
            <div className="rounded-lg border border-dashed border-border p-3 text-xs text-muted-foreground">
              {words.noInbound}
            </div>
          )}
        </div>

        {/* CENTER: BOUNDED CONTEXT FRAME */}
        <div
          ref={frameRef}
          className="rounded-2xl border-2 border-border bg-card/80 p-4 shadow-sm"
        >
          <div className="relative z-20 mb-3 flex items-center justify-between gap-4 border-b border-border pb-3">
            <div>
              <div className="flex items-center gap-2">
                <span className="rounded-md bg-primary px-2 py-0.5 text-xs font-semibold text-primary-foreground">
                  {words.boundedContextKicker}
                </span>
                <span className="font-mono text-base font-bold">
                  {model.ctx.name}
                </span>
                <span className="text-xs text-muted-foreground">
                  ({model.ctx.service})
                </span>
              </div>
              {model.ctx.description ? (
                <p className="mt-1 text-xs text-muted-foreground">
                  {model.ctx.description}
                </p>
              ) : null}
            </div>
            <div className="flex shrink-0 items-center gap-2 text-xs">
              <span className="rounded-md border border-border bg-background px-2 py-1">
                {model.ctx.aggregates.length} {words.aggregates}
              </span>
              <span className="rounded-md border border-border bg-background px-2 py-1">
                {model.procs.length} {words.processors}
              </span>
            </div>
          </div>

          {/* 2-COLUMN COMPACT FLOW: Aggregates (Commands -> Events inside) | Processors */}
          <div className="flex items-start gap-20 pt-4 pl-7">
            {/* Col 1: Composite Aggregates */}
            <div ref={aggColRef} className="shrink-0 space-y-2.5">
              <div className="relative z-20 flex items-center justify-between gap-3 text-xs font-semibold text-[var(--chart-3)]">
                <span>
                  {words.colAggregates}{" "}
                  <span className="font-normal text-muted-foreground">
                    ({words.colCommands} → {words.colEvents})
                  </span>
                </span>
                {onToggleAllAggs && model.aggregates.length > 1 ? (
                  <button
                    type="button"
                    onClick={(e) => {
                      e.stopPropagation();
                      const allCollapsed = model.aggregates.every((a) =>
                        collapsedAggs.has(`${model.ctx.name}.${a.agg.name}`),
                      );
                      onToggleAllAggs(!allCollapsed);
                    }}
                    className="rounded border border-border bg-card px-2 py-0.5 font-normal text-muted-foreground hover:bg-accent hover:text-foreground"
                  >
                    {model.aggregates.every((a) =>
                      collapsedAggs.has(`${model.ctx.name}.${a.agg.name}`),
                    )
                      ? words.expandAll
                      : words.collapseAll}
                  </button>
                ) : null}
              </div>
              {model.aggregates.map((a) => {
                const collapseKey = `${model.ctx.name}.${a.agg.name}`;
                const isCollapsed = collapsedAggs.has(collapseKey);
                const aggCmds = model.commands.filter(
                  (c) => c.aggName === a.agg.name,
                );
                const aggEvts = model.events.filter(
                  (e) => e.aggName === a.agg.name,
                );

                return (
                  <div
                    key={a.id}
                    data-l2-node={a.id}
                    onClick={(e) => {
                      e.stopPropagation();
                      onSelect({
                        type: "aggregate",
                        id: a.id,
                        l2NodeId: a.id,
                        context: model.ctx.name,
                        data: a,
                      });
                    }}
                    className={`topo-tint-aggregate cursor-pointer rounded-xl border-2 shadow-sm transition-all hover:border-primary ${clsFor(a.id)}`}
                  >
                    <div
                      className={`relative z-20 flex items-center justify-between gap-3 px-3.5 py-2.5 ${
                        isCollapsed ? "" : "border-b border-border"
                      }`}
                    >
                      <div className="min-w-0">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="topo-badge-aggregate rounded px-1.5 py-0.5 text-xs font-semibold">
                            {words.aggregateKicker}
                          </span>
                          <span className="font-mono text-sm font-bold">
                            {a.agg.name}
                          </span>
                          {a.published ? (
                            <span
                              title={a.topic ?? ""}
                              className="topo-badge-event rounded px-1.5 py-0.5 text-xs"
                            >
                              ◉ {words.published}
                            </span>
                          ) : null}
                          {a.agg.schedules.length > 0 ? (
                            <span className="topo-badge-saga rounded px-1.5 py-0.5 text-xs">
                              ⏱ {words.selfSchedule}
                            </span>
                          ) : null}
                        </div>
                        {a.agg.description ? (
                          <p className="mt-0.5 max-w-md truncate text-xs text-muted-foreground">
                            {a.agg.description}
                          </p>
                        ) : null}
                      </div>
                      <div className="flex shrink-0 items-center gap-1.5">
                        <span className="rounded border border-border bg-card px-1.5 py-0.5 font-mono text-xs">
                          {aggCmds.length}C · {aggEvts.length}E
                        </span>
                        <button
                          type="button"
                          aria-label={
                            isCollapsed ? words.expandAgg : words.collapseAgg
                          }
                          onClick={(e) => {
                            e.stopPropagation();
                            onToggleCollapseAgg(collapseKey);
                          }}
                          className="flex size-6 items-center justify-center rounded-md border border-border bg-card font-mono text-xs hover:bg-accent"
                        >
                          {isCollapsed ? "▸" : "▾"}
                        </button>
                      </div>
                    </div>

                    {!isCollapsed ? (
                      <div className="rounded-b-[10px] bg-card/55 p-2.5">
                        <div className="flex items-start gap-12">
                          <div className="relative z-20 w-60 shrink-0 space-y-1.5">
                            <div className="flex items-center justify-between text-xs font-semibold text-[var(--chart-1)]">
                              <span>{words.colCommands}</span>
                              <span className="font-mono text-muted-foreground">
                                {aggCmds.length}
                              </span>
                            </div>
                            {aggCmds.map((c) => (
                              <div
                                key={c.id}
                                data-l2-node={c.id}
                                onClick={(e) => {
                                  e.stopPropagation();
                                  onSelect({
                                    type: "command",
                                    id: c.id,
                                    l2NodeId: c.id,
                                    context: model.ctx.name,
                                    data: c,
                                  });
                                }}
                                className={`cursor-pointer rounded-lg border px-2.5 py-1.5 transition-all hover:border-primary ${
                                  c.cmd.mounted
                                    ? "topo-tint-reactor border-dashed"
                                    : "topo-tint-command"
                                } ${clsFor(c.id)}`}
                              >
                                <div className="flex items-center justify-between gap-1.5">
                                  <span
                                    title={c.cmd.name}
                                    className="truncate font-mono text-xs font-semibold"
                                  >
                                    {c.cmd.name}
                                  </span>
                                  <div className="flex shrink-0 items-center gap-1">
                                    {c.cmd.creation === "required" ? (
                                      <span className="topo-badge-projection rounded px-1.5 py-0.5 text-xs">
                                        {words.creationReq}
                                      </span>
                                    ) : null}
                                    {c.cmd.creation === "allowed" ? (
                                      <span className="topo-badge-projection rounded px-1.5 py-0.5 text-xs">
                                        {words.creationAllow}
                                      </span>
                                    ) : null}
                                    {c.cmd.internal ? (
                                      <span
                                        title={words.internalOnly}
                                        className="rounded bg-secondary px-1.5 py-0.5 text-xs text-secondary-foreground"
                                      >
                                        🔒
                                      </span>
                                    ) : null}
                                    {c.cmd.mounted ? (
                                      <span
                                        title={words.mountedTransform}
                                        className="topo-badge-reactor rounded px-1.5 py-0.5 text-xs"
                                      >
                                        ↪
                                      </span>
                                    ) : null}
                                    {c.cmd.system ? (
                                      <span className="rounded bg-secondary px-1.5 py-0.5 text-xs text-muted-foreground">
                                        {words.systemBadge}
                                      </span>
                                    ) : null}
                                  </div>
                                </div>
                              </div>
                            ))}
                          </div>

                          <div className="relative z-20 w-60 shrink-0 space-y-1.5">
                            <div className="flex items-center justify-between text-xs font-semibold text-[var(--chart-4)]">
                              <span>{words.colEvents}</span>
                              <span className="font-mono text-muted-foreground">
                                {aggEvts.length}
                              </span>
                            </div>
                            {aggEvts.map((ev) => (
                              <div
                                key={ev.id}
                                data-l2-node={ev.id}
                                onClick={(e) => {
                                  e.stopPropagation();
                                  onSelect({
                                    type: "event",
                                    id: ev.id,
                                    l2NodeId: ev.id,
                                    context: model.ctx.name,
                                    data: ev,
                                  });
                                }}
                                className={`topo-tint-event cursor-pointer rounded-lg border px-2.5 py-1.5 transition-all hover:border-primary ${clsFor(ev.id)}`}
                              >
                                <div className="flex items-center justify-between gap-1.5">
                                  <span
                                    title={ev.evt.name}
                                    className="truncate font-mono text-xs font-semibold"
                                  >
                                    {ev.evt.name}
                                  </span>
                                  <div className="flex shrink-0 items-center gap-1">
                                    {ev.published ? (
                                      <span
                                        title={words.published}
                                        className="text-xs text-[var(--chart-4)]"
                                      >
                                        ◉
                                      </span>
                                    ) : null}
                                    <span className="font-mono text-xs text-muted-foreground">
                                      v{ev.evt.revision}
                                    </span>
                                  </div>
                                </div>
                              </div>
                            ))}
                          </div>
                        </div>
                      </div>
                    ) : null}
                  </div>
                );
              })}
            </div>

            {/* Col 2: Processors (SAGA / Projection / Reactor) */}
            <div ref={procColRef} className="relative z-20 w-72 shrink-0 space-y-2">
              <div className="flex items-center justify-between gap-2 text-xs font-semibold text-[var(--chart-5)]">
                <span>{words.colProcessors}</span>
                {onToggleAllProcs && model.procs.length > 1 ? (
                  <button
                    type="button"
                    onClick={(e) => {
                      e.stopPropagation();
                      const allCollapsed = model.procs.every((p) =>
                        collapsedProcs?.has(`${model.ctx.name}.${p.name}`),
                      );
                      onToggleAllProcs(!allCollapsed);
                    }}
                    className="shrink-0 rounded border border-border bg-card px-2 py-0.5 font-normal text-muted-foreground hover:bg-accent hover:text-foreground"
                  >
                    {model.procs.every((p) =>
                      collapsedProcs?.has(`${model.ctx.name}.${p.name}`),
                    )
                      ? words.expandAll
                      : words.collapseAll}
                  </button>
                ) : null}
              </div>
              {model.procs.length > 0 ? (
                model.procs.map((p) => {
                  const procId = `proc:${p.name}`;
                  const procKey = `${model.ctx.name}.${p.name}`;
                  const procCollapsed = Boolean(collapsedProcs?.has(procKey));
                  const tint =
                    p.kind === "saga"
                      ? "topo-tint-saga"
                      : p.kind === "projection"
                        ? "topo-tint-projection"
                        : "topo-tint-reactor";
                  const badge =
                    p.kind === "saga"
                      ? "topo-badge-saga"
                      : p.kind === "projection"
                        ? "topo-badge-projection"
                        : "topo-badge-reactor";

                  return (
                    <div
                      key={procId}
                      data-l2-node={procId}
                      onClick={(e) => {
                        e.stopPropagation();
                        onSelect({
                          type: "processor",
                          id: procId,
                          l2NodeId: procId,
                          context: model.ctx.name,
                          data: p,
                        });
                      }}
                      className={`cursor-pointer rounded-xl border p-2.5 transition-all hover:border-primary ${tint} ${clsFor(procId)}`}
                    >
                      <div
                        className={`flex items-center justify-between gap-1.5 ${
                          procCollapsed ? "" : "mb-1.5"
                        }`}
                      >
                        <span
                          title={p.name}
                          className="min-w-0 flex-1 truncate font-mono text-xs font-bold"
                        >
                          {p.name}
                        </span>
                        <span
                          className={`shrink-0 rounded px-1.5 py-0.5 text-xs font-semibold uppercase ${badge}`}
                        >
                          {p.kind}
                        </span>
                        {onToggleCollapseProc ? (
                          <button
                            type="button"
                            aria-label={procCollapsed ? words.expandProc : words.collapseProc}
                            title={procCollapsed ? words.expandProc : words.collapseProc}
                            onClick={(e) => {
                              e.stopPropagation();
                              onToggleCollapseProc(procKey);
                            }}
                            className="flex size-5 shrink-0 items-center justify-center rounded border border-border bg-card font-mono text-xs hover:bg-accent"
                          >
                            {procCollapsed ? "▸" : "▾"}
                          </button>
                        ) : null}
                      </div>
                      {!procCollapsed ? (
                      <div className="space-y-1">
                        {p.handlers.map((h) => {
                          const hdlId = `hdl:${h.name}`;
                          const outCmds = [...h.derives, ...h.calls, ...h.schedules].map(
                            (c) => parseFullRef(c).name,
                          );
                          return (
                            <div
                              key={hdlId}
                              data-l2-node={hdlId}
                              onClick={(e) => {
                                e.stopPropagation();
                                onSelect({
                                  type: "handler",
                                  id: hdlId,
                                  l2NodeId: hdlId,
                                  context: model.ctx.name,
                                  data: { processor: p, handler: h },
                                });
                              }}
                              className={`cursor-pointer rounded-md border border-border bg-card/90 px-2 py-1.5 transition-all hover:border-primary ${clsFor(hdlId)}`}
                            >
                              <div className="truncate font-mono text-xs font-medium">
                                {h.fn}()
                              </div>
                              <div className="mt-0.5 flex flex-wrap items-center gap-1 text-xs">
                                {h.job ? (
                                  <span className="topo-badge-saga rounded px-1.5 py-0.5">
                                    ⏱ {h.job.cron}
                                  </span>
                                ) : null}
                                {h.committed ? (
                                  <span className="topo-badge-projection rounded px-1.5 py-0.5">
                                    ✓ @OnCommitted
                                  </span>
                                ) : null}
                                {h.rejected ? (
                                  <span className="topo-badge-error rounded px-1.5 py-0.5">
                                    ✕ @OnRejected
                                  </span>
                                ) : null}
                                {h.source.context && !h.job ? (
                                  <span className="truncate text-muted-foreground">
                                    ←{" "}
                                    {h.source.context !== model.ctx.name
                                      ? `${h.source.context}: `
                                      : ""}
                                    {h.source.events.length
                                      ? h.source.events.join(", ")
                                      : words.allEvents}
                                  </span>
                                ) : null}
                              </div>
                              {outCmds.length > 0 ? (
                                <div className="mt-0.5 truncate font-mono text-xs text-[var(--chart-1)]">
                                  {h.calls.length > 0
                                    ? "⚡"
                                    : h.derives.length > 0
                                      ? "➤"
                                      : "⏱"}{" "}
                                  {outCmds.join(", ")}
                                </div>
                              ) : null}
                            </div>
                          );
                        })}
                      </div>
                      ) : (
                        <div className="mt-0.5 font-mono text-xs text-muted-foreground">
                          {p.handlers.length} {words.handlersHeading}
                        </div>
                      )}
                    </div>
                  );
                })
              ) : (
                <div className="rounded-lg border border-dashed border-border p-3 text-xs text-muted-foreground">
                  {words.noSubscriptions}
                </div>
              )}
            </div>
          </div>
        </div>

        {/* RIGHT OUTSIDE: OUTBOUND GROUPED BY PEER CONTEXT */}
        <div ref={outboundColRef} className="relative z-20 w-64 shrink-0 space-y-2.5 pt-10">
          <div>
            <div className="text-xs font-semibold text-foreground">
              {words.outboundTitle}
            </div>
            <div className="text-xs text-muted-foreground">
              {words.outboundSub}
            </div>
          </div>
          {model.outboundGroups.length > 0 ? (
            <div className="space-y-2.5">
              {model.outboundGroups.map((grp) => (
                <div
                  key={grp.id}
                  data-l2-node={grp.id}
                  onClick={(e) => {
                    e.stopPropagation();
                    onSelect({
                      type: "outboundGroup",
                      id: grp.id,
                      l2NodeId: grp.id,
                      context: model.ctx.name,
                      data: grp,
                    });
                  }}
                  className={`topo-tint-external cursor-pointer space-y-2 rounded-xl border border-dashed p-2.5 transition-all hover:border-primary ${clsFor(grp.id)}`}
                >
                  <div className="flex items-center justify-between gap-2 border-b border-border pb-1.5">
                    <span className="truncate font-mono text-xs font-bold">
                      {grp.peerContext}
                    </span>
                    {knownContexts.has(grp.peerContext) ? (
                      <button
                        type="button"
                        title={words.jumpPeer}
                        onClick={(e) => {
                          e.stopPropagation();
                          onJumpPeer(grp.peerContext);
                        }}
                        className="shrink-0 rounded bg-secondary px-1.5 py-0.5 text-xs font-medium text-secondary-foreground hover:bg-primary hover:text-primary-foreground"
                      >
                        →
                      </button>
                    ) : null}
                  </div>
                  <div className="space-y-1.5">
                    {grp.items.map((item) => (
                      <div
                        key={item.id}
                        data-l2-node={item.id}
                        onClick={(e) => {
                          e.stopPropagation();
                          onSelect({
                            type: "outbound",
                            id: item.id,
                            l2NodeId: item.id,
                            context: model.ctx.name,
                            data: item,
                          });
                        }}
                        className={`cursor-pointer rounded-md border border-border bg-card/90 px-2.5 py-1.5 transition-all hover:border-primary ${clsFor(item.id)}`}
                      >
                        <div className="flex items-center justify-between gap-1.5">
                          <span
                            title={item.primaryText}
                            className="truncate font-mono text-xs font-semibold"
                          >
                            {item.primaryText}
                          </span>
                          {protocolBadge(item, words)}
                        </div>
                        <div
                          title={item.secondaryText}
                          className="mt-0.5 truncate font-mono text-xs text-muted-foreground"
                        >
                          {item.secondaryText}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              ))}
            </div>
          ) : (
            <div className="rounded-lg border border-dashed border-border p-3 text-xs text-muted-foreground">
              {words.noOutbound}
            </div>
          )}
        </div>
      </div>
      </div>
    </div>
  );
});
