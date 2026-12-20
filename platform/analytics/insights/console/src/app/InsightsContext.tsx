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

import type { DatasetEntry } from "@ahoo-wang/wow-client";
import type { Issue } from "@ahoo-wang/wow-view-engine";
import type { DatasetsState } from "@ahoo-wang/wow-view-engine/react";
import type {
  ColorMode,
  WowViewStoreTier,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import type { EmbedRolePreset } from "@/lib/embedSnippets.ts";
import type { InsightsServices } from "@/services/insights.ts";
import {
  InsightsContext,
  type DatasetCardMeta,
  type InsightsContextValue,
} from "./insightsStore.ts";

const COLOR_MODE_STORAGE_KEY = "wow-insights-color-mode";

function detectColorMode(): ColorMode {
  try {
    const stored = window.localStorage.getItem(COLOR_MODE_STORAGE_KEY);
    if (stored === "dark" || stored === "light") return stored;
  } catch {
    // Ignore storage read errors.
  }
  if (
    typeof document !== "undefined" &&
    document.documentElement.classList.contains("dark")
  ) {
    return "dark";
  }
  return "light";
}

function toReadIssue(caught: unknown): Issue {
  const detail =
    caught instanceof Error && caught.message ? caught.message : undefined;
  return {
    code: "dataset.read.failed",
    severity: "error",
    path: [],
    ...(detail ? { params: { detail } } : {}),
  };
}

export function InsightsProvider({
  services,
  initialRolePreset = "analyst",
  children,
}: {
  readonly services: InsightsServices;
  readonly initialRolePreset?: EmbedRolePreset;
  readonly children: ReactNode;
}) {
  const [storeTier, setStoreTier] = useState<WowViewStoreTier | null>(
    null,
  );
  const [ready, setReady] = useState(false);
  const [rolePreset, setRolePreset] =
    useState<EmbedRolePreset>(initialRolePreset);
  const [colorMode, setColorMode] = useState<ColorMode>(detectColorMode);
  const [refreshTick, setRefreshTick] = useState(0);
  const [entriesById, setEntriesById] = useState<
    ReadonlyMap<string, DatasetEntry>
  >(() => new Map());
  const [state, setState] = useState<{
    readonly datasets: DatasetsState["datasets"];
    readonly duplicates: DatasetsState["duplicates"];
    readonly status: DatasetsState["status"];
    readonly error: Issue | null;
  }>({
    datasets: [],
    duplicates: [],
    status: "loading",
    error: null,
  });

  const bootedRef = useRef(false);

  useEffect(() => {
    if (typeof document !== "undefined") {
      document.documentElement.classList.toggle("dark", colorMode === "dark");
    }
    try {
      window.localStorage.setItem(COLOR_MODE_STORAGE_KEY, colorMode);
    } catch {
      // Ignore storage write errors.
    }
  }, [colorMode]);

  useEffect(() => {
    let active = true;

    async function load() {
      setState((current) => ({ ...current, status: "loading", error: null }));
      try {
        if (!bootedRef.current) {
          const result = await services.app.ready();
          bootedRef.current = true;
          if (!active) return;
          setStoreTier(result.storeTier);
          setReady(true);
          const listed = await services.app.datasetClient
            .list()
            .catch(() => ({ datasets: [] as readonly DatasetEntry[] }));
          if (!active) return;
          setEntriesById(
            new Map(
              listed.datasets.map((entry) => [
                `${entry.context}.${entry.dataset}`,
                entry,
              ]),
            ),
          );
          setState({
            datasets: result.datasets,
            duplicates: [],
            status: "success",
            error: null,
          });
        } else {
          const refreshed = await services.app.refreshDatasets();
          const listed = await services.app.datasetClient
            .list()
            .catch(() => ({ datasets: [] as readonly DatasetEntry[] }));
          if (!active) return;
          setEntriesById(
            new Map(
              listed.datasets.map((entry) => [
                `${entry.context}.${entry.dataset}`,
                entry,
              ]),
            ),
          );
          setState({
            datasets: refreshed.datasets,
            duplicates: refreshed.duplicates,
            status: "success",
            error: null,
          });
        }
      } catch (caught: unknown) {
        if (!active) return;
        setReady(true);
        setState((current) => ({
          ...current,
          status: "error",
          error: toReadIssue(caught),
        }));
      }
    }

    void load();
    return () => {
      active = false;
    };
  }, [services, refreshTick]);

  const refresh = useCallback(() => {
    setRefreshTick((n) => n + 1);
  }, []);

  const toggleColorMode = useCallback(() => {
    setColorMode((current) => (current === "dark" ? "light" : "dark"));
  }, []);

  const datasetsState = useMemo<DatasetsState>(
    () => ({
      datasets: state.datasets,
      duplicates: state.duplicates,
      status: state.status,
      error: state.error,
      refresh,
    }),
    [state, refresh],
  );

  const datasetCards = useMemo<readonly DatasetCardMeta[]>(() => {
    return state.datasets.map((resource) => {
      const entry = entriesById.get(resource.id);
      const rawDef = services.app.engine.definitions.get(resource.id);
      const definition = rawDef?.kind === "data" ? rawDef : undefined;
      const title =
        entry?.title ?? resource.entry.title ?? definition?.title ?? resource.id;
      const tags = entry?.tags?.length ? entry.tags : [resource.entry.context];
      return {
        id: resource.id,
        context: resource.entry.context,
        dataset: resource.entry.dataset,
        title,
        ...(entry?.description ? { description: entry.description } : {}),
        tags,
        ...(entry ? { entry } : {}),
        ...(definition ? { definition } : {}),
      };
    });
  }, [state.datasets, entriesById, services.app.engine]);

  const value = useMemo<InsightsContextValue>(
    () => ({
      services,
      datasetsState,
      datasetCards,
      storeTier,
      ready,
      rolePreset,
      colorMode,
      setRolePreset,
      toggleColorMode,
      refresh,
    }),
    [
      services,
      datasetsState,
      datasetCards,
      storeTier,
      ready,
      rolePreset,
      colorMode,
      toggleColorMode,
      refresh,
    ],
  );

  return (
    <InsightsContext.Provider value={value}>
      {children}
    </InsightsContext.Provider>
  );
}
