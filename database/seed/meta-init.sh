#!/bin/sh
# Metadata database: the API logs in as dbf_api, a member of dbf_app, and never as the schema owner. Flyway alone uses the
# owner account (SPRING_FLYWAY_USER). The V8 migration grants dbf_app exactly the table privileges it needs.
psql -v ON_ERROR_STOP=1 -v pw="$APP_DB_PASSWORD" -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
create role dbf_app nologin nosuperuser nocreatedb nocreaterole noreplication nobypassrls;
create role dbf_api login nosuperuser nocreatedb nocreaterole noreplication nobypassrls in role dbf_app password :'pw';
SQL
