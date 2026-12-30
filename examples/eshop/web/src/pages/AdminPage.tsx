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

import { useRef, useState, type FormEvent, type ReactNode } from "react";
import { type Snapshot, WaitPlan } from "@ahoo-wang/wow-client";
import {
  type BrandState,
  type CategoryState,
  EshopCatalogContract,
  type ProductState,
} from "@/generated/catalog/eshop-catalog";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from "@/components/ui/card";
import {
  Empty,
  EmptyDescription,
  EmptyHeader,
  EmptyTitle,
} from "@/components/ui/empty";
import { Field, FieldGroup, FieldLabel } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { Skeleton } from "@/components/ui/skeleton";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { useStocks, type Stock } from "@/shop/catalog";
import { asc } from "@ahoo-wang/wow-client/dsl";
import { readWholeList } from "@/shop/lists";
import { ProblemAlert } from "@/shop/problems";
import { useSession } from "@/shop/session";
import { money, useLoad, useTitle, type Loaded } from "@/shop/useLoad";

/** The form's fields by name. */
function fields(event: FormEvent<HTMLFormElement>): Record<string, string> {
  event.preventDefault();
  const form = event.currentTarget;
  const values = Object.fromEntries(
    [...new FormData(form).entries()].map(([name, value]) => [
      name,
      String(value).trim(),
    ]),
  );
  return values;
}

const SELECT =
  "h-8 rounded-lg border border-input bg-background px-2 text-sm";

/**
 * The wait of a product command: until the store the product queries read
 * holds it. With the `search` profile those queries read the catalog's
 * Elasticsearch copy, which `snapshot` does not reach, and the page reloads
 * its product list right after; without it, the same as `snapshot`.
 */
const LISTED = { wait: WaitPlan.of(EshopCatalogContract.Wait.queryable()) };

/** What an action came to, shown where it was taken: a form or a product's row. */
interface Feedback {
  readonly place: string;
  readonly done?: string;
  readonly error?: unknown;
}

/**
 * A command of the page: the slot of what it acts on (`price:mug`), what it
 * says, and how it is sent under the request id it is given. While its outcome
 * is unknown, the same one again is the same request (`SameRequests`).
 */
interface Command {
  readonly slot: string;
  readonly body: unknown;
  readonly send: (requestId: string) => Promise<unknown>;
}

/** Sends a command and says what it came to at its place; the lists are read again after it. */
type Act = (
  place: string,
  command: Command,
  done: string,
  form?: HTMLFormElement,
) => Promise<void>;

/**
 * The employee's catalog administration: brands and categories, products
 * with their prices and publication, and each product's stock in the
 * inventory service. Each action's outcome, done or refused, is shown where
 * it was taken.
 */
