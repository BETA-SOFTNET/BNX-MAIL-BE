-- Rollback for V2__account_quota_and_trial.sql
ALTER TABLE users
    DROP COLUMN IF EXISTS trial_started_at,
    DROP COLUMN IF EXISTS trial_expires_at,
    DROP COLUMN IF EXISTS digilocker_verified,
    DROP COLUMN IF EXISTS paid_sub_id_enabled;
