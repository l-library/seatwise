#!/bin/sh
# Sourced by the MySQL entrypoint, so shell options must not leak: use a subshell.
(
set -eu

: "${MYSQL_DATABASE:?MYSQL_DATABASE is required}"
: "${MYSQL_ROOT_PASSWORD:?MYSQL_ROOT_PASSWORD is required}"
: "${SEATWISE_MIGRATOR_PASSWORD:?SEATWISE_MIGRATOR_PASSWORD is required}"
: "${SEATWISE_WRITE_PASSWORD:?SEATWISE_WRITE_PASSWORD is required}"
: "${SEATWISE_RO_PASSWORD:?SEATWISE_RO_PASSWORD is required}"

SEATWISE_MIGRATOR_USER=seatwise_migrator
SEATWISE_WRITE_USER=seatwise_app
SEATWISE_RO_USER=seatwise_ro

validate_identifier() {
    case "$1" in
        ""|*[!A-Za-z0-9_]*)
            echo "Database and account names may contain only letters, digits, and underscores." >&2
            exit 1
            ;;
    esac
}

validate_password() {
    case "$1" in
        ""|*[!A-Za-z0-9]*)
            echo "Database passwords must be non-empty alphanumeric strings." >&2
            exit 1
            ;;
    esac
    if [ "${#1}" -lt 32 ]; then
        echo "Database passwords must contain at least 32 characters." >&2
        exit 1
    fi
}

validate_identifier "$MYSQL_DATABASE"
validate_identifier "$SEATWISE_MIGRATOR_USER"
validate_identifier "$SEATWISE_WRITE_USER"
validate_identifier "$SEATWISE_RO_USER"
validate_password "$MYSQL_ROOT_PASSWORD"
validate_password "$SEATWISE_MIGRATOR_PASSWORD"
validate_password "$SEATWISE_WRITE_PASSWORD"
validate_password "$SEATWISE_RO_PASSWORD"

if [ "$SEATWISE_MIGRATOR_USER" = "$SEATWISE_WRITE_USER" ] ||
    [ "$SEATWISE_MIGRATOR_USER" = "$SEATWISE_RO_USER" ] ||
    [ "$SEATWISE_WRITE_USER" = "$SEATWISE_RO_USER" ]; then
    echo "The migration, application, and prediction accounts must be different." >&2
    exit 1
fi

{
    printf "CREATE USER IF NOT EXISTS '%s'@'%%' IDENTIFIED BY '%s';\n" \
        "$SEATWISE_MIGRATOR_USER" "$SEATWISE_MIGRATOR_PASSWORD"
    printf "CREATE USER IF NOT EXISTS '%s'@'%%' IDENTIFIED BY '%s';\n" \
        "$SEATWISE_WRITE_USER" "$SEATWISE_WRITE_PASSWORD"
    printf "CREATE USER IF NOT EXISTS '%s'@'%%' IDENTIFIED BY '%s';\n" \
        "$SEATWISE_RO_USER" "$SEATWISE_RO_PASSWORD"
    printf "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW ON %s.* TO '%s'@'%%' WITH GRANT OPTION;\n" \
        "$MYSQL_DATABASE" "$SEATWISE_MIGRATOR_USER"
} | mysql --protocol=socket --user=root --password="$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"
)
