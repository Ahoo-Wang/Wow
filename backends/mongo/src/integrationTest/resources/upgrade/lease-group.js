db.wow_lease.dropIndex('lease_key');
db.wow_lease.updateMany(
  { subscription_group: { $exists: true } },
  { $rename: { subscription_group: 'lease_group' } },
);
db.wow_checkpoint.dropIndex('checkpoint_key');
db.wow_checkpoint.updateMany(
  { subscription_group: { $exists: true } },
  { $rename: { subscription_group: 'lease_group' } },
);
