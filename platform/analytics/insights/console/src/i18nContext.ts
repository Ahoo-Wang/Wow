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

import type { SignedOut } from "@ahoo-wang/wow-console-kit";
import type { CallerFormLabels } from "@ahoo-wang/wow-console-kit/app";
import type { ViewMessages } from "@ahoo-wang/wow-view-engine/ui/embed";
import { createContext, useContext } from "react";

export type Locale = "zh-CN" | "en";

export interface CallerMessages extends CallerFormLabels {
  readonly link: string;
  readonly nobody: string;
  readonly needed: string;
  readonly signedOut: Readonly<Record<SignedOut, string>>;
}

export interface PortalMessages {
  readonly brandTitle: string;
  readonly brandSubtitle: string;
  readonly caller: CallerMessages;
  readonly nav: {
    readonly plaza: string;
    readonly explore: string;
    readonly dashboards: string;
    readonly embed: string;
  };
  readonly role: {
    readonly label: string;
    /** Says that the preset grants nothing. */
    readonly hint: string;
    readonly viewer: string;
    readonly analyst: string;
    readonly admin: string;
  };
  readonly theme: {
    readonly light: string;
    readonly dark: string;
    readonly toggleLabel: string;
  };
  readonly error: {
    readonly title: string;
    readonly description: string;
    readonly retry: string;
    readonly home: string;
  };
  readonly plaza: {
    readonly heading: string;
    readonly subtitle: string;
    readonly searchPlaceholder: string;
    readonly allTopics: string;
    readonly favoritesOnly: string;
    readonly refresh: string;
    readonly loading: string;
    readonly emptyTitle: string;
    readonly emptyBody: string;
    readonly noMatchTitle: string;
    readonly noMatchBody: string;
    readonly errorTitle: string;
    readonly retry: string;
    readonly exploreAction: string;
    readonly embedAction: string;
    readonly guideAction: string;
    readonly favoriteAdd: string;
    readonly favoriteRemove: string;
    readonly metricsLabel: string;
    readonly scopedBadge: string;
    readonly maskedBadge: string;
    readonly guideTitle: string;
    readonly guideClose: string;
    readonly guideEmptyFields: string;
    readonly guideSensitiveNote: string;
    readonly guideSummaryLabel: string;
    readonly guideColumnsLabel: string;
    readonly countSummary: (shown: number, total: number) => string;
  };
  /** Whose datasets a page may miss, `{services}`. */
  readonly missingDatasets: string;
  /** Datasets whose details could not be read, `{datasets}`. */
  readonly missingDatasetDetails: string;
  /** Catalogs that could not be listed, `{count}`. */
  readonly missingDatasetCatalogs: string;
  /** Stored dataset wordings could not be read. */
  readonly missingDatasetWordings: string;
  readonly explore: {
    readonly heading: string;
    readonly subtitle: string;
    readonly backToPlaza: string;
  };
  readonly dashboards: {
    readonly heading: string;
    readonly subtitle: string;
    readonly storageShared: string;
    readonly storageLocal: string;
    readonly storageSession: string;
    readonly storageLocalHint: string;
  };
  readonly embed: {
    readonly heading: string;
    readonly subtitle: string;
    readonly datasetLabel: string;
    readonly noDatasets: string;
    readonly modeLabel: string;
    readonly modes: {
      readonly quickAnalysis: { readonly label: string; readonly desc: string };
      readonly quickTable: { readonly label: string; readonly desc: string };
      readonly viewHost: { readonly label: string; readonly desc: string };
      readonly viewApp: { readonly label: string; readonly desc: string };
    };
    readonly heightLabel: string;
    readonly interactionLabel: string;
    readonly interactionFull: string;
    readonly interactionReadOnly: string;
    readonly codeTitle: string;
    readonly copyCode: string;
    readonly copied: string;
    readonly previewTitle: string;
    readonly previewSubtitle: string;
    readonly openInExplorer: string;
  };
}

export interface I18nContextValue {
  readonly locale: Locale;
  readonly messages: PortalMessages;
  readonly engineMessages: ViewMessages;
  setLocale(locale: Locale): void;
  toggleLocale(): void;
}

export const I18nContext = createContext<I18nContextValue | null>(null);

export function useI18n(): I18nContextValue {
  const ctx = useContext(I18nContext);
  if (!ctx) {
    throw new Error("useI18n must be used within an I18nProvider.");
  }
  return ctx;
}
