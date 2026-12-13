--liquibase formatted sql

--changeset lstreckeisen:16
CREATE TABLE pdf_render_account_budget
(
    account_id    bigint                   PRIMARY KEY REFERENCES applicant_account_entity (id) ON DELETE CASCADE,
    reset_at      timestamp with time zone NOT NULL,
    request_count integer                  NOT NULL CHECK (request_count > 0)
);
