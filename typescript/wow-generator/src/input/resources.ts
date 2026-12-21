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

import { readFile } from 'fs';

/** How long a remote document may take before the request is abandoned. */
export const DEFAULT_HTTP_TIMEOUT_MS = 30_000;

/** Maximum size in bytes accepted for a remote Manifest or configuration document. */
export const DEFAULT_MAX_HTTP_BYTES = 50 * 1024 * 1024;

/**
 * Options for loading a resource over HTTP. Files ignore them.
 */
export interface LoadResourceOptions {
  /** Request headers, for example `Authorization`. */
  readonly headers?: Record<string, string>;
  /** Milliseconds before the request is abandoned. */
  readonly timeoutMs?: number;
  /** Maximum response size in bytes accepted over http(s). */
  readonly maxBytes?: number;
  /** Abandons the request when it aborts, as an interrupted run does. */
  readonly signal?: AbortSignal;
}

/**
 * Removes credentials, query parameters, and fragments from an http(s) URL so
 * tokens carried in a query string never land in logs or error messages (#9889).
 */
export function redactLocation(path: string): string {
  if (!isHttpLocation(path)) return path;
  try {
    const parsed = new URL(path);
    parsed.username = '';
    parsed.password = '';
    parsed.search = '';
    parsed.hash = '';
    return parsed.toString();
  } catch {
    return path.replace(/[?#].*$/, '');
  }
}

/**
 * Tells whether a location names an http(s) resource rather than a file.
 *
 * @param path - A file path or URL
 * @returns True for an `http://` or `https://` URL
 */
export function isHttpLocation(path: string): boolean {
  return /^https?:\/\//i.test(path);
}

export function loadResource(
  path: string,
  options: LoadResourceOptions = {},
): Promise<string> {
  if (isHttpLocation(path)) {
    return loadHttpResource(path, options);
  }
  return loadFile(path);
}

/**
 * Fetches a resource and returns its body.
 *
 * A response outside 2xx is a failure: a 401 or 404 page is not the document
 * the caller asked for, and parsing it would only fail later with a message
 * about the page instead of the request.
 *
 * @param url - The http(s) URL
 * @param options - Headers and timeout
 * @returns The response body as text
 * @throws Error naming the status, the timeout or the network failure; the
 * caller names the URL
 */
export async function loadHttpResource(
  url: string,
  options: LoadResourceOptions = {},
): Promise<string> {
  const timeoutMs = options.timeoutMs ?? DEFAULT_HTTP_TIMEOUT_MS;
  const maxBytes = options.maxBytes ?? DEFAULT_MAX_HTTP_BYTES;
  let response: Response;
  try {
    const timeout = AbortSignal.timeout(timeoutMs);
    response = await fetch(url, {
      headers: options.headers,
      signal: options.signal
        ? AbortSignal.any([options.signal, timeout])
        : timeout,
    });
  } catch (error) {
    const reason =
      error instanceof Error && error.name === 'TimeoutError'
        ? `no response within ${timeoutMs} ms`
        : networkReason(error);
    throw new Error(reason, { cause: error });
  }
  if (!response.ok) {
    const status = [response.status, response.statusText]
      .filter(Boolean)
      .join(' ');
    throw new Error(`HTTP ${status}`);
  }
  return await readBoundedText(response, maxBytes);
}

async function readBoundedText(
  response: Response,
  maxBytes: number,
): Promise<string> {
  const lengthHeader = response.headers?.get?.('content-length');
  if (lengthHeader !== null && lengthHeader !== undefined) {
    const declared = Number(lengthHeader);
    if (Number.isFinite(declared) && declared > maxBytes) {
      await response.body?.cancel().catch(() => undefined);
      throw new Error(`response exceeds maximum size of ${maxBytes} bytes`);
    }
  }
  if (!response.body || typeof response.body.getReader !== 'function') {
    const text = await response.text();
    if (Buffer.byteLength(text, 'utf8') > maxBytes) {
      throw new Error(`response exceeds maximum size of ${maxBytes} bytes`);
    }
    return text;
  }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => undefined);
        throw new Error(`response exceeds maximum size of ${maxBytes} bytes`);
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  return Buffer.concat(chunks, total).toString('utf8');
}

/**
 * Explains a failed fetch. Node reports every network failure as "fetch
 * failed" and keeps the actual reason - DNS, refused connection, TLS - in
 * `cause`.
 */
function networkReason(error: unknown): string {
  if (!(error instanceof Error)) return String(error);
  const cause = error.cause;
  if (cause instanceof Error && cause.message) {
    return `${error.message} (${cause.message})`;
  }
  return error.message;
}

export function loadFile(path: string): Promise<string> {
  return new Promise((resolve, reject) => {
    readFile(path, 'utf-8', (err, data) => {
      if (err) {
        reject(err);
      } else {
        resolve(data);
      }
    });
  });
}
