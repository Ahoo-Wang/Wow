// A topic's lease group and the topic id it has now, as the node's refusal names them: its subscriptions'
// checkpoints of no incarnation become those of that id. The markers stay.
const group = 'shop-service/topic:wow.sales.order.state';
const incarnation = 'qHN7g6eVTvKORde9xAkaOw';
db.wow_checkpoint.updateMany(
  // A topic's group alone, of no incarnation: given a log group or an incarnation's by mistake, it moves nothing.
  { lease_group: { $eq: group, $regex: '^[^#]*/topic:[^#]*$' }, subscription: { $not: /^wow\.incarnation#/ } },
  { $set: { lease_group: group + '#' + incarnation } },
);
// A context's log group and its command topic's id: its intake's checkpoints alone; the log subscriptions' stay.
const intake = 'shop-service/shop';
const commands = 'Zt3k9JvXQyWmB2c8LwA1Rg';
db.wow_checkpoint.updateMany(
  { lease_group: { $eq: intake, $regex: '^[^#]*$' }, subscription: { $in: ['wow.commands', 'wow.ledger.commands'] } },
  { $set: { lease_group: intake + '#' + commands } },
);
