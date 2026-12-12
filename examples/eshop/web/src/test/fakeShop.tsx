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

import { render } from "@testing-library/react";
import { createMemoryRouter, RouterProvider } from "react-router";
import type { CommandResult } from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import { routes } from "@/App";
import { SessionProvider, type User } from "@/shop/session";

/** A request the fake services received. */
export interface Received {
  readonly method: string;
  readonly path: string;
  readonly headers: Record<string, string>;
  readonly body: unknown;
}

/**
 * An answer: a JSON body with its status, none (`204 No Content`), a
 * server-sent event stream of results, or such a stream as a service wrote
 * it, byte for byte.
 */
export type Answer =
  | { readonly status?: number; readonly json: unknown }
  | { readonly noContent: true }
  | { readonly events: readonly CommandResult[] }
  | { readonly stream: string };

type Route = [method: string, path: RegExp, answer: (request: Received) => Answer];

/**
 * The five services as one `fetch`: each request is matched against the
 * routes in order, and recorded in `received`; an unmatched one is a 404
 * problem, as the services answer it.
 */
export function fakeServices(routes: Route[]) {
  const received: Received[] = [];
  const transport = async (
    input: RequestInfo | URL,
    init: RequestInit = {},
  ): Promise<Response> => {
    const url = new URL(String(input instanceof Request ? input.url : input), "http://shop");
    const headers = Object.fromEntries(
      new Headers(init.headers).entries(),
    );
    const request: Received = {
      method: init.method ?? "GET",
      path: url.pathname + url.search,
      headers,
      body: typeof init.body === "string" ? JSON.parse(init.body) : init.body,
    };
    received.push(request);
    const route = routes.find(
      ([method, path]) => method === request.method && path.test(request.path),
    );
    if (!route) return problem(404, "Not Found", "wow.route.not-found");
    const answer = route[2](request);
    if ("noContent" in answer) return new Response(null, { status: 204 });
    if ("stream" in answer) {
      return new Response(answer.stream, {
        status: 200,
        headers: { "Content-Type": "text/event-stream;charset=UTF-8" },
      });
    }
    if ("events" in answer) {
      const text = answer.events
        .map(
          (event, index) =>
            `id:${index}\nevent:${event.hop.stage.toLowerCase()}\ndata:${JSON.stringify(event)}\n\n`,
        )
        .join("")
        // The node ends a whole stream with `end` after its last result.
        .concat('event:end\ndata:{"reason":"complete"}\n\n');
      return new Response(text, {
        status: 200,
        headers: { "Content-Type": "text/event-stream" },
      });
    }
    return new Response(JSON.stringify(answer.json), {
      status: answer.status ?? 200,
      headers: {
        "Content-Type":
          (answer.status ?? 200) >= 400
            ? "application/problem+json"
            : "application/json",
      },
    });
  };
  return { transport: transport as typeof fetch, received };
}

/**
 * Holds, from `hold()` on, the reads of `transport` that match `method` and
 * `path`: a page's re-read that has not landed yet. `release()` hands the
 * held ones on to `transport`, and `fail()` answers each as a gateway does
 * for a service that did not answer (502, no Wow code); either one stops
 * holding. `held` is how many wait; a read its page aborts stops waiting.
 * A held read reaches `transport`, and its `received`, only when released.
 */
export function holdReads(transport: typeof fetch, method: string, path: RegExp) {
  let holding = false;
  const waiting: ((answer: Response | undefined) => void)[] = [];
  const held: typeof fetch = async (input, init = {}) => {
    const url = new URL(String(input instanceof Request ? input.url : input), "http://shop");
    if (holding && (init.method ?? "GET") === method && path.test(url.pathname)) {
      const signal = init.signal ?? undefined;
      signal?.throwIfAborted();
      const answer = await new Promise<Response | undefined>((resolve, reject) => {
        const wait = (value: Response | undefined) => {
          signal?.removeEventListener("abort", abort);
          resolve(value);
        };
        const abort = () => {
          waiting.splice(waiting.indexOf(wait), 1);
          reject(signal?.reason);
        };
        signal?.addEventListener("abort", abort, { once: true });
        waiting.push(wait);
      });
      if (answer) return answer;
    }
    return transport(input, init);
  };
  const answerAll = (answer: () => Response | undefined) => {
    holding = false;
    for (const resolve of waiting.splice(0)) resolve(answer());
  };
  return {
    transport: held,
    get held() {
      return waiting.length;
    },
    hold: () => {
      holding = true;
    },
    release: () => answerAll(() => undefined),
    fail: () =>
      answerAll(
        () =>
          new Response(JSON.stringify({ title: "Bad Gateway", status: 502 }), {
            status: 502,
            headers: { "Content-Type": "application/problem+json" },
          }),
      ),
  };
}

/** A problem+json answer. */
export function problem(
  status: number,
  title: string,
  code: string,
  extra: Record<string, unknown> = {},
): Response {
  return new Response(
    JSON.stringify({
      type: `urn:wow:error:${code}`,
      title,
      status,
      code,
      ...extra,
    }),
    { status, headers: { "Content-Type": "application/problem+json" } },
  );
}

/** A problem answer for a route. */
export function problemAnswer(
  status: number,
  title: string,
  code: string,
  extra: Record<string, unknown> = {},
): Answer {
  return {
    status,
    json: { type: `urn:wow:error:${code}`, title, status, code, ...extra },
  };
}

/** A command's result. */
export function result(
  overrides: Partial<CommandResult> & {
    context?: string;
    aggregate?: string;
    id?: string;
  } = {},
): CommandResult {
  const { context = "eshop-catalog", aggregate = "product", id = "mug", ...rest } =
    overrides;
  return commandResultOf({ type: { context, name: aggregate }, tenantId: "(0)", id }, rest);
}

/** A snapshot record as the query routes answer it. */
export function snapshot<S>(aggregateId: string, state: S, extra: object = {}) {
  return {
    aggregateId,
    tenantId: "(0)",
    ownerId: null,
    spaceId: null,
    version: 1,
    deleted: false,
    tags: {},
    firstEventTime: 0,
    lastEventTime: 0,
    operator: null,
    firstOperator: null,
    state,
    ...extra,
  };
}

/** A state view as `GET …/{id}/state` answers it. */
export function stateView<S>(
  context: string,
  aggregate: string,
  id: string,
  state: S,
  ownerId: string | null = null,
) {
  return {
    ref: { type: { context, name: aggregate }, tenantId: "(0)", id },
    version: 1,
    scope: { ownerId, spaceId: null },
    deleted: false,
    tags: {},
    state,
  };
}

/** Renders the app at `path`, acting as `user`, on `transport`. */
export function renderShop(path: string, user: User, transport: typeof fetch) {
  const router = createMemoryRouter(routes, { initialEntries: [path] });
  return {
    router,
    ...render(
      <SessionProvider initialUser={user} transport={transport}>
        <RouterProvider router={router} />
      </SessionProvider>,
    ),
  };
}

export const ALICE: User = { id: "alice", role: "buyer" };
export const ERIN: User = { id: "erin", role: "employee" };
