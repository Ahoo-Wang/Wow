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

import { expect, test, type Page, type Request } from "@playwright/test";
import { accessToken, APP, REVOKED_JTI } from "./cosec.ts";
import { CONNECTION, DATABASE, putTable } from "./warehouse.ts";
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";

/*
 * The console against the catalog server in its production shape, the
 * `cosec` profile, behind the CoSec gateway (here its stand-in,
 * `e2e/cosec-gateway.mjs`): the data owner signs in with a CoSec access
 * token, which the gateway verifies and forwards as the identity the service
 * reads the caller from. No identity header a client sends is trusted.
 */

const EDITOR = accessToken("eve", ["analytics.catalog.editor"]);

/** The console in English, signed in as nobody. */
async function open(page: Page, path = "/#/sources") {
  await page.addInitScript(() =>
    localStorage.setItem("wow-analytics-catalog-console.locale", "en"),
  );
  await page.goto(path);
}

async function signIn(page: Page, token: string) {
  await expect(page.getByText("Sign in to read the catalog")).toBeVisible();
  await page.getByLabel("Access token").fill(token);
  await page.getByRole("button", { name: "Sign in" }).click();
}

test.describe.configure({ mode: "serial" });

test("a request without a token is answered 401, and no identity header is trusted", async ({
  request,
}) => {
  const query = "/analytics-catalog/source/snapshot/query";
  const data = { kind: "list", filter: { op: "match-all" } };
  expect((await request.post(query, { data })).status()).toBe(401);
  const headers = { [DevelopmentCallerHeaders.USER]: "eve", [DevelopmentCallerHeaders.ROLES]: "analytics.catalog.admin" };
  expect((await request.post(query, { data, headers })).status()).toBe(401);
  // The gateway strips a client's own CoSec-Identity: the service sees an anonymous request, not a malformed one.
  const forged = { "CoSec-Identity": "forged" };
  expect((await request.post(query, { data, headers: forged })).status()).toBe(
    401,
  );
});

