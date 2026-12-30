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

import type { Fetcher } from "@ahoo-wang/fetcher";
import {
  invalidateDatasetDirectoryCache,
  type Issue,
} from "@ahoo-wang/wow-view-engine";
import type { DatasetsState } from "@ahoo-wang/wow-view-engine/react";
import type {
  ColorMode,
  WowViewApp,
  WowViewStoreTier,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
  type ReactNode,
} from "react";
import type { EmbedRolePreset } from "@/lib/embedSnippets.ts";
import type { InsightsServices } from "@/services/insights.ts";
import {
  InsightsContext,
  PortalContext,
  type DatasetCardMeta,
  type InsightsContextValue,
  type PortalContextValue,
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
  return {
    code: "dataset.read.failed",
    severity: "error",
    path: [],
    params: {
      reason: caught instanceof Error ? caught.message : String(caught),
    },
  };
}

function SessionProvider({
  portal,
  app,
  fetcher,
  children,
}: {
  readonly portal: PortalContextValue;
  readonly app: WowViewApp;
  readonly fetcher: Fetcher;
  readonly children: ReactNode;
}) {
  const [storeTier, setStoreTier] = useState<WowViewStoreTier | null>(null);
  const [refreshTick, setRefreshTick] = useState(0);
  const [state, setState] = useState<Omit<DatasetsState, "refresh">>({
    datasets: [],
    duplicates: [],
    missing: [],
    status: "loading",
    error: null,
  });

  const bootedRef = useRef(false);

  useEffect(() => {
    let active = true;

    async function load() {
      setState((current) => ({ ...current, status: "loading", error: null }));
      try {
        if (!bootedRef.current) {
          const result = await app.ready();
          bootedRef.current = true;
          if (!active) return;
          setStoreTier(result.storeTier);
          setState({
            datasets: result.datasets,
            duplicates: result.duplicates,
            missing: result.missing,
            status: "success",
            error: null,
          });
          return;
        }
        const refreshed = await app.refreshDatasets();
        if (!active) return;
        setState({ ...refreshed, status: "success", error: null });
      } catch (caught: unknown) {
        if (!active) return;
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
  }, [app, refreshTick]);

  const refresh = useCallback(() => {
    // The embed previews resolve a dataset by its id through the directory
    // kept for the fetcher they are given, which is this session's: the
    // portal's own (`services.fetcher`) is another key of that cache.
    invalidateDatasetDirectoryCache(portal.services.fetcher);
    invalidateDatasetDirectoryCache(fetcher);
    setRefreshTick((n) => n + 1);
  }, [portal.services.fetcher, fetcher]);

  const datasetsState = useMemo<DatasetsState>(
    () => ({ ...state, refresh }),
    [state, refresh],
  );

  const datasetCards = useMemo<readonly DatasetCardMeta[]>(
    () =>
      state.datasets.map(({ id, entry }) => ({
        id,
        title: entry.title ?? app.engine.definitions.get(id)?.title ?? id,
      })),
    [state.datasets, app.engine],
  );

  const value = useMemo<InsightsContextValue>(
    () => ({
      ...portal,
      app,
      fetcher,
      datasetsState,
      datasetCards,
      storeTier,
      refresh,
    }),
    [portal, app, fetcher, datasetsState, datasetCards, storeTier, refresh],
  );

  return (
    <InsightsContext.Provider value={value}>
      {children}
    </InsightsContext.Provider>
  );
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
  const [rolePreset, setRolePreset] =
    useState<EmbedRolePreset>(initialRolePreset);
  const [colorMode, setColorMode] = useState<ColorMode>(detectColorMode);
  const session = useSyncExternalStore(
    services.session.subscribe,
    services.session.get,
  );

  useEffect(() => {
    if (typeof document !== "undefined") {
      document.documentElement.classList.toggle("dark", colorMode === "dark");
    }
  }, [colorMode]);

  const toggleColorMode = useCallback(() => {
    setColorMode((current) => {
      const next: ColorMode = current === "dark" ? "light" : "dark";
      try {
        window.localStorage.setItem(COLOR_MODE_STORAGE_KEY, next);
      } catch {
        // Ignore storage write errors.
      }
      return next;
    });
  }, []);

  const portal = useMemo<PortalContextValue>(
    () => ({
      services,
      rolePreset,
      colorMode,
      setRolePreset,
      toggleColorMode,
    }),
    [services, rolePreset, colorMode, toggleColorMode],
  );

  return (
    <PortalContext.Provider value={portal}>
      {session ? (
        <SessionProvider
          key={session.id}
          portal={portal}
          app={session.app}
          fetcher={session.fetcher}
        >
          {children}
        </SessionProvider>
      ) : (
        children
      )}
    </PortalContext.Provider>
  );
}
