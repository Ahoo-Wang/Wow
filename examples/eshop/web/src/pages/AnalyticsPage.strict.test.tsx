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


import { StrictMode } from "react";
import { render } from "@testing-library/react";
import { createMemoryRouter, RouterProvider } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { routes } from "@/App";
import { SessionProvider } from "@/shop/session";
import { ERIN } from "@/test/fakeShop";
import type * as EshopAnalytics from "@/analytics/eshopAnalytics";

const disposed = vi.hoisted(() => ({ count: 0 }));

vi.mock("@/analytics/eshopAnalytics", async (importOriginal) => {
  const original =
    await importOriginal<typeof EshopAnalytics>();
  return {
    ...original,
    createEshopAnalyticsApp: (
      ...args: Parameters<typeof original.createEshopAnalyticsApp>
    ) => {
      const app = original.createEshopAnalyticsApp(...args);
      const dispose = app.dispose.bind(app);
      return {
        ...app,
        dispose: () => {
          disposed.count += 1;
          dispose();
        },
      };
    },
  };
});

describe("the analytics page under StrictMode (#9976)", () => {
  it("keeps its view app over the remount and disposes it on unmount", async () => {
    const transport = (async () =>
      new Response(null, { status: 404 })) as typeof fetch;
    const router = createMemoryRouter(routes, {
      initialEntries: ["/analytics"],
    });
    const { unmount } = render(
      <StrictMode>
        <SessionProvider initialUser={ERIN} transport={transport}>
          <RouterProvider router={router} />
        </SessionProvider>
      </StrictMode>,
    );
    // The disposal a cleanup queues runs on a microtask.
    await Promise.resolve();
    await Promise.resolve();
    expect(disposed.count).toBe(0);
    unmount();
    await Promise.resolve();
    expect(disposed.count).toBe(1);
  });
});
