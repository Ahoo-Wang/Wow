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
import { fixtureError } from "./fixtureErrors";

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
    const answer = cursorPageOf(request, route[2](request));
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

/** How a command fails before `transport` sees it: the connection drops, a gateway answers 502 in the service's place, or a problem. */
export type Loss = "network" | "gateway" | Answer;

/**
 * `transport` where the commands `path` matches fail as `losses` say, one
 * each, and then reach it. `sent` holds each of them, lost or not: the
 * request id it went out under, its user and its path.
 */
export function loseAnswers(
  transport: typeof fetch,
  path: RegExp,
  losses: readonly Loss[] = ["gateway"],
) {
  const left = [...losses];
  const sent: { id: string | null; user: string | null; path: string }[] = [];
  const losing: typeof fetch = async (input, init = {}) => {
    const url = new URL(String(input instanceof Request ? input.url : input), "http://shop");
    if (init.method !== "POST" || !path.test(url.pathname)) return transport(input, init);
    const headers = new Headers(init.headers);
    sent.push({
      id: headers.get("wow-request-id"),
      user: headers.get("wow-user"),
      path: url.pathname,
    });
    const loss = left.shift();
    if (loss === undefined) return transport(input, init);
    if (loss === "network") throw new TypeError("Failed to fetch");
    const lost: Answer =
      loss === "gateway" ? { status: 502, json: { title: "Bad Gateway", status: 502 } } : loss;
    if (!("json" in lost)) throw fixtureError("loseAnswers answers problems only.");
    return new Response(JSON.stringify(lost.json), {
      status: lost.status,
      headers: { "Content-Type": "application/problem+json" },
    });
  };
  return { transport: losing, sent };
}

type Filter = { op: string; field?: string; value?: unknown; values?: unknown[]; operands?: Filter[] };

/** A record's value at a dotted field path (`state.name`, `aggregateId`). */
function valueAt(record: unknown, field: string): unknown {
  return field.split(".").reduce<unknown>((value, key) => (value as Record<string, unknown>)?.[key], record);
}

function matches(record: unknown, where: Filter): boolean {
  const value = () => valueAt(record, where.field ?? "") as string | number;
  const than = where.value as string | number;
  switch (where.op) {
    case "match-all":
      return true;
    case "ids":
      return (where.values ?? []).includes(valueAt(record, "aggregateId"));
    case "eq":
      return value() === than;
    case "gt":
      return value() > than;
    case "lt":
      return value() < than;
    case "and":
      return (where.operands ?? []).every((operand) => matches(record, operand));
    case "or":
      return (where.operands ?? []).some((operand) => matches(record, operand));
    default:
      throw new Error(`The fake services do not read the filter ${where.op}.`);
  }
}

/**
 * A snapshot query's answer over `records`, as a service answers it: those
 * its filter matches (match-all, ids, eq, gt, lt, and, or), in its sort.
 * A `list` answers at most its `limit` and whether more matched; a `cursor`
 * appends the aggregate id to its sort, answers a page of its `size`
 * (`pageSize` when absent: the service's 100, or fewer, so that a few
 * records take several pages) from where its `cursor` says, and the cursor
 * of the next page, or `null` after the last.
 */
export function listAnswer(records: readonly object[], body: unknown, pageSize = 100): Answer {
  const query = body as {
    kind?: string;
    filter?: Filter;
    sort?: { field: string; direction: "asc" | "desc" }[];
    limit?: number;
    size?: number;
    cursor?: string | null;
  };
  const sort = [
    ...(query.sort ?? []),
    ...(query.kind === "cursor" ? [{ field: "aggregateId", direction: "asc" as const }] : []),
  ];
  const matched = records.filter((record) => matches(record, query.filter ?? { op: "match-all" }));
  const sorted = [...matched].sort((a, b) => {
    for (const { field, direction } of sort) {
      const [x, y] = [valueAt(a, field) as string | number, valueAt(b, field) as string | number];
      if (x !== y) return (x < y ? -1 : 1) * (direction === "desc" ? -1 : 1);
    }
    return 0;
  });
  if (query.kind === "cursor") {
    const start = query.cursor ? Number(query.cursor.replace("after-", "")) : 0;
    const end = start + (query.size ?? pageSize);
    return {
      json: { list: sorted.slice(start, end), nextCursor: end < sorted.length ? `after-${end}` : null },
    };
  }
  const limit = query.limit ?? 100;
  return { json: { list: sorted.slice(0, limit), limited: sorted.length > limit } };
}

/**
 * A route's answer to a cursor query: a list answer that holds no
 * `nextCursor` (a fixture's whole list, `{ list, limited }`) is the one and
 * last page; a cursor page (`listAnswer`'s, or a route's own) as it is.
 */
function cursorPageOf(request: Received, answer: Answer): Answer {
  const kind = (request.body as { kind?: string } | undefined)?.kind;
  if (kind !== "cursor" || !("json" in answer) || (answer.status ?? 200) >= 400) return answer;
  const json = answer.json as { list?: unknown; nextCursor?: unknown; limited?: unknown };
  if (!Array.isArray(json?.list) || "nextCursor" in json) return answer;
  if (json.limited === true)
    throw fixtureError(
      `${request.path}: a list answer that says more matched answers no cursor query; answer its pages (listAnswer).`,
    );
  return { ...answer, json: { list: json.list, nextCursor: null } };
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