export function AdminPage() {
  useTitle("Catalog admin");
  const { user, clients, requests } = useSession();
  const [feedback, setFeedback] = useState<Feedback>();
  const [stockRevision, setStockRevision] = useState(0);
  const busyRef = useRef(new Set<string>());
  const [lists, reload] = useLoad(
    // The whole of each list, by name, page by page through the service's
    // cursor; a list past the read's bound is cut, and the page says so
    // where it is shown.
    async (signal) => {
      const [brands, categories, products] = await Promise.all([
        readWholeList(clients.catalog.brand.snapshots, [asc("state.name")], signal),
        readWholeList(clients.catalog.category.snapshots, [asc("state.name")], signal),
        readWholeList(clients.catalog.product.snapshots, [asc("state.name")], signal),
      ]);
      return {
        brands: brands.rows,
        categories: categories.rows,
        products: products.rows,
        cut: { brands: brands.cut, categories: categories.cut, products: products.cut },
      };
    },
    `admin:${user.id}`,
  );
  const products = lists.status === "loaded" ? lists.value.products : [];
  const [stocks, reloadStocks] = useStocks(
    products.map((product) => product.aggregateId),
    stockRevision,
  );

  const act: Act = async (place, command, done, form) => {
    if (busyRef.current.has(place)) return;
    busyRef.current.add(place);
    setFeedback(undefined);
    try {
      await requests.send(command.slot, command.body, command.send);
      // Only once it was carried out: one that failed, or whose outcome is
      // unknown, is sent again from the form as it stands.
      form?.reset();
      setFeedback({ place, done });
    } catch (error) {
      setFeedback({ place, error });
    } finally {
      busyRef.current.delete(place);
    }
    reload();
    setStockRevision((revision) => revision + 1);
  };

  /** The outcome of the last action, when it was taken at `place`. */
  const feedbackAt = (place: string): ReactNode => {
    if (feedback?.place !== place) return null;
    return feedback.error !== undefined ? (
      <ProblemAlert error={feedback.error} service="catalog" />
    ) : (
      <p role="status" className="text-sm text-muted-foreground">
        {feedback.done}
      </p>
    );
  };

  return (
    <div className="flex flex-col gap-4">
      {user.role !== "employee" && (
        <p className="text-sm text-muted-foreground" role="note">
          Only an employee changes the catalog and the stock: the catalog and
          inventory services refuse these commands to {user.id}.
        </p>
      )}
      {lists.status === "failed" && (
        <ProblemAlert
          error={lists.error}
          service="catalog"
          retrying={lists.retrying}
          onRetry={reload}
        />
      )}
      <div className="grid gap-4 lg:grid-cols-3">
        <NamedList
          kind="brand"
          title="Brands"
          records={lists.status === "loaded" ? lists.value.brands : undefined}
          cut={lists.status === "loaded" && lists.value.cut.brands}
          create={(name, id, requestId) =>
            clients.catalog.brand.commands.createBrand(
              { name },
              { aggregateId: id || undefined, requestId },
            )
          }
          rename={(id, name, requestId) =>
            clients.catalog.brand.commands.renameBrand(id, { name }, { requestId })
          }
          act={act}
          feedbackAt={feedbackAt}
        />
        <NamedList
          kind="category"
          title="Categories"
          records={lists.status === "loaded" ? lists.value.categories : undefined}
          cut={lists.status === "loaded" && lists.value.cut.categories}
          create={(name, id, requestId) =>
            clients.catalog.category.commands.createCategory(
              { name },
              { aggregateId: id || undefined, requestId },
            )
          }
          rename={(id, name, requestId) =>
            clients.catalog.category.commands.renameCategory(id, { name }, { requestId })
          }
          act={act}
          feedbackAt={feedbackAt}
        />
        <Card>
          <CardHeader>
            <CardTitle>New product</CardTitle>
            <CardDescription>
              A draft; publish it once it has a brand and a category.
            </CardDescription>
          </CardHeader>
          <CardContent className="flex flex-col gap-3">
            <form
              aria-label="New product"
              onSubmit={(event) => {
                const form = event.currentTarget;
                const { id, name, price, brandId, categoryId, description } =
                  fields(event);
                const product = {
                  name,
                  price,
                  description,
                  brandId: brandId || null,
                  categoryId: categoryId || null,
                };
                return act(
                  "new-product",
                  {
                    slot: "new-product",
                    body: { id, ...product },
                    send: (requestId) =>
                      clients.catalog.product.commands.createProduct(product, {
                        aggregateId: id || undefined,
                        ...LISTED,
                        requestId,
                      }),
                  },
                  `Created the draft ${name}.`,
                  form,
                );
              }}
            >
              <FieldGroup>
                <Field>
                  <FieldLabel htmlFor="product-id">Id</FieldLabel>
                  <Input id="product-id" name="id" placeholder="Generated" />
                </Field>
                <Field>
                  <FieldLabel htmlFor="product-name">Name</FieldLabel>
                  <Input id="product-name" name="name" />
                </Field>
                <Field>
                  <FieldLabel htmlFor="product-description">
                    Description
                  </FieldLabel>
                  <Input id="product-description" name="description" />
                </Field>
                <Field>
                  <FieldLabel htmlFor="product-price">Price</FieldLabel>
                  <Input
                    id="product-price"
                    name="price"
                    type="number"
                    min="0"
                    step="0.01"
                    required
                  />
                </Field>
                <ReferenceFields
                  idPrefix="product"
                  brands={lists.status === "loaded" ? lists.value.brands : []}
                  categories={lists.status === "loaded" ? lists.value.categories : []}
                />
                <Button type="submit">Create product</Button>
              </FieldGroup>
            </form>
            {feedbackAt("new-product")}
          </CardContent>
        </Card>
      </div>
      {lists.status === "loading" && <Skeleton className="h-32 w-full" />}
      {lists.status === "loaded" && products.length === 0 && !lists.value.cut.products && (
        <Empty>
          <EmptyHeader>
            <EmptyTitle>No products yet</EmptyTitle>
            <EmptyDescription>
              Create one above: it starts as a draft.
            </EmptyDescription>
          </EmptyHeader>
        </Empty>
      )}
      {stocks.status === "failed" && products.length > 0 && (
        <ProblemAlert
          error={stocks.error}
          service="inventory"
          subject="Inventory stock"
          retrying={stocks.retrying}
          onRetry={reloadStocks}
        />
      )}
      {lists.status === "loaded" && lists.value.cut.products && (
        <CutNote count={products.length} what="products" />
      )}
      {lists.status === "loaded" && products.length > 0 && (
        <Table aria-label="Catalog products">
          <TableHeader>
            <TableRow>
              <TableHead>Product</TableHead>
              <TableHead>Status</TableHead>
              <TableHead>Price</TableHead>
              <TableHead>Stock (available / on hand)</TableHead>
              <TableHead />
            </TableRow>
          </TableHeader>
          <TableBody>
            {products.map((product) => (
              <ProductRow
                key={product.aggregateId}
                product={product}
                brands={lists.value.brands}
                categories={lists.value.categories}
                stocks={stocks}
                held={lists.refreshing === true}
                act={act}
                feedbackAt={feedbackAt}
              />
            ))}
          </TableBody>
        </Table>
      )}
    </div>
  );
}

