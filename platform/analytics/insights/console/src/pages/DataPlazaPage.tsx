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

import { DatasetPlaza } from "@ahoo-wang/wow-view-engine/ui/workbench";
import { Code2Icon } from "lucide-react";
import { useCallback, useMemo } from "react";
import { Link, useNavigate } from "react-router";
import { useCaller, useInsights } from "@/app/insightsStore.ts";
import { useI18n } from "@/i18nContext.ts";
import { useFavoriteDatasets } from "@/lib/favorites.ts";

export function DataPlazaPage() {
  const { messages } = useI18n();
  const { datasetsState } = useInsights();
  const { favorites, toggleFavorite } = useFavoriteDatasets(useCaller());
  const navigate = useNavigate();

  const favoriteList = useMemo(() => [...favorites], [favorites]);
  const handleSelect = useCallback(
    (datasetId: string) => {
      void navigate(`/explore?dataset=${encodeURIComponent(datasetId)}`);
    },
    [navigate],
  );

  return (
    <DatasetPlaza
      datasets={datasetsState}
      onSelect={handleSelect}
      favorites={favoriteList}
      onToggleFavorite={toggleFavorite}
      title={messages.plaza.heading}
      subtitle={messages.plaza.subtitle}
      renderCardAction={(dataset) => (
        <Link
          to={`/embed?dataset=${encodeURIComponent(dataset.id)}`}
          className="inline-flex h-7 items-center gap-1 rounded-md border border-border bg-background px-2.5 text-xs font-medium text-foreground no-underline transition-colors hover:bg-muted"
        >
          <Code2Icon className="h-3.5 w-3.5" aria-hidden="true" />
          <span>{messages.plaza.embedAction}</span>
        </Link>
      )}
      className="p-0 sm:p-0"
    />
  );
}
