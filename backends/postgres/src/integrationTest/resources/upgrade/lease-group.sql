ALTER TABLE wow_lease RENAME COLUMN subscription_group TO lease_group;
ALTER TABLE wow_checkpoint RENAME COLUMN subscription_group TO lease_group;