/**
 * The product's brand or category when the list does not hold it (past a
 * cut list, or gone), by its id: the form keeps it unless it is changed,
 * rather than saving none.
 */
function UnlistedOption({
  id,
  listed,
}: {
  id: string | null | undefined;
  listed: readonly { readonly aggregateId: string }[];
}) {
  if (!id || listed.some((record) => record.aggregateId === id)) return null;
  return <option value={id}>{id}</option>;
}

/** A brand's or a category's selects of a product's form: none, one of those listed, or the product's own. */
function ReferenceFields({
  idPrefix,
  brands,
  categories,
  product,
}: {
  idPrefix: string;
  brands: readonly Snapshot<BrandState>[];
  categories: readonly Snapshot<CategoryState>[];
  product?: ProductState;
}) {
  return (
    <>
      <Field>
        <FieldLabel htmlFor={`${idPrefix}-brand`}>Brand</FieldLabel>
        <select
          id={`${idPrefix}-brand`}
          name="brandId"
          className={SELECT}
          defaultValue={product?.brandId ?? ""}
        >
          <option value="">None</option>
          <UnlistedOption id={product?.brandId} listed={brands} />
          {brands.map((brand) => (
            <option key={brand.aggregateId} value={brand.aggregateId}>
              {brand.state.name}
            </option>
          ))}
        </select>
      </Field>
      <Field>
        <FieldLabel htmlFor={`${idPrefix}-category`}>Category</FieldLabel>
        <select
          id={`${idPrefix}-category`}
          name="categoryId"
          className={SELECT}
          defaultValue={product?.categoryId ?? ""}
        >
          <option value="">None</option>
          <UnlistedOption id={product?.categoryId} listed={categories} />
          {categories.map((category) => (
            <option key={category.aggregateId} value={category.aggregateId}>
              {category.state.name}
            </option>
          ))}
        </select>
      </Field>
    </>
  );
}

