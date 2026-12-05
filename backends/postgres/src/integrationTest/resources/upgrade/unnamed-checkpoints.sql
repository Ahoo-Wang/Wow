DELETE FROM wow_checkpoint
WHERE lease_group = 'shop-service/topic:wow.sales.order.state'
  AND strpos(lease_group, '/topic:') > 0 AND strpos(lease_group, '#') = 0
  AND NOT starts_with(subscription, 'wow.incarnation#');
DELETE FROM wow_checkpoint
WHERE lease_group = 'shop-service/shop' AND strpos(lease_group, '#') = 0
  AND subscription IN ('wow.commands', 'wow.ledger.commands');
