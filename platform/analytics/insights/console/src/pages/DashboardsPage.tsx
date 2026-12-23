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

import { DashboardWorkbench } from "@ahoo-wang/wow-view-engine/ui/dashboard";
import { CloudIcon, HardDriveIcon } from "lucide-react";
import { useCallback } from "react";
import { useSearchParams } from "react-router";
import { useInsights } from "@/app/insightsStore.ts";
import { MissingDatasets } from "@/app/MissingDatasets.tsx";
import { useI18n } from "@/i18nContext.ts";
import { INSIGHTS_DASHBOARD_ID } from "@/services/insights.ts";

export function DashboardsPage() {
  const { messages } = useI18n();
  const { storeTier } = useInsights();
  const [searchParams, setSearchParams] = useSearchParams();

  const boardId = searchParams.get("board");

  const handleBoardChange = useCallback(
    (nextBoardId: string | null) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          if (nextBoardId) {
            next.set("board", nextBoardId);
          } else {
            next.delete("board");
          }
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  const storageLabel =
    storeTier === "remote"
      ? messages.dashboards.storageShared
      : storeTier === "local"
        ? messages.dashboards.storageLocal
        : messages.dashboards.storageSession;

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-4">
      <div className="flex flex-col gap-2 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <h1 className="text-2xl font-semibold tracking-tight">
            {messages.dashboards.heading}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            {messages.dashboards.subtitle}
          </p>
        </div>

        {storeTier !== null && (
          <span
            data-store-tier={storeTier}
            className={[
              "inline-flex items-center gap-1.5 self-start rounded-full border px-3 py-1 text-xs font-medium sm:self-auto",
              storeTier === "remote"
                ? "border-primary/30 bg-accent text-accent-foreground"
                : "border-border bg-card text-muted-foreground",
            ].join(" ")}
          >
            {storeTier === "remote" ? (
              <CloudIcon className="h-3.5 w-3.5" aria-hidden="true" />
            ) : (
              <HardDriveIcon className="h-3.5 w-3.5" aria-hidden="true" />
            )}
            <span>{storageLabel}</span>
          </span>
        )}
      </div>

      {storeTier !== null && storeTier !== "remote" && (
        <div className="rounded-lg border border-border bg-muted/50 px-3.5 py-2 text-xs text-muted-foreground">
          {messages.dashboards.storageLocalHint}
        </div>
      )}

      <MissingDatasets />

      <div className="flex min-h-[580px] flex-1 flex-col overflow-hidden rounded-xl border border-border bg-card shadow-xs">
        <DashboardWorkbench
          definitionId={INSIGHTS_DASHBOARD_ID}
          instanceId={boardId}
          onInstanceChange={handleBoardChange}
        />
      </div>
    </div>
  );
}
