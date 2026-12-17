package com.pinsure.server.tools;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.pinsure.common.Dates;
import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Passwords;
import com.pinsure.server.Sql;
import com.pinsure.server.Users;

/** Creates repeatable synthetic demo data into an initialized, empty demo database. */
public final class DemoSeeder {
    public static final String DEFAULT_CONFIG = "config/pinsure.properties";
    private static String currentPhase = "start";

    private DemoSeeder() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || !"seed".equals(args[0])) {
            System.err.println("Usage: DemoSeeder seed [config-file]");
            System.exit(2);
        }
        String path = args.length > 1 ? args[1] : DEFAULT_CONFIG;
        if (!new File(path).isFile()) {
            System.err.println("Config file not found, using built-in defaults: " + path);
        }
        Config config = Config.load(new File(path));
        System.exit(seed(config, System.out));
    }

    public static int seed(Config config, PrintStream out) {
        try {
            String local = DatabaseTool.localProblem(config.get("db.url"));
            if (local != null) {
                out.println("REFUSED: " + local);
                return 1;
            }
            Db db = new Db(config);
            Connection c = db.open();
            try {
                String demo = DatabaseTool.demoProblem(c);
                if (demo != null) {
                    out.println("REFUSED: " + demo);
                    return 1;
                }
                if (hasRows(c, "CUSTOMER") || hasRows(c, "POLICY") || hasRows(c, "APP_USER")
                        || hasRows(c, "AGENT")) {
                    out.println("REFUSED: the seed target already holds users or business data");
                    return 1;
                }
                seedData(config, db, c, out);
                c.commit();
            } finally {
                Db.closeQuietly(c);
            }
            return 0;
        } catch (Exception ex) {
            String detail = ex.getMessage();
            if (detail == null || detail.length() == 0) {
                detail = ex.getClass().getSimpleName();
            }
            out.println("REFUSED: seeding failed during " + currentPhase + ": " + detail);
            return 1;
        }
    }

    private static boolean hasRows(Connection c, String table) throws Exception {
        return Sql.count(c, "SELECT COUNT(*) FROM " + table) > 0;
    }

    private static void seedData(Config config, Db db, Connection c, PrintStream out) throws Exception {
        currentPhase = "users";
        Timestamp now = new Timestamp(Dates.parse("2026-06-01").getTime());
        int iterations = config.getInt("security.pbkdf2.iterations", 20000);
        List<String[]> credentials = new ArrayList<String[]>();

        createUser(c, now, "admin", "Demo Administrator", "admin@example.test", "ADMIN", iterations, credentials);
        createUser(c, now, "agent1", "Alex Agent", "agent1@example.test", "AGENT", iterations, credentials);
        createUser(c, now, "agent2", "Morgan Agent", "agent2@example.test", "AGENT", iterations, credentials);
        createUser(c, now, "uw1", "Underwriter One", "uw1@example.test", "UNDERWRITER", iterations, credentials);
        createUser(c, now, "adj1", "Adjuster One", "adj1@example.test", "ADJUSTER", iterations, credentials);
        createUser(c, now, "adj2", "Adjuster Two", "adj2@example.test", "ADJUSTER", iterations, credentials);
        createUser(c, now, "cmgr1", "Claims Manager", "cmgr1@example.test", "CLAIMS_MGR", iterations, credentials);
        createUser(c, now, "bill1", "Billing Clerk", "bill1@example.test", "BILLING", iterations, credentials);
        createUser(c, now, "bill2", "Billing Manager", "bill2@example.test", "BILLING", iterations, credentials);
        createUser(c, now, "audit1", "Synthetic Auditor", "audit1@example.test", "AUDITOR", iterations, credentials);

        currentPhase = "agents";
        Sql.insert(c, "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, EMAIL, PHONE, STATE_CODE, COMMISSION_RATE, "
                + "STATUS_CODE) VALUES (?,?,?,?,?,?,?)", "agent1", "Alex Agent", "agent1@example.test", "555-0101",
                "CO", new BigDecimal("0.1000"), "ACTIVE");
        int agent2Id = Sql.insert(c, "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, EMAIL, PHONE, STATE_CODE, "
                + "COMMISSION_RATE, STATUS_CODE) VALUES (?,?,?,?,?,?,?)", "agent2", "Morgan Agent",
                "agent2@example.test", "555-0102", "FL", new BigDecimal("0.1000"), "ACTIVE");

        Random random = new Random(20260601L);
        String[] states = {"CO", "FL", "GA", "OH", "TX", "WA"};
        String[] cities = {"Denver", "Miami", "Atlanta", "Columbus", "Austin", "Seattle"};
        String[] firstNames = {"Avery", "Blake", "Casey", "Dakota", "Emery", "Finley", "Hayden", "Jordan", "Kelly", "Logan"};
        String[] lastNames = {"Sample", "Example", "Testperson", "Demonstration", "Synthetic"};
        String[] plans = {"ANNUAL", "SEMI", "QUARTER", "MONTH10"};
        String[] types = {"HO3", "HO5", "HO6", "DP3"};
        int policySerial = 0;

        currentPhase = "customers and policies";
        for (int i = 1; i <= 100; i++) {
            int si = i % states.length;
            int credit = 500 + random.nextInt(351);
            String tier = credit >= 750 ? "PREFERRED" : (credit >= 650 ? "STANDARD" : "SUBSTANDARD");
            int customerId = Sql.insert(c, "INSERT INTO CUSTOMER (CUSTOMER_NO, FIRST_NAME, LAST_NAME, DATE_OF_BIRTH, "
                    + "EMAIL, PHONE, ADDRESS_LINE1, CITY, STATE_CODE, POSTAL_CODE, CREDIT_SCORE, RISK_TIER, "
                    + "STATUS_CODE, ROW_VERSION, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    "CUS-" + pad(i, 6), firstNames[i % firstNames.length], lastNames[(i / 2) % lastNames.length],
                    Dates.parse("1970-01-" + pad((i % 28) + 1, 2)), "customer" + i + "@example.test",
                    "555-" + pad(1000 + i, 4), i + " Sample Street", cities[si], states[si],
                    String.format("%05d", 10000 + i), Integer.valueOf(credit), tier, "ACTIVE",
                    Integer.valueOf(1), now, "seed", now, "seed");

            int propertyCount = i <= 50 ? 2 : 1;
            for (int p = 0; p < propertyCount && policySerial < 150; p++) {
                policySerial++;
                int yearBuilt = 1950 + random.nextInt(70);
                int roofYear = Math.max(yearBuilt, 2000 + random.nextInt(24));
                String territory = states[si] + (p + 1);
                int propertyId = Sql.insert(c, "INSERT INTO PROPERTY (CUSTOMER_ID, ADDRESS_LINE1, CITY, STATE_CODE, "
                        + "POSTAL_CODE, PROPERTY_TYPE, YEAR_BUILT, SQUARE_FEET, STORIES, CONSTRUCTION_TYPE, ROOF_TYPE, "
                        + "ROOF_YEAR, PROTECTION_CLASS, PROTECTIVE_DEVICES, TERRITORY_CODE, REPLACEMENT_VALUE, "
                        + "PRIOR_CLAIMS_5YR, CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        Integer.valueOf(customerId), i + "-" + (p + 1) + " Demo Avenue", cities[si], states[si],
                        String.format("%05d", 10000 + i), "SINGLE_FAMILY", Integer.valueOf(yearBuilt),
                        Integer.valueOf(1200 + random.nextInt(2800)), Integer.valueOf(1 + random.nextInt(2)),
                        p == 0 ? "FRAME" : "MASONRY", "ASPHALT", Integer.valueOf(roofYear),
                        Integer.valueOf(1 + random.nextInt(9)), p % 2 == 0 ? "SMOKE" : "ALARM", territory,
                        new BigDecimal("250000.00"), Integer.valueOf(random.nextInt(3)), now, "seed");

                seedPolicy(c, now, policySerial, customerId, propertyId, agent2Id, states[si],
                        plans[(i + p) % plans.length], types[(i + p) % types.length], random);
            }
        }

        // Directly add enough operational records to make the completed demo useful and coherent.
        currentPhase = "invoices claims";
        List<Map<String, Object>> policies = Sql.list(c, "SELECT POLICY_ID, POLICY_NO, CUSTOMER_ID, TOTAL_PREMIUM "
                + "FROM POLICY");
        int claimSerial = 0;
        for (int i = 0; i < policies.size() && i < 150; i++) {
            Map<String, Object> pol = policies.get(i);
            int policyId = ((Number) pol.get("policyId")).intValue();
            Date effective = (Date) Sql.scalar(c, "SELECT EFFECTIVE_DATE FROM POLICY WHERE POLICY_ID = ?",
                    Integer.valueOf(policyId));
            int invoiceNo = i + 1;
            BigDecimal amount = (BigDecimal) pol.get("totalPremium");
            if (amount == null) amount = new BigDecimal("1000.00");
            Sql.insert(c, "INSERT INTO INVOICE (INVOICE_NO,POLICY_ID,INSTALLMENT_NO,DUE_DATE,AMOUNT_DUE,"
                    + "AMOUNT_PAID,LATE_FEE_AMT,STATUS_CODE,ISSUED_AT) VALUES (?,?,?,?,?,?,?,?,?)",
                    "INV-" + pad(invoiceNo, 6), Integer.valueOf(policyId), Integer.valueOf(1), effective,
                    amount, i % 4 == 0 ? new BigDecimal("0.00") : amount, new BigDecimal("0.00"),
                    i % 4 == 0 ? "OPEN" : "PAID", now);
            if (i % 4 != 0) {
                Sql.insert(c, "INSERT INTO PREMIUM_PAYMENT (PAYMENT_REF,POLICY_ID,PAYMENT_DATE,AMOUNT,METHOD_CODE,"
                        + "STATUS_CODE,RECORDED_BY,RECORDED_AT) VALUES (?,?,?,?,?,?,?,?)",
                        "RCT-" + pad(i + 1, 6), Integer.valueOf(policyId), effective, amount,
                        i % 2 == 0 ? "ACH" : "CHECK", "POSTED", "bill1", now);
            }
            if (i % 13 == 0) {
                claimSerial++;
                int claimId = Sql.insert(c, "INSERT INTO CLAIM (CLAIM_NO,POLICY_ID,LOSS_DATE,REPORTED_DATE,LOSS_TYPE,"
                        + "LOSS_DESCRIPTION,LOSS_ESTIMATE,STATUS_CODE,COMPLEXITY,ASSIGNED_TO,POLICE_REPORT_FLAG,"
                        + "DEDUCTIBLE_AMT,TOTAL_RESERVE,TOTAL_PAID,TOTAL_RECOVERED,FRAUD_SCORE,SIU_FLAG,"
                        + "ROW_VERSION,CREATED_AT,CREATED_BY,UPDATED_AT,UPDATED_BY) VALUES "
                        + "(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        "CLM-" + pad(claimSerial, 6), Integer.valueOf(policyId),
                        Dates.parse("2026-05-10"), Dates.parse("2026-05-11"), "WATER",
                        "Synthetic water loss for training", new BigDecimal("5000.00"), "INVESTIGATING",
                        "MODERATE", "adj1", Integer.valueOf(0), new BigDecimal("1000.00"),
                        new BigDecimal("3000.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                        Integer.valueOf(i % 39 == 0 ? 65 : 10), Integer.valueOf(i % 39 == 0 ? 1 : 0),
                        Integer.valueOf(1), now, "seed", now, "seed");
                Sql.insert(c, "INSERT INTO CLAIM_RESERVE (CLAIM_ID,RESERVE_AMT,REASON_TEXT,STATUS_CODE,REQUESTED_BY,"
                        + "REQUESTED_AT) VALUES (?,?,?,?,?,?)", Integer.valueOf(claimId),
                        new BigDecimal("3000.00"), "Initial synthetic reserve", "APPROVED", "adj1", now);
                Sql.insert(c, "INSERT INTO CLAIM_ACTIVITY (CLAIM_ID,ACTIVITY_TYPE,DESCRIPTION,DUE_DATE,STATUS_CODE,"
                        + "CREATED_AT,CREATED_BY) VALUES (?,?,?,?,?,?,?)", Integer.valueOf(claimId), "NOTE",
                        "Synthetic claim activity", Dates.parse("2026-06-10"), "OPEN", now, "adj1");
            }
        }

        currentPhase = "tasks";
        for (int i = 0; i < 100; i++) {
            Map<String, Object> pol = i < policies.size() ? policies.get(i) : policies.get(policies.size() - 1);
            int policyId = ((Number) pol.get("policyId")).intValue();
            Sql.insert(c, "INSERT INTO TASK (TASK_KIND,TITLE,DESCRIPTION,ENTITY_TYPE,ENTITY_ID,ASSIGNED_TO,DUE_DATE,"
                    + "PRIORITY,STATUS_CODE,CREATED_BY,CREATED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    i % 5 == 0 ? "DIARY" : "TASK", "Synthetic follow-up " + i,
                    "Demo workflow item", "POLICY", Integer.valueOf(policyId),
                    i % 2 == 0 ? "adj1" : "agent1", Dates.parse("2026-07-" + pad((i % 28) + 1, 2)),
                    i % 7 == 0 ? "HIGH" : "NORMAL", i % 3 == 0 ? "DONE" : "OPEN",
                    "seed", now);
        }
        for (int i = 0; i < 10; i++) {
            Sql.insert(c, "INSERT INTO NOTIFICATION (USERNAME,SUBJECT_TEXT,BODY_TEXT,SOURCE_REF,READ_FLAG,CREATED_AT)"
                    + " VALUES (?,?,?,?,?,?)", i % 2 == 0 ? "adj1" : "agent1",
                    "Synthetic notification " + i, "This is demo workflow data.", "SEED",
                    Integer.valueOf(i % 4 == 0 ? 1 : 0), now);
        }

        writeCredentials(config, credentials, out);
        printCounts(c, out);
    }

    private static void createUser(Connection c, Timestamp now, String username, String displayName, String email,
            String role, int iterations, List<String[]> credentials) throws Exception {
        String password = Passwords.generate();
        int id = Users.create(c, now, username, displayName, email,
                java.util.Arrays.asList(new String[] {role}), password, iterations, false);
        Users.setPassword(c, now, id, password, iterations, true);
        credentials.add(new String[] {username, role, password});
    }

    private static int seedPolicy(Connection c, Timestamp now, int serial, int customerId, int propertyId,
            int agentId, String state, String plan, String type, Random random) throws Exception {
        String status = serial % 9 == 0 ? "QUOTE" : (serial % 17 == 0 ? "CANCELLED" : "ACTIVE");
        Date effective = Dates.parse(status.equals("ACTIVE") ? "2026-01-01" : "2026-07-01");
        Date expiration = Dates.parse(status.equals("ACTIVE") ? "2027-01-01" : "2027-07-01");
        BigDecimal base = new BigDecimal(850 + random.nextInt(900)).setScale(2);
        BigDecimal tax = base.multiply(new BigDecimal("0.02")).setScale(2, BigDecimal.ROUND_HALF_UP);
        BigDecimal fee = new BigDecimal("25.00");
        BigDecimal total = base.add(tax).add(fee);
        int deductible = serial % 4 == 0 ? 2500 : (serial % 3 == 0 ? 1000 : 500);
        int policyId = Sql.insert(c, "INSERT INTO POLICY (POLICY_NO,CUSTOMER_ID,PROPERTY_ID,AGENT_ID,POLICY_TYPE,"
                + "STATUS_CODE,EFFECTIVE_DATE,EXPIRATION_DATE,TERM_MONTHS,DEDUCTIBLE_AMT,PAYMENT_PLAN_CODE,"
                + "BASE_PREMIUM,TAX_AMT,FEE_AMT,TOTAL_PREMIUM,ROW_VERSION,CREATED_AT,CREATED_BY,UPDATED_AT,UPDATED_BY)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                "POL-" + pad(serial, 6), Integer.valueOf(customerId), Integer.valueOf(propertyId),
                Integer.valueOf(agentId), type, status, effective, expiration,
                Integer.valueOf(serial % 2 == 0 ? 12 : 6), new BigDecimal(deductible).setScale(2),
                plan, base, tax, fee, total, Integer.valueOf(1), now, "seed", now, "seed");
        int[] limits = {300000, 30000, 150000, 60000, 100000};
        String[] codes = {"DWELL", "OTHSTR", "PERSPROP", "LOSSUSE", "LIAB"};
        for (int i = 0; i < codes.length; i++) {
            Sql.insert(c, "INSERT INTO POLICY_COVERAGE (POLICY_ID,COVERAGE_CODE,LIMIT_AMT,PREMIUM_AMT)"
                    + " VALUES (?,?,?,?)", Integer.valueOf(policyId), codes[i],
                    new BigDecimal(limits[i]).setScale(2), new BigDecimal("0.00"));
        }
        Sql.insert(c, "INSERT INTO POLICY_HISTORY (POLICY_ID,EVENT_TIME,EVENT_TYPE,FROM_STATUS,TO_STATUS,USERNAME,"
                + "NOTE_TEXT) VALUES (?,?,?,?,?,?,?)", Integer.valueOf(policyId), now, "CREATED",
                null, status, "seed", "Synthetic seed policy");
        return policyId;
    }

    private static void writeCredentials(Config config, List<String[]> credentials, PrintStream out) throws Exception {
        File file = new File(config.get("demo.credentialsFile"));
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new Exception("could not create credentials directory");
        }
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(file), "UTF-8"));
        try {
            for (int i = 0; i < credentials.size(); i++) {
                String[] row = credentials.get(i);
                writer.write(row[0]);
                writer.write('\t');
                writer.write(row[1]);
                writer.write('\t');
                writer.write(row[2]);
                writer.write('\n');
            }
        } finally {
            writer.close();
        }
        out.println("Credentials file: " + file.getPath());
    }

    private static void printCounts(Connection c, PrintStream out) throws Exception {
        long[] counts = {
            Sql.count(c, "SELECT COUNT(*) FROM CUSTOMER"),
            Sql.count(c, "SELECT COUNT(*) FROM POLICY"),
            Sql.count(c, "SELECT COUNT(*) FROM APP_USER"),
            Sql.count(c, "SELECT COUNT(*) FROM CLAIM"),
            Sql.count(c, "SELECT COUNT(*) FROM INVOICE"),
            Sql.count(c, "SELECT COUNT(*) FROM TASK")
        };
        long related = 0;
        for (int i = 0; i < DatabaseTool.RELATED_TABLES.size(); i++) {
            String table = DatabaseTool.RELATED_TABLES.get(i);
            related += Sql.count(c, "SELECT COUNT(*) FROM " + table);
        }
        out.println("Measured: customers " + counts[0] + ", policies " + counts[1] + ", users " + counts[2]
                + ", claims " + counts[3] + ", invoices " + counts[4] + ", tasks " + counts[5]
                + ", related records " + related);
    }

    private static String pad(int value, int width) {
        String s = Integer.toString(value);
        while (s.length() < width) s = "0" + s;
        return s;
    }
}
