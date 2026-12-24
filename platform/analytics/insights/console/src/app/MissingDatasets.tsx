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

import { useInsights } from "@/app/insightsStore.ts";
import { useI18n } from "@/i18nContext.ts";

/** Whose datasets may be missing, on a page whose engine component does not say it. */
export function MissingDatasets() {
  const { messages } = useI18n();
  const { missing } = useInsights().datasetsState;
  if (missing.length === 0) return null;
  const lines: string[] = [];
  const services = [
    ...new Set(
      missing.flatMap((item) =>
        item.kind === "upstream" ? [item.upstream] : [],
      ),
    ),
  ];
  if (services.length > 0) {
    lines.push(messages.missingDatasets.replace("{services}", services.join(", ")));
  }
  const datasets = [
    ...new Set(
      missing.flatMap((item) =>
        item.kind === "dataset" ? [item.entry.title?.trim() || item.id] : [],
      ),
    ),
  ];
  if (datasets.length > 0) {
    lines.push(
      messages.missingDatasetDetails.replace("{datasets}", datasets.join(", ")),
    );
  }
  const catalogs = new Set(
    missing.flatMap((item) => (item.kind === "catalog" ? [item.catalog] : [])),
  ).size;
  if (catalogs > 0) {
    lines.push(
      messages.missingDatasetCatalogs.replace("{count}", String(catalogs)),
    );
  }
  if (missing.some((item) => item.kind === "wordings")) {
    lines.push(messages.missingDatasetWordings);
  }
  if (lines.length === 0) return null;
  return (
    <p
      role="alert"
      className="rounded-lg border border-border bg-card px-3 py-2 text-sm text-muted-foreground"
    >
      {lines.join(" ")}
    </p>
  );
}
