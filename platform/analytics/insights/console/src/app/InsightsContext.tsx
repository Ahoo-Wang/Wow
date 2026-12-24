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
  return {
    code: "dataset.read.failed",
    severity: "error",
    path: [],
    params: {
      reason: caught instanceof Error ? caught.message : String(caught),
    },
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
  const [state, setState] = useState<Omit<DatasetsState, "refresh">>({
    datasets: [],
    duplicates: [],
    missing: [],
    status: "loading",
    error: null,
  });

  const bootedRef = useRef(false);

  useEffect(() => {
    if (typeof document !== "undefined") {
      document.documentElement.classList.toggle("dark", colorMode === "dark");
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
          setState({
            datasets: result.datasets,
            duplicates: result.duplicates,
            missing: result.missing,
            status: "success",
            error: null,
          });
          return;
        }
        const refreshed = await services.app.refreshDatasets();
        if (!active) return;
        setState({ ...refreshed, status: "success", error: null });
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

  const datasetsState = useMemo<DatasetsState>(
    () => ({ ...state, refresh }),
    [state, refresh],
  );

  const datasetCards = useMemo<readonly DatasetCardMeta[]>(
    () =>
      state.datasets.map(({ id, entry }) => ({
        id,
        title:
          entry.title ??
          services.app.engine.definitions.get(id)?.title ??
          id,
        target:
          entry.path === undefined ? id : { ...entry, path: entry.path },
      })),
    [state.datasets, services.app.engine],
  );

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
