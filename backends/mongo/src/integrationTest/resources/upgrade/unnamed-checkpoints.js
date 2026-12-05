// A topic's lease group, as the node's refusal names it: its subscriptions' checkpoints of no incarnation go, and
// each then reads the topic from where it starts. The markers stay. Run once per group the refusal names.
const group = 'shop-service/topic:wow.sales.order.state';
db.wow_checkpoint.deleteMany({ lease_group: group, subscription: { $not: /^wow\.incarnation#/ } });
// A context's log group, as the refusal names it: its intake's checkpoints alone; the log subscriptions' stay.
const intake = 'shop-service/shop';
db.wow_checkpoint.deleteMany({ lease_group: intake, subscription: { $in: ['wow.commands', 'wow.ledger.commands'] } });
