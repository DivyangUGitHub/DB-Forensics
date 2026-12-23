-- Same roles as database/seed/meta-init.sh: the API logs in as dbf_api; Flyway uses the container's owner account.
create role dbf_app nologin nosuperuser nocreatedb nocreaterole noreplication nobypassrls;
create role dbf_api login nosuperuser nocreatedb nocreaterole noreplication nobypassrls in role dbf_app password 'api-login-pass-1';
