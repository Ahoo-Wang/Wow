UPDATE wow_checkpoint SET lease_group = 'shop-service/topic:wow.sales.order.state#qHN7g6eVTvKORde9xAkaOw'
WHERE lease_group = 'shop-service/topic:wow.sales.order.state'
  AND strpos(lease_group, '/topic:') > 0 AND strpos(lease_group, '#') = 0
  AND NOT starts_with(subscription, 'wow.incarnation#');
UPDATE wow_checkpoint SET lease_group = 'shop-service/shop#Zt3k9JvXQyWmB2c8LwA1Rg'
WHERE lease_group = 'shop-service/shop' AND strpos(lease_group, '#') = 0
  AND subscription IN ('wow.commands', 'wow.ledger.commands');
