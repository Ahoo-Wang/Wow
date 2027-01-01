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

import {
  useCallback,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import type { DatasetResource } from "@ahoo-wang/wow-view-engine";
import { useDatasets } from "@ahoo-wang/wow-view-engine/react";
import { useReactRouter } from "@ahoo-wang/wow-view-engine/react-router";
import { ViewHost } from "@ahoo-wang/wow-view-engine/ui";
import { useI18n } from "@/i18n.tsx";
import { callerKey } from "@/services/caller.ts";
import { notFound } from "@/services/routes.ts";
import { consoleBindings } from "@/views/bindings.ts";
import { datasetCellRenderers } from "@/views/datasetCells.tsx";
import { engineMessages } from "@/views/messages.ts";
import {
  REFERENCE_WORDS,
  referenceActionMessages,
  referenceActions,
  type ReferenceActions,
} from "@/views/referenceActions.ts";
import {
  ServedProvider,
  type ReferenceFailure,
  type Served,
} from "./served.tsx";
import { useCaller, useServices, useSettings } from "./services.tsx";
import { COLOR_MODE_STORAGE_KEY } from "./ThemeMenu.tsx";

/** Wow's blue, the console's brand over the engine's default look. */
const BRAND = "oklch(0.546 0.245 262.881)";

/** One read of the actions the rows of the datasets it was `for` offer. */
interface ReferencesRead {
  for: readonly DatasetResource[];
  actions: Readonly<Record<string, ReferenceActions>>;
  failures: readonly ReferenceFailure[];
}

const NOTHING_READ: ReferencesRead = { for: [], actions: {}, failures: [] };

/**
 * The actions each served dataset's rows offer, read again whenever the
 * datasets are, and on `retry`. One the catalog has none for (a 404: it
 * serves no such dataset, or an older one no such route) offers none; one
 * whose could not be read offers none either, and is among the `failures`.
 */
function useReferences(datasets: readonly DatasetResource[]) {
  const { references } = useServices();
  const [read, setRead] = useState(NOTHING_READ);
  const [retries, setRetries] = useState(0);
  const retry = useCallback(() => setRetries((count) => count + 1), []);
  useEffect(() => {
    let live = true;
    const actions: Record<string, ReferenceActions> = {};
    Promise.all(
      datasets.map(({ id }) =>
        references.actions(id).then(
          (offered): ReferenceFailure | null => {
            actions[id] = offered;
            return null;
          },
          (error: unknown) => {
            console.warn(`[datasets] ${id} offers no row actions`, error);
            return notFound(error) ? null : { dataset: id, error };
          },
        ),
      ),
    ).then((entries) => {
      const failures = entries.filter((entry) => entry !== null);
      if (live) setRead({ for: datasets, actions, failures });
    });
    return () => {
      live = false;
    };
  }, [datasets, references, retries]);
  const current = read.for === datasets ? read : NOTHING_READ;
  return { actions: current.actions, failures: current.failures, retry };
}

/**
 * The datasets the node serves (the view engine's `useDatasets`), read again
 * for each caller — another one sees other datasets and may act on other
 * rows — and on `refresh`, with the actions their rows offer.
 */
function useServed(): Served {
  const { datasets } = useServices();
  const caller = useCaller();
  const served = useDatasets(
    datasets,
    caller ? { key: callerKey(caller) } : { paused: true },
  );
  const { actions, failures, retry } = useReferences(served.datasets);
  return useMemo(
    () => ({
      ...served,
      references: actions,
      referenceFailures: failures,
      retryReferences: retry,
    }),
    [served, actions, failures, retry],
  );
}

/**
 * The console as the view engine's host (host-integration.md 4.2): its one
 * engine, its route table and the data owner's actions, the datasets served
 * with their rows' actions, the router, the language in force, and the
 * engine's theme.
 */
export function CatalogHost({ children }: { children: ReactNode }) {
  const { engine, commands, references, settings: store } = useServices();
  const { locale } = useI18n();
  const served = useServed();
  const caller = useCaller();
  const settings = useSettings();
  // The catalog answers nobody: its settings are read once someone calls, and
  // one caller's read is not waited for, nor its failure said, for another.
  useEffect(() => {
    if (caller) store.load(callerKey(caller));
    else store.abandon();
  }, [caller, store]);
  const bindings = useMemo(
    () =>
      consoleBindings(
        commands,
        served.datasets,
        (id) => {
          const actions = served.references[id];
          return actions
            ? referenceActions(
                actions,
                references.send,
                REFERENCE_WORDS[locale],
              )
            : undefined;
        },
        {
          // By the token's roles also where CoSec's policies decide, which
          // the console cannot read ahead: what is not known is not offered.
          roles: () => caller?.roles ?? [],
          settings,
          locale,
        },
      ),
    [
      commands,
      served.datasets,
      served.references,
      references.send,
      locale,
      caller,
      settings,
    ],
  );
  const messages = useMemo(
    () => ({
      ...engineMessages(locale),
      ...referenceActionMessages(served.references, REFERENCE_WORDS[locale]),
    }),
    [locale, served.references],
  );
  const cellRenderers = useMemo(() => datasetCellRenderers(locale), [locale]);
  return (
    <ServedProvider served={served}>
      <ViewHost
        engine={engine}
        router={useReactRouter()}
        locale={locale}
        messages={messages}
        bindings={bindings}
        cellRenderers={cellRenderers}
        brand={BRAND}
        rememberColorMode={COLOR_MODE_STORAGE_KEY}
      >
        {children}
      </ViewHost>
    </ServedProvider>
  );
}
