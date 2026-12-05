DELETE FROM wow_checkpoint
WHERE starts_with(lease_group, 'shop-service/topic:') AND strpos(lease_group, '#') = 0
  AND NOT starts_with(subscription, 'wow.incarnation#');
DELETE FROM wow_checkpoint
WHERE starts_with(lease_group, 'shop-service/') AND strpos(lease_group, '#') = 0
  AND subscription IN ('wow.commands', 'wow.ledger.commands');
