ALTER TABLE spread_template ADD COLUMN is_default INTEGER NOT NULL DEFAULT 0 CHECK (is_default IN (0, 1));

CREATE UNIQUE INDEX one_default_template_per_kind ON spread_template (kind) WHERE is_default = 1;

UPDATE spread_template SET is_default = 1
WHERE id IN (
    '00000000-0000-0000-0000-000000000001',
    '00000000-0000-0000-0000-000000000005',
    '00000000-0000-0000-0000-000000000113'
);
