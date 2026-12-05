// The service whose nodes refuse to start on checkpoints of no incarnation, as their refusal names its groups.
const service = 'shop-service';
const prefix = service.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
// Its topic subscriptions' checkpoints under a topic's lease group, which names no incarnation; the markers stay.
db.wow_checkpoint.deleteMany({
  lease_group: { $regex: '^' + prefix + '/topic:[^#]*$' },
  subscription: { $not: /^wow\.incarnation#/ },
});
// Its command intakes' own checkpoints under a context's log group; the log subscriptions' stay.
db.wow_checkpoint.deleteMany({
  lease_group: { $regex: '^' + prefix + '/[^#]*$' },
  subscription: { $in: ['wow.commands', 'wow.ledger.commands'] },
});
