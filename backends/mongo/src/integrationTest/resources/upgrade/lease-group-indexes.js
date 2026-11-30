db.wow_lease.createIndex(
  { lease_group: 1, partition: 1 },
  { unique: true, name: 'lease_key' },
);
db.wow_checkpoint.createIndex(
  { lease_group: 1, subscription: 1, partition: 1 },
  { unique: true, name: 'checkpoint_key' },
);
