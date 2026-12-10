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

import { Languages, UserRound } from "lucide-react";
import { Link, NavLink, Outlet } from "react-router";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { useI18n } from "@/i18n.tsx";
import {
  APPROVER_ROLE,
  EDITOR_ROLE,
  isApprover,
  isEditor,
} from "@/services/caller.ts";
import {
  BOARDS_PATH,
  CALLER_PATH,
  DATASETS_PATH,
  DRAFT_PATH,
  ROWS_PATH,
  SOURCES_PATH,
} from "@/views/bindings.ts";
import { CatalogHost } from "./CatalogHost.tsx";
import { ThemeMenu } from "./ThemeMenu.tsx";
import { useCaller } from "./services.tsx";

function LanguageMenu() {
  const { locale, setLocale, t } = useI18n();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="ghost"
            size="icon"
            aria-label={t("language")}
            title={t("language")}
          />
        }
      >
        <Languages />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuRadioGroup
          value={locale}
          onValueChange={(value) => {
            if (value === "en" || value === "zh-CN") setLocale(value);
          }}
        >
          <DropdownMenuRadioItem value="en" closeOnClick>
            English
          </DropdownMenuRadioItem>
          <DropdownMenuRadioItem value="zh-CN" closeOnClick>
            中文
          </DropdownMenuRadioItem>
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

/** Who the console calls as, and the way to change it. */
function CallerLink() {
  const { t } = useI18n();
  const caller = useCaller();
  return (
    <Button
      variant="ghost"
      size="sm"
      render={<Link to={CALLER_PATH} />}
      aria-label={`${t("caller")}: ${caller ? caller.user : t("signedOut")}`}
    >
      <UserRound data-icon="inline-start" />
      <span className="max-w-40 truncate">
        {caller ? caller.user : t("signedOut")}
      </span>
      {caller && isApprover(caller) ? (
        <Badge variant="secondary" className="max-sm:hidden">
          {APPROVER_ROLE}
        </Badge>
      ) : caller && isEditor(caller) ? (
        <Badge variant="secondary" className="max-sm:hidden">
          {EDITOR_ROLE}
        </Badge>
      ) : null}
    </Button>
  );
}

/** The console's places, each a page of the top bar. */
const PLACES = [
  [SOURCES_PATH, "openSources"],
  [DATASETS_PATH, "openDatasets"],
  [ROWS_PATH, "rows"],
  [BOARDS_PATH, "boards"],
  [DRAFT_PATH, "draft"],
] as const;

/**
 * The console's shell: one bar with the product, its places — the
 * sources, the datasets, a served dataset's rows, the boards over them and
 * the drafts — then the caller, the theme and the language; the
 * page below fills the rest of the window and scrolls inside itself.
 */
export default function App() {
  const { t } = useI18n();
  return (
    <CatalogHost>
      <div className="fve-tokens bg-background text-foreground">
        <div className="flex h-svh flex-col overflow-hidden">
          {/* One bar where it fits; at a phone's width the places fold to a
              row of their own under the product and the caller, scrolling
              sideways if they must, so every control stays reachable. */}
          <header className="relative z-10 flex min-h-13 shrink-0 flex-wrap items-center gap-x-4 border-b border-sidebar-border bg-sidebar px-4 text-sidebar-foreground">
            <Link
              to={SOURCES_PATH}
              className="inline-flex items-center gap-2 font-semibold whitespace-nowrap"
            >
              <img src="logo.svg" alt="" className="size-5.5" />
              <span className="max-sm:sr-only">{t("product")}</span>
            </Link>
            <nav
              className="order-last -mx-4 flex h-11 w-[calc(100%+2rem)] gap-1 overflow-x-auto px-2 sm:order-none sm:mx-0 sm:h-13 sm:w-auto sm:overflow-visible sm:px-0"
              aria-label={t("product")}
            >
              {PLACES.map(([path, label]) => (
                <NavLink
                  key={path}
                  to={path}
                  className="inline-flex h-full items-center border-b-2 border-transparent px-3 font-medium whitespace-nowrap text-muted-foreground hover:text-foreground aria-[current=page]:border-primary aria-[current=page]:text-foreground"
                >
                  {t(label)}
                </NavLink>
              ))}
            </nav>
            <div className="ml-auto flex h-13 min-w-0 items-center gap-1.5">
              <CallerLink />
              <ThemeMenu />
              <LanguageMenu />
            </div>
          </header>
          <main
            id="main-content"
            tabIndex={-1}
            className="flex min-h-0 flex-1 flex-col outline-none"
          >
            <Outlet />
          </main>
        </div>
      </div>
    </CatalogHost>
  );
}
