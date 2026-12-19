--liquibase formatted sql

--changeset lstreckeisen:017-add-pending-github-link
CREATE TABLE pending_github_link
(
    account_id      bigint       PRIMARY KEY REFERENCES applicant_account_entity (id) ON DELETE CASCADE,
    confirmation_id uuid         NOT NULL,
    github_id       varchar(255) NOT NULL,
    github_login    varchar(255) NOT NULL,
    email_version   bigint       NOT NULL,
    expires_at      timestamp with time zone NOT NULL
);
