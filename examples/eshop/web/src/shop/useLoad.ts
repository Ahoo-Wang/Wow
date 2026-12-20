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

/** A decimal as whole units of `10^-scale`, or `null` for text that is not one. */
function decimalOf(amount: string | number): { units: bigint; scale: number } | null {
  const text = String(amount).trim();
  const match = /^([+-]?)(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?$/.exec(text);
  if (!match || (match[2] === "" && (match[3] ?? "") === "")) return null;
  const [, sign, whole, fraction = "", exponent = "0"] = match;
  let digits = `${whole}${fraction}`;
  let scale = fraction.length - Number(exponent);
  if (scale < 0) {
    digits += "0".repeat(-scale);
    scale = 0;
  }
  const units = BigInt(digits === "" ? "0" : digits);
  return { units: sign === "-" ? -units : units, scale };
}

/** `amount` as exact decimal text. */
function decimalText({ units, scale }: { units: bigint; scale: number }): string {
  const negative = units < 0n;
  const digits = (negative ? -units : units).toString().padStart(scale + 1, "0");
  const whole = digits.slice(0, digits.length - scale);
  const fraction = scale === 0 ? "" : `.${digits.slice(digits.length - scale)}`;
  return `${negative ? "-" : ""}${whole}${fraction}`;
}

/**
 * The sum of `amounts`, each a decimal's exact text times its quantity, as
 * exact decimal text for {@link money}: money is never computed in doubles
 * (a price of 1.115 times 3 is 3.345, which a double holds as 3.3449…).
 * `NaN` when one of them is not a decimal.
 */
export function moneySum(
  amounts: readonly { amount: string | number; times?: number }[],
): string {
  let units = 0n;
  let scale = 0;
  for (const { amount, times = 1 } of amounts) {
    const decimal = decimalOf(amount);
    if (!decimal || !Number.isSafeInteger(times)) return "NaN";
    const term = decimal.units * BigInt(times);
    if (decimal.scale > scale) {
      units *= 10n ** BigInt(decimal.scale - scale);
      scale = decimal.scale;
    }
    units += term * 10n ** BigInt(scale - decimal.scale);
  }
  return decimalText({ units, scale });
}
