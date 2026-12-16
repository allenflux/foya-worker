#!/bin/bash
# Run on the Linux Compose host. This archive includes credentials and delivery state.
set +x
set -euo pipefail
umask 077
ulimit -c 0

fail() {
    printf 'foya-backup: %s\n' "$1" >&2
    exit 1
}

cd -- "$(dirname -- "$0")/.."
backup_dir=${FOYA_BACKUP_DIR:-/root/foya-worker-backups/postgres}
reserve_kib=$((1024 * 1024))

# Require a canonical absolute path, with no symlinks even in the parent directories.
[[ "$backup_dir" == /* && "$backup_dir" != / && "$backup_dir" == "$(realpath -m -- "$backup_dir")" ]] ||
    fail 'Use an absolute backup directory without symlinks or path aliases.'
mkdir -p -- "$backup_dir"
[[ -O "$backup_dir" && "$(stat -c %a -- "$backup_dir")" == 700 && "$(realpath -- "$backup_dir")" == "$backup_dir" ]] ||
    fail 'The backup directory must belong to the current user and have mode 0700.'
exec 9<"$backup_dir"
flock -n 9 || fail 'Another backup owns the directory lock.'

# Account for the live DB and retain 1 GiB of free space. Also cap the actual dump
# in case compressed on-disk data expands substantially during export.
available=$(df -Pk -- "$backup_dir" | awk 'NR == 2 {print $4}')
db_kib=$(docker compose exec -T postgres psql -X -U postgres -d foya_worker -Atc \
    'SELECT pg_database_size(current_database()) / 1024 + 1' 2>/dev/null) ||
    fail 'Cannot determine database size. Check the Compose PostgreSQL service.'
[[ "$available" =~ ^[1-9][0-9]{0,17}$ && "$db_kib" =~ ^[1-9][0-9]{0,17}$ ]] ||
    fail 'Invalid filesystem or database size.'
(( available >= reserve_kib + db_kib )) || fail 'Insufficient disk space for the database and 1 GiB reserve.'

stamp=$(date -u +%Y%m%dT%H%M%SZ)
staging=$(mktemp -d -- "$backup_dir/.foya_worker-$stamp-XXXXXXXX")
published="$backup_dir/${staging##*/.}"
cleanup() {
    if [[ -n "$staging" && -d "$staging" && ! -L "$staging" ]]; then
        rm -f -- "$staging/foya_worker.dump" "$staging/SHA256SUMS"
        rmdir -- "$staging"
    fi
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

archive="$staging/foya_worker.dump"
(
    ulimit -f "$((available - reserve_kib))" || exit 1
    docker compose exec -T postgres pg_dump -U postgres -d foya_worker -Fc
) > "$archive" 2>/dev/null || fail 'pg_dump failed. No archive published.'
[[ -s "$archive" ]] || fail 'Empty database archive.'
docker compose exec -T postgres pg_restore -l < "$archive" >/dev/null 2>&1 ||
    fail 'Archive contents list is unreadable.'
# Listing only verifies the table of contents. Read every data block without
# connecting to a database or executing the generated SQL.
docker compose exec -T postgres pg_restore --file=/dev/null < "$archive" >/dev/null 2>&1 ||
    fail 'Archive data is unreadable.'
(
    cd -- "$staging"
    sha256sum foya_worker.dump > SHA256SUMS
    chmod 600 foya_worker.dump SHA256SUMS
    sha256sum -c SHA256SUMS >/dev/null
)

# Publish dump and checksum together on the same filesystem. Never replace a
# previous backup, even if two runs share a timestamp or a target already exists.
mv -Tn -- "$staging" "$published"
[[ ! -e "$staging" ]] || fail 'Backup destination already exists.'
staging=''
printf 'foya-backup: verified %s/foya_worker.dump\n' "$published"
