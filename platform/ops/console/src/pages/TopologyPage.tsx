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
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ChangeEvent,
  type MouseEvent as ReactMouseEvent,
} from "react";
import {
  ChevronDown,
  Maximize,
  Maximize2,
  Minimize,
  RefreshCw,
  SlidersHorizontal,
  Upload,
  X,
} from "lucide-react";
import { CallerGate } from "@/app/CallerGate.tsx";
import { useServices } from "@/app/services.tsx";
import {
  Alert,
  AlertDescription,
  AlertTitle,
  Button,
} from "@ahoo-wang/wow-console-kit/ui";
import { useI18n } from "@/i18n.tsx";
import { callerKey, isOperator, type OpsCaller } from "@/services/caller.ts";
import { TopologyInspector } from "@/topology/TopologyInspector.tsx";
import { TopologyL1Canvas } from "@/topology/TopologyL1Canvas.tsx";
import { TopologyL2Canvas } from "@/topology/TopologyL2Canvas.tsx";
import {
  buildCrossContextLinks,
  buildL2Model,
  buildSearchIndex,
  DEFAULT_FILTERS,
  groupCrossLinks,
  groupProcessors,
  hasL2Node,
  isProcessorVisible,
  isProtocolVisible,
  parseManifestJson,
  withPlaceholderContexts,
  type CrossContextLink,
  type L2Model,
  type TopologyFilters,
  type TopologyRecord,
} from "@/topology/topologyGraph.ts";
import { TOPOLOGY_WORDS } from "@/topology/topologyWords.ts";
import { useTopologyRead } from "@/topology/useTopologyRead.ts";
import type { TopologySelection } from "@/topology/types.ts";
import { problemText } from "@/views/parkedCommands.ts";

interface TopologyError {
  kind: "load" | "remove" | "import";
  detail: string | null;
}

function isSelectionVisible(
  sel: TopologySelection | null,
  level: "L1" | "L2",
  records: readonly TopologyRecord[],
  crossLinks: readonly CrossContextLink[],
  filters: TopologyFilters,
  l2Model: L2Model | null,
): boolean {
  if (!sel) return true;
  if (level === "L1") {
    if (sel.type === "context") {
      return records.some((r) => r.name === sel.id);
    }
    if (sel.type === "l1Edge") {
      const visible = crossLinks.filter(
        (l) =>
          isProcessorVisible(l.processorKind, filters) &&
          isProtocolVisible(l.protocol, filters),
      );
      return groupCrossLinks(visible).some((g) => g.id === sel.id);
    }
    return false;
  }
  if (!l2Model || !("l2NodeId" in sel)) return false;
  return hasL2Node(l2Model, sel.l2NodeId);
}

