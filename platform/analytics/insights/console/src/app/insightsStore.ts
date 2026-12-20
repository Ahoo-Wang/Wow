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
import type { DataViewDefinition } from "@ahoo-wang/wow-view-engine";
import type { DatasetsState } from "@ahoo-wang/wow-view-engine/react";
import type {
  ColorMode,
  WowViewStoreTier,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import { createContext, useContext } from "react";
import type { EmbedRolePreset } from "@/lib/embedSnippets.ts";
import type { InsightsServices } from "@/services/insights.ts";

export interface DatasetCardMeta {
  readonly id: string;
  readonly context: string;
  readonly dataset: string;
  readonly title: string;
  readonly description?: string;
  readonly tags: readonly string[];
  readonly entry?: DatasetEntry;
  readonly definition?: DataViewDefinition;
}

export interface InsightsContextValue {
  readonly services: InsightsServices;
  readonly datasetsState: DatasetsState;
  readonly datasetCards: readonly DatasetCardMeta[];
  /** Where boards are kept; `null` until the store is known. */
  readonly storeTier: WowViewStoreTier | null;
  readonly ready: boolean;
  readonly rolePreset: EmbedRolePreset;
  readonly colorMode: ColorMode;
  setRolePreset(preset: EmbedRolePreset): void;
  toggleColorMode(): void;
  refresh(): void;
}

export const InsightsContext = createContext<InsightsContextValue | null>(null);

export function useInsights(): InsightsContextValue {
  const ctx = useContext(InsightsContext);
  if (!ctx) {
    throw new Error("useInsights must be used within an InsightsProvider.");
  }
  return ctx;
}
