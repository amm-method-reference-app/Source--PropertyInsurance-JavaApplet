package com.pinsure.server.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

public class BatchMainTest {
    private static final String DIR = "build/agents/writerA-docs-web-jobs/batchcfg/";

    private TestEnv t;
    private final List<File> temp = new ArrayList<File>();
    private ByteArrayOutputStream outBytes;
    private ByteArrayOutputStream errBytes;
    private PrintStream out;
    private PrintStream err;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("batchmain");
        outBytes = new ByteArrayOutputStream();
        errBytes = new ByteArrayOutputStream();
        out = new PrintStream(outBytes, true, "UTF-8");
        err = new PrintStream(errBytes, true, "UTF-8");
    }

    @After
    public void tearDown() {
        for (int i = 0; i < temp.size(); i++) {
            temp.get(i).delete();
        }
    }

    /** A job with a fixed list of items; the ones in failOn throw. It writes nothing to the database. */
    static class FakeJob implements Job {
        final String name;
        final List<Object> items;
        final Set<Object> failOn = new HashSet<Object>();

        FakeJob(String name, Object... items) {
            this.name = name;
            this.items = new ArrayList<Object>(Arrays.asList(items));
        }

        public String name() {
            return name;
        }

        public String description() {
            return "fake";
        }

        public List<Object> select(Ctx ctx) throws Exception {
            return new ArrayList<Object>(items);
        }

        public void process(Ctx ctx, Object item) throws Exception {
            if (failOn.contains(item)) {
                throw new IllegalStateException("cannot process " + item);
            }
        }
    }

    private String outText() throws Exception {
        return outBytes.toString("UTF-8");
    }

    private String errText() throws Exception {
        return errBytes.toString("UTF-8");
    }

    private String[] outLines() throws Exception {
        String text = outText().trim();
        return text.length() == 0 ? new String[0] : text.split("\\r?\\n");
    }

    private long count(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    private int execute(List<Job> jobs, List<String> problems, String which) {
        return BatchMain.execute(t.env, jobs, problems, which, out, err);
    }

    private static List<Job> jobs(Job... jobs) {
        return new ArrayList<Job>(Arrays.asList(jobs));
    }

    // ------------------------------------------------------------------ execute: exit codes and lines

    @Test
    public void allSuccessGivesExitZeroAndOneLinePerJob() throws Exception {
        int rc = execute(jobs(new FakeJob("JOB_ONE", Integer.valueOf(1), Integer.valueOf(2)), new FakeJob("JOB_TWO")),
                new ArrayList<String>(), "ALL");
        assertEquals(0, rc);
        String[] lines = outLines();
        assertEquals(2, lines.length);
        assertTrue(lines[0], lines[0].matches("JOB_ONE SUCCESS read=2 ok=2 failed=0 run=\\d+"));
        assertTrue(lines[1], lines[1].matches("JOB_TWO SUCCESS read=0 ok=0 failed=0 run=\\d+"));
        assertEquals("", errText());
        assertEquals(2L, count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'SUCCESS' AND TRIGGERED_BY = 'batch-cli'"));
    }

    @Test
    public void aSingleNamedJobRunsAlone() throws Exception {
        int rc = execute(jobs(new FakeJob("JOB_ONE", Integer.valueOf(1)), new FakeJob("JOB_TWO", Integer.valueOf(1))),
                new ArrayList<String>(), "JOB_TWO");
        assertEquals(0, rc);
        assertEquals(1, outLines().length);
        assertTrue(outLines()[0], outLines()[0].startsWith("JOB_TWO SUCCESS"));
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN WHERE JOB_NAME = 'JOB_ONE'"));
    }

    @Test
    public void aPartialJobGivesExitOneButTheOtherJobsStillRun() throws Exception {
        FakeJob partial = new FakeJob("JOB_ONE", Integer.valueOf(1), Integer.valueOf(2));
        partial.failOn.add(Integer.valueOf(2));
        int rc = execute(jobs(partial, new FakeJob("JOB_TWO", Integer.valueOf(1))), new ArrayList<String>(), "ALL");
        assertEquals(1, rc);
        String[] lines = outLines();
        assertEquals(2, lines.length);
        assertTrue(lines[0], lines[0].matches("JOB_ONE PARTIAL read=2 ok=1 failed=1 run=\\d+"));
        assertTrue(lines[1], lines[1].startsWith("JOB_TWO SUCCESS"));
    }

    @Test
    public void aFailedJobGivesExitOne() throws Exception {
        FakeJob failing = new FakeJob("JOB_ONE", Integer.valueOf(1));
        failing.failOn.add(Integer.valueOf(1));
        assertEquals(1, execute(jobs(failing), new ArrayList<String>(), "JOB_ONE"));
        assertTrue(outLines()[0], outLines()[0].matches("JOB_ONE FAILED read=1 ok=0 failed=1 run=\\d+"));
    }

    @Test
    public void aJobThatIsAlreadyRunningIsReportedAsRefused() throws Exception {
        Connection c = t.env.db().open();
        try {
            Sql.update(c, "INSERT INTO JOB_RUN (JOB_NAME, STARTED_AT, STATUS_CODE, ITEMS_READ, ITEMS_OK, ITEMS_FAILED, "
                    + "TRIGGERED_BY) VALUES ('JOB_ONE', ?, 'RUNNING', 0, 0, 0, 'someone')", t.clock.now());
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        int rc = execute(jobs(new FakeJob("JOB_ONE", Integer.valueOf(1)), new FakeJob("JOB_TWO")),
                new ArrayList<String>(), "ALL");
        assertEquals(1, rc);
        String[] lines = outLines();
        assertEquals(2, lines.length);
        assertTrue(lines[0], lines[0].startsWith("JOB_ONE REFUSED "));
        assertTrue(lines[0], lines[0].indexOf("already running") >= 0);
        assertTrue(lines[1], lines[1].startsWith("JOB_TWO SUCCESS"));
    }

    @Test
    public void anUnknownJobNameIsAUsageErrorAndRunsNothing() throws Exception {
        int rc = execute(jobs(new FakeJob("JOB_ONE", Integer.valueOf(1))), new ArrayList<String>(), "NO_SUCH");
        assertEquals(1, rc);
        assertEquals("", outText());
        assertTrue(errText(), errText().indexOf("Unknown job: NO_SUCH") >= 0);
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN"));
    }

    @Test
    public void anEchoedJobNameIsMadePrintableAndShort() throws Exception {
        String hostile = "bad\u0007\u001b[31mname-" + new String(new char[100]).replace('\0', 'x');
        assertEquals(1, execute(jobs(new FakeJob("JOB_ONE")), new ArrayList<String>(), hostile));
        String text = errText();
        assertFalse(text, text.indexOf('\u0007') >= 0);
        assertFalse(text, text.indexOf('\u001b') >= 0);
        assertTrue(text, text.length() < 100);
        assertTrue(text, text.startsWith("Unknown job: bad?"));
    }

    @Test
    public void jobsThatCouldNotBeLoadedMakeAllExitOneEvenWhenTheOthersSucceed() throws Exception {
        List<String> problems = new ArrayList<String>();
        problems.add("missing class com.pinsure.server.jobs.GhostJob");
        int rc = execute(jobs(new FakeJob("JOB_ONE", Integer.valueOf(1))), problems, "ALL");
        assertEquals(1, rc);
        String[] lines = outLines();
        assertEquals(2, lines.length);
        assertEquals("NOT AVAILABLE missing class com.pinsure.server.jobs.GhostJob", lines[0]);
        assertTrue(lines[1], lines[1].startsWith("JOB_ONE SUCCESS"));
    }

    @Test
    public void aSingleJobIsNotAffectedByOtherJobsThatCouldNotBeLoaded() throws Exception {
        List<String> problems = new ArrayList<String>();
        problems.add("missing class com.pinsure.server.jobs.GhostJob");
        assertEquals(0, execute(jobs(new FakeJob("JOB_ONE", Integer.valueOf(1))), problems, "JOB_ONE"));
        assertEquals(1, outLines().length);
    }

    @Test
    public void allWithNoJobsAtAllIsExitZero() throws Exception {
        assertEquals(0, execute(new ArrayList<Job>(), new ArrayList<String>(), "ALL"));
        assertEquals("", outText());
    }

    // ------------------------------------------------------------------ run(): arguments and refusals

    @Test
    public void wrongNumberOfArgumentsIsAUsageErrorWithExitOne() throws Exception {
        String[][] bad = {null, new String[0], {"A", "b", "c"}};
        for (int i = 0; i < bad.length; i++) {
            ByteArrayOutputStream e = new ByteArrayOutputStream();
            int rc = BatchMain.run(bad[i], new PrintStream(new ByteArrayOutputStream()), new PrintStream(e));
            assertEquals(1, rc);
            assertTrue(e.toString("UTF-8"), e.toString("UTF-8").startsWith("Usage: BatchMain <JobName|ALL> [config-file]"));
        }
    }

    private String writeConfig(String... pairs) throws Exception {
        new File(DIR).mkdirs();
        File f = new File(DIR + "batch-" + System.nanoTime() + ".properties");
        temp.add(f);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            sb.append(pairs[i]).append('=').append(pairs[i + 1]).append('\n');
        }
        OutputStream o = new FileOutputStream(f);
        try {
            o.write(sb.toString().getBytes("UTF-8"));
        } finally {
            o.close();
        }
        return f.getPath();
    }

    private String testDbUrl() {
        return t.env.config().get("db.url");
    }

    /** A config file for the test database; TestEnv opens it with no user, so the file must say the same. */
    private String testDbConfig() throws Exception {
        return writeConfig("db.url", testDbUrl(), "db.user", "", "db.password", "");
    }

    @Test
    public void aDatabaseOnAnotherHostIsRefusedWithoutEchoingCredentials() throws Exception {
        String cfg = writeConfig("db.url", "jdbc:derby://db.example.com:1527/pinsuredb", "db.user", "someuser",
                "db.password", "s3cret-pw-value");
        int rc = BatchMain.run(new String[] {"ALL", cfg}, out, err);
        assertEquals(1, rc);
        assertEquals("", outText());
        String text = errText();
        assertTrue(text, text.startsWith("Refused: "));
        assertFalse(text, text.indexOf("s3cret-pw-value") >= 0);
        assertFalse(text, text.indexOf("someuser") >= 0);
        assertFalse(text, text.indexOf("jdbc:") >= 0);
    }

    @Test
    public void aDatabaseWithoutTheDemoMarkerIsRefused() throws Exception {
        new File(DIR).mkdirs();
        String emptyDb = "jdbc:derby:" + DIR + "empty-" + System.nanoTime() + "/db;create=true";
        String cfg = writeConfig("db.url", emptyDb);
        int rc = BatchMain.run(new String[] {"ALL", cfg}, out, err);
        assertEquals(1, rc);
        assertEquals("", outText());
        assertTrue(errText(), errText().startsWith("Refused: "));
        assertTrue(errText(), errText().indexOf("DB_MARKER") >= 0);
    }

    @Test
    public void aDatabaseWithAnotherTitleIsRefused() throws Exception {
        Connection c = t.env.db().open();
        try {
            Sql.update(c, "UPDATE DB_MARKER SET MARKER_VALUE = 'Some other system' WHERE MARKER_NAME = 'APP_TITLE'");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        String cfg = testDbConfig();
        assertEquals(1, BatchMain.run(new String[] {"ALL", cfg}, out, err));
        assertTrue(errText(), errText().startsWith("Refused: "));
        assertTrue(errText(), errText().indexOf("title does not match") >= 0);
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN"));
    }

    @Test
    public void theDemoDatabaseIsAcceptedAndAnUnknownJobIsStillRefused() throws Exception {
        String cfg = testDbConfig();
        int rc = BatchMain.run(new String[] {"NO_SUCH_JOB", cfg}, out, err);
        assertEquals(1, rc);
        assertTrue(errText(), errText().indexOf("Unknown job: NO_SUCH_JOB") >= 0);
        assertFalse(errText(), errText().indexOf("Refused") >= 0);
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN"));
    }

    @Test
    public void aMissingConfigFileFallsBackToTheLoopbackDefaults() throws Exception {
        // the defaults point at 127.0.0.1:1528; with no server there the start is refused, never run elsewhere
        int rc = BatchMain.run(new String[] {"NO_SUCH_JOB", DIR + "does-not-exist.properties"}, out, err);
        assertEquals(1, rc);
        assertTrue(errText(), errText().indexOf("Config file not found, using built-in defaults") >= 0);
        assertEquals("", outText());
    }

    @Test
    public void exitCodeConstantsMatchTheDocumentedContract() {
        assertEquals(0, BatchMain.EXIT_OK);
        assertEquals(1, BatchMain.EXIT_JOB_PROBLEM);
        assertEquals(1, BatchMain.EXIT_USAGE);
    }
}