function TopologyWorkbench({ caller }: { caller: OpsCaller }) {
  const { locale } = useI18n();
  const words = TOPOLOGY_WORDS[locale];
  const { topology } = useServices();

  const [importedRecords, setImportedRecords] = useState<TopologyRecord[] | null>(
    null,
  );
  const [error, setError] = useState<TopologyError | null>(null);
  const loadFailed = useCallback(
    (detail: string | null) =>
      setError(detail === null ? null : { kind: "load", detail }),
    [],
  );
  const {
    records: serverRecords,
    reads: serverReads,
    readsUnavailable,
    cut: serverCut,
    loading,
    load,
    mountedRef,
  } = useTopologyRead(topology, loadFailed);
  const readByContext = useMemo(
    () =>
      importedRecords !== null || (serverReads.length === 0 && !readsUnavailable)
        ? null
        : new Map(serverReads.map((read) => [read.context, read])),
    [importedRecords, serverReads, readsUnavailable],
  );
  const failingReads = useMemo(
    () =>
      importedRecords !== null
        ? []
        : serverReads.filter((read) => read.failure !== null),
    [importedRecords, serverReads],
  );
  const showReadsUnavailable = importedRecords === null && readsUnavailable;
  const [removing, setRemoving] = useState(false);

  const [level, setLevel] = useState<"L1" | "L2">("L1");
  const [activeContext, setActiveContext] = useState<string | null>(null);
  const [selection, setSelection] = useState<TopologySelection | null>(null);
  const [filters, setFilters] = useState<TopologyFilters>(DEFAULT_FILTERS);
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [mobileInspectorOpen, setMobileInspectorOpen] = useState(false);
  const [collapsedAggs, setCollapsedAggs] = useState<Set<string>>(() => new Set());
  const [collapsedProcs, setCollapsedProcs] = useState<Set<string>>(() => new Set());
  const [initializedL2Ctxs, setInitializedL2Ctxs] = useState<Set<string>>(
    () => new Set(),
  );
  const [zoom, setZoom] = useState(1);
  const [fullscreen, setFullscreen] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchOpen, setSearchOpen] = useState(false);
  const [ctxMenuOpen, setCtxMenuOpen] = useState(false);
  const [ctxFilter, setCtxFilter] = useState("");
  const [ctxStripWidth, setCtxStripWidth] = useState(0);

  const fileInputRef = useRef<HTMLInputElement>(null);
  const searchBoxRef = useRef<HTMLDivElement>(null);
  const ctxMenuRef = useRef<HTMLDivElement>(null);
  const ctxStripRef = useRef<HTMLDivElement>(null);
  const canvasScrollRef = useRef<HTMLElement>(null);
  const contentSizeRef = useRef<{ w: number; h: number }>({ w: 0, h: 0 });
  const panCleanupRef = useRef<(() => void) | null>(null);
  const suppressCanvasClickRef = useRef(false);
  const autoFitKeyRef = useRef<string | null>(null);
  const autoFitPassesRef = useRef(0);
  const manualZoomRef = useRef(false);
  useEffect(() => {
    if (!searchOpen && !ctxMenuOpen) return;
    const handlePointerDown = (event: MouseEvent) => {
      if (
        searchOpen &&
        searchBoxRef.current &&
        !searchBoxRef.current.contains(event.target as Node)
      ) {
        setSearchOpen(false);
      }
      if (
        ctxMenuOpen &&
        ctxMenuRef.current &&
        !ctxMenuRef.current.contains(event.target as Node)
      ) {
        setCtxMenuOpen(false);
      }
    };
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setSearchOpen(false);
        setCtxMenuOpen(false);
      }
    };
    document.addEventListener("mousedown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("mousedown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [searchOpen, ctxMenuOpen]);

  const baseRecords = importedRecords ?? serverRecords;
  // How many contexts a cut read holds, which the map, the inspector and search say they are the first of.
  const cutAt =
    importedRecords === null && serverCut ? serverRecords.length : null;
  const ofFirst =
    cutAt === null ? null : words.ofFirst.replace("{count}", String(cutAt));
  const crossLinks = useMemo(
    () => buildCrossContextLinks(baseRecords),
    [baseRecords],
  );
  const records = useMemo(
    () => withPlaceholderContexts(baseRecords, crossLinks),
    [baseRecords, crossLinks],
  );
  const realRecords = useMemo(
    () => records.filter((r) => !r.placeholder),
    [records],
  );

  const resolvedContext = useMemo(() => {
    if (activeContext && realRecords.some((r) => r.name === activeContext)) {
      return activeContext;
    }
    return realRecords[0]?.name ?? null;
  }, [activeContext, realRecords]);

  // Reset scroll and manual-zoom lock whenever switching between L1/L2 or jumping to another context.
  useEffect(() => {
    manualZoomRef.current = false;
    autoFitPassesRef.current = 0;
    const el = canvasScrollRef.current;
    if (el && typeof el.scrollTo === "function") {
      el.scrollTo({ top: 0, left: 0 });
    }
  }, [level, resolvedContext]);

  // Ctrl / Cmd + mouse wheel (and trackpad pinch) zooms smoothly around the cursor.
  useEffect(() => {
    const scroller = canvasScrollRef.current;
    if (!scroller) return;
    const handleWheel = (event: WheelEvent) => {
      if ((!event.ctrlKey && !event.metaKey) || event.deltaY === 0) return;
      event.preventDefault();
      manualZoomRef.current = true;
      const step = event.deltaY < 0 ? 0.1 : -0.1;
      setZoom((prev) => {
        const next = Math.min(1.6, Math.max(0.25, +(prev + step).toFixed(2)));
        if (next === prev) return prev;
        const rect = scroller.getBoundingClientRect();
        const mouseX = event.clientX - rect.left;
        const mouseY = event.clientY - rect.top;
        const ratio = next / prev;
        requestAnimationFrame(() => {
          scroller.scrollLeft = (scroller.scrollLeft + mouseX) * ratio - mouseX;
          scroller.scrollTop = (scroller.scrollTop + mouseY) * ratio - mouseY;
        });
        return next;
      });
    };
    scroller.addEventListener("wheel", handleWheel, { passive: false });
    return () => scroller.removeEventListener("wheel", handleWheel);
  }, []);

  // Exit fullscreen on Escape (after any open search/context dropdown has closed).
  useEffect(() => {
    if (!fullscreen) return;
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape" && !searchOpen && !ctxMenuOpen) {
        setFullscreen(false);
      }
    };
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [fullscreen, searchOpen, ctxMenuOpen]);

  // Expand to fill the viewport (`fixed inset-0 z-40`) rather than calling the
  // browser's native Fullscreen API: native top-layer fullscreen intercepts top-edge
  // pointer events on macOS/Chrome, exits on OS file pickers (`Import Manifest`),
  // and hides `document.body`-portaled menus behind the top layer.
  const toggleFullscreen = useCallback(() => {
    setFullscreen((v) => !v);
  }, []);

  const fitCanvas = useCallback(() => {
    manualZoomRef.current = true;
    const scroller = canvasScrollRef.current;
    const { w, h } = contentSizeRef.current;
    if (!scroller || w <= 0 || h <= 0) return;
    const vw = scroller.clientWidth;
    const vh = scroller.clientHeight;
    if (vw <= 0 || vh <= 0) return;
    const scaleX = (vw - 48) / w;
    const scaleY = (vh - 96) / h;
    const nextZoom = Math.min(1, Math.max(0.25, Math.floor(Math.min(scaleX, scaleY) * 20) / 20));
    setZoom(nextZoom);
    if (typeof scroller.scrollTo === "function") {
      scroller.scrollTo({ top: 0, left: 0 });
    }
  }, []);

  const handleLayoutChange = useCallback(
    (size: { w: number; h: number }) => {
      contentSizeRef.current = size;
      if (manualZoomRef.current) return;
      const fitKey = `${level}:${resolvedContext ?? ""}:${realRecords.length}`;
      if (autoFitKeyRef.current !== fitKey) {
        autoFitKeyRef.current = fitKey;
        autoFitPassesRef.current = 0;
      }
      // Allow up to 2 passes so auto-fit settles on real measured card heights (not just initial estimates).
      if (autoFitPassesRef.current >= 2) return;
      const scroller = canvasScrollRef.current;
      if (!scroller || scroller.clientWidth <= 0 || scroller.clientHeight <= 0) return;
      autoFitPassesRef.current += 1;
      const scaleX = (scroller.clientWidth - 32) / size.w;
      const scaleY = (scroller.clientHeight - 72) / size.h;
      const rawFit = Math.min(scaleX, scaleY);
      if (rawFit < 1) {
        const minAuto = level === "L1" ? 0.35 : 0.55;
        const nextZoom = Math.min(
          1,
          Math.max(minAuto, Math.floor(rawFit * 20) / 20),
        );
        setZoom(nextZoom);
      } else {
        setZoom(1);
      }
    },
    [level, resolvedContext, realRecords.length],
  );

  const handleCanvasMouseDown = (event: ReactMouseEvent<HTMLElement>) => {
    if (event.button !== 0) return;
    const target = event.target as HTMLElement | null;
    if (
      target?.closest(
        "button, input, a, [data-l1-ctx], [data-l2-node], svg g.cursor-pointer",
      )
    ) {
      return;
    }
    const scroller = canvasScrollRef.current;
    if (!scroller) return;
    panCleanupRef.current?.();
    const startX = event.clientX;
    const startY = event.clientY;
    const startScrollLeft = scroller.scrollLeft;
    const startScrollTop = scroller.scrollTop;
    let moved = false;
    scroller.classList.remove("cursor-grab");
    scroller.classList.add("cursor-grabbing", "select-none");

    const handleMouseMove = (moveEvent: MouseEvent) => {
      const dx = moveEvent.clientX - startX;
      const dy = moveEvent.clientY - startY;
      if (Math.abs(dx) > 4 || Math.abs(dy) > 4) {
        moved = true;
      }
      scroller.scrollLeft = startScrollLeft - dx;
      scroller.scrollTop = startScrollTop - dy;
    };
    const cleanup = () => {
      window.removeEventListener("mousemove", handleMouseMove);
      window.removeEventListener("mouseup", handleMouseUp);
      scroller.classList.remove("cursor-grabbing", "select-none");
      scroller.classList.add("cursor-grab");
      panCleanupRef.current = null;
    };
    const handleMouseUp = () => {
      if (moved) suppressCanvasClickRef.current = true;
      cleanup();
    };
    panCleanupRef.current = cleanup;
    window.addEventListener("mousemove", handleMouseMove);
    window.addEventListener("mouseup", handleMouseUp);
  };

  useEffect(() => () => panCleanupRef.current?.(), []);

  useEffect(() => {
    if (level !== "L2") return;
    const el = ctxStripRef.current;
    if (!el) return;
    const measure = () => setCtxStripWidth(el.clientWidth);
    measure();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, [level, realRecords.length, fullscreen]);

  const { inlineContexts, overflowContexts } = useMemo(() => {
    if (realRecords.length === 0) {
      return { inlineContexts: [] as TopologyRecord[], overflowContexts: [] as TopologyRecord[] };
    }
    const pillWidth = (name: string) => Math.ceil(name.length * 8 + 28);
    const gap = 4;

    let maxInline: number;
    if (ctxStripWidth <= 0) {
      maxInline = Math.min(realRecords.length, 5);
    } else {
      const totalAll = realRecords.reduce(
        (sum, c, idx) => sum + pillWidth(c.name) + (idx > 0 ? gap : 0),
        0,
      );
      if (totalAll <= ctxStripWidth) {
        return { inlineContexts: [...realRecords], overflowContexts: [] as TopologyRecord[] };
      }
      const budget = Math.max(0, ctxStripWidth - 78);
      let used = 0;
      let count = 0;
      for (const c of realRecords) {
        const w = pillWidth(c.name) + (count > 0 ? gap : 0);
        if (count > 0 && used + w > budget) break;
        used += w;
        count++;
      }
      maxInline = Math.max(1, count);
    }

    const inline = realRecords.slice(0, maxInline);
    const overflow = realRecords.slice(maxInline);
    if (resolvedContext && !inline.some((c) => c.name === resolvedContext)) {
      const activeIdx = overflow.findIndex((c) => c.name === resolvedContext);
      if (activeIdx >= 0) {
        const [activeRec] = overflow.splice(activeIdx, 1);
        const displaced = inline.pop();
        inline.push(activeRec);
        if (displaced) overflow.unshift(displaced);
      }
    }
    return { inlineContexts: inline, overflowContexts: overflow };
  }, [realRecords, ctxStripWidth, resolvedContext]);

  const filteredContexts = useMemo(() => {
    const q = ctxFilter.trim().toLowerCase();
    if (!q) return overflowContexts;
    return realRecords.filter(
      (c) =>
        c.name.toLowerCase().includes(q) || c.service.toLowerCase().includes(q),
    );
  }, [realRecords, overflowContexts, ctxFilter]);

  const l2Model = useMemo(
    () =>
      level === "L2" && resolvedContext
        ? buildL2Model(records, crossLinks, resolvedContext, filters)
        : null,
    [level, resolvedContext, records, crossLinks, filters],
  );

  const effectiveSelection = useMemo(
    () =>
      isSelectionVisible(selection, level, records, crossLinks, filters, l2Model)
        ? selection
        : null,
    [selection, level, records, crossLinks, filters, l2Model],
  );

  // Lazily build search index only once the user opens or types in search, with pre-lowercased fields.
  const searchIndex = useMemo(() => {
    if (!searchOpen && !searchQuery.trim()) return [];
    return buildSearchIndex(realRecords).map((hit) => ({
      hit,
      labelLower: hit.label.toLowerCase(),
      subLower: hit.sub.toLowerCase(),
    }));
  }, [realRecords, searchOpen, searchQuery]);

  const searchHits = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return [];
    const results: (typeof searchIndex)[number]["hit"][] = [];
    for (const entry of searchIndex) {
      if (entry.labelLower.includes(q) || entry.subLower.includes(q)) {
        results.push(entry.hit);
        if (results.length >= 12) break;
      }
    }
    return results;
  }, [searchIndex, searchQuery]);

  const initCompactL2State = useCallback(
    (ctxName: string, focusId: string | null) => {
      const rec = records.find((r) => r.name === ctxName);
      if (!rec) return;
      const focusedAgg =
        focusId?.startsWith("agg:")
          ? focusId.slice(4)
          : focusId?.startsWith("cmd:") || focusId?.startsWith("evt:")
            ? focusId.slice(4).split(".")[0]
            : null;
      const focusedProc = focusId?.startsWith("proc:") ? focusId.slice(5) : null;

      if (!initializedL2Ctxs.has(ctxName)) {
        setInitializedL2Ctxs((prev) => {
          const next = new Set(prev);
          next.add(ctxName);
          return next;
        });
        if (rec.aggregates.length > 3) {
          const keepOpen = focusedAgg ?? rec.aggregates[0]?.name;
          setCollapsedAggs((prev) => {
            const next = new Set(prev);
            rec.aggregates.forEach((a) => {
              if (a.name !== keepOpen) next.add(`${ctxName}.${a.name}`);
            });
            return next;
          });
        }
        const procs = groupProcessors(rec);
        if (procs.length > 8) {
          setCollapsedProcs((prev) => {
            const next = new Set(prev);
            procs.forEach((p, idx) => {
              if (p.name !== focusedProc && (focusedProc || idx >= 3)) {
                next.add(`${ctxName}.${p.name}`);
              }
            });
            return next;
          });
        }
      }

      if (focusedAgg) {
        setCollapsedAggs((prev) => {
          const key = `${ctxName}.${focusedAgg}`;
          if (!prev.has(key)) return prev;
          const next = new Set(prev);
          next.delete(key);
          return next;
        });
      }
      if (focusedProc) {
        setCollapsedProcs((prev) => {
          const key = `${ctxName}.${focusedProc}`;
          if (!prev.has(key)) return prev;
          const next = new Set(prev);
          next.delete(key);
          return next;
        });
      }
    },
    [records, initializedL2Ctxs],
  );

  const drillIntoContext = useCallback(
    (ctxName: string, focusId: string | null = null) => {
      if (!realRecords.some((r) => r.name === ctxName)) return;
      initCompactL2State(ctxName, focusId);
      setLevel("L2");
      setActiveContext(ctxName);
      if (focusId) {
        const model = buildL2Model(records, crossLinks, ctxName, filters);
        if (model) {
          if (focusId.startsWith("cmd:")) {
            const found = model.commands.find((c) => c.id === focusId);
            setSelection(
              found
                ? {
                    type: "command",
                    id: focusId,
                    l2NodeId: focusId,
                    context: ctxName,
                    data: found,
                  }
                : null,
            );
            return;
          }
          if (focusId.startsWith("agg:")) {
            const found = model.aggregates.find((a) => a.id === focusId);
            setSelection(
              found
                ? {
                    type: "aggregate",
                    id: focusId,
                    l2NodeId: focusId,
                    context: ctxName,
                    data: found,
                  }
                : null,
            );
            return;
          }
          if (focusId.startsWith("evt:")) {
            const found = model.events.find((e) => e.id === focusId);
            setSelection(
              found
                ? {
                    type: "event",
                    id: focusId,
                    l2NodeId: focusId,
                    context: ctxName,
                    data: found,
                  }
                : null,
            );
            return;
          }
          if (focusId.startsWith("proc:")) {
            const found = model.procs.find((p) => `proc:${p.name}` === focusId);
            setSelection(
              found
                ? {
                    type: "processor",
                    id: focusId,
                    l2NodeId: focusId,
                    context: ctxName,
                    data: found,
                  }
                : null,
            );
            return;
          }
        }
      }
      setSelection(null);
    },
    [realRecords, records, crossLinks, filters, initCompactL2State],
  );

  const handleToggleCollapseAgg = useCallback((key: string) => {
    setCollapsedAggs((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }, []);

  const handleToggleCollapseProc = useCallback((key: string) => {
    setCollapsedProcs((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }, []);

  const handleToggleAllAggs = useCallback(
    (collapse: boolean) => {
      if (!l2Model) return;
      const ctxName = l2Model.ctx.name;
      setCollapsedAggs((prev) => {
        const next = new Set(prev);
        for (const a of l2Model.aggregates) {
          const key = `${ctxName}.${a.agg.name}`;
          if (collapse) next.add(key);
          else next.delete(key);
        }
        return next;
      });
    },
    [l2Model],
  );

  const handleToggleAllProcs = useCallback(
    (collapse: boolean) => {
      if (!l2Model) return;
      const ctxName = l2Model.ctx.name;
      setCollapsedProcs((prev) => {
        const next = new Set(prev);
        for (const p of l2Model.procs) {
          const key = `${ctxName}.${p.name}`;
          if (collapse) next.add(key);
          else next.delete(key);
        }
        return next;
      });
    },
    [l2Model],
  );

  const handleRemoveContext = useCallback(
    async (ctxName: string, reason?: string) => {
      setRemoving(true);
      setError(null);
      try {
        const trimmed = reason?.trim();
        if (trimmed) {
          await topology.remove(ctxName, trimmed);
        } else {
          await topology.remove(ctxName);
        }
        if (!mountedRef.current) return;
        setSelection(null);
        await load();
      } catch (failure) {
        if (!mountedRef.current) return;
        setError({ kind: "remove", detail: problemText(failure) });
      } finally {
        if (mountedRef.current) {
          setRemoving(false);
        }
      }
    },
    [topology, load, mountedRef],
  );

  const handleImportFiles = useCallback(
    async (event: ChangeEvent<HTMLInputElement>) => {
      const files = event.target.files;
      if (!files || files.length === 0) return;
      try {
        const parsed: TopologyRecord[] = [];
        for (const file of Array.from(files)) {
          const text = await file.text();
          parsed.push(...parseManifestJson(JSON.parse(text)));
        }
        if (parsed.length > 0) {
          const byName = new Map<string, TopologyRecord>();
          for (const rec of importedRecords ?? []) byName.set(rec.name, rec);
          for (const rec of parsed) byName.set(rec.name, rec);
          setImportedRecords(Array.from(byName.values()));
          setSelection(null);
          setError(null);
        } else {
          setError({ kind: "import", detail: null });
        }
      } catch (failure) {
        setError({ kind: "import", detail: problemText(failure) });
      } finally {
        event.target.value = "";
      }
    },
    [importedRecords],
  );

  const toggleFilter = (key: keyof TopologyFilters) => {
    const nextFilters = { ...filters, [key]: !filters[key] };
    setFilters(nextFilters);
    if (selection) {
      const nextL2 =
        level === "L2" && resolvedContext
          ? buildL2Model(records, crossLinks, resolvedContext, nextFilters)
          : null;
      if (
        !isSelectionVisible(
          selection,
          level,
          records,
          crossLinks,
          nextFilters,
          nextL2,
        )
      ) {
        setSelection(null);
      }
    }
  };

  const errorTitle =
    error?.kind === "remove"
      ? words.removeFailed
      : error?.kind === "import"
        ? words.importFailed
        : words.loadFailed;
  const errorDetail =
    error?.detail ?? (error?.kind === "import" ? words.importNoContexts : "");

  return (
    <div
      className={
        fullscreen
          ? "fixed inset-0 z-40 flex flex-col overflow-hidden bg-background"
          : "flex min-h-0 flex-1 flex-col overflow-hidden bg-background"
      }
    >
      {/* Sub-toolbar: z-40 keeps toolbar controls and Search/+N dropdowns above <aside> (z-30) and the sticky canvas banner (z-30). */}
      <div className="relative z-40 flex shrink-0 items-center gap-2 border-b border-border bg-card px-4 py-2">
        <h1 className="sr-only">{words.title}</h1>
        <div className="inline-flex shrink-0 rounded-lg border border-border bg-background p-0.5 text-xs">
          <button
            type="button"
            onClick={() => {
              setLevel("L1");
              setSelection(null);
            }}
            className={`rounded-md px-3 py-1.5 font-medium transition-colors ${
              level === "L1"
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:text-foreground"
            }`}
          >
            {words.level1}
          </button>
          <button
            type="button"
            disabled={realRecords.length === 0}
            onClick={() => {
              if (resolvedContext) initCompactL2State(resolvedContext, null);
              setLevel("L2");
              setSelection(null);
            }}
            className={`rounded-md px-3 py-1.5 font-medium transition-colors disabled:opacity-40 ${
              level === "L2"
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:text-foreground"
            }`}
          >
            {words.level2}
          </button>
        </div>

        {/* Context switcher in L2: show as many inline pills as fit the available width, overflow rest into searchable dropdown */}
        {level === "L2" && realRecords.length > 0 ? (
          <div
            ref={ctxStripRef}
            className="flex min-w-0 flex-1 items-center gap-1"
          >
            <div className="flex min-w-0 items-center gap-1 overflow-hidden">
              {inlineContexts.map((c) => (
                <button
                  key={c.name}
                  type="button"
                  onClick={() => drillIntoContext(c.name)}
                  className={`shrink-0 rounded-md border px-2.5 py-1 font-mono text-xs font-medium whitespace-nowrap transition-colors ${
                    resolvedContext === c.name
                      ? "border-primary bg-primary/15 text-foreground"
                      : "border-border bg-background text-muted-foreground hover:text-foreground"
                  }`}
                >
                  {c.name}
                </button>
              ))}
            </div>
            {overflowContexts.length > 0 ? (
              <div ref={ctxMenuRef} className="relative shrink-0">
                <button
                  type="button"
                  aria-label={words.switchContext}
                  onClick={() => {
                    setCtxMenuOpen((v) => !v);
                    setCtxFilter("");
                  }}
                  className="inline-flex items-center gap-1 rounded-md border border-border bg-background px-2 py-1 font-mono text-xs font-medium text-muted-foreground transition-colors hover:border-primary hover:text-foreground"
                >
                  <span>+{overflowContexts.length}</span>
                  <ChevronDown className="size-3.5" />
                </button>
                {ctxMenuOpen ? (
                  <div className="absolute left-0 top-full z-40 mt-1 w-72 rounded-lg border border-border bg-card p-1.5 shadow-xl">
                    <input
                      type="text"
                      value={ctxFilter}
                      aria-label={words.filterContexts}
                      placeholder={words.filterContexts}
                      onChange={(e) => setCtxFilter(e.target.value)}
                      className="mb-1.5 w-full rounded-md border border-border bg-background px-2.5 py-1.5 text-xs focus:ring-2 focus:ring-primary focus:outline-none"
                    />
                    <div className="max-h-72 overflow-y-auto">
                      {filteredContexts.length === 0 ? (
                        <div className="p-2 text-xs text-muted-foreground">
                          {words.noMatches}
                        </div>
                      ) : (
                        filteredContexts.map((c) => (
                          <button
                            key={c.name}
                            type="button"
                            onClick={() => {
                              setCtxMenuOpen(false);
                              drillIntoContext(c.name);
                            }}
                            className={`flex w-full items-center justify-between gap-2 rounded px-2.5 py-1.5 text-left text-xs transition-colors hover:bg-accent ${
                              resolvedContext === c.name
                                ? "bg-primary/15 font-semibold text-foreground"
                                : "text-muted-foreground"
                            }`}
                          >
                            <span className="truncate font-mono">{c.name}</span>
                            <span className="shrink-0 font-mono text-muted-foreground">
                              {c.aggregates.length}A · {groupProcessors(c).length}P
                            </span>
                          </button>
                        ))
                      )}
                    </div>
                  </div>
                ) : null}
              </div>
            ) : null}
          </div>
        ) : null}

        {importedRecords ? (
          <div className="inline-flex items-center gap-1.5 rounded-full border border-primary/40 bg-primary/10 px-2.5 py-1 text-xs">
            <span>{words.importedBadge}</span>
            <button
              type="button"
              onClick={() => {
                setImportedRecords(null);
                setSelection(null);
              }}
              className="font-medium underline hover:opacity-80"
            >
              {words.clearImported}
            </button>
          </div>
        ) : null}

        {/* Right controls */}
        <div className="relative z-10 ml-auto flex shrink-0 items-center gap-2">
          <div ref={searchBoxRef} className="relative">
            <input
              type="text"
              value={searchQuery}
              aria-label={words.searchPlaceholder}
              placeholder={words.searchPlaceholder}
              onFocus={() => setSearchOpen(true)}
              onClick={() => setSearchOpen(true)}
              onChange={(e) => {
                setSearchQuery(e.target.value);
                setSearchOpen(true);
              }}
              className="w-44 rounded-md border border-border bg-background py-1.5 pr-7 pl-2.5 text-xs focus:ring-2 focus:ring-primary focus:outline-none sm:w-60"
            />
            {searchQuery ? (
              <button
                type="button"
                aria-label={words.clearSearch}
                onClick={() => {
                  setSearchQuery("");
                  setSearchOpen(false);
                }}
                className="absolute top-1/2 right-2 -translate-y-1/2 text-muted-foreground hover:text-foreground"
              >
                <X className="size-3.5" />
              </button>
            ) : null}
            {searchOpen && searchQuery.trim() ? (
              <div className="absolute right-0 top-full z-40 mt-1 max-h-80 w-96 max-w-[calc(100vw-2rem)] overflow-y-auto rounded-lg border border-border bg-card p-1 shadow-xl">
                {ofFirst ? (
                  <div className="px-2.5 pt-1.5 text-[11px] text-muted-foreground">
                    {ofFirst}
                  </div>
                ) : null}
                {searchHits.length === 0 ? (
                  <div className="p-2.5 text-xs text-muted-foreground">
                    {words.noMatches}
                  </div>
                ) : (
                  searchHits.map((hit) => (
                    <button
                      key={`${hit.kind}:${hit.context}:${hit.focusId ?? hit.label}`}
                      type="button"
                      onClick={() => {
                        setSearchOpen(false);
                        if (hit.kind === "context") {
                          const rec = records.find((r) => r.name === hit.context);
                          setLevel("L1");
                          setSelection(
                            rec
                              ? { type: "context", id: rec.name, data: rec }
                              : null,
                          );
                        } else {
                          drillIntoContext(hit.context, hit.focusId);
                        }
                      }}
                      className="flex w-full flex-col gap-0.5 rounded px-2.5 py-1.5 text-left text-xs hover:bg-accent"
                    >
                      <span className="break-all font-mono font-medium">
                        {hit.label}
                      </span>
                      <span className="truncate text-muted-foreground">
                        {hit.kind} · {hit.sub}
                      </span>
                    </button>
                  ))
                )}
              </div>
            ) : null}
          </div>

          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => setFiltersOpen((v) => !v)}
          >
            <SlidersHorizontal className="size-3.5" />
            <span className="max-sm:hidden">{words.filters}</span>
          </Button>

          <input
            ref={fileInputRef}
            type="file"
            multiple
            accept=".json,application/json"
            className="hidden"
            onChange={(e) => void handleImportFiles(e)}
          />
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => fileInputRef.current?.click()}
          >
            <Upload className="size-3.5" />
            <span className="max-md:hidden">{words.importManifest}</span>
          </Button>

          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={loading}
            aria-label={words.refresh}
            onClick={() => void load()}
          >
            <RefreshCw className={`size-3.5 ${loading ? "animate-spin" : ""}`} />
          </Button>

          <Button
            type="button"
            variant="outline"
            size="sm"
            aria-label={fullscreen ? words.exitFullscreen : words.enterFullscreen}
            title={fullscreen ? words.exitFullscreen : words.enterFullscreen}
            onClick={toggleFullscreen}
          >
            {fullscreen ? (
              <Minimize className="size-3.5" />
            ) : (
              <Maximize className="size-3.5" />
            )}
          </Button>

          <Button
            type="button"
            variant="outline"
            size="sm"
            className="lg:hidden"
            onClick={() => setMobileInspectorOpen((v) => !v)}
          >
            {words.detailsToggle}
          </Button>
        </div>
      </div>

      {/* Collapsible Filter Bar */}
      {filtersOpen ? (
        <div className="relative z-30 flex shrink-0 flex-wrap items-center gap-x-5 gap-y-2 border-b border-border bg-background px-4 py-2 text-xs">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-muted-foreground">
              {words.processorsLabel}
            </span>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.saga}
                onChange={() => toggleFilter("saga")}
                className="accent-primary"
              />
              <span>SAGA</span>
            </label>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.projection}
                onChange={() => toggleFilter("projection")}
                className="accent-primary"
              />
              <span>Projection</span>
            </label>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.reactor}
                onChange={() => toggleFilter("reactor")}
                className="accent-primary"
              />
              <span>Reactor</span>
            </label>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-muted-foreground">
              {words.protocolsLabel}
            </span>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.event}
                onChange={() => toggleFilter("event")}
                className="accent-primary"
              />
              <span>{words.protoEvent}</span>
            </label>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.derive}
                onChange={() => toggleFilter("derive")}
                className="accent-primary"
              />
              <span>{words.protoDerive}</span>
            </label>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.call}
                onChange={() => toggleFilter("call")}
                className="accent-primary"
              />
              <span>{words.protoCall}</span>
            </label>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.receipt}
                onChange={() => toggleFilter("receipt")}
                className="accent-primary"
              />
              <span>{words.protoReceipt}</span>
            </label>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.schedule}
                onChange={() => toggleFilter("schedule")}
                className="accent-primary"
              />
              <span>{words.protoSchedule}</span>
            </label>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-muted-foreground">
              {words.detailLabel}
            </span>
            <label className="inline-flex cursor-pointer items-center gap-1.5">
              <input
                type="checkbox"
                checked={filters.systemCmds}
                onChange={() => toggleFilter("systemCmds")}
                className="accent-primary"
              />
              <span>{words.showSystemCmds}</span>
            </label>
          </div>
        </div>
      ) : null}

      {error ? (
        <div className="shrink-0 px-4 pt-3">
          <Alert variant="destructive">
            <AlertTitle>{errorTitle}</AlertTitle>
            <AlertDescription>{errorDetail}</AlertDescription>
          </Alert>
        </div>
      ) : null}

      {cutAt !== null ? (
        <div className="shrink-0 px-4 pt-3" data-testid="topology-cut">
          <Alert>
            <AlertDescription>
              {words.cutNotice.replace("{count}", String(cutAt))}
            </AlertDescription>
          </Alert>
        </div>
      ) : null}

      {failingReads.length > 0 ? (
        <div className="shrink-0 px-4 pt-3" data-testid="topology-failing-reads">
          <Alert variant="destructive">
            <AlertDescription>
              {words.failingReadsBanner.replace(
                "{contexts}",
                failingReads
                  .map((r) => `${r.context} (${r.failure})`)
                  .join(", "),
              )}
            </AlertDescription>
          </Alert>
        </div>
      ) : showReadsUnavailable ? (
        <div className="shrink-0 px-4 pt-3" data-testid="topology-reads-unavailable">
          <Alert>
            <AlertDescription>{words.freshnessUnavailable}</AlertDescription>
          </Alert>
        </div>
      ) : null}

      {/* Workspace: Canvas + Inspector */}
      <div className="relative flex min-h-0 flex-1 overflow-hidden">
        <div className="flex min-w-0 flex-1 flex-col overflow-hidden">
          <section
            ref={canvasScrollRef}
            onMouseDown={handleCanvasMouseDown}
            className="topo-dot-grid relative min-h-0 flex-1 cursor-grab overflow-auto bg-background"
            onClick={() => {
              if (suppressCanvasClickRef.current) {
                suppressCanvasClickRef.current = false;
                return;
              }
              setSearchOpen(false);
              setCtxMenuOpen(false);
              if (effectiveSelection) setSelection(null);
            }}
          >
            {loading && records.length === 0 ? (
              <div className="flex h-full items-center justify-center text-sm text-muted-foreground">
                {words.loading}
              </div>
            ) : records.length === 0 ? (
              <div className="flex h-full flex-col items-center justify-center gap-3 p-8 text-center">
                <h2 className="text-base font-semibold">{words.emptyTitle}</h2>
                <p className="max-w-md text-xs leading-relaxed text-muted-foreground">
                  {words.emptyHint}
                </p>
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  onClick={() => fileInputRef.current?.click()}
                >
                  <Upload className="size-3.5" />
                  {words.importManifest}
                </Button>
              </div>
            ) : (
              <>
                <div className="pointer-events-none sticky top-3 left-3 z-30 h-0 px-3">
                  <div className="pointer-events-auto inline-flex items-center gap-2 rounded-lg border border-border bg-card/95 px-3 py-1.5 text-xs shadow-sm backdrop-blur">
                    <span>{level === "L1" ? words.bannerL1 : words.bannerL2}</span>
                    {effectiveSelection ? (
                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          setSelection(null);
                        }}
                        className="rounded bg-secondary px-2 py-0.5 font-medium text-secondary-foreground hover:opacity-80"
                      >
                        {words.clearFocus}
                      </button>
                    ) : null}
                  </div>
                </div>

                <div className="flex min-h-full min-w-full p-3 pt-12 pb-4">
                  <div className="m-auto">
                    {level === "L1" ? (
                      <TopologyL1Canvas
                        records={records}
                        crossLinks={crossLinks}
                        filters={filters}
                        zoom={zoom}
                        selection={effectiveSelection}
                        readByContext={readByContext}
                        readsUnavailable={showReadsUnavailable}
                        words={words}
                        onSelect={setSelection}
                        onDrill={(ctxName) => drillIntoContext(ctxName)}
                        onLayoutChange={handleLayoutChange}
                      />
                    ) : l2Model ? (
                      <TopologyL2Canvas
                        model={l2Model}
                        records={records}
                        zoom={zoom}
                        selection={effectiveSelection}
                        collapsedAggs={collapsedAggs}
                        collapsedProcs={collapsedProcs}
                        words={words}
                        onSelect={setSelection}
                        onToggleCollapseAgg={handleToggleCollapseAgg}
                        onToggleCollapseProc={handleToggleCollapseProc}
                        onToggleAllAggs={handleToggleAllAggs}
                        onToggleAllProcs={handleToggleAllProcs}
                        onJumpPeer={(ctxName) => drillIntoContext(ctxName)}
                        onLayoutChange={handleLayoutChange}
                      />
                    ) : null}
                  </div>
                </div>
              </>
            )}
          </section>

          {/* Docked bottom footer: Legend + Zoom/Fit controls (never floats over cards) */}
          {records.length > 0 ? (
            <div className="z-20 flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-border bg-card px-4 py-1.5 text-xs">
              <div className="hidden flex-wrap items-center gap-x-4 gap-y-1 sm:flex">
                <span className="inline-flex items-center gap-1.5">
                  <span className="inline-block h-0.5 w-4 bg-[var(--chart-5)]" />
                  ⚡ {words.legendSync}
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="inline-block h-0.5 w-4 bg-[var(--chart-1)]" />
                  ➤ {words.legendAsync}
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="inline-block h-0.5 w-4 bg-[var(--chart-4)]" />
                  ◉ {words.legendEvent}
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="inline-block w-4 border-t-2 border-dashed border-destructive" />
                  ↩ {words.legendReceipt}
                </span>
              </div>

              <div className="ml-auto inline-flex items-center overflow-hidden rounded-md border border-border bg-background text-xs">
                <button
                  type="button"
                  aria-label={words.zoomOut}
                  onClick={() => {
                    manualZoomRef.current = true;
                    setZoom((z) => Math.max(0.25, +(z - 0.1).toFixed(2)));
                  }}
                  className="px-2.5 py-1 font-mono hover:bg-accent"
                >
                  −
                </button>
                <span className="border-x border-border px-2 py-1 font-mono text-muted-foreground tabular-nums">
                  {Math.round(zoom * 100)}%
                </span>
                <button
                  type="button"
                  aria-label={words.zoomIn}
                  onClick={() => {
                    manualZoomRef.current = true;
                    setZoom((z) => Math.min(1.6, +(z + 0.1).toFixed(2)));
                  }}
                  className="px-2.5 py-1 font-mono hover:bg-accent"
                >
                  +
                </button>
                <button
                  type="button"
                  onClick={fitCanvas}
                  className="inline-flex items-center gap-1 border-l border-border px-2.5 py-1 hover:bg-accent"
                >
                  <Maximize2 className="size-3" />
                  {words.zoomFit}
                </button>
                <button
                  type="button"
                  onClick={() => {
                    manualZoomRef.current = true;
                    setZoom(1);
                  }}
                  className="border-l border-border px-2.5 py-1 hover:bg-accent"
                >
                  {words.zoomReset}
                </button>
              </div>
            </div>
          ) : null}
        </div>

        {/* Right Inspector */}
        <aside
          className={`${
            mobileInspectorOpen ? "flex" : "hidden lg:flex"
          } absolute inset-y-0 right-0 z-30 w-full shrink-0 flex-col border-l border-border bg-card shadow-2xl sm:w-96 lg:static lg:w-[22rem] lg:shadow-none`}
        >
          <TopologyInspector
            level={level}
            activeContext={resolvedContext}
            records={records}
            crossLinks={crossLinks}
            readByContext={readByContext}
            readsUnavailable={showReadsUnavailable}
            ofFirst={ofFirst}
            selection={effectiveSelection}
            canRemove={isOperator(caller)}
            removing={removing}
            words={words}
            onDrill={(ctxName) => drillIntoContext(ctxName)}
            onRemoveContext={(ctxName, reason) =>
              handleRemoveContext(ctxName, reason)
            }
            onCloseMobile={() => setMobileInspectorOpen(false)}
          />
        </aside>
      </div>
    </div>
  );
}

/**
 * The static topology page: L1 Context Map (cross-context collaborations) and
 * L2 Context Inside (composite aggregate cards with commands/events, processors,
 * and peer-grouped inbound/outbound boundaries).
 */
export default function TopologyPage() {
  return (
    <CallerGate>
      {(caller) => <TopologyWorkbench key={callerKey(caller)} caller={caller} />}
    </CallerGate>
  );
}
