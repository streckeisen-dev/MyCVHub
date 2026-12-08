--liquibase formatted sql

--changeset lstreckeisen:015-bind-email-verification
ALTER TABLE applicant_account_entity ADD COLUMN email_version bigint NOT NULL DEFAULT 0;
ALTER TABLE applicant_account_entity ADD COLUMN last_verification_issued_at timestamp;
ALTER TABLE account_verification_entity ADD COLUMN email_version bigint;
