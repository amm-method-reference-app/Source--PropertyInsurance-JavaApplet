package com.pinsure.server.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import javax.servlet.Servlet;
import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import com.pinsure.common.ApiProtocol;
import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;
import com.pinsure.server.jobs.Scheduler;
import com.pinsure.server.tools.DatabaseTool;

/** Start-up checks (config path, local and demo database only), the body limit, the lifecycle and web.xml. */
public class AppListenerTest {
    private static final String DIR = "build/agents/writerA-docs-web-jobs/listenercfg/";

    private static TestEnv demo;

    private final List<File> temp = new ArrayList<File>();
    private final List<LogRecord> records = Collections.synchronizedList(new ArrayList<LogRecord>());
    private Logger logger;
    private Level savedLevel;
    private boolean savedParents;
    private Handler handler;
    private String savedProperty;
    private ServletStubs.Context context;

    @BeforeClass
    public static void createDemoDatabase() throws Exception {
        demo = TestEnv.create("applistener");
    }

    @AfterClass
    public static void forget() {
        demo = null;
    }

    @Before
    public void setUp() {
        savedProperty = System.getProperty(AppListener.PARAM_CONFIG);
        System.clearProperty(AppListener.PARAM_CONFIG);
        context = new ServletStubs.Context();
        logger = Logger.getLogger(AppListener.class.getName());
        savedLevel = logger.getLevel();
        savedParents = logger.getUseParentHandlers();
        logger.setLevel(Level.ALL);
        logger.setUseParentHandlers(false);
        handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
    }

    @After
    public void tearDown() {
        logger.removeHandler(handler);
        logger.setLevel(savedLevel);
        logger.setUseParentHandlers(savedParents);
        if (savedProperty == null) {
            System.clearProperty(AppListener.PARAM_CONFIG);
        } else {
            System.setProperty(AppListener.PARAM_CONFIG, savedProperty);
        }
        for (int i = 0; i < temp.size(); i++) {
            temp.get(i).delete();
        }
    }

