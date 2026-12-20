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

import { useState, type FormEvent } from "react";
import {
  DEFAULT_TENANT,
  parseRoles,
  type ConsoleCaller,
  type ConsoleCallerStore,
} from "../services/caller.js";
import { Button } from "../ui/button.js";
import {
  Card,
  CardContent,
  CardDescription,
  CardFooter,
  CardHeader,
  CardTitle,
} from "../ui/card.js";
import {
  Field,
  FieldDescription,
  FieldGroup,
  FieldLabel,
} from "../ui/field.js";
import { Input } from "../ui/input.js";

/** Localized strings displayed by {@link ConsoleCallerForm}. */
export interface CallerFormLabels {
  readonly signInTitle: string;
  readonly signedInAs: (user: string) => string;
  readonly signOutToken: string;
  readonly signInDescription: string;
  readonly token: string;
  readonly tokenRefused: string;
  readonly signIn: string;
  readonly callerTitle: string;
  readonly callerDescription: string;
  readonly user: string;
  readonly tenant: string;
  readonly roles: string;
  readonly rolesHint: string;
  readonly save: string;
  readonly signOut: string;
}

export interface ConsoleCallerFormProps {
  readonly callers: Pick<ConsoleCallerStore, "signsIn" | "set" | "signIn">;
  readonly caller: ConsoleCaller | null;
  readonly defaultRole: string;
  readonly defaultTenant?: string;
  readonly labels: CallerFormLabels;
  readonly onDone?: () => void;
}

/**
 * Signs in with a CoSec access token, which a deployment verifies and reads
 * the caller from; or, for a local run, names the caller the console sends as
 * headers (`Wow-User`, `Wow-Tenant`, `Wow-Roles`), kept on this machine.
 */
export function ConsoleCallerForm({
  callers,
  caller,
  defaultRole,
  defaultTenant = DEFAULT_TENANT,
  labels,
  onDone,
}: ConsoleCallerFormProps) {
  return (
    <div className="flex w-full max-w-md flex-col gap-4">
      {callers.signsIn ? (
        caller?.via === "cosec" ? (
          <SignedIn
            callers={callers}
            user={caller.user}
            labels={labels}
            onDone={onDone}
          />
        ) : (
          <TokenForm callers={callers} labels={labels} onDone={onDone} />
        )
      ) : null}
      <HeadersForm
        callers={callers}
        caller={caller}
        defaultRole={defaultRole}
        defaultTenant={defaultTenant}
        labels={labels}
        onDone={onDone}
      />
    </div>
  );
}

/** Who is signed in with a CoSec token, and the way out. */
function SignedIn({
  callers,
  user,
  labels,
  onDone,
}: {
  callers: Pick<ConsoleCallerStore, "set">;
  user: string;
  labels: CallerFormLabels;
  onDone?: () => void;
}) {
  return (
    <Card>
      <CardHeader>
        <CardTitle>{labels.signInTitle}</CardTitle>
        <CardDescription>{labels.signedInAs(user)}</CardDescription>
      </CardHeader>
      <CardFooter>
        <Button
          type="button"
          variant="outline"
          onClick={() => {
            callers.set(null);
            onDone?.();
          }}
        >
          {labels.signOutToken}
        </Button>
      </CardFooter>
    </Card>
  );
}

/** Signs in with an access token the enterprise's CoSec issued. */
function TokenForm({
  callers,
  labels,
  onDone,
}: {
  callers: Pick<ConsoleCallerStore, "signIn">;
  labels: CallerFormLabels;
  onDone?: () => void;
}) {
  const [token, setToken] = useState("");
  const [refused, setRefused] = useState(false);

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const value = token.trim().replace(/^Bearer\s+/i, "");
    if (value === "") return;
    if (!callers.signIn(value)) {
      setRefused(true);
      return;
    }
    onDone?.();
  };

  return (
    <Card>
      <form onSubmit={submit} aria-label={labels.signInTitle}>
        <CardHeader>
          <CardTitle>{labels.signInTitle}</CardTitle>
          <CardDescription>{labels.signInDescription}</CardDescription>
        </CardHeader>
        <CardContent className="py-4">
          <Field data-invalid={refused || undefined}>
            <FieldLabel htmlFor="caller-token">{labels.token}</FieldLabel>
            <Input
              id="caller-token"
              type="password"
              value={token}
              autoComplete="off"
              aria-invalid={refused || undefined}
              onChange={(event) => {
                setToken(event.target.value);
                setRefused(false);
              }}
            />
            {refused ? (
              <FieldDescription role="alert">
                {labels.tokenRefused}
              </FieldDescription>
            ) : null}
          </Field>
        </CardContent>
        <CardFooter>
          <Button type="submit" disabled={token.trim() === ""}>
            {labels.signIn}
          </Button>
        </CardFooter>
      </form>
    </Card>
  );
}

/**
 * Names the caller the console sends as headers, for a local run of the
 * service (a development profile, `dev`).
 */
function HeadersForm({
  callers,
  caller,
  defaultRole,
  defaultTenant,
  labels,
  onDone,
}: {
  callers: Pick<ConsoleCallerStore, "set">;
  caller: ConsoleCaller | null;
  defaultRole: string;
  defaultTenant: string;
  labels: CallerFormLabels;
  onDone?: () => void;
}) {
  const current = caller?.via === "cosec" ? null : caller;
  const [user, setUser] = useState(current?.user ?? "");
  const [tenant, setTenant] = useState(current?.tenant ?? defaultTenant);
  const [roles, setRoles] = useState(
    current ? current.roles.join(", ") : defaultRole,
  );

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (user.trim() === "") return;
    const named: ConsoleCaller = {
      user: user.trim(),
      tenant: tenant.trim() || defaultTenant,
      roles: parseRoles(roles),
    };
    callers.set(named);
    onDone?.();
  };

  return (
    <Card>
      <form onSubmit={submit} aria-label={labels.callerTitle}>
        <CardHeader>
          <CardTitle>{labels.callerTitle}</CardTitle>
          <CardDescription>{labels.callerDescription}</CardDescription>
        </CardHeader>
        <CardContent className="py-4">
          <FieldGroup>
            <Field>
              <FieldLabel htmlFor="caller-user">{labels.user}</FieldLabel>
              <Input
                id="caller-user"
                value={user}
                required
                autoComplete="off"
                onChange={(event) => setUser(event.target.value)}
              />
            </Field>
            <Field>
              <FieldLabel htmlFor="caller-tenant">{labels.tenant}</FieldLabel>
              <Input
                id="caller-tenant"
                value={tenant}
                autoComplete="off"
                onChange={(event) => setTenant(event.target.value)}
              />
            </Field>
            <Field>
              <FieldLabel htmlFor="caller-roles">{labels.roles}</FieldLabel>
              <Input
                id="caller-roles"
                value={roles}
                autoComplete="off"
                onChange={(event) => setRoles(event.target.value)}
              />
              <FieldDescription>{labels.rolesHint}</FieldDescription>
            </Field>
          </FieldGroup>
        </CardContent>
        <CardFooter className="gap-2">
          <Button type="submit" disabled={user.trim() === ""}>
            {labels.save}
          </Button>
          {current ? (
            <Button
              type="button"
              variant="outline"
              onClick={() => {
                callers.set(null);
                onDone?.();
              }}
            >
              {labels.signOut}
            </Button>
          ) : null}
        </CardFooter>
      </form>
    </Card>
  );
}
