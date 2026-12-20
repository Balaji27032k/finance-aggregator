import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import org.flywaydb.core.Flyway;

/**
 * One-off migration from the old MySQL database to PostgreSQL, done through JDBC like the application does.
 * Run it through scripts/migrate-mysql-to-postgres.ps1, which sets the classpath and environment.
 *
 * Modes:
 *   check    connect to both databases and print what is there (changes nothing)
 *   migrate  create the PostgreSQL tables with the app's Flyway migrations, copy every row, then verify
 *   verify   compare every row of both databases
 *
 * Environment: MYSQL_HOST, MYSQL_PORT, MYSQL_DB, MYSQL_USER, MYSQL_PASSWORD,
 *              PG_HOST, PG_PORT, PG_DB, PG_USER, PG_PASSWORD, CA_PEM (Aiven CA certificate),
 *              MIGRATIONS_DIR (default backend/src/main/resources/db/migration).
 * Optional test overrides: SRC_JDBC_URL/SRC_USER/SRC_PASSWORD and DST_JDBC_URL/DST_USER/DST_PASSWORD.
 */
public class MigrateMysqlToPostgres {

    // Parents before children so foreign keys hold while copying.
    private static final List<String> TABLES = List.of(
            "sync_devices", "raw_financial_events", "outbox_events", "financial_transactions",
            "message_staging", "money_profile", "market_rates");
    private static final int BATCH = 500;

    public static void main(String[] args) throws Exception {
        // Timestamps in both databases are UTC wall-clock values; a UTC JVM keeps them unshifted.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        String mode = args.length > 0 ? args[0] : "check";
        switch (mode) {
            case "check" -> {
                try (Connection my = source(); Connection pg = target()) {
                    check(my, pg);
                }
            }
            case "migrate" -> migrate();
            case "verify" -> {
                try (Connection my = source(); Connection pg = target()) {
                    System.exit(verify(my, pg) ? 0 : 1);
                }
            }
            default -> throw new IllegalArgumentException("Use check, migrate or verify");
        }
    }

