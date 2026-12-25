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

import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import { CONSOLE_CONFIG_PATH } from "@ahoo-wang/wow-console-kit";

afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
  document.body.innerHTML = "";
});

it("shows a failed read of the configuration, and starts once it is read again", async () => {
  let configs = 0;
  let failing = true;
  vi.stubGlobal(
    "fetch",
    vi.fn<typeof fetch>(async (input) => {
      if (String(input) !== CONSOLE_CONFIG_PATH)
        return Response.json({ datasets: [] });
      configs++;
      return failing
        ? new Response("<html>secret page</html>", { status: 502 })
        : Response.json({ viewStore: { enabled: false, basePath: "" } });
    }),
  );
  localStorage.setItem("wow-analytics-catalog-console.locale", "en");
  document.body.innerHTML = `<div id="root"></div>`;
  await import("@/main.tsx");

  expect(await screen.findByRole("alert")).toHaveTextContent("The server answered 502.");
  expect(document.body).not.toHaveTextContent("secret page");
  expect(screen.queryByRole("navigation")).toBeNull();
  const before = configs;
  failing = false;
  await userEvent.click(screen.getByRole("button", { name: "Try again" }));
  expect((await screen.findAllByRole("navigation")).length).toBeGreaterThan(0);
  expect(document.body).not.toHaveTextContent("The console could not start");
  expect(configs).toBe(before + 1);
});