    private String writeConfig(String... pairs) throws Exception {
        new File(DIR).mkdirs();
        File f = new File(DIR + "listener-" + System.nanoTime() + ".properties");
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

    /** The demo database of this class as the listener must be told to open it (no user, as TestEnv does). */
    private Config demoConfig() {
        return demo.env.config().with("db.user", "").with("db.password", "");
    }

    private String logText() {
        StringBuilder sb = new StringBuilder();
        synchronized (records) {
            for (int i = 0; i < records.size(); i++) {
                sb.append(records.get(i).getMessage()).append('\n');
            }
        }
        return sb.toString();
    }

    private static int countThreads(String name) {
        int n = 0;
        for (Thread th : Thread.getAllStackTraces().keySet()) {
            if (name.equals(th.getName()) && th.isAlive()) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ configPath

    @Test
    public void theDefaultConfigPathIsUsedWhenNothingElseIsGiven() {
        assertEquals(DatabaseTool.DEFAULT_CONFIG, AppListener.configPath(null));
        assertEquals(DatabaseTool.DEFAULT_CONFIG, AppListener.configPath(""));
        assertEquals(DatabaseTool.DEFAULT_CONFIG, AppListener.configPath("   "));
    }

    @Test
    public void theContextParameterIsUsedWhenThereIsNoSystemProperty() {
        assertEquals("conf/other.properties", AppListener.configPath("conf/other.properties"));
        assertEquals("conf/other.properties", AppListener.configPath("  conf/other.properties  "));
    }

    @Test
    public void theSystemPropertyWinsOverTheContextParameter() {
        System.setProperty(AppListener.PARAM_CONFIG, "/etc/pinsure/site.properties");
        assertEquals("/etc/pinsure/site.properties", AppListener.configPath("conf/other.properties"));
        assertEquals("/etc/pinsure/site.properties", AppListener.configPath(null));
        System.setProperty(AppListener.PARAM_CONFIG, "   ");
        assertEquals("conf/other.properties", AppListener.configPath("conf/other.properties"));
        assertEquals(DatabaseTool.DEFAULT_CONFIG, AppListener.configPath(null));
    }

    // ------------------------------------------------------------------ startupProblem

    @Test
    public void aDatabaseOnAnotherHostIsRefusedWithoutUrlOrCredentials() {
        Config c = Config.defaults().with("db.url", "jdbc:derby://db.example.com:1527/pinsuredb")
                .with("db.user", "someuser").with("db.password", "s3cret-pw-value");
        String problem = AppListener.startupProblem(c);
        assertNotNull(problem);
        assertFalse(problem, problem.indexOf("s3cret-pw-value") >= 0);
        assertFalse(problem, problem.indexOf("someuser") >= 0);
        assertFalse(problem, problem.indexOf("jdbc:") >= 0);
        assertFalse(problem, problem.indexOf("pinsuredb") >= 0);
    }

    @Test
    public void everyKindOfNonLocalUrlIsRefused() {
        String[] bad = {"", "jdbc:derby://10.0.0.5:1527/db", "jdbc:derby://example.com/db",
            "jdbc:derby://127.0.0.1.example.com:1527/db", "jdbc:derby://localhost.example.com:1527/db",
            "jdbc:derby:memory:demo;create=true", "jdbc:derby://\\\\server\\share", "jdbc:derby:////server/share/db",
            "jdbc:oracle:thin:@127.0.0.1:1521:x", "jdbc:postgresql://127.0.0.1/db", "http://127.0.0.1/db"};
        for (int i = 0; i < bad.length; i++) {
            String problem = AppListener.startupProblem(Config.defaults().with("db.url", bad[i]));
            assertNotNull("url " + bad[i], problem);
            assertFalse(problem, problem.indexOf("jdbc:oracle") >= 0);
        }
    }

    @Test
    public void aLocalDatabaseWithoutTheDemoMarkerIsRefused() throws Exception {
        new File(DIR).mkdirs();
        String url = "jdbc:derby:" + DIR + "nomarker-" + System.nanoTime() + "/db;create=true";
        String problem = AppListener.startupProblem(Config.defaults().with("db.url", url).with("db.user", "")
                .with("db.password", ""));
        assertNotNull(problem);
        assertTrue(problem, problem.indexOf("DB_MARKER") >= 0);
        assertFalse(problem, problem.indexOf(DIR) >= 0);
    }

    @Test
    public void aDatabaseWithAnotherTitleIsRefused() throws Exception {
        TestEnv other = TestEnv.create("applistener-title");
        Connection c = other.env.db().open();
        try {
            Sql.update(c, "UPDATE DB_MARKER SET MARKER_VALUE = 'Production claims system' "
                    + "WHERE MARKER_NAME = 'APP_TITLE'");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        String problem = AppListener.startupProblem(other.env.config().with("db.user", "").with("db.password", ""));
        assertNotNull(problem);
        assertTrue(problem, problem.indexOf("title does not match") >= 0);
        assertFalse(problem, problem.indexOf("Production claims system") >= 0);
    }

    @Test
    public void theDemoDatabaseIsAccepted() {
        assertNull(AppListener.startupProblem(demoConfig()));
    }

    @Test
    public void aLoopbackDatabaseThatIsNotRunningGivesAFixedMessageWithoutUrlOrPassword() {
        Config c = Config.defaults().with("db.url", "jdbc:derby://127.0.0.1:1/pinsuredb").with("db.user", "u1")
                .with("db.password", "hunter2-not-real");
        String problem = AppListener.startupProblem(c);
        assertNotNull(problem);
        assertFalse(problem, problem.indexOf("hunter2-not-real") >= 0);
        assertFalse(problem, problem.indexOf("jdbc:") >= 0);
        assertFalse(problem, problem.indexOf("127.0.0.1") >= 0);
        assertTrue(problem, problem.indexOf("not reachable") >= 0 || problem.indexOf("database error") >= 0);
    }

    // ------------------------------------------------------------------ maxBody

    @Test
    public void theBodyLimitCoversABase64UploadOfTheLargestFilePlusItsEnvelope() {
        // default files.maxBytes 1048576 -> 1398104 base64 characters + 65536 for the JSON around them
        assertEquals(1398104 + 65536, AppListener.maxBody(Config.defaults()));
        assertEquals(((10000000 + 2) / 3) * 4 + 65536, AppListener.maxBody(Config.defaults().with("files.maxBytes",
                "10000000")));
    }

    @Test
    public void theBodyLimitNeverDropsBelowTheProtocolMinimum() {
        assertEquals(ApiProtocol.MAX_BODY_BYTES, AppListener.maxBody(Config.defaults().with("files.maxBytes", "10")));
        assertEquals(ApiProtocol.MAX_BODY_BYTES, AppListener.maxBody(Config.defaults().with("files.maxBytes", "0")));
        assertEquals(ApiProtocol.MAX_BODY_BYTES, AppListener.maxBody(Config.defaults().with("files.maxBytes", "-5")));
    }

    @Test
    public void theBodyLimitHasACeilingOf32Mebibytes() {
        assertEquals(32 * 1024 * 1024, AppListener.maxBody(Config.defaults().with("files.maxBytes", "2000000000")));
        assertEquals(32 * 1024 * 1024, AppListener.maxBody(Config.defaults().with("files.maxBytes",
                Integer.toString(Integer.MAX_VALUE))));
        int justBelow = AppListener.maxBody(Config.defaults().with("files.maxBytes", "20000000"));
        assertTrue(justBelow + "", justBelow > 20000000 && justBelow < 32 * 1024 * 1024);
    }

    // ------------------------------------------------------------------ lifecycle

    private ServletContextEvent event() {
        return new ServletContextEvent(context.proxy);
    }

    private static boolean registryComplete() {
        return new ModuleRegistry().problems().isEmpty();
    }

    @Test
    public void aNonLocalDatabaseStopsTheStartWithNothingPublishedAndNothingLeaked() throws Exception {
        context.initParams.put(AppListener.PARAM_CONFIG, writeConfig("db.url", "jdbc:derby://db.example.com:1527/x",
                "db.user", "someuser", "db.password", "s3cret-pw-value", "scheduler.enabled", "true"));
        AppListener listener = new AppListener();
        int threads = countThreads("pinsure-scheduler");
        try {
            listener.contextInitialized(event());
            fail("start must be refused");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage(), ex.getMessage().startsWith("Startup refused: "));
            assertFalse(ex.getMessage(), ex.getMessage().indexOf("s3cret-pw-value") >= 0);
            assertFalse(ex.getMessage(), ex.getMessage().indexOf("jdbc:") >= 0);
        }
        assertTrue(context.attributes.toString(), context.attributes.isEmpty());
        assertEquals(threads, countThreads("pinsure-scheduler"));
        String log = logText();
        assertTrue(log, log.indexOf("startup refused") >= 0);
        assertFalse(log, log.indexOf("s3cret-pw-value") >= 0);
        assertFalse(log, log.indexOf("someuser") >= 0);
        assertFalse(log, log.indexOf("jdbc:") >= 0);
    }

    @Test
    public void aDatabaseWithoutTheDemoMarkerStopsTheStart() throws Exception {
        new File(DIR).mkdirs();
        context.initParams.put(AppListener.PARAM_CONFIG, writeConfig("db.url",
                "jdbc:derby:" + DIR + "nomarker2-" + System.nanoTime() + "/db;create=true", "db.user", "",
                "db.password", ""));
        try {
            new AppListener().contextInitialized(event());
            fail("start must be refused");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage(), ex.getMessage().indexOf("DB_MARKER") >= 0);
        }
        assertTrue(context.attributes.toString(), context.attributes.isEmpty());
    }

    @Test
    public void theSystemPropertyConfigFileIsTheOneThatIsLoaded() throws Exception {
        // the context parameter names a valid demo database, the system property names a refused one: refused wins
        context.initParams.put(AppListener.PARAM_CONFIG, writeConfig("db.url", demo.env.config().get("db.url"),
                "db.user", "", "db.password", "", "scheduler.enabled", "false"));
        System.setProperty(AppListener.PARAM_CONFIG, writeConfig("db.url", "jdbc:derby://db.example.com:1527/x"));
        try {
            new AppListener().contextInitialized(event());
            fail("the file named by the system property must be used");
        } catch (IllegalStateException ex) {
            assertTrue(ex.getMessage(), ex.getMessage().indexOf("db.example.com") >= 0);
        }
        assertTrue(context.attributes.isEmpty());
    }

    @Test
    public void aCompleteApplicationStartsPublishesTheGatewayAndStopsCleanly() throws Exception {
        context.initParams.put(AppListener.PARAM_CONFIG, writeConfig("db.url", demo.env.config().get("db.url"),
                "db.user", "", "db.password", "", "scheduler.enabled", "false", "files.maxBytes", "2097152"));
        AppListener listener = new AppListener();
        if (!registryComplete()) {
            // This class path lacks some module or job classes of the application: the start must be refused
            // as incomplete, never half-started.
            try {
                listener.contextInitialized(event());
                fail("an incomplete application must not start");
            } catch (IllegalStateException ex) {
                assertTrue(ex.getMessage(), ex.getMessage().indexOf("incomplete") >= 0);
            }
            assertTrue(context.attributes.toString(), context.attributes.isEmpty());
            assertTrue(logText(), logText().indexOf("incomplete") >= 0);
            return;
        }
        listener.contextInitialized(event());
        try {
            assertTrue(context.attributes.get(AppListener.ATTR_GATEWAY) instanceof Gateway);
            assertEquals(Integer.valueOf(AppListener.maxBody(Config.defaults().with("files.maxBytes", "2097152"))),
                    context.attributes.get(AppListener.ATTR_MAX_BODY));
            assertNull("scheduler.enabled=false starts no scheduler", context.attributes.get(AppListener.ATTR_SCHEDULER));
            // the published gateway answers
            Gateway g = (Gateway) context.attributes.get(AppListener.ATTR_GATEWAY);
            assertEquals(401, g.handle("auth", "me", null, null, "{}").status);
            assertEquals(404, g.handle("nothing", "here", null, null, "{}").status);
            String log = logText();
            assertTrue(log, log.indexOf("started") >= 0);
            assertTrue(log, log.indexOf("scheduler is disabled") >= 0);
            assertFalse(log, log.indexOf("jdbc:") >= 0);
        } finally {
            listener.contextDestroyed(event());
        }
        assertTrue(context.attributes.toString(), context.attributes.isEmpty());
    }

    @Test
    public void theSchedulerIsStartedWhenEnabledAndStoppedOnDestroy() throws Exception {
        if (!registryComplete()) {
            return; // covered by the refusal branch of aCompleteApplicationStartsPublishesTheGatewayAndStopsCleanly
        }
        context.initParams.put(AppListener.PARAM_CONFIG, writeConfig("db.url", demo.env.config().get("db.url"),
                "db.user", "", "db.password", "", "scheduler.enabled", "true"));
        int before = countThreads("pinsure-scheduler");
        AppListener listener = new AppListener();
        listener.contextInitialized(event());
        try {
            assertTrue(context.attributes.get(AppListener.ATTR_SCHEDULER) instanceof Scheduler);
            assertEquals(before + 1, countThreads("pinsure-scheduler"));
            assertTrue(((Scheduler) context.attributes.get(AppListener.ATTR_SCHEDULER)).scheduledCount() > 0);
        } finally {
            listener.contextDestroyed(event());
        }
        long end = System.currentTimeMillis() + 5000;
        while (countThreads("pinsure-scheduler") > before && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertEquals(before, countThreads("pinsure-scheduler"));
        assertTrue(context.attributes.toString(), context.attributes.isEmpty());
        // destroying twice is harmless
        listener.contextDestroyed(event());
    }

    @Test
    public void destroyingAListenerThatNeverStartedIsHarmless() {
        context.attributes.put("unrelated", "keep");
        new AppListener().contextDestroyed(event());
        assertEquals("keep", context.attributes.get("unrelated"));
        assertTrue(logText(), logText().indexOf("stopped") >= 0);
    }

    // ------------------------------------------------------------------ web.xml

    private static Document webXml() throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        DocumentBuilder b = f.newDocumentBuilder();
        return b.parse(new File("webapp/WEB-INF/web.xml"));
    }

    private static List<String> texts(Document d, String tag) {
        List<String> out = new ArrayList<String>();
        NodeList nodes = d.getElementsByTagNameNS("*", tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            out.add(nodes.item(i).getTextContent().trim());
        }
        return out;
    }

    @Test
    public void webXmlIsServlet25WithTheConfigParameterTheListenerAndTheApiServlet() throws Exception {
        Document d = webXml();
        Element root = d.getDocumentElement();
        assertEquals("web-app", root.getLocalName());
        assertEquals("2.5", root.getAttribute("version"));
        assertEquals(Collections.singletonList(AppListener.PARAM_CONFIG), texts(d, "param-name"));
        assertEquals(Collections.singletonList("config/pinsure.properties"), texts(d, "param-value"));
        assertEquals(Collections.singletonList(AppListener.class.getName()), texts(d, "listener-class"));
        assertEquals(Collections.singletonList(ApiServlet.class.getName()), texts(d, "servlet-class"));
        assertEquals(Collections.singletonList("/api/*"), texts(d, "url-pattern"));
        assertEquals(texts(d, "servlet-name").get(0), texts(d, "servlet-name").get(1));
    }

    @Test
    public void theClassesNamedInWebXmlLoadAndHaveTheRightTypes() throws Exception {
        Document d = webXml();
        Class<?> listener = Class.forName(texts(d, "listener-class").get(0));
        assertTrue(ServletContextListener.class.isAssignableFrom(listener));
        listener.newInstance();
        Class<?> servlet = Class.forName(texts(d, "servlet-class").get(0));
        assertTrue(Servlet.class.isAssignableFrom(servlet));
        assertTrue(javax.servlet.http.HttpServlet.class.isAssignableFrom(servlet));
        assertEquals(DatabaseTool.DEFAULT_CONFIG, texts(d, "param-value").get(0));
    }

    @Test
    public void webXmlHoldsNoCredentialsAndNoSecurityRelevantDefaults() throws Exception {
        byte[] raw = new byte[(int) new File("webapp/WEB-INF/web.xml").length()];
        java.io.FileInputStream in = new java.io.FileInputStream("webapp/WEB-INF/web.xml");
        try {
            int off = 0;
            while (off < raw.length) {
                int n = in.read(raw, off, raw.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
        } finally {
            in.close();
        }
        String text = new String(raw, "UTF-8");
        // strip comments: the explanation there may mention the password variable by name
        String code = text.replaceAll("(?s)<!--.*?-->", "");
        assertFalse(code, code.toLowerCase().indexOf("password") >= 0);
        assertFalse(code, code.toLowerCase().indexOf("jdbc:") >= 0);
        assertFalse(code, code.toLowerCase().indexOf("secret") >= 0);
        assertFalse(code, code.indexOf("<security-role") >= 0 && code.indexOf("<role-name>") < 0);
    }
}
