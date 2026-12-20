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

import { Component, type PropsWithChildren } from "react";
import {
  isRouteErrorResponse,
  Link,
  useNavigate,
  useRouteError,
} from "react-router";
import { Button } from "../ui/button.js";
import {
  Card,
  CardContent,
  CardDescription,
  CardFooter,
  CardHeader,
  CardTitle,
} from "../ui/card.js";

/** Localized strings displayed by {@link ConsoleErrorBoundary} and {@link ConsoleRouteError}. */
export interface ErrorBoundaryLabels {
  readonly title: string;
  readonly description: string;
  readonly retry: string;
  readonly home: string;
}

export interface ConsoleErrorBoundaryProps extends PropsWithChildren {
  readonly homePath: string;
  readonly resolveLabels: (
    languages: readonly string[],
  ) => ErrorBoundaryLabels;
}

export interface ConsoleRouteErrorProps {
  readonly homePath: string;
  readonly labels: ErrorBoundaryLabels;
}

function messageOf(error: unknown): string | undefined {
  if (isRouteErrorResponse(error)) {
    return error.statusText
      ? `${error.status} ${error.statusText}`
      : String(error.status);
  }
  if (error instanceof Error && error.message) return error.message;
  if (typeof error === "string" && error.length > 0) return error;
  return undefined;
}

const HOME_LINK_CLASS =
  "inline-flex h-8 items-center justify-center rounded-md border border-input bg-background px-3 text-sm font-medium hover:bg-accent hover:text-accent-foreground";

/** Top-level error boundary catching uncaught render-phase errors across a console. */
export class ConsoleErrorBoundary extends Component<
  ConsoleErrorBoundaryProps,
  { error: unknown }
> {
  override state: { error: unknown } = { error: null };

  static getDerivedStateFromError(error: unknown): { error: unknown } {
    return { error };
  }

  private readonly retry = () => {
    this.setState({ error: null });
  };

  override render() {
    if (this.state.error === null) return this.props.children;
    const languages = [
      typeof document !== "undefined" ? document.documentElement.lang : "",
      ...(typeof navigator !== "undefined" ? (navigator.languages ?? []) : []),
    ].filter(Boolean);
    const labels = this.props.resolveLabels(languages);
    const detail = messageOf(this.state.error);
    return (
      <div className="mx-auto flex min-h-svh max-w-lg items-center justify-center p-6">
        <Card role="alert" className="w-full">
          <CardHeader>
            <CardTitle>{labels.title}</CardTitle>
            <CardDescription>{labels.description}</CardDescription>
          </CardHeader>
          {detail && (
            <CardContent>
              <p className="break-words text-sm text-muted-foreground">
                {detail}
              </p>
            </CardContent>
          )}
          <CardFooter className="gap-2">
            <Button type="button" onClick={this.retry}>
              {labels.retry}
            </Button>
            <a href={`#${this.props.homePath}`} className={HOME_LINK_CLASS}>
              {labels.home}
            </a>
          </CardFooter>
        </Card>
      </div>
    );
  }
}

/** Root React Router `errorElement` providing localized recovery actions on route errors. */
export function ConsoleRouteError({
  homePath,
  labels,
}: ConsoleRouteErrorProps) {
  const error = useRouteError();
  const navigate = useNavigate();
  const detail = messageOf(error);
  return (
    <div className="mx-auto flex min-h-svh max-w-lg items-center justify-center p-6">
      <Card role="alert" className="w-full">
        <CardHeader>
          <CardTitle>{labels.title}</CardTitle>
          <CardDescription>{labels.description}</CardDescription>
        </CardHeader>
        {detail && (
          <CardContent>
            <p className="break-words text-sm text-muted-foreground">
              {detail}
            </p>
          </CardContent>
        )}
        <CardFooter className="gap-2">
          <Button type="button" onClick={() => void navigate(0)}>
            {labels.retry}
          </Button>
          <Link to={homePath} className={HOME_LINK_CLASS}>
            {labels.home}
          </Link>
        </CardFooter>
      </Card>
    </div>
  );
}
