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

// Paint <html> before the first frame so dark mode does not flash light while
// the module bundle loads; ViewHost's ColorModeHost takes over once mounted
// using the same storage key.
(() => {
  let mode = "system";
  try {
    const kept = window.localStorage.getItem(
      "wow-analytics-catalog-console.color-mode",
    );
    if (kept === "light" || kept === "dark" || kept === "system") mode = kept;
  } catch {
    // Storage refused (a private window, blocked site data).
  }
  const dark =
    mode === "dark" ||
    (mode === "system" &&
      typeof window.matchMedia === "function" &&
      window.matchMedia("(prefers-color-scheme: dark)").matches);
  const root = document.documentElement;
  root.classList.toggle("dark", dark);
  root.style.colorScheme = dark ? "dark" : "light";
})();