/** Says that a list holds only the first `count` of its records by name. */
function CutNote({ count, what }: { count: number; what: string }) {
  return (
    <p className="text-sm text-muted-foreground">
      {count === 0
        ? `No ${what} are listed: the catalog says it has some.`
        : `The first ${count} ${what} by name are listed: the catalog has more.`}
    </p>
  );
}

/** The brands or the categories: each listed and renamed in place, and a new one. */
function NamedList({
  kind,
  title,
  records,
  cut,
  create,
  rename,
  act,
  feedbackAt,
}: {
  kind: "brand" | "category";
  title: string;
  records: readonly Snapshot<BrandState | CategoryState>[] | undefined;
  cut: boolean;
  create: (name: string, id: string, requestId: string) => Promise<unknown>;
  rename: (id: string, name: string, requestId: string) => Promise<unknown>;
  act: Act;
  feedbackAt: (place: string) => ReactNode;
}) {
  return (
    <Card>
      <CardHeader>
        <CardTitle>{title}</CardTitle>
      </CardHeader>
      <CardContent className="flex flex-col gap-3">
        {records && records.length === 0 && !cut && (
          <p className="text-sm text-muted-foreground">None yet.</p>
        )}
        {records && records.length > 0 && (
          <ul className="flex flex-col gap-2" aria-label={title}>
            {records.map((record) => (
              <li key={record.aggregateId} className="flex flex-col gap-1">
                <form
                  className="flex items-center gap-1"
                  aria-label={`Rename ${record.state.name}`}
                  onSubmit={(event) => {
                    const form = event.currentTarget;
                    const { name } = fields(event);
                    const slot = `${kind}:${record.aggregateId}`;
                    return act(
                      slot,
                      {
                        slot,
                        body: { name },
                        send: (requestId) => rename(record.aggregateId, name, requestId),
                      },
                      `Renamed ${record.state.name} to ${name}.`,
                      form,
                    );
                  }}
                >
                  <span className="min-w-0 flex-1 truncate text-sm">
                    {record.state.name}{" "}
                    <span className="text-xs text-muted-foreground">
                      {record.aggregateId}
                    </span>
                  </span>
                  <Input
                    name="name"
                    className="w-28"
                    aria-label={`New name of ${record.state.name}`}
                  />
                  <Button
                    type="submit"
                    size="sm"
                    variant="outline"
                    aria-label={`Rename ${record.state.name}`}
                  >
                    Rename
                  </Button>
                </form>
                {feedbackAt(`${kind}:${record.aggregateId}`)}
              </li>
            ))}
          </ul>
        )}
        {cut && records && (
          <CutNote count={records.length} what={kind === "brand" ? "brands" : "categories"} />
        )}
        <form
          aria-label={`New ${kind}`}
          onSubmit={(event) => {
            const form = event.currentTarget;
            const { id, name } = fields(event);
            const slot = `new-${kind}`;
            return act(
              slot,
              { slot, body: { id, name }, send: (requestId) => create(name, id, requestId) },
              `Created ${name}.`,
              form,
            );
          }}
        >
          <FieldGroup>
            <Field>
              <FieldLabel htmlFor={`${kind}-id`}>Id</FieldLabel>
              <Input id={`${kind}-id`} name="id" placeholder="Generated" />
            </Field>
            <Field>
              <FieldLabel htmlFor={`${kind}-name`}>Name</FieldLabel>
              <Input id={`${kind}-name`} name="name" />
            </Field>
            <Button type="submit">Create {kind}</Button>
          </FieldGroup>
        </form>
        {feedbackAt(`new-${kind}`)}
      </CardContent>
    </Card>
  );
}

function nameOf(
  records: readonly Snapshot<BrandState | CategoryState>[],
  id: string | null | undefined,
): string {
  if (!id) return "—";
  return records.find((record) => record.aggregateId === id)?.state.name ?? id;
}

/** A product's stock as its row shows it. */
function stockText(stocks: Loaded<ReadonlyMap<string, Stock>>, id: string): ReactNode {
  if (stocks.status === "loading") return "…";
  if (stocks.status === "failed")
    return <span title="The inventory service did not answer.">unavailable</span>;
  const stock = stocks.value.get(id) ?? { available: 0, onHand: 0 };
  return `${stock.available} / ${stock.onHand}`;
}

