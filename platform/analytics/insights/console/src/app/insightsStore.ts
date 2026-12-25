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
import type { ConsoleCaller, SignedOut } from "@ahoo-wang/wow-console-kit";
import type { DatasetsState } from "@ahoo-wang/wow-view-engine/react";
import type { QuickDatasetTarget } from "@ahoo-wang/wow-view-engine/ui/embed";
import type {
  ColorMode,
  WowViewApp,
  WowViewStoreTier,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import { createContext, useContext, useSyncExternalStore } from "react";
import type { EmbedRolePreset } from "@/lib/embedSnippets.ts";
import type {
  InsightsServices,
  InsightsSession,
} from "@/services/insights.ts";

export interface DatasetCardMeta {
  readonly id: string;
  readonly title: string;
  /** What an embed of it opens: its directory entry with the path it is served on, or its id. */
  readonly target: QuickDatasetTarget;
}

export interface PortalContextValue {
  readonly services: InsightsServices;
  readonly rolePreset: EmbedRolePreset;
  readonly colorMode: ColorMode;
  setRolePreset(preset: EmbedRolePreset): void;
  toggleColorMode(): void;
}

export interface InsightsContextValue extends PortalContextValue {
  readonly app: WowViewApp;
  /** Session-scoped fetcher for embedded dataset widgets. */
  readonly fetcher: Fetcher;
  readonly datasetsState: DatasetsState;
  readonly datasetCards: readonly DatasetCardMeta[];
  /** Where boards are kept; `null` until the store is known. */
  readonly storeTier: WowViewStoreTier | null;
  refresh(): void;
}

export const PortalContext = createContext<PortalContextValue | null>(null);
export const InsightsContext = createContext<InsightsContextValue | null>(null);

export function usePortal(): PortalContextValue {
  const ctx = useContext(PortalContext);
  if (!ctx) {
    throw new Error("usePortal must be used within an InsightsProvider.");
  }
  return ctx;
}

/** The active caller session, or `null` when nobody is signed in. */
export function useSession(): InsightsSession | null {
  const { session } = usePortal().services;
  return useSyncExternalStore(session.subscribe, session.get);
}

/** The caller in force, redrawn when it changes. */
export function useCaller(): ConsoleCaller | null {
  const { callers } = usePortal().services;
  return useSyncExternalStore(callers.subscribe, callers.get);
}

/** Why the portal was last signed out, redrawn when it changes. */
export function useSignedOut(): SignedOut | null {
  const { callers } = usePortal().services;
  return useSyncExternalStore(callers.subscribe, callers.signedOut);
}

export function useInsights(): InsightsContextValue {
  const ctx = useContext(InsightsContext);
  if (!ctx) {
    throw new Error("useInsights must be used within an active Insights session.");
  }
  return ctx;
}