test("a catalog role held in another tenant than (platform) is refused, naming the rule", async ({
  request,
}) => {
  const query = "/analytics-catalog/source/snapshot/query";
  const data = { kind: "list", filter: { op: "match-all" } };
  const token = accessToken("mallory", ["analytics.catalog.editor"], {
    tenantId: "(0)",
  });
  const answer = await request.post(query, {
    data,
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(answer.status()).toBe(403);
  const problem = await answer.json();
  expect(problem.code).toBe("wow.auth.forbidden");
  expect(problem.detail).toContain("a platform role");
});

test("the gateway decides in the token's app: on the console's route a token for another app, or for none, is refused, whatever CoSec-App-Id names", async ({
  request,
}) => {
  const query = "/analytics-catalog/source/snapshot/query";
  const data = { kind: "list", filter: { op: "match-all" } };
  for (const app of ["another-console", null]) {
    const token = accessToken("eve", ["analytics.catalog.editor"], { app });
    const answer = await request.post(query, {
      data,
      headers: { Authorization: `Bearer ${token}`, "CoSec-App-Id": APP },
    });
    expect(answer.status()).toBe(403);
    expect((await answer.json()).type).toBe(
      "https://cosec.ahoo.me/problems/scope-rejected",
    );
  }
  // The console's own token passes, whatever app a client names.
  const own = await request.post(query, {
    data,
    headers: { Authorization: `Bearer ${EDITOR}`, "CoSec-App-Id": "another-console" },
  });
  expect(own.status()).toBe(200);
});

test("an analyst signs in with a CoSec token and drafts a source in its name", async ({
  page,
  request,
}) => {
  const table = `cosec_${Date.now().toString(36)}`;
  const source = await putTable(request, table, [
    { name: "tenant", type: "String" },
  ]);
  const sent: Request[] = [];
  page.on("request", (it) => {
    if (new URL(it.url()).pathname.startsWith("/analytics-catalog/")) sent.push(it);
  });
  await open(page, "/#/draft");
  await signIn(page, EDITOR);
  await expect(page.getByRole("link", { name: /Caller: eve/ })).toBeVisible();
  const form = page.getByRole("form", { name: "Draft a source" });
  // The catalog's own connection, read from its settings.
  await expect(form.getByLabel("Connection")).toHaveValue(CONNECTION);
  await form.getByLabel("Database").fill(DATABASE);
  await form.getByLabel("Table").fill(table);
  await form.getByRole("button", { name: "Draft" }).click();
  await expect(form.getByText(`Drafted ${source}.`)).toBeVisible();
  // Every request carries the token, and none names an app: CoSec 8 takes the token's.
  expect(sent.length).toBeGreaterThan(0);
  for (const headers of await Promise.all(sent.map((it) => it.allHeaders()))) {
    expect(headers.authorization).toBe(`Bearer ${EDITOR}`);
    expect(headers).not.toHaveProperty("cosec-app-id");
  }
});

test("a token the gateway refuses signs the console out", async ({ page }) => {
  await open(page);
  await signIn(
    page,
    accessToken(
      "mallory",
      ["analytics.catalog.admin"],
      { validFor: -60 },
    ),
  );
  await expect(page.getByText("Sign in to read the catalog")).toBeVisible();
  await expect(
    page.getByRole("link", { name: /Caller: No caller/ }),
  ).toBeVisible();
});

test("a token the gateway refuses later signs the console out, saying so", async ({
  page,
}) => {
  await open(page);
  // Well formed and unexpired, so the console takes it; signed with another
  // secret, so the gateway answers 401.
  await signIn(
    page,
    accessToken(
      "mallory",
      ["analytics.catalog.admin"],
      { secret: "a-secret-the-gateway-does-not-know" },
    ),
  );
  await expect(
    page.getByText(
      "Your CoSec access token was refused (401): sign in with another.",
    ),
  ).toBeVisible();
  await expect(
    page.getByRole("link", { name: /Caller: No caller/ }),
  ).toBeVisible();
});

test("a token the gateway revoked is answered 401 token-revoked, and signs the console out", async ({
  page,
  request,
}) => {
  const revoked = accessToken("mallory", ["analytics.catalog.admin"], { jti: REVOKED_JTI });
  const answer = await request.post(
    "/analytics-catalog/source/snapshot/query",
    {
      data: { kind: "list", filter: { op: "match-all" } },
      headers: { Authorization: `Bearer ${revoked}`, "CoSec-Request-Id": "e2e-revoked-1" },
    },
  );
  expect(answer.status()).toBe(401);
  expect(answer.headers()["cosec-request-id"]).toBe("e2e-revoked-1");
  expect(await answer.json()).toMatchObject({
    type: "https://cosec.ahoo.me/problems/token-revoked",
    code: "TOKEN_REVOKED",
    requestId: "e2e-revoked-1",
  });
  await open(page);
  await signIn(page, revoked);
  await expect(
    page.getByText(
      "Your CoSec access token was refused (401): sign in with another.",
    ),
  ).toBeVisible();
  await expect(
    page.getByRole("link", { name: /Caller: No caller/ }),
  ).toBeVisible();
});

test("a token the gateway holds as expired signs the console out while this browser still holds it valid", async ({
  page,
}) => {
  // This browser's clock is ten minutes behind the gateway's, so the console
  // takes a token that expired a minute ago. The gateway answers 401
  // `token-expired`, which the CoSec client answers with a refresh; the
  // console has none, and a refresh that fails other than with a 401 keeps
  // the session. Only the console's own sign-out, ahead of the client's
  // interceptor, ends it.
  await page.clock.setFixedTime(Date.now() - 10 * 60_000);
  await open(page);
  await signIn(
    page,
    accessToken("mallory", ["analytics.catalog.admin"], { validFor: -60 }),
  );
  await expect(
    page.getByText(
      "Your CoSec access token was refused (401): sign in with another.",
    ),
  ).toBeVisible();
  await expect(
    page.getByRole("link", { name: /Caller: No caller/ }),
  ).toBeVisible();
});
