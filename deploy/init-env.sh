#!/bin/sh
# Run from the project directory. Retain all existing settings without sourcing .env.
set -eu
umask 077
test -f .env || cp .env.example .env
chmod 600 .env
for key in FOYA_POSTGRES_PASSWORD FOYA_DB_PASSWORD FOYA_ADMIN_PASSWORD; do
    if grep -Eq "^${key}=.+" .env; then continue; fi
    value=$(openssl rand -hex 32)
    if grep -q "^${key}=$" .env; then
        sed "s/^${key}=$/${key}=${value}/" .env > .env.new
        mv .env.new .env
    else
        printf '\n%s=%s\n' "$key" "$value" >> .env
    fi
done
