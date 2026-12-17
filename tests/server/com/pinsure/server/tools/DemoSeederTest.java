package com.pinsure.server.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.sql.Connection;
import java.util.Map;

import org.junit.Test;

import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Passwords;
import com.pinsure.server.Sql;

/** Real-schema tests for the guarded demo seeder. */
public class DemoSeederTest {
    @Test
    public void seedsTargetCountsAndSecondSeedIsRefused() throws Exception {
        String dir = "build/testdb/seed-" + System.nanoTime();
        File base = new File(dir);
        base.mkdirs();
        String url = "jdbc:derby:" + base.getPath().replace('\\', '/') + "/db;create=true";
        Config config = Config.defaults()
                .with("db.url", url)
                .with("db.user", "")
                .with("db.password", "")
                .with("security.pbkdf2.iterations", "1000")
                .with("demo.credentialsFile", dir + "/demo-credentials.txt")
                .with("files.dir", dir + "/documents");
        DatabaseTool.init(config, new PrintStream(new ByteArrayOutputStream()));

        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(capture, true, "UTF-8");
        int seedRc = DemoSeeder.seed(config, out);
        assertEquals(capture.toString("UTF-8"), 0, seedRc);

        Db db = new Db(config);
        Connection c = db.open();
        try {
            long customers = Sql.count(c, "SELECT COUNT(*) FROM CUSTOMER");
            long policies = Sql.count(c, "SELECT COUNT(*) FROM POLICY");
            long users = Sql.count(c, "SELECT COUNT(*) FROM APP_USER");
            long related = 0;
            for (int i = 0; i < DatabaseTool.RELATED_TABLES.size(); i++) {
                related += Sql.count(c, "SELECT COUNT(*) FROM " + DatabaseTool.RELATED_TABLES.get(i));
            }
            assertTrue("customers=" + customers, customers >= 100);
            assertTrue("policies=" + policies, policies >= 150);
            assertTrue("users=" + users, users >= 10);
            assertTrue("related=" + related, related >= 500);
            assertTrue(new File(config.get("demo.credentialsFile")).isFile());
            assertTrue(capture.toString("UTF-8").indexOf("Password") < 0);
        } finally {
            Db.closeQuietly(c);
        }

        ByteArrayOutputStream second = new ByteArrayOutputStream();
        assertEquals(1, DemoSeeder.seed(config, new PrintStream(second, true, "UTF-8")));
        assertTrue(second.toString("UTF-8").contains("REFUSED"));
    }

    @Test
    public void refusesNonLocalUrl() throws Exception {
        Config config = Config.defaults().with("db.url", "jdbc:derby://10.1.2.3:1528/pinsuredb");
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        assertEquals(1, DemoSeeder.seed(config, new PrintStream(capture, true, "UTF-8")));
        assertTrue(capture.toString("UTF-8").contains("REFUSED"));
    }

    @Test
    public void credentialsVerifyAgainstStoredHashes() throws Exception {
        String dir = "build/testdb/seed-creds-" + System.nanoTime();
        File base = new File(dir);
        base.mkdirs();
        String url = "jdbc:derby:" + base.getPath().replace('\\', '/') + "/db;create=true";
        Config config = Config.defaults()
                .with("db.url", url).with("db.user", "").with("db.password", "")
                .with("security.pbkdf2.iterations", "1000")
                .with("demo.credentialsFile", dir + "/demo-credentials.txt")
                .with("files.dir", dir + "/documents");
        DatabaseTool.init(config, new PrintStream(new ByteArrayOutputStream()));
        assertEquals(0, DemoSeeder.seed(config, new PrintStream(new ByteArrayOutputStream())));

        Db db = new Db(config);
        Connection c = db.open();
        try {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.FileReader(config.get("demo.credentialsFile")));
            try {
                String line;
                int lines = 0;
                while ((line = reader.readLine()) != null) {
                    String[] fields = line.split("\\t");
                    assertEquals(3, fields.length);
                    Map<String, Object> user = Sql.one(c,
                            "SELECT PASSWORD_HASH,PASSWORD_SALT,HASH_ITERATIONS FROM APP_USER WHERE USERNAME = ?",
                            fields[0]);
                    assertTrue(user != null);
                    assertTrue(Passwords.verify(fields[2], (String) user.get("passwordSalt"),
                            ((Number) user.get("hashIterations")).intValue(), (String) user.get("passwordHash")));
                    lines++;
                }
                assertTrue(lines >= 10);
            } finally {
                reader.close();
            }
        } finally {
            Db.closeQuietly(c);
        }
    }
}