    // ---------------------------------------------------------------- connections

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing environment variable " + name);
        }
        return value;
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Connection source() throws Exception {
        String override = System.getenv("SRC_JDBC_URL");
        if (override != null && !override.isBlank()) {
            return DriverManager.getConnection(override, envOr("SRC_USER", "sa"), envOr("SRC_PASSWORD", ""));
        }
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate ca;
        try (var in = Files.newInputStream(Path.of(env("CA_PEM")))) {
            ca = (X509Certificate) cf.generateCertificate(in);
        }
        char[] pass = "changeit".toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, pass);
        ks.setCertificateEntry("aiven-ca", ca);
        Path store = Files.createTempFile("aiven-ca", ".p12");
        store.toFile().deleteOnExit();
        try (OutputStream out = Files.newOutputStream(store)) {
            ks.store(out, pass);
        }
        Properties p = new Properties();
        p.setProperty("user", env("MYSQL_USER"));
        p.setProperty("password", env("MYSQL_PASSWORD"));
        p.setProperty("sslMode", "VERIFY_CA");
        p.setProperty("trustCertificateKeyStoreUrl", store.toUri().toString());
        p.setProperty("trustCertificateKeyStoreType", "PKCS12");
        p.setProperty("trustCertificateKeyStorePassword", "changeit");
        p.setProperty("connectionTimeZone", "UTC");
        p.setProperty("connectTimeout", "20000");
        p.setProperty("socketTimeout", "120000");
        System.out.println("Connecting to MySQL " + env("MYSQL_HOST") + " ...");
        Connection c = DriverManager.getConnection(
                "jdbc:mysql://" + env("MYSQL_HOST") + ":" + env("MYSQL_PORT") + "/" + env("MYSQL_DB"), p);
        System.out.println("  MySQL connected.");
        return c;
    }

    private static String targetUrl() {
        String override = System.getenv("DST_JDBC_URL");
        if (override != null && !override.isBlank()) {
            return override;
        }
        return "jdbc:postgresql://" + env("PG_HOST") + ":" + env("PG_PORT") + "/" + env("PG_DB")
                + "?sslmode=verify-ca&sslrootcert=" + env("CA_PEM").replace('\\', '/') + "&connectTimeout=20";
    }

    private static String targetUser() {
        return envOr("DST_USER", System.getenv("DST_JDBC_URL") == null ? env("PG_USER") : "sa");
    }

    private static String targetPassword() {
        return envOr("DST_PASSWORD", System.getenv("DST_JDBC_URL") == null ? env("PG_PASSWORD") : "");
    }

    private static Connection target() throws Exception {
        System.out.println("Connecting to PostgreSQL ...");
        Connection c = DriverManager.getConnection(targetUrl(), targetUser(), targetPassword());
        if (System.getenv("DST_JDBC_URL") == null) {
            try (Statement st = c.createStatement()) {
                st.execute("SET TIME ZONE 'UTC'");
            }
        }
        System.out.println("  PostgreSQL connected.");
        return c;
    }

    // ---------------------------------------------------------------- metadata

    private static long count(Connection c, String table) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // MySQL: SCHEMA() is the current database. PostgreSQL (and H2): current_schema().
    private static String schemaFn(boolean mysql) {
        return mysql ? "SCHEMA()" : "current_schema()";
    }

    private static boolean exists(Connection c, String table, boolean mysql) throws Exception {
        String sql = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = " + schemaFn(mysql)
                + " AND LOWER(table_name) = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1) > 0;
            }
        }
    }

    private static List<String> columns(Connection c, String table, boolean mysql) throws Exception {
        String sql = "SELECT column_name FROM information_schema.columns WHERE table_schema = " + schemaFn(mysql)
                + " AND LOWER(table_name) = ? ORDER BY ordinal_position";
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1).toLowerCase());
                }
            }
        }
        return out;
    }

    private static List<String> common(Connection my, Connection pg, String table) throws Exception {
        List<String> src = columns(my, table, true);
        List<String> dst = columns(pg, table, false);
        List<String> shared = new ArrayList<>();
        for (String col : src) {
            if (dst.contains(col)) {
                shared.add(col);
            }
        }
        List<String> skipped = new ArrayList<>(src);
        skipped.removeAll(shared);
        if (!skipped.isEmpty()) {
            System.out.println("  note: " + table + " columns only in MySQL (not copied): " + skipped);
        }
        List<String> missing = new ArrayList<>(dst);
        missing.removeAll(src);
        if (!missing.isEmpty()) {
            System.out.println("  note: " + table + " columns only in PostgreSQL (left to defaults): " + missing);
        }
        return shared;
    }

    // ---------------------------------------------------------------- modes

    private static void check(Connection my, Connection pg) throws Exception {
        System.out.printf("%n%-24s %10s %10s%n", "table", "mysql", "postgres");
        for (String t : TABLES) {
            String m = exists(my, t, true) ? String.valueOf(count(my, t)) : "(missing)";
            String p = exists(pg, t, false) ? String.valueOf(count(pg, t)) : "(missing)";
            System.out.printf("%-24s %10s %10s%n", t, m, p);
        }
        List<String> others = new ArrayList<>();
        try (Statement st = my.createStatement();
                ResultSet rs = st.executeQuery("SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = SCHEMA() ORDER BY 1")) {
            while (rs.next()) {
                others.add(rs.getString(1));
            }
        }
        others.removeIf(n -> TABLES.contains(n.toLowerCase()));
        System.out.println("Other MySQL tables (not copied): " + others);
    }

    private static void migrate() throws Exception {
        try (Connection my = source()) {
            createSchema();
            try (Connection pg = target()) {
                copy(my, pg);
                System.out.println();
                if (!verify(my, pg)) {
                    throw new IllegalStateException("Verification failed");
                }
            }
        }
        System.out.println("\nMIGRATION COMPLETE.");
    }

    private static void createSchema() {
        String dir = Path.of(envOr("MIGRATIONS_DIR", "backend/src/main/resources/db/migration"))
                .toAbsolutePath().toString();
        System.out.println("Creating PostgreSQL tables with Flyway migrations from " + dir);
        var result = Flyway.configure()
                .dataSource(targetUrl(), targetUser(), targetPassword())
                .locations("filesystem:" + dir)
                .load()
                .migrate();
        System.out.println("  Flyway applied " + result.migrationsExecuted + " migration(s); schema version "
                + result.targetSchemaVersion);
    }

    private static Object convert(Object v) {
        if (v instanceof Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        return v;
    }

    private static void copy(Connection my, Connection pg) throws Exception {
        for (String t : TABLES) {
            if (!exists(pg, t, false)) {
                throw new IllegalStateException("PostgreSQL table " + t + " does not exist");
            }
            if (count(pg, t) > 0) {
                throw new IllegalStateException("PostgreSQL table " + t + " already has rows; refusing to copy again. "
                        + "Run the verify mode to compare, or empty the tables first.");
            }
        }
        pg.setAutoCommit(false);
        try {
            for (String t : TABLES) {
                if (!exists(my, t, true)) {
                    System.out.println(t + ": not in MySQL, skipped");
                    continue;
                }
                List<String> cols = common(my, pg, t);
                String select = "SELECT " + String.join(", ", cols) + " FROM " + t;
                String insert = "INSERT INTO " + t + " (" + String.join(", ", cols) + ") VALUES ("
                        + "?, ".repeat(cols.size() - 1) + "?)";
                long rows = 0;
                try (Statement st = my.createStatement(); ResultSet rs = st.executeQuery(select);
                        PreparedStatement ps = pg.prepareStatement(insert)) {
                    int pending = 0;
                    while (rs.next()) {
                        for (int i = 1; i <= cols.size(); i++) {
                            ps.setObject(i, convert(rs.getObject(i)));
                        }
                        ps.addBatch();
                        rows++;
                        if (++pending == BATCH) {
                            ps.executeBatch();
                            pending = 0;
                        }
                    }
                    if (pending > 0) {
                        ps.executeBatch();
                    }
                }
                System.out.println(t + ": copied " + rows + " rows");
                if (rows > 0 && cols.contains("id") && !t.equals("money_profile") && !t.equals("market_rates")) {
                    long max;
                    try (Statement st = pg.createStatement();
                            ResultSet rs = st.executeQuery("SELECT MAX(id) FROM " + t)) {
                        rs.next();
                        max = rs.getLong(1);
                    }
                    // New rows must continue after the copied ids.
                    try (Statement st = pg.createStatement()) {
                        st.execute("ALTER TABLE " + t + " ALTER COLUMN id RESTART WITH " + (max + 1));
                    }
                }
            }
            pg.commit();
            System.out.println("Copy committed.");
        } catch (Exception e) {
            pg.rollback();
            System.out.println("Copy failed; rolled back, PostgreSQL tables are still empty.");
            throw e;
        } finally {
            pg.setAutoCommit(true);
        }
    }

    // ---------------------------------------------------------------- verification

    private static Object normalise(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp ts) {
            return ts.toLocalDateTime().toString();
        }
        if (v instanceof BigDecimal bd) {
            return bd.stripTrailingZeros().toPlainString();
        }
        if (v instanceof Boolean b) {
            return b ? "1" : "0";
        }
        if (v instanceof Number n) {
            return String.valueOf(n.longValue());
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (v instanceof java.time.temporal.TemporalAccessor) {
            return v.toString();
        }
        return v.toString().stripTrailing();
    }

    private static Map<Object, List<Object>> load(Connection c, String table, List<String> cols) throws Exception {
        Map<Object, List<Object>> out = new LinkedHashMap<>();
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT " + String.join(", ", cols) + " FROM " + table
                        + " ORDER BY " + cols.get(0))) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    row.add(normalise(rs.getObject(i)));
                }
                out.put(row.get(0), row);
            }
        }
        return out;
    }

    private static boolean verify(Connection my, Connection pg) throws Exception {
        System.out.println("Verifying every row ...");
        boolean ok = true;
        for (String t : TABLES) {
            if (!exists(my, t, true)) {
                continue;
            }
            List<String> cols = common(my, pg, t);
            Map<Object, List<Object>> a = load(my, t, cols);
            Map<Object, List<Object>> b = load(pg, t, cols);
            int diffs = 0;
            for (var e : a.entrySet()) {
                if (!e.getValue().equals(b.get(e.getKey()))) {
                    if (diffs++ < 3) {
                        System.out.println("  DIFF in " + t + ", key " + e.getKey());
                    }
                }
            }
            boolean same = a.size() == b.size() && diffs == 0;
            ok &= same;
            System.out.printf("  %-24s mysql=%d postgres=%d differing=%d  %s%n", t, a.size(), b.size(), diffs,
                    same ? "OK" : "MISMATCH");
        }
        System.out.println(ok ? "VERIFIED: every row matches." : "VERIFICATION FAILED.");
        return ok;
    }
}
