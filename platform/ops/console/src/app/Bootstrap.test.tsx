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

import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { StrictMode } from "react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ConsoleBootstrap } from "@ahoo-wang/wow-console-kit/app";

const CONFIG = { viewStore: { enabled: true, basePath: "/gw" } };

describe("ConsoleBootstrap", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("builds the console once under strict mode, on the configuration read", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => Response.json(CONFIG)));
    const start = vi.fn(() => <p>started</p>);
    render(
      <StrictMode>
        <ConsoleBootstrap locale="en" start={start} />
      </StrictMode>,
    );
    expect(await screen.findByText("started")).toBeInTheDocument();
    expect(start).toHaveBeenCalledTimes(1);
    expect(start).toHaveBeenCalledWith(CONFIG);
  });

  it("keeps the reason, in the language in force, while it reads again", async () => {
    const answers: ((response: Response) => void)[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(() => new Promise<Response>((resolve) => answers.push(resolve))),
    );
    const start = () => <p>started</p>;
    const { rerender } = render(<ConsoleBootstrap locale="zh-CN" start={start} />);
    await act(async () => answers[0](new Response("", { status: 503 })));
    expect(screen.getByRole("alert")).toHaveTextContent("服务端返回了 503。");

    await userEvent.click(screen.getByRole("button", { name: "重试" }));
    expect(screen.getByRole("button", { name: "重试" })).toBeDisabled();
    rerender(<ConsoleBootstrap locale="en" start={start} />);
    expect(screen.getByRole("alert")).toHaveTextContent("The server answered 503.");
    expect(answers).toHaveLength(2);

    await act(async () => answers[1](Response.json(CONFIG)));
    expect(screen.getByText("started")).toBeInTheDocument();
  });

  it("re-enables retry and shows the latest failure when retrying fails again", async () => {
    const replies = [
      () => Promise.reject(new Error("offline")),
      () => Promise.resolve(new Response("<html>login</html>", { status: 200 })),
    ];
    let index = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(() => replies[index++]()),
    );
    render(<ConsoleBootstrap locale="en" start={() => <p>started</p>} />);
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The server could not be reached.",
    );

    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The server's answer is not a console configuration.",
    );
    expect(screen.getByRole("button", { name: "Try again" })).toBeEnabled();
  });

  it("shows the configured timeout duration in seconds when reading times out", async () => {
    const limit = new AbortController();
    const timeout = vi
      .spyOn(AbortSignal, "timeout")
      .mockReturnValue(limit.signal);
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>(
        (_input, init) =>
          new Promise((_resolve, reject) => {
            init?.signal?.addEventListener("abort", () =>
              reject(new DOMException("timed out", "TimeoutError")),
            );
          }),
      ),
    );
    try {
      render(<ConsoleBootstrap locale="en" start={() => <p>started</p>} />);
      await act(async () => limit.abort());
      expect(await screen.findByRole("alert")).toHaveTextContent(
        "The server did not answer within 30 seconds.",
      );
    } finally {
      timeout.mockRestore();
    }
  });

  it("says what building the console failed with", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => Response.json(CONFIG)));
    render(
      <ConsoleBootstrap
        locale="en"
        start={() => {
          throw new Error("no storage");
        }}
      />,
    );
    expect(await screen.findByRole("alert")).toHaveTextContent("no storage");
  });
});
