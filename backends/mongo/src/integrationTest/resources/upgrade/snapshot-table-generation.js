const names = db.getCollectionNames();
for (const record of db.wow_snapshot_table.find({ generation: { $exists: false } }).toArray()) {
  if (names.includes(record._id)) {
    db.wow_snapshot_table.updateOne(
      { _id: record._id, generation: { $exists: false } },
      { $set: { generation: 1 } },
    );
  } else {
    db.wow_snapshot_table.deleteOne({ _id: record._id, generation: { $exists: false } });
  }
}
