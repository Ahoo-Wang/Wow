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

import { useCallback, useEffect, useState } from "react";

/** Sets the page's title, `<page> · Wow eShop`, while the page is shown. */
export function useTitle(page: string): void {
  useEffect(() => {
    document.title = `${page} · Wow eShop`;
    return () => {
      document.title = "Wow eShop";
    };
  }, [page]);
}

/** A read's state: its value once loaded (with `refreshing` during a reload), or its error (with `retrying` during a retry). */
export type Loaded<T> =
  | { readonly status: "loading" }
  | {
      readonly status: "loaded";
      readonly value: T;
      readonly refreshing?: boolean;
    }
  | {
      readonly status: "failed";
      readonly error: unknown;
      readonly retrying?: boolean;
    };

/**
 * Runs `load` when `key` changes, and again on `reload()`; a newer run wins
 * over an older one still in flight.
 */
export function useLoad<T>(
  load: (signal: AbortSignal) => Promise<T>,
  key: string,
): [Loaded<T>, () => void] {
  const [state, setState] = useState<Loaded<T> & { key: string; run: number }>(
    { status: "loading", key, run: 0 },
  );
  const [run, setRun] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    load(controller.signal).then(
      (value) => {
        if (!controller.signal.aborted)
          setState({ status: "loaded", value, key, run });
      },
      (error: unknown) => {
        if (!controller.signal.aborted)
          setState({ status: "failed", error, key, run });
      },
    );
    return () => controller.abort();
    // `load` is a new function each render; `key` names what it reads.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key, run]);
  const reload = useCallback(() => setRun((value) => value + 1), []);
  // A result of another key is stale; reloading a loaded or failed read keeps
  // the current view or alert mounted (`refreshing` / `retrying`) so keyboard
  // focus and controls stay in place while the reload runs.
  const current: Loaded<T> =
    state.key !== key
      ? { status: "loading" }
      : state.run !== run
        ? state.status === "loaded"
          ? { status: "loaded", value: state.value, refreshing: true }
          : state.status === "failed"
            ? { status: "failed", error: state.error, retrying: true }
            : { status: "loading" }
        : state;
  return [current, reload];
}

const USD = new Intl.NumberFormat("en-US", {
  style: "currency",
  currency: "USD",
});

function isStringNumericLiteral(
  value: string,
): value is Intl.StringNumericLiteral {
  return /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(value);
}

/**
 * An amount in the shop's currency: a decimal as its exact text (review R4-Q,
 * Q-9), which `Intl.NumberFormat` formats from its digits (ES2023), or a number
 * the page computed.
 */
export function money(amount: string | number): string {
  if (typeof amount === "number") return USD.format(amount);
  const trimmed = amount.trim();
  if (isStringNumericLiteral(trimmed)) return USD.format(trimmed);
  return USD.format(Number(trimmed));
}