/**
 * One product: its price, its publication, its stock in the inventory, and,
 * opened, its name, description, brand and category, or its discontinuation.
 * While the products are read again after an action (`held`), the row shows
 * the product as it was before it, so none of its actions does anything:
 * Publish or Delist would act on the status shown, and every action on a
 * product just discontinued. They keep their focus, marked `aria-disabled`.
 */
function ProductRow({
  product,
  brands,
  categories,
  stocks,
  held,
  act: actOnRow,
  feedbackAt,
}: {
  product: Snapshot<ProductState>;
  brands: readonly Snapshot<BrandState>[];
  categories: readonly Snapshot<CategoryState>[];
  stocks: Loaded<ReadonlyMap<string, Stock>>;
  held: boolean;
  act: Act;
  feedbackAt: (place: string) => ReactNode;
}) {
  const { clients } = useSession();
  const [editing, setEditing] = useState(false);
  const act: Act = (...action) => (held ? Promise.resolve() : actOnRow(...action));
  const id = product.aggregateId;
  const state = product.state;
  const place = `product:${id}`;
  return (
    <>
      <TableRow data-testid="admin-product" data-product={id}>
        <TableCell>
          <div className="font-medium">{state.name}</div>
          <div className="text-xs text-muted-foreground">
            {id} · {nameOf(brands, state.brandId)} ·{" "}
            {nameOf(categories, state.categoryId)}
          </div>
        </TableCell>
        <TableCell>
          <Badge variant={state.status === "PUBLISHED" ? "default" : "outline"}>
            {state.status}
          </Badge>
        </TableCell>
        <TableCell>
          <form
            className="flex items-center gap-1"
            aria-label={`Price of ${id}`}
            onSubmit={(event) => {
              const form = event.currentTarget;
              const { price } = fields(event);
              return act(
                place,
                {
                  slot: `price:${id}`,
                  body: { price },
                  send: (requestId) =>
                    clients.catalog.product.commands.changeProductPrice(
                      id,
                      { price },
                      { ...LISTED, requestId },
                    ),
                },
                `Changed the price of ${state.name} to ${price ? money(price) : "nothing"}.`,
                form,
              );
            }}
          >
            <span className="w-16">{money(state.price)}</span>
            <Input
              name="price"
              type="number"
              min="0"
              step="0.01"
              required
              className="w-24"
              aria-label={`New price of ${id}`}
            />
            <Button
              type="submit"
              size="sm"
              variant="outline"
              aria-label={`Change the price of ${state.name}`}
              aria-disabled={held}
            >
              Change
            </Button>
          </form>
        </TableCell>
        <TableCell>
          <form
            className="flex items-center gap-1"
            aria-label={`Stock of ${id}`}
            onSubmit={(event) => {
              const form = event.currentTarget;
              const { quantity } = fields(event);
              return act(
                place,
                {
                  slot: `stock:${id}`,
                  body: { quantity },
                  send: (requestId) =>
                    clients.inventory.stock.commands.receiveStock(
                      { quantity: Number(quantity) },
                      { aggregateId: id, requestId },
                    ),
                },
                `Received ${quantity} of ${state.name}.`,
                form,
              );
            }}
          >
            <span className="w-24" data-testid="stock">
              {stockText(stocks, id)}
            </span>
            <Input
              name="quantity"
              type="number"
              min="1"
              step="1"
              required
              className="w-20"
              aria-label={`Quantity of ${id} received`}
            />
            <Button
              type="submit"
              size="sm"
              variant="outline"
              aria-label={`Receive stock of ${state.name}`}
              aria-disabled={held}
            >
              Receive
            </Button>
          </form>
        </TableCell>
        <TableCell>
          <div className="flex items-center gap-1">
            {state.status === "PUBLISHED" ? (
              <Button
                size="sm"
                variant="outline"
                aria-label={`Delist ${state.name}`}
                aria-disabled={held}
                onClick={() =>
                  act(
                    place,
                    {
                      slot: `publication:${id}`,
                      body: "delist",
                      send: (requestId) =>
                        clients.catalog.product.commands.delistProduct(
                          id,
                          {},
                          { ...LISTED, requestId },
                        ),
                    },
                    `Delisted ${state.name}.`,
                  )
                }
              >
                Delist
              </Button>
            ) : (
              <Button
                size="sm"
                aria-label={`Publish ${state.name}`}
                aria-disabled={held}
                onClick={() =>
                  act(
                    place,
                    {
                      slot: `publication:${id}`,
                      body: "publish",
                      send: (requestId) =>
                        clients.catalog.product.commands.publishProduct(
                          id,
                          {},
                          { ...LISTED, requestId },
                        ),
                    },
                    `Published ${state.name}.`,
                  )
                }
              >
                Publish
              </Button>
            )}
            <Button
              size="sm"
              variant="ghost"
              aria-expanded={editing}
              aria-label={`Edit ${state.name}`}
              onClick={() => setEditing(!editing)}
            >
              Edit
            </Button>
          </div>
        </TableCell>
      </TableRow>
      {(editing || feedbackAt(place)) && (
        <TableRow>
          <TableCell colSpan={5} className="whitespace-normal">
            <div className="flex flex-col gap-3">
            {feedbackAt(place)}
            {editing && (
              <div className="flex flex-col gap-4 lg:flex-row">
                <form
                  className="flex-1"
                  aria-label={`Edit ${id}`}
                  onSubmit={(event) => {
                    const { name, description, brandId, categoryId } = fields(event);
                    const details = {
                      name,
                      description,
                      brandId: brandId || null,
                      categoryId: categoryId || null,
                    };
                    return act(
                      place,
                      {
                        slot: `details:${id}`,
                        body: details,
                        send: (requestId) =>
                          clients.catalog.product.commands.updateProduct(id, details, {
                            ...LISTED,
                            requestId,
                          }),
                      },
                      `Saved ${name}.`,
                    );
                  }}
                >
                  <FieldGroup className="grid gap-3 sm:grid-cols-2">
                    <Field>
                      <FieldLabel htmlFor={`edit-${id}-name`}>Name</FieldLabel>
                      <Input id={`edit-${id}-name`} name="name" defaultValue={state.name} />
                    </Field>
                    <Field>
                      <FieldLabel htmlFor={`edit-${id}-description`}>
                        Description
                      </FieldLabel>
                      <Input
                        id={`edit-${id}-description`}
                        name="description"
                        defaultValue={state.description}
                      />
                    </Field>
                    <ReferenceFields
                      idPrefix={`edit-${id}`}
                      brands={brands}
                      categories={categories}
                      product={state}
                    />
                    <div>
                      <Button type="submit" aria-label={`Save ${state.name}`} aria-disabled={held}>
                        Save
                      </Button>
                    </div>
                  </FieldGroup>
                </form>
                <form
                  className="flex flex-col gap-2 lg:w-64"
                  aria-label={`Discontinue ${id}`}
                  onSubmit={(event) => {
                    const { reason } = fields(event);
                    return act(
                      place,
                      {
                        slot: `discontinue:${id}`,
                        body: { reason },
                        send: (requestId) =>
                          clients.catalog.product.commands.discontinueProduct(
                            id,
                            { reason },
                            { ...LISTED, requestId },
                          ),
                      },
                      `Discontinued ${state.name}: it left the catalog.`,
                    );
                  }}
                >
                  <Field>
                    <FieldLabel htmlFor={`discontinue-${id}-reason`}>
                      Discontinue for good, because
                    </FieldLabel>
                    <Input id={`discontinue-${id}-reason`} name="reason" />
                  </Field>
                  <div>
                    <Button
                      type="submit"
                      variant="destructive"
                      aria-label={`Discontinue ${state.name}`}
                      aria-disabled={held}
                    >
                      Discontinue
                    </Button>
                  </div>
                </form>
              </div>
            )}
            </div>
          </TableCell>
        </TableRow>
      )}
    </>
  );
}
