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
import {
  AnalyticsCatalogRoutes,
  type CatalogSettings,
} from "@/generated/index.ts";
import { unrouted } from "./routes.ts";

export type { CatalogSettings };

/**
 * The catalog's settings as the console has them: not read yet, read, or
 * not readable, in which case every view is shown and the service has the
 * last word. Not readable is either an older catalog without the route, which
 * has no `error`, or a failure, whose `error` the pages say. It stays so, and
 * the pages with it, while the settings are read again (`retrying`).
 */
export type SettingsState =
  | { status: "reading" }
  | { status: "read"; settings: CatalogSettings }
  | { status: "failed"; error?: unknown; retrying?: boolean };

/**
 * What the catalog this console works with is set to (`GET
 * /analytics-catalog/settings`): its connection, the approvals it takes, and
 * whether its roles decide who sends what. Read once a caller is in force —
 * the catalog answers nobody — and kept: they are the node's, the same for
 * every caller. Until they are read, a read is its caller's: what one asked
 * earlier comes to says nothing to the next.
 */
export class SettingsStore {
  private state: SettingsState = { status: "reading" };
  private reading = false;
  /** Whom the last read was made for. */
  private scope: string | undefined;
  /** Moved on by each read and when its caller leaves: the answer of an earlier one is let go. */
  private generation = 0;
  private readonly listeners = new Set<() => void>();

  constructor(private readonly read: () => Promise<CatalogSettings>) {}

  get = (): SettingsState => this.state;

  /** The settings once read, else `null`. */
  settings = (): CatalogSettings | null =>
    this.state.status === "read" ? this.state.settings : null;

  /**
   * Reads the settings for the caller `scope` names, unless they are read, or
   * being read for that caller; again after a failure. Another caller's
   * failure, or a read still under way for one, is not this one's.
   */
  load(scope?: string): void {
    if (this.state.status === "read") return;
    if (scope !== this.scope) {
      this.scope = scope;
      if (this.state.status === "failed") this.settle({ status: "reading" });
    } else if (this.reading) {
      return;
    } else if (this.state.status === "failed") {
      this.settle({ ...this.state, retrying: true });
    }
    this.reading = true;
    const generation = ++this.generation;
    const answer = (state: SettingsState) => {
      this.reading = false;
      this.settle(state);
    };
    this.read().then(
      (settings) => {
        if (generation === this.generation)
          answer({ status: "read", settings });
      },
      (error: unknown) => {
        if (generation !== this.generation) return;
        console.warn(
          "[settings] the catalog's settings could not be read",
          error,
        );
        answer(
          unrouted(error) ? { status: "failed" } : { status: "failed", error },
        );
      },
    );
  }

  /** Nobody calls any more: what was not read is the next caller's to read anew. */
  abandon(): void {
    this.generation += 1;
    this.reading = false;
    this.scope = undefined;
    if (this.state.status === "failed") this.settle({ status: "reading" });
  }

  private settle(state: SettingsState): void {
    this.state = state;
    for (const listener of this.listeners) listener();
  }

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };
}

/** The settings of the catalog `fetcher` reaches, through its generated client. */
export function settingsStore(fetcher: Fetcher): SettingsStore {
  const routes = new AnalyticsCatalogRoutes({ fetcher });
  return new SettingsStore(() => routes.settings());
}
