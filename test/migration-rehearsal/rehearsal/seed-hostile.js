// The hostile rows of the rehearsal: views written straight into the 9.x store, whole (their streams and their
// snapshot), each holding values a 9.x store can hold and the driver never sends. 9.x never loads them (their ids are
// in no book of the driver's), so it never rewrites them: its own snapshot store would, saving what its driver's codec
// made of a `$ref`. hostile-expected.json holds the state each must have in V10, written by hand and not by any
// decoder; `driver hostile` compares them (HostileRows.kt).
//
// The documents have the shape 9.x writes a view's in (MongoEventStore, MongoSnapshotStore). The index is 9.x's own,
// which exists already where 9.x has run: migrate-data walks the streams in it.
//
// mongosh <uri> --eval 'var example = "wow_example_db"' seed-hostile.js
const store = db.getSiblingDB(example);
const streams = store.getCollection("view_event_stream");
const snapshots = store.getCollection("view_snapshot");
streams.createIndex({ aggregateId: 1, version: 1 }, { unique: true });
const TENANT = "t0";
const OWNER = "u-hostile";
const COMMITTED = 1700000000000;
const at = (version) => NumberLong(String(COMMITTED + version));

/** An event of a view, [name] with [body]. */
const event = (name, type, body) => ({ name, type, body });
const created = (title, config) =>
  event("view_created", "ViewCreated", {
    definitionId: "def-hostile",
    title,
    audience: "personal",
    appId: "rehearsal-app",
    config,
  });
const renamed = (title) => event("view_renamed", "ViewRenamed", { title });

/** Writes the view [id]: a stream for each of [events], then its snapshot; [versionOf] makes a stream's version a BSON number. */
function view(id, events, versionOf = (version) => version) {
  const scope = { tenantId: TENANT, ownerId: OWNER, spaceId: "" };
  const state = { id };
  events.forEach(({ name, type, body }, index) => {
    const version = index + 1;
    const key = `${id}-${version}`;
    const command = name === "view_created" ? "create_view" : "rename_view";
    streams.insertOne({
      _id: key,
      contextName: "view-store",
      aggregateName: "view",
      header: { command_operator: OWNER, trace_id: `${key}-c`, upstream_id: `${key}-c`, upstream_name: command },
      aggregateId: id,
      ...scope,
      commandId: `${key}-c`,
      requestId: `${key}-c`,
      version: versionOf(version),
      body: [
        { id: `${key}-e`, name, revision: "0.0.1", bodyType: `me.ahoo.wow.viewstore.api.view.${type}`, body },
      ],
      createTime: at(version),
      size: 1,
    });
    Object.assign(state, body);
  });
  snapshots.insertOne({
    _id: id,
    contextName: "view-store",
    aggregateName: "view",
    ...scope,
    version: events.length,
    eventId: `${id}-${events.length}-e`,
    firstOperator: OWNER,
    operator: OWNER,
    firstEventTime: at(1),
    eventTime: at(events.length),
    state,
    snapshotTime: at(events.length),
    tags: {},
    deleted: false,
  });
}

// An object the driver's default codec makes a DBRef of, dropping `note` (#9297).
view("hostile-dbref", [created("DBRef", { kind: "record", ref: { $ref: "orders", $id: "o-1", note: "kept" } })]);
// The same with a `$ref` that is no text, on which that codec throws.
view("hostile-dbref-number", [created("DBRef by number", { kind: "record", ref: { $ref: 7, $id: null } })]);
view("hostile-keys", [
  created("Keys", { kind: "record", "a.b": 1, $c: 2, nested: { "d.e.f": { $gt: 3 }, "": 4 }, list: [{ "g.h": 5 }] }),
]);
// 2^53 + 1, which a double cannot hold, and decimals with their scale.
view("hostile-numbers", [
  created("Numbers", {
    kind: "record",
    long: NumberLong("9007199254740993"),
    scale: NumberDecimal("2.50"),
    digits: NumberDecimal("12345678901234567890.123456789"),
    small: NumberDecimal("-0.0000001"),
    double: 0.1,
  }),
]);
// JSON has no such number: V10 keeps their names as text, as the import writes any NaN or infinity (#8147).
view("hostile-non-finite", [
  created("Non-finite", {
    kind: "record",
    decimals: [NumberDecimal("NaN"), NumberDecimal("Infinity"), NumberDecimal("-Infinity")],
    doubles: [NaN, Infinity, -Infinity],
  }),
]);
// Its streams' versions as the old mongo shell wrote every number. Its snapshot's is the integer 9.x writes: compare
// reads no other yet (README, "What the hostile rows do not show").
view("hostile-double-version", [created("Double", { kind: "record" }), renamed("Double, renamed")], Double);
view("hostile-empties", [
  created("Empties", { kind: "record", none: null, list: [1, null, [null]], object: {}, array: [], nested: [[], {}] }),
]);
view("hostile-dotted-i", [created("\u0130stanbul", { kind: "record", text: "I\u0131i\u0130", "\u0130": "\u0130" })]);
view("hostile-nul", [created("NUL", { kind: "record", text: "a\u0000b" })]);

print(JSON.stringify({ command: "seed-hostile", views: snapshots.countDocuments({ ownerId: OWNER }) }));
