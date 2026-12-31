# Migration rehearsal

The blue-green migration rehearsal (design [07 §3](../../documentation/designs/07-migration.md), decision D32). It runs one complete 9.x → V10 cut-over of the 9.x example and of the view store the example-server embeds, then rolls it back twice: once before V10 has written, and once after. Two V10 hosts take over, both on one database: this host (context `example`) and the V10 view store service (`platform/view-store`, context `view-store`).

Before that online cut-over, it runs an offline one of the same data into a database of its own, the default way (decision D267 ⑳): 9.x stops, then `import`, `compare` and `snapshot` run and the V10 hosts start. Their sampled states must equal 9.x's from before it stopped. The report times its write stop beside the online one.

Each run imports into both V10 stores: the offline cut-over into MongoDB and the online one into PostgreSQL, or the other way round with `OFFLINE_STORE=postgres`. V10's MongoDB is a replica set of its own, beside the standalone 9.x keeps its data in. The kind arm imports into PostgreSQL alone: it proves the image and the Job, not the store.

- **`src/main/kotlin/.../example`** is the 9.x example's order and cart ported to V10, in context `example`. The commands and events use the names [`rehearsal/migration-map.json`](rehearsal/migration-map.json) gives them.
  - `OrderCreated` is at revision 2, with an `@Upgrade` from the 9.x shape.
  - The 9.x `OrderPayDuplicated` and `OrderOverPaid` events are retired.
  - The order's 9.x tags are its access attributes (D390 F): `region` and `teams`, which `TagOrder` sets (`OrderTagged`, mapped from 9.x's `default_resource_tags_applied`), and `country` and `province`, derived from the address as 9.x's tags extractor derived `address-country` and `address-province`. Its access policy (`RehearsalServer.orderAccess`) lets a caller of a region (`X-Rehearsal-Region`) read and change that region's orders, an owner its own, and a tenant-level caller every order of its tenant.
  - `CartSaga.onOrderCreated` is where the 9.x compensation service's unresolved executions are parked.
  - It is a rehearsal-only host: never published, outside the coverage reports and the ABI checks.
