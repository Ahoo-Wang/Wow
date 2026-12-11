CREATE TABLE IF NOT EXISTS wow_migrate_checkpoint (
    name text COLLATE "C" CONSTRAINT "wow_migrate_checkpoint__pkey" PRIMARY KEY,
    version bigint NOT NULL,
    checkpoints jsonb NOT NULL,
    fences jsonb NOT NULL,
    updated_at bigint NOT NULL
);

CREATE TABLE IF NOT EXISTS wow_migrate_imported_key (
    checkpoint text COLLATE "C" NOT NULL,
    sequence bigserial NOT NULL,
    prepare_key text COLLATE "C" NOT NULL,
    imported_key jsonb NOT NULL,
    CONSTRAINT "wow_migrate_imported_key__pkey" PRIMARY KEY (checkpoint, sequence)
);

CREATE INDEX IF NOT EXISTS "wow_migrate_imported_key__by_name" ON wow_migrate_imported_key (checkpoint, prepare_key, sequence);
