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

import { Fetcher } from "@ahoo-wang/fetcher";
import { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import type { ViewEngine } from "@ahoo-wang/wow-view-engine";
import { historySource, type HistorySource } from "@/detail/entryHistory.ts";
import {
  topologyService,
  type TopologyService,
} from "@/topology/topologyService.ts";
import {
  createOpsEngine,
  createOpsViewStore,
  parkedSource,
} from "@/views/engine.ts";
import { parkedCommands, type ParkedCommands } from "@/views/parkedCommands.ts";
import { CallerStore, callerHeaders, forgetOnChange } from "./caller.ts";
import {
  DEFAULT_CONSOLE_CONFIG,
  withCoSec,
  type ConsoleConfig,
} from "@ahoo-wang/wow-console-kit";

/** What the console talks to the ops service with. */
export interface OpsServices {
  callers: CallerStore;
  fetcher: Fetcher;
  commands: ParkedCommands;
  engine: ViewEngine;
  /** An entry's event streams: its history. */
  history: HistorySource;
  /** Active bounded-context static topologies and operator removal. */
  topology: TopologyService;
}

/**
 * How long a request is waited for, in milliseconds: a service that stops
 * answering ends in an error the page says, rather than a page that reads
 * 「正在查询」 for ever. An action waits for its snapshot inside it too.
 */
export const REQUEST_TIMEOUT = 30_000;

/**
 * The console's services on one fetcher, same-origin: the ops server serves
 * the console and the API from one place, and Vite forwards the API in
 * development. Every request carries the caller in force: the CoSec token it
 * signed in with, or the headers of a local run. A token the service refuses
 * (401) signs the console out.
 */
export function createOpsServices(
  tokens: TokenStorage = new TokenStorage(),
  callers: CallerStore = new CallerStore(undefined, tokens),
  fetcher: Fetcher = new Fetcher({ baseURL: "", timeout: REQUEST_TIMEOUT }),
  config: ConsoleConfig = DEFAULT_CONSOLE_CONFIG,
): OpsServices {
  // A 401 signs out only the caller whose credentials the refused request
  // carried — a token the gateway or the service refused, or a caller of
  // headers a deployment does not read — and the sign-in page says which.
  withCoSec(fetcher, tokens, (exchange) => callers.refused(exchange));
  fetcher.interceptors.request.use(callerHeaders(callers.get));
  const store = config.viewStore.enabled
    ? createOpsViewStore(fetcher, callers.get, config.viewStore.basePath)
    : undefined;
  const engine = createOpsEngine({
    source: parkedSource(fetcher),
    ...(store ? { store } : {}),
  });
  forgetOnChange(callers, engine);
  return {
    callers,
    fetcher,
    commands: parkedCommands(fetcher),
    engine,
    history: historySource(fetcher),
    topology: topologyService(fetcher),
  };
}
