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

/** Runtime view store settings served by `GET /console-config.json`. */
export interface ConsoleViewStoreConfig {
  readonly enabled: boolean;
  readonly basePath: string;
}

/** Runtime console configuration read once before creating services. */
export interface ConsoleConfig {
  readonly viewStore: ConsoleViewStoreConfig;
}

/** Backwards-compatible default: keep saved views in browser storage. */
export const DEFAULT_CONSOLE_CONFIG: ConsoleConfig = {
  viewStore: {
    enabled: false,
    basePath: "",
  },
};

export const CONSOLE_CONFIG_PATH = "/console-config.json";

function normalizeBasePath(value: unknown): string | null {
  if (value === undefined || value === null) return "";
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  if (trimmed === "") return "";
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\") ||
    trimmed.includes("?") ||
    trimmed.includes("#") ||
    /\s/.test(trimmed)
  ) {
    return null;
  }
  return trimmed.replace(/\/+$/, "");
}

function parseConsoleConfig(raw: unknown): ConsoleConfig {
  if (typeof raw !== "object" || raw === null) return DEFAULT_CONSOLE_CONFIG;
  const viewStore = (raw as { viewStore?: unknown }).viewStore;
  if (typeof viewStore !== "object" || viewStore === null) {
    return DEFAULT_CONSOLE_CONFIG;
  }
  const { enabled, basePath } = viewStore as {
    enabled?: unknown;
    basePath?: unknown;
  };
  const normalizedBasePath = normalizeBasePath(basePath);
  if (normalizedBasePath === null) return DEFAULT_CONSOLE_CONFIG;
  if (enabled !== true) {
    return { viewStore: { enabled: false, basePath: normalizedBasePath } };
  }
  return { viewStore: { enabled: true, basePath: normalizedBasePath } };
}

/**
 * Reads runtime console configuration from `GET /console-config.json` before
 * mounting the app. Falls back to {@link DEFAULT_CONSOLE_CONFIG} on 404,
 * network error, or malformed JSON so local development without a server stays
 * backwards-compatible.
 */
export async function loadConsoleConfig(
  fetchImpl: typeof fetch = fetch,
): Promise<ConsoleConfig> {
  try {
    const response = await fetchImpl(CONSOLE_CONFIG_PATH, {
      cache: "no-store",
      headers: { Accept: "application/json" },
    });
    if (!response.ok) return DEFAULT_CONSOLE_CONFIG;
    return parseConsoleConfig(await response.json());
  } catch {
    return DEFAULT_CONSOLE_CONFIG;
  }
}
