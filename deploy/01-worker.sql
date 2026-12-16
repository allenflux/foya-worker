-- Executed once by the official Postgres image on an empty volume.
-- The application owns its schema objects but has no cluster administration rights.
\getenv worker_password FOYA_DB_PASSWORD
CREATE ROLE foya LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD :'worker_password';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO foya;
