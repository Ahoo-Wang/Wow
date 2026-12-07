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

import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createMemoryRouter, RouterProvider } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ErrorBoundary, RouteError } from "@/app/ErrorBoundary.tsx";
import { I18nProvider } from "@/i18n.tsx";
import { ROUTES } from "@/router.tsx";
import { OVERVIEW_PATH } from "@/views/bindings.ts";

describe("ErrorBoundary and RouteError", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    document.documentElement.lang = "en";
  });

  it("wires errorElement onto the root route", () => {
    expect(ROUTES[0].errorElement).toBeDefined();
  });

  it("catches uncaught render errors and recovers when the user retries", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    let shouldFail = true;
    function Flaky() {
      if (shouldFail) throw new Error("boom in render");
      return <div>recovered view</div>;
    }

    render(
      <ErrorBoundary>
        <Flaky />
      </ErrorBoundary>,
    );

    expect(screen.getByRole("alert")).toHaveTextContent("Something went wrong");
    expect(screen.getByText("boom in render")).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Back to overview" }),
    ).toHaveAttribute("href", `#${OVERVIEW_PATH}`);

    shouldFail = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(screen.getByText("recovered view")).toBeInTheDocument();
  });

  it("renders a localized route error fallback with recovery actions", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    function BrokenRoute(): never {
      throw new Error("route exploded");
    }
    const router = createMemoryRouter(
      [
        {
          path: "/",
          element: <BrokenRoute />,
          errorElement: <RouteError />,
        },
      ],
      { initialEntries: ["/"] },
    );

    render(
      <I18nProvider initial="zh-CN">
        <RouterProvider router={router} />
      </I18nProvider>,
    );

    expect(screen.getByRole("alert")).toHaveTextContent("页面发生错误");
    expect(screen.getByText("route exploded")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "重试" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "返回概览" })).toHaveAttribute(
      "href",
      OVERVIEW_PATH,
    );
  });
});
