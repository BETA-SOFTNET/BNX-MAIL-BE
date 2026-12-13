-- Reversible migration: Account Types, Quota & Trial fields (additive only)
-- Safe to run on production without locking or deleting existing rows.

ALTER TABLE users
    ADD COLUMN IF NOT EXISTS trial_started_at TIMESTAMP NULL,
    ADD COLUMN IF NOT EXISTS trial_expires_at TIMESTAMP NULL,
    ADD COLUMN IF NOT EXISTS digilocker_verified BOOLEAN DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS paid_sub_id_enabled BOOLEAN DEFAULT FALSE;

-- NOTE: Unique/partial indexes for quota enforcement should be applied ONLY AFTER
-- running the data-audit report and resolving any legacy duplicate rows:
-- CREATE UNIQUE INDEX IF NOT EXISTS uq_users_public_primary_mobile ON users (phone_number) WHERE account_type = 'PUBLIC' AND is_primary = TRUE AND is_sub_id = FALSE;
-- CREATE UNIQUE INDEX IF NOT EXISTS uq_users_public_secondary_mobile ON users (phone_number) WHERE account_type = 'PUBLIC' AND is_primary = FALSE AND is_sub_id = FALSE;
-- CREATE UNIQUE INDEX IF NOT EXISTS uq_users_business_secondary_mobile ON users (phone_number) WHERE account_type = 'BUSINESS' AND is_primary = FALSE AND is_sub_id = FALSE;
