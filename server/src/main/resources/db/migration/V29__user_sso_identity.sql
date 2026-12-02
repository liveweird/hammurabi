ALTER TABLE users
    ADD COLUMN sso_issuer VARCHAR(512),
    ADD COLUMN sso_subject VARCHAR(255),
    ADD CONSTRAINT ck_users_sso_identity_pair
        CHECK ((sso_issuer IS NULL) = (sso_subject IS NULL));

-- Identity uniqueness follows the users table's soft-delete rule: deleting an account
-- frees the identity for an administrator to link explicitly to another active account.
CREATE UNIQUE INDEX uq_users_sso_identity
    ON users (sso_issuer, sso_subject)
    WHERE NOT marked_as_deleted AND sso_subject IS NOT NULL;
