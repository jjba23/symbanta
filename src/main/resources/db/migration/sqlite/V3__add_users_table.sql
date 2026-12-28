-- symbanta
--
-- SPDX-License-Identifier: MIT
-- Copyright © Josep Bigorra <jjbigorra@gmail.com>

CREATE TABLE IF NOT EXISTS app_users
(
    id       INTEGER      PRIMARY KEY AUTOINCREMENT,
    username VARCHAR(255) NOT NULL UNIQUE,
    password VARCHAR(255) NOT NULL,
    role     VARCHAR(50) DEFAULT 'ROLE_USER'
);

CREATE INDEX IF NOT EXISTS idx_app_users_username ON app_users (username);
