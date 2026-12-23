package io.dbforensics;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Stamps every metadata-database connection with the caller's {@link DbScope} and, outside migrations, switches it to the
 * restricted {@code dbf_app} role. That role is not the table owner, cannot bypass row-level security, cannot change the
 * schema, and may only insert into the append-only tables (evidence, reports, security events, AI audit).
 */
@Configuration
class ScopedDataSource {
    static final String APP_ROLE = "dbf_app";
    private static final Logger log = LoggerFactory.getLogger(ScopedDataSource.class);

    /** Whether row-level security is enforced for application connections, decided on the first non-migration connection. */
    /**
     * appRole: connections switch to dbf_app. enforced: row-level security applies to them. loginRestricted: the login role
     * itself is not the schema owner and cannot bypass row-level security, so even a session that reset its role stays
     * restricted (the strongest setup).
     */
    record Enforcement(boolean appRole, boolean enforced, boolean loginRestricted, String detail) {}

    static final class Scoped extends DelegatingDataSource {
        private volatile Enforcement enforcement;

        Scoped(DataSource target) { super(target); }

        @Override
        public Connection getConnection() throws SQLException { return stamp(super.getConnection()); }

        @Override
        public Connection getConnection(String user, String password) throws SQLException {
            return stamp(super.getConnection(user, password));
        }

        Enforcement enforcement() throws SQLException {
            Enforcement e = enforcement;
            if (e == null) {
                try (Connection c = super.getConnection()) { e = probe(c); }
            }
            return e;
        }

        private Connection stamp(Connection c) throws SQLException {
            try {
                String scope = DbScope.current();
                boolean migrating = DbScope.MIGRATION.equals(scope);
                if (!migrating && (enforcement == null || !enforcement.appRole())) { // a negative answer is re-checked
                    reset(c);
                    enforcement = probe(c);
                }
                String role = !migrating && enforcement.appRole() ? APP_ROLE : "none";
                try (var ps = c.prepareStatement("select set_config('role', ?, false), set_config('dbf.org', ?, false)")) {
                    ps.setString(1, role);
                    ps.setString(2, migrating ? DbScope.SYSTEM : scope);
                    ps.execute();
                }
                return c;
            } catch (SQLException | RuntimeException e) {
                c.close();
                throw e;
            }
        }

        private static void reset(Connection c) throws SQLException {
            try (var st = c.createStatement()) { st.execute("reset role"); }
        }

        private static Enforcement probe(Connection c) throws SQLException {
            try (var st = c.createStatement(); var rs = st.executeQuery("""
                    select exists (select 1 from pg_roles where rolname = 'dbf_app'),
                           coalesce((select pg_has_role(current_user, 'dbf_app', 'SET')
                                     from pg_roles where rolname = 'dbf_app'), false),
                           (select rolsuper or rolbypassrls from pg_roles where rolname = current_user),
                           (select rolsuper or rolbypassrls from pg_roles where rolname = 'dbf_app'),
                           exists (select 1 from pg_tables where schemaname = 'public' and tablename = 'evidence'
                                   and tableowner = current_user)""")) {
                rs.next();
                boolean exists = rs.getBoolean(1), canSet = rs.getBoolean(2), loginBypasses = rs.getBoolean(3);
                Boolean appBypasses = (Boolean) rs.getObject(4);
                boolean loginOwns = rs.getBoolean(5);
                boolean loginRestricted = !loginBypasses && !loginOwns;
                if (exists && canSet && !Boolean.TRUE.equals(appBypasses)) {
                    return loginRestricted
                        ? new Enforcement(true, true, true, "the API logs in as a non-owner role and runs as dbf_app under "
                            + "row-level security")
                        : new Enforcement(true, true, false, "connections switch to dbf_app under row-level security, but the "
                            + "login role owns the schema, so a session that reset its role would regain owner rights; log in "
                            + "as a separate role (docs/security.md)");
                }
                if (!loginBypasses)
                    return new Enforcement(false, true, false, "dbf_app is not usable; row-level security is forced on the "
                        + "owner role, but the owner could still disable it");
                return new Enforcement(false, false, false, "the database user is a superuser or bypasses row-level security "
                    + "and cannot switch to dbf_app; tenant isolation relies on application checks only");
            }
        }
    }

    @Bean
    static BeanPostProcessor scopedDataSourceWrapper() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof DataSource ds && !(bean instanceof Scoped) && "dataSource".equals(name) ? new Scoped(ds) : bean;
            }
        };
    }

    /** Flyway runs as the schema owner; everything else runs as dbf_app once the migration has created it. */
    @Bean
    FlywayMigrationStrategy ownerMigrations() {
        return flyway -> DbScope.run(DbScope.MIGRATION, flyway::migrate);
    }

    private final DataSource dataSource;
    private final Props props;

    ScopedDataSource(DataSource dataSource, Props props) { this.dataSource = dataSource; this.props = props; }

    Enforcement enforcement() {
        try {
            return dataSource instanceof Scoped s ? s.enforcement() : new Enforcement(false, false, false, "connection wrapper not installed");
        } catch (SQLException e) {
            return new Enforcement(false, false, false, "could not check: " + e.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void report() {
        Enforcement e = enforcement();
        boolean require = props.security() == null || !Boolean.FALSE.equals(props.security().requireRls());
        if (e.enforced() && e.appRole()) log.info("tenant isolation: {}", e.detail());
        else if (require) throw new IllegalStateException("DBF_REQUIRE_RLS is on but " + e.detail()
            + ". Let the database user create the dbf_app role (CREATEROLE), or create it and grant it to that user.");
        else log.warn("tenant isolation weakened: {}", e.detail());
    }
}
