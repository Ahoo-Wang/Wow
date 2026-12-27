CREATE OR REPLACE VIEW `wow_datasets`.`ds_shop_orders_8a0f8068929ad405ae31aadfc06b52ab_v3` AS
SELECT
    `o`.`tenant` AS `tenant_id`,
    `o`.`owner` AS `owner_id`,
    `o`.`member_id` AS `order_id`,
    `o`.`phone` AS `phone`,
    JSONExtractString(`m`.`state`, 'customer', 'phone') AS `member_phone`,
    `r`.`name` AS `region`,
    `o`.`amount` AS `amount`,
    toStartOfMonth(`o`.`placed_at`) AS `month`,
    `m`.`access` AS `__access_m__raw`,
    `m`.`access_owner` AS `__access_m_owner`,
    `m`.`access_space` AS `__access_m_space`
FROM `analytics`.`orders` AS `o`
GLOBAL LEFT JOIN (SELECT `id`, `tenant_id`, `state`, `access`, `access_owner`, `access_space` FROM `analytics`.`shop__member__state` FINAL) AS `m` ON `o`.`tenant` = `m`.`tenant_id` AND `o`.`member_id` = `m`.`id`
GLOBAL INNER JOIN `analytics`.`regions` AS `r` ON `o`.`region` = `r`.`code`
WHERE ((`o`.`amount` > 0))
SETTINGS join_use_nulls = 1
