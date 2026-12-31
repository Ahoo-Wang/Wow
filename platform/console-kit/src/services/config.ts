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

import { REQUEST_TIMEOUT } from "./requestTimeout.js";

/** Runtime view store settings served by `GET /console-config.json`. */
export interface ConsoleViewStoreConfig {
  readonly enabled: boolean;
  readonly basePath: string;
}

/** Runtime console configuration read once before creating services. */
export interface ConsoleConfig {
  readonly viewStore: ConsoleViewStoreConfig;
}

/** What a server that has no such route (404) gives: saved views stay in browser storage. */
export const DEFAULT_CONSOLE_CONFIG: ConsoleConfig = {
  viewStore: {
    enabled: false,
    basePath: "",
  },
};

export const CONSOLE_CONFIG_PATH = "/console-config.json";

/**
 * Whether a path stays on the console's own origin: it starts with a single `/`
 * and holds no `.` or `..` segment (percent-encoded or with `;` matrix
 * parameters included), `://`, `?`, `#`, `\`, white space or control character.
 * The console servers hold the same rule; the shared table
 * `same-origin-paths.json` keeps them equal.
 */
function isSameOriginPath(path: string): boolean {
  return (
    path.startsWith("/") &&
    !path.startsWith("//") &&
    !path.includes("://") &&
    // Not `\s`, which adds U+FEFF: the servers' rule does not.
    !/[?#\\\p{White_Space}\p{Cc}]/u.test(path) &&
    !/\/(?:\.|%2e){1,2}(?:[/;]|$)/i.test(path)
  );
}

function normalizeBasePath(value: unknown): string | null {
  if (value === undefined || value === null) return "";
  // Before trimming, which could drop a control character at either end.
  if (typeof value !== "string" || /\p{Cc}/u.test(value)) return null;
  // Not `trim()`, which drops U+FEFF too: the servers' trimming does not.
  const trimmed = value.replace(/^\p{White_Space}+|\p{White_Space}+$/gu, "");
  if (trimmed === "") return "";
  return isSameOriginPath(trimmed) ? trimmed.replace(/\/+$/, "") : null;
}

/**
 * Why the configuration could not be read: the server answered with an error
 * (`status`), did not answer within {@link REQUEST_TIMEOUT} (`timeout`) or at
 * all (`unreachable`), or answered something that is no configuration
 * (`unreadable`).
 */
export type ConsoleConfigFailure =
  | "status"
  | "timeout"
  | "unreachable"
  | "unreadable";

/** The configuration could not be read. Its message quotes nothing of the answer's body. */
export class ConsoleConfigError extends Error {
  override readonly name = "ConsoleConfigError";

  constructor(
    readonly failure: ConsoleConfigFailure,
    /** The answer's status, for a `status` failure. */
    readonly status?: number,
    options?: ErrorOptions,
  ) {
    super(
      `GET ${CONSOLE_CONFIG_PATH}: ${failure}${status === undefined ? "" : ` ${status}`}`,
      options,
    );
  }
}

function parseConsoleConfig(body: string): ConsoleConfig {
  let raw: unknown;
  try {
    raw = JSON.parse(body);
  } catch {
    // The SyntaxError quotes the body, which may be a gateway's own page.
    throw new ConsoleConfigError("unreadable");
  }
  const viewStore = (raw as { viewStore?: unknown } | null)?.viewStore;
  const { enabled, basePath } = (viewStore ?? {}) as {
    enabled?: unknown;
    basePath?: unknown;
  };
  const normalizedBasePath = normalizeBasePath(basePath);
  if (typeof enabled !== "boolean" || normalizedBasePath === null)
    throw new ConsoleConfigError("unreadable");
  return { viewStore: { enabled, basePath: normalizedBasePath } };
}

/**
 * Reads the runtime console configuration from `GET /console-config.json`,
 * before the console starts. Only a 404 gives {@link DEFAULT_CONSOLE_CONFIG}:
 * the console's own server always answers this route, so any other failure is
 * a {@link ConsoleConfigError} and never "there is no view store".
 */
export async function loadConsoleConfig(
  fetchImpl: typeof fetch = fetch,
): Promise<ConsoleConfig> {
  // Over the body too, not the head alone.
  const signal = AbortSignal.timeout(REQUEST_TIMEOUT);
  let response: Response;
  let body: string;
  try {
    response = await fetchImpl(CONSOLE_CONFIG_PATH, {
      cache: "no-store",
      headers: { Accept: "application/json" },
      signal,
    });
    body = response.ok ? await response.text() : "";
  } catch (cause) {
    throw new ConsoleConfigError(
      signal.aborted ? "timeout" : "unreachable",
      undefined,
      { cause },
    );
  }
  if (response.status === 404) return DEFAULT_CONSOLE_CONFIG;
  if (!response.ok) throw new ConsoleConfigError("status", response.status);
  return parseConsoleConfig(body);
}
