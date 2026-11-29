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

/**
 * What the test harness itself does to the page, and not the engine: the
 * accessibility addon's vision simulator puts its SVG filters into `<body>`
 * as markup carrying a `style` attribute, once per story; and since
 * Storybook 10.6.2 the highlight overlay of `storybook/internal/csf` draws its
 * menu with a `<style>` of its own as a story starts (`sb-vitest/deps/csf-*`
 * under the test runner, which Firefox and WebKit report with Vite's
 * `?v=<hash>` and Chromium without, #7312). Named by the file that reports
 * it, so nothing the engine or its libraries do can hide here.
 */
const HARNESS = [
  /\/@storybook\/addon-a11y\//,
  /\/sb-vitest\/deps\/csf-[\w-]+\.js(?:\?v=\w+)?$/,
  /\/node_modules\/storybook\/dist\/csf\//,
];

/** Whether a violation reported from `file` is the harness's own. */
export function isHarnessSource(file: string): boolean {
  return HARNESS.some(pattern => pattern.test(file));
}
