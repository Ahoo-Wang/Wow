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
} from "react";
import { RefreshCw, SlidersHorizontal, Upload, X } from "lucide-react";
import { CallerGate } from "@/app/CallerGate.tsx";
import { useServices } from "@/app/services.tsx";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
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

  const [serverRecords, setServerRecords] = useState<TopologyRecord[]>([]);
  const [importedRecords, setImportedRecords] = useState<TopologyRecord[] | null>(
    null,
  );
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<TopologyError | null>(null);
  const [removing, setRemoving] = useState(false);

  const [level, setLevel] = useState<"L1" | "L2">("L1");
  const [activeContext, setActiveContext] = useState<string | null>(null);
  const [selection, setSelection] = useState<TopologySelection | null>(null);
  const [filters, setFilters] = useState<TopologyFilters>(DEFAULT_FILTERS);
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [mobileInspectorOpen, setMobileInspectorOpen] = useState(false);
  const [collapsedAggs, setCollapsedAggs] = useState<Set<string>>(() => new Set());
  const [zoom, setZoom] = useState(1);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchOpen, setSearchOpen] = useState(false);

  const fileInputRef = useRef<HTMLInputElement>(null);
  const searchBoxRef = useRef<HTMLDivElement>(null);
  const mountedRef = useRef(true);
  const loadSeqRef = useRef(0);

  const load = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    setLoading(true);
    setError(null);
    try {
      const next = await topology.list();
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      setServerRecords(next);
    } catch (failure) {
      if (!mountedRef.current || seq !== loadSeqRef.current) return;
      setError({ kind: "load", detail: problemText(failure) });
    } finally {
      if (mountedRef.current && seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [topology]);

  useEffect(() => {
    mountedRef.current = true;
    const seq = ++loadSeqRef.current;
    topology
      .list()
      .then((next) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        setServerRecords(next);
        setError(null);
      })
      .catch((failure) => {
        if (!mountedRef.current || seq !== loadSeqRef.current) return;
        setError({ kind: "load", detail: problemText(failure) });
      })
      .finally(() => {
        if (mountedRef.current && seq === loadSeqRef.current) {
          setLoading(false);
        }
      });
    return () => {
      mountedRef.current = false;
      loadSeqRef.current += 1;
    };
  }, [topology]);

  useEffect(() => {
    if (!searchOpen) return;
    const handlePointerDown = (event: MouseEvent) => {
      if (
        searchBoxRef.current &&
        !searchBoxRef.current.contains(event.target as Node)
      ) {
        setSearchOpen(false);
      }
    };
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setSearchOpen(false);
      }
    };
    document.addEventListener("mousedown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("mousedown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [searchOpen]);

  const baseRecords = importedRecords ?? serverRecords;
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

  const searchIndex = useMemo(() => buildSearchIndex(realRecords), [realRecords]);
  const searchHits = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return [];
    return searchIndex
      .filter(
        (hit) =>
          hit.label.toLowerCase().includes(q) ||
          hit.sub.toLowerCase().includes(q),
      )
      .slice(0, 12);
  }, [searchIndex, searchQuery]);

  const drillIntoContext = useCallback(
    (ctxName: string, focusId: string | null = null) => {
      if (!realRecords.some((r) => r.name === ctxName)) return;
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
    [realRecords, records, crossLinks, filters],
  );

  const handleToggleCollapseAgg = useCallback((key: string) => {
    setCollapsedAggs((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }, []);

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
    [topology, load],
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
    <div className="flex min-h-0 flex-1 flex-col overflow-hidden bg-background">
      {/* Sub-toolbar */}
      <div className="z-20 flex shrink-0 flex-wrap items-center gap-2 border-b border-border bg-card px-4 py-2">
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

        {/* Context switcher in L2 */}
        {level === "L2" && realRecords.length > 0 ? (
          <div className="flex items-center gap-1 overflow-x-auto whitespace-nowrap">
            {realRecords.map((c) => (
              <button
                key={c.name}
                type="button"
                onClick={() => drillIntoContext(c.name)}
                className={`rounded-md border px-2.5 py-1 font-mono text-xs font-medium transition-colors ${
                  resolvedContext === c.name
                    ? "border-primary bg-primary/15 text-foreground"
                    : "border-border bg-background text-muted-foreground hover:text-foreground"
                }`}
              >
                {c.name}
              </button>
            ))}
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
        <div className="ml-auto flex min-w-0 items-center gap-2">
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
              <div className="absolute right-0 top-full z-40 mt-1 max-h-72 w-80 overflow-y-auto rounded-lg border border-border bg-card p-1 shadow-xl">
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
                      className="flex w-full items-center justify-between gap-2 rounded px-2.5 py-1.5 text-left text-xs hover:bg-accent"
                    >
                      <span className="truncate font-mono font-medium">
                        {hit.label}
                      </span>
                      <span className="shrink-0 text-muted-foreground">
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
            className="lg:hidden"
            onClick={() => setMobileInspectorOpen((v) => !v)}
          >
            {words.detailsToggle}
          </Button>
        </div>
      </div>

      {/* Collapsible Filter Bar */}
      {filtersOpen ? (
        <div className="z-20 flex shrink-0 flex-wrap items-center gap-x-5 gap-y-2 border-b border-border bg-background px-4 py-2 text-xs">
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

      {/* Workspace: Canvas + Inspector */}
      <div className="relative flex min-h-0 flex-1 overflow-hidden">
        <section
          className="topo-dot-grid relative min-w-0 flex-1 overflow-auto bg-background"
          onClick={() => {
            setSearchOpen(false);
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
              <div className="sticky top-3 left-3 z-20 mx-3 mt-3 inline-flex items-center gap-2 rounded-lg border border-border bg-card/95 px-3 py-1.5 text-xs shadow-sm backdrop-blur">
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

              <div className="min-w-max p-6 pb-20">
                {level === "L1" ? (
                  <TopologyL1Canvas
                    records={records}
                    crossLinks={crossLinks}
                    filters={filters}
                    zoom={zoom}
                    selection={effectiveSelection}
                    words={words}
                    onSelect={setSelection}
                    onDrill={(ctxName) => drillIntoContext(ctxName)}
                  />
                ) : l2Model ? (
                  <TopologyL2Canvas
                    model={l2Model}
                    records={records}
                    zoom={zoom}
                    selection={effectiveSelection}
                    collapsedAggs={collapsedAggs}
                    words={words}
                    onSelect={setSelection}
                    onToggleCollapseAgg={handleToggleCollapseAgg}
                    onJumpPeer={(ctxName) => drillIntoContext(ctxName)}
                  />
                ) : null}
              </div>

              {/* Legend */}
              <div className="sticky bottom-3 left-3 z-20 mx-3 mb-3 hidden w-fit flex-wrap items-center gap-x-4 gap-y-1 rounded-lg border border-border bg-card/95 px-3 py-1.5 text-xs shadow-sm backdrop-blur sm:inline-flex">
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

              {/* Zoom controls */}
              <div
                onClick={(e) => e.stopPropagation()}
                className="fixed right-4 bottom-4 z-20 inline-flex items-center overflow-hidden rounded-lg border border-border bg-card/95 text-xs shadow-md backdrop-blur lg:right-[23rem]"
              >
                <button
                  type="button"
                  aria-label={words.zoomOut}
                  onClick={() =>
                    setZoom((z) => Math.max(0.6, +(z - 0.1).toFixed(2)))
                  }
                  className="px-2.5 py-1.5 font-mono hover:bg-accent"
                >
                  −
                </button>
                <span className="border-x border-border px-2 py-1.5 font-mono text-muted-foreground tabular-nums">
                  {Math.round(zoom * 100)}%
                </span>
                <button
                  type="button"
                  aria-label={words.zoomIn}
                  onClick={() =>
                    setZoom((z) => Math.min(1.4, +(z + 0.1).toFixed(2)))
                  }
                  className="px-2.5 py-1.5 font-mono hover:bg-accent"
                >
                  +
                </button>
                <button
                  type="button"
                  onClick={() => setZoom(1)}
                  className="border-l border-border px-2.5 py-1.5 hover:bg-accent"
                >
                  {words.zoomReset}
                </button>
              </div>
            </>
          )}
        </section>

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
