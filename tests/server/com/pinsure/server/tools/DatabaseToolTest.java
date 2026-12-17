package com.pinsure.server.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.sql.Connection;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Sql;

public class DatabaseToolTest {
    private Config config;
    private File creds;
    private ByteArrayOutputStream buf;
    private PrintStream out;

    @Before
    public void setUp() throws Exception {
        File base = new File("build/testdb/dbtool-" + System.nanoTime());
        base.mkdirs();
        creds = new File(base, "demo-credentials.txt");
        config = Config.defaults().with("db.url", "jdbc:derby:" + base.getPath().replace('\\', '/') + "/db")
                .with("db.user", "").with("demo.credentialsFile", creds.getPath());
        buf = new ByteArrayOutputStream();
        out = new PrintStream(buf, true, "UTF-8");
    }

    private String output() throws Exception {
        return buf.toString("UTF-8");
    }

    private Connection open() throws Exception {
        return new Db(config).open();
    }

    @Test
    public void localCheckAcceptsLoopbackAndFoldersOnly() {
        assertNull(DatabaseTool.localProblem("jdbc:derby://127.0.0.1:1528/pinsuredb"));
        assertNull(DatabaseTool.localProblem("jdbc:derby://localhost:1528/pinsuredb"));
        assertNull(DatabaseTool.localProblem("jdbc:derby:data/db"));
        assertNotNull(DatabaseTool.localProblem("jdbc:derby://10.0.0.5:1528/pinsuredb"));
        assertNotNull(DatabaseTool.localProblem("jdbc:derby://dbhost.example:1528/pinsuredb"));
        assertNotNull(DatabaseTool.localProblem("jdbc:derby:memory:x"));
        assertNotNull(DatabaseTool.localProblem("jdbc:oracle:thin:@x:1521:y"));
        assertNotNull(DatabaseTool.localProblem(""));
    }

    @Test
    public void initCreatesSchemaWithMarkerAndRefusesSecondRun() throws Exception {
        assertEquals(0, DatabaseTool.init(config, out));
        Connection c = open();
        try {
            assertNull(DatabaseTool.demoProblem(c));
            assertEquals(7L, Sql.count(c, "SELECT COUNT(*) FROM APP_ROLE"));
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals(1, DatabaseTool.init(config, out));
        assertTrue(output().indexOf("already holds the schema") >= 0);
    }

    @Test
    public void verifyAndResetRefuseDatabaseWithoutMarker() throws Exception {
        Db db = new Db(config.get("db.url") + ";create=true", "", "");
        Connection c = db.open();
        try {
            Sql.update(c, "CREATE TABLE OTHER_APP (ID INTEGER)");
            Sql.update(c, "INSERT INTO OTHER_APP VALUES (1)");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals(1, DatabaseTool.verify(config, out));
        assertEquals(1, DatabaseTool.reset(config, new StringReader(DatabaseTool.RESET_PHRASE + "\n"), out));
        c = open();
        try {
            assertEquals(1L, Sql.count(c, "SELECT COUNT(*) FROM OTHER_APP"));
        } finally {
            Db.closeQuietly(c);
        }
    }

    @Test
    public void wrongMarkerTitleIsRefused() throws Exception {
        assertEquals(0, DatabaseTool.init(config, out));
        Connection c = open();
        try {
            Sql.update(c, "UPDATE DB_MARKER SET MARKER_VALUE = 'Production' WHERE MARKER_NAME = 'APP_TITLE'");
            c.commit();
            assertNotNull(DatabaseTool.demoProblem(c));
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals(1, DatabaseTool.reset(config, new StringReader(DatabaseTool.RESET_PHRASE + "\n"), out));
    }

    @Test
    public void resetNeedsExactPhraseAndThenEmptiesData() throws Exception {
        assertEquals(0, DatabaseTool.init(config, out));
        Connection c = open();
        try {
            Sql.update(c, "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, STATE_CODE, COMMISSION_RATE, STATUS_CODE) "
                    + "VALUES ('AG-T1', 'Test Agency', 'CO', 0.1000, 'ACTIVE')");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        FileOutputStream f = new FileOutputStream(creds);
        f.write("synthetic".getBytes("UTF-8"));
        f.close();

        assertEquals(1, DatabaseTool.reset(config, new StringReader("delete all demo data\n"), out));
        assertEquals(1, DatabaseTool.reset(config, new StringReader(""), out));
        c = open();
        try {
            assertEquals(1L, Sql.count(c, "SELECT COUNT(*) FROM AGENT"));
        } finally {
            Db.closeQuietly(c);
        }
        assertTrue(creds.isFile());

        assertEquals(0, DatabaseTool.reset(config, new StringReader(DatabaseTool.RESET_PHRASE + "\r\n"), out));
        c = open();
        try {
            assertEquals(0L, Sql.count(c, "SELECT COUNT(*) FROM AGENT"));
            assertEquals(7L, Sql.count(c, "SELECT COUNT(*) FROM APP_ROLE"));
            assertNull(DatabaseTool.demoProblem(c));
        } finally {
            Db.closeQuietly(c);
        }
        assertFalse(creds.isFile());
    }

    @Test
    public void verifyReportsTargetsSeparatelyFromCounts() throws Exception {
        assertEquals(0, DatabaseTool.init(config, out));
        assertEquals(0, DatabaseTool.verify(config, out));
        String text = output();
        assertTrue(text.indexOf("targets, not results") >= 0);
        assertTrue(text.indexOf("Measured now: customers 0, policies 0") >= 0);
    }
}
