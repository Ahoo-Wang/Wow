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

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useSearchParams } from "react-router";
import { useDatasets } from "@ahoo-wang/wow-view-engine/react";
import { useReactRouter } from "@ahoo-wang/wow-view-engine/react-router";
import {
  DatasetWorkbench,
  ViewHost,
  type WowViewStoreTier,
} from "@ahoo-wang/wow-view-engine/ui";
import {
  analyticsRolePreset,
  createEshopAnalyticsApp,
} from "@/analytics/eshopAnalytics";
import { Badge } from "@/components/ui/badge";
import { useSession } from "@/shop/session";
import { useTitle } from "@/shop/useLoad";

const DATASET_PARAM = "dataset";
const VIEW_PARAM = "view";

const STORE_TIER_LABEL: Record<WowViewStoreTier, string> = {
  remote: "Remote view store",
  local: "Browser local views",
  ephemeral: "Session views",
};

/**
 * Dataset analytics workbench powered by `createWowViewApp` and `ViewHost`.
 * Automatically bridges the eShop shadcn theme (`tokenSource="auto"`), probes
 * `/view-store/capabilities` with local fallback, and adapts controls to the
 * active user role (`analyst` for employees, `viewer` for buyers).
 */
export function AnalyticsPage() {
  useTitle("Analytics");
  const { user, clients } = useSession();
  const router = useReactRouter();
  const [params, setParams] = useSearchParams();
  const rolePreset = analyticsRolePreset(user);
  const [storeTier, setStoreTier] = useState<WowViewStoreTier | null>(null);

  const app = useMemo(
    () => createEshopAnalyticsApp(user, clients),
    [user, clients],
  );
  const initializedRef = useRef(false);
  // The apps a cleanup is about to dispose. StrictMode runs the effect again
  // for the same app right after its cleanup: that run keeps the app.
  const disposingRef = useRef(new Set<typeof app>());

  useEffect(() => {
    const disposing = disposingRef.current;
    initializedRef.current = false;
    disposing.delete(app);
    return () => {
      disposing.add(app);
      queueMicrotask(() => {
        if (!disposing.delete(app)) return;
        app.dispose();
      });
    };
  }, [app]);

  const datasetsSource = useMemo(
    () => ({
      async refresh(options?: { signal?: AbortSignal }) {
        if (!initializedRef.current) {
          try {
            const ready = await app.ready();
            setStoreTier(ready.storeTier);
            return {
              datasets: ready.datasets,
              duplicates: ready.duplicates,
              missing: ready.missing,
            };
          } finally {
            initializedRef.current = true;
          }
        }
        return app.refreshDatasets(options);
      },
    }),
    [app],
  );

  const served = useDatasets(datasetsSource, { key: user.id });

  const onDatasetChange = useCallback(
    (dataset: string) => setParams({ [DATASET_PARAM]: dataset }),
    [setParams],
  );

  const onInstanceChange = useCallback(
    (view: string | null) =>
      setParams((current) => {
        const next = new URLSearchParams(current);
        if (view === null) next.delete(VIEW_PARAM);
        else next.set(VIEW_PARAM, view);
        return next;
      }),
    [setParams],
  );

  return (
    <div
      className="flex flex-col gap-3"
      data-testid="analytics-page"
      data-role-preset={rolePreset}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-sm text-muted-foreground">
          Explore published datasets as{" "}
          <span className="font-medium text-foreground">{rolePreset}</span>.
        </p>
        {storeTier !== null && (
          <Badge
            variant="outline"
            data-testid="analytics-store-tier"
            data-store-tier={storeTier}
          >
            {STORE_TIER_LABEL[storeTier]}
          </Badge>
        )}
      </div>
      <ViewHost
        app={app}
        router={router}
        tokenSource="auto"
        rolePreset={rolePreset}
        height="auto"
      >
        <DatasetWorkbench
          key={user.id}
          datasets={served}
          datasetId={params.get(DATASET_PARAM)}
          onDatasetChange={onDatasetChange}
          instanceId={params.get(VIEW_PARAM)}
          onInstanceChange={onInstanceChange}
          landmark="region"
        />
      </ViewHost>
    </div>
  );
}