- **`src/main/kotlin/.../driver`** drives the 9.x example-server and this host over HTTP:
  - `seed`: orders through their lifecycles, half of them tagged before any address change (a region and teams; some tagged again with another region and no team, some cleared), and carts;
  - `traffic`: moves orders on or tags them again, fills carts, or creates new orders. It fails when the host confirmed no order at a higher version, when a command on an order is applied without a higher version, and when a command is refused for anything but a race that very command can lose to another of its workers (`unexpected`): an append on a version another took, or, only for a command that moves an order on, the order's status. With `--concurrency=1` there is no other worker, so every refusal is unexpected;
  - `await`: waits until this host holds what 9.x wrote;
  - `states`, `compare`: an order's state read on both sides, compared numbers by value, without the V10 order's access attributes, which 9.x kept as tags (migrate-data `compare` checks those);
  - `access`: once migrate-data's `snapshot` has stamped the imported orders (the rehearsal checks that no order stream is left without access attributes, and that the hosts claim no walk of it), a caller of the region most of a tenant's orders are tagged with reads each order's state and counts its streams: those of its region, all of them, and none of the others; and no stream another region's order wrote is among the events it lists. The online cut-over runs it on the standby hosts before the activation and again right after it;
  - `views …` (`ViewsDriver`): the view store's part. `seed` creates views in 9.x and takes them through saves, renames, shares, claims and deletions, with each user's preferences and each tenant's dataset wordings; `traffic` renames personal views, or creates some, and fails when the host confirmed no rename at a higher version, which a book without a personal view always does, and when any command is refused or applied without a higher version; `await` and `states` read them on V10 (its state routes) and on 9.x (its snapshot queries, since the 9.x view store closes its state routes), and fail on a view the host does not show, printing whether it is absent, deleted, or could not be read. 9.x drops a snapshot save that fails and acknowledges the command's event all the same, so a view whose 9.x snapshot stays behind its booked version is printed `STALE`, listed apart, and left out of the comparison and counted (the kind arm's NodePort resets 9.x's MongoDB connections now and then); `verify` renames in 9.x, after the rollback, every view V10 renamed, on the version V10 left. Every view's config carries plain payloads 9.x takes over HTTP (decimals, a long no double holds, keys with a dot and a dollar, a null, empty members), so that 9.x's own encoding of them is in each comparison;
  - `hostile` (`HostileRows`): the [hostile rows](#hostile-rows), read from the V10 view store and compared with `hostile-expected.json`.
- **[`rehearsal/rehearse.sh`](rehearsal/rehearse.sh)** runs the steps with migrate-data and writes `steps.jsonl` and `report.md` (rendered by [`rehearsal/report.py`](rehearsal/report.py)). Its header lists the steps and the environment it reads.
  - Through the dual-run window the V10 host runs on standby (`wow.node.standby`): it serves reads, is ready, and refuses commands with `wow.node.standby`. At the cut-over, after the final pass, the script activates it on its internal port as a node of its service (`Wow-Service`), as an operator would (deployment run book, "Standby for a migration's cut-over").
  - A step passes for a reason its log shows, not by an exit code alone. A comparison that differs passes only when its summary counts the instances its `DIFFERS` lines name, of the same aggregates, and every part of each line reads whole and is a kind `EXPLAINED_KINDS` explains. The rollback after V10 created orders and views passes only when the export names both new events, each closing its context's rollback, and no other conflict. The V10 hosts have started only when both have.
- **[`rehearsal/migration-map.json`](rehearsal/migration-map.json)** maps both: the order and the cart, and the view store's `view`, `view_preferences` and `dataset_wording`. A 9.x view's `ViewAudienceChanged` (a share or a claim, a 9.x owner transfer) imports as V10's history-only event of that name, composed with the `wow.lifecycle.OwnerTransferred` to the owner it moved the view to (a `lifecycle` entry). The 9.x deletion of a view is V10's `AggregateDeleted`; that of a dataset wording is V10's `DatasetWordingCleared`.
- **[`rehearsal/seed-compensation.js`](rehearsal/seed-compensation.js)** writes the 9.x compensation service's unresolved executions, as that service keeps them.

## Hostile rows

The comparisons above set one decoder's answer against another's: `migrate-data compare` reads the events and the snapshots of 9.x with the same code, so a value it reads wrong on both sides is equal, and wrong (#9297). The hostile rows are judged by a file no decoder wrote. They hold the import's rule, **P1: every value a 9.x store can hold is imported unchanged, or refused by name before the import starts.**

- **[`rehearsal/seed-hostile.js`](rehearsal/seed-hostile.js)** writes a few whole views, their streams and their snapshot, straight into the 9.x store, under ids no book of the driver's holds. 9.x never loads them, so it never rewrites them: an object with `$ref`, `$id` and a third member; a `$ref` that is no text; keys holding `.` and `$`; 2^53 + 1; decimals with their scale; NaN and the infinities; versions stored as doubles; `null` inside a list; empty objects and arrays; `İ`; a text holding `\u0000`.
- **[`rehearsal/hostile-expected.json`](rehearsal/hostile-expected.json)** holds the state each must have in V10, written by hand: write a new row's state from the rule, never from what a run prints. Each cut-over reads the rows from V10 once its hosts serve (`offline-hostile`, `hostile`) and compares them, numbers by their digits. A row a store cannot hold names that store and the reason under `refusedBy`: the map of an import into it leaves the row out, and V10 must answer that it is absent (404): a read that fails shows nothing, and a deleted view was imported.
- **`refused_by_name`** in `rehearse.sh` runs `check` with a map that leaves none of them out: it must fail and name each row the store cannot hold, and pass where there is none. A `check` that fails for another reason, or does not run, ends the rehearsal.

[`rehearsal/hostile.sh`](rehearsal/hostile.sh) runs them alone, on both stores, on this checkout's code: it needs neither 9.x nor a runner. [`test/mutations/check.sh`](../mutations/check.sh) runs it over patches that put a fixed defect back, and requires that it fails on each: #9297, #7983, #9004 and #10300.

### What the hostile rows do not show

- Checkpoints of one 9.x store used against another (#9850): a run has one 9.x store. migrate-data's own tests hold it.
- A value in a typed field: the rows are views, whose config is free-form.
- The rollback: V10 writes nothing to these views, so `export` writes none of their values back.

## Running

The heavy run is on GitHub Actions: push a branch `ci-repro/migration-rehearsal/<name>`. Settings come from `rehearsal/run.json` at the pushed commit, or from the workflow's inputs once it is on the default branch. See [`migration-rehearsal.yml`](../../.github/workflows/migration-rehearsal.yml). Without settings a push runs the runner arm alone, with MongoDB as the offline cut-over's store. A `run.json` of `{"offline_store": "postgres", "migrate_in": "both"}`, in a commit for that push alone, runs the other store order and the kind arm.

A smoke run on a workstation, small sizes only:

```bash
./gradlew :migration-rehearsal:installDist :view-store-server:installDist :migrate-data:installDist
# The 9.x example-server, built from a v10-9x-baseline checkout in ../ninex: ./gradlew :example-server:installDist -x test
NINEX_HOME="$PWD/../ninex/example/example-server/build/install/example-server" \
WORK=/tmp/rehearsal ORDERS=60 DUAL_RUN_SECONDS=5 V10_SECONDS=5 \
test/migration-rehearsal/rehearsal/rehearse.sh
```

The V10 hosts, migrate-data and the Manifests are this checkout's own builds unless the variables in the script's header name others. It needs Docker, JDK 21 in `JAVA_HOME` and Python 3. The stores run in containers on ports 27017 (9.x's MongoDB), 27018 (V10's MongoDB) and 5432, changed with `REHEARSAL_MONGO_PORT`, `REHEARSAL_TARGET_MONGO_PORT` and `REHEARSAL_POSTGRES_PORT`. They are removed after the run unless `KEEP_STORES=true`.

## Explained differences

`compare` may differ only in what `rehearse.sh` lists as explained for each aggregate (`EXPLAINED_KINDS`), each signed off under design 07 §3 step 4. A stream the V10 log lacks, and a reserved key or an execution that differs, ends the run. The explained kinds:

- `example-service.order`, `$access.province`: 9.x merged the tags its extractor derived into the ones it kept, so an order whose address changed after its last tags kept its former province among them. V10's `province` attribute is the current one. This is an intended change; `check` warns of those snapshots.

- `view-store.view`, `config.decimals[]` and `config.doubles[]`, of the hostile row alone: NaN and the infinities are numbers in BSON, and JSON has none. V10 keeps their names as text (`"NaN"`). This is an intended change (#8147).

- `view-store.dataset_wording`, any field of a wording 9.x deleted (`@deleted`): 9.x's `ClearDatasetWording` was a `DeleteAggregate`, which kept the wording's last values and let it never be set again. V10 clears it (`DatasetWordingCleared`), keeps it, and sets it again. This is an intended change.
