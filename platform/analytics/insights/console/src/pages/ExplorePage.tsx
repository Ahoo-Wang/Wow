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

import { DatasetWorkbench } from "@ahoo-wang/wow-view-engine/ui/workbench";
import { ArrowLeftIcon } from "lucide-react";
import { useCallback } from "react";
import { Link, useSearchParams } from "react-router";
import { useInsights } from "@/app/insightsStore.ts";
import { useI18n } from "@/i18nContext.ts";

export function ExplorePage() {
  const { messages } = useI18n();
  const { datasetsState } = useInsights();
  const [searchParams, setSearchParams] = useSearchParams();

  const datasetId = searchParams.get("dataset");
  const instanceId = searchParams.get("view");

  const handleDatasetChange = useCallback(
    (nextId: string) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.set("dataset", nextId);
          next.delete("view");
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  const handleInstanceChange = useCallback(
    (nextInstanceId: string | null) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          if (nextInstanceId) {
            next.set("view", nextInstanceId);
          } else {
            next.delete("view");
          }
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-4">
      <div className="flex flex-col gap-2 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <h1 className="text-2xl font-semibold tracking-tight">
            {messages.explore.heading}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            {messages.explore.subtitle}
          </p>
        </div>

        <Link
          to="/plaza"
          className="inline-flex h-8 items-center gap-1.5 self-start rounded-md border border-border bg-card px-3 text-xs font-medium text-foreground no-underline transition-colors hover:bg-muted sm:self-auto"
        >
          <ArrowLeftIcon className="h-3.5 w-3.5" aria-hidden="true" />
          <span>{messages.explore.backToPlaza}</span>
        </Link>
      </div>

      <div className="flex min-h-[560px] flex-1 flex-col overflow-hidden rounded-xl border border-border bg-card shadow-xs">
        <DatasetWorkbench
          datasets={datasetsState}
          datasetId={datasetId}
          defaultView="dataset"
          onDatasetChange={handleDatasetChange}
          instanceId={instanceId}
          onInstanceChange={handleInstanceChange}
          className="min-h-[560px] flex-1"
        />
      </div>
    </div>
  );
}
