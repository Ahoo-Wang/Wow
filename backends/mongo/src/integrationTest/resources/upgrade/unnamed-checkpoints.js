// A topic's lease group, as the node's refusal names it: its subscriptions' checkpoints of no incarnation go, and
// each then reads the topic from where it starts. The markers stay. Run once per group the refusal names.
const group = 'shop-service/topic:wow.sales.order.state';
// A topic's group alone, of no incarnation: given a log group or an incarnation's by mistake, it deletes nothing.
db.wow_checkpoint.deleteMany({
  lease_group: { $eq: group, $regex: '^[^#]*/topic:[^#]*$' },
  subscription: { $not: /^wow\.incarnation#/ },
});
// A context's log group, as the refusal names it: its intake's checkpoints alone; the log subscriptions' stay.
const intake = 'shop-service/shop';
db.wow_checkpoint.deleteMany({
  lease_group: { $eq: intake, $regex: '^[^#]*$' },
  subscription: { $in: ['wow.commands', 'wow.ledger.commands'] },
});
