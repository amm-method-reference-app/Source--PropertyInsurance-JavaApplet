import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Reproducible line counter for PropertyInsurance-JavaApplet. Run from the project root:
 * <pre>CountLoc [outputFile]</pre>
 * Rules (the same ones are quoted in every document):
 * <ul>
 * <li>Physical lines: every line in the file.</li>
 * <li>Nonblank lines: lines with at least one non-whitespace character.</li>
 * <li>Code lines (Java, SQL, properties, cmd): nonblank lines left after removing comments. A line holding only
 * a comment, or inside a block comment, does not count. A line with code and a trailing comment counts. Comment
 * markers inside string and character literals are ignored.</li>
 * <li>Markup and documents (xml, html, md): physical and nonblank lines only; no comment rule is applied.</li>
 * <li>Excluded: build/, data/, lib/, deploy/, _previous-scaffold/, this script folder, and any folder named .git.</li>
 * </ul>
 * "Application plus test source" is the Java in src/ and tests/. SQL, config, scripts, markup and documents are
 * reported in separate groups and are not part of that figure.
 */
public final class CountLoc {
    private static final List<String> EXCLUDED_TOP = Arrays.asList("build", "data", "lib", "deploy",
            "_previous-scaffold", ".git");

    private static final class Group {
        final String name;
        final String style;
        final boolean source;
        long files;
        long physical;
        long nonblank;
        long code;

        Group(String name, String style, boolean source) {
            this.name = name;
            this.style = style;
            this.source = source;
        }
    }

    private static final class Entry {
        final String path;
        final Group group;
        long physical;
        long nonblank;
        long code;

        Entry(String path, Group group) {
            this.path = path;
            this.group = group;
        }
    }

    private final List<Group> groups = new ArrayList<Group>();
    private final List<Entry> entries = new ArrayList<Entry>();
    private final Group appCommon = add("Application Java: src/common", "java", true);
    private final Group appServer = add("Application Java: src/server", "java", true);
    private final Group appApplet = add("Application Java: src/applet", "java", true);
    private final Group testServer = add("Test Java: tests/server", "java", true);
    private final Group testApplet = add("Test Java: tests/applet", "java", true);
    private final Group sql = add("SQL (database/)", "sql", false);
    private final Group config = add("Configuration (config/, webapp/WEB-INF, applet page)", "markup", false);
    private final Group scripts = add("Build and scripts (build.xml, scripts/, deploy-scripts)", "script", false);
    private final Group docs = add("Documents (README, docs/)", "markup", false);

    private Group add(String name, String style, boolean source) {
        Group g = new Group(name, style, source);
        groups.add(g);
        return g;
    }

    public static void main(String[] args) throws IOException {
        CountLoc c = new CountLoc();
        File root = new File(".").getCanonicalFile();
        c.walk(root, root);
        String text = c.report();
        System.out.print(text);
        if (args.length > 0) {
            PrintWriter w = new PrintWriter(new OutputStreamWriter(new FileOutputStream(args[0]), "UTF-8"));
            try {
                w.print(text);
            } finally {
                w.close();
            }
        }
    }

    private void walk(File dir, File root) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) {
            return;
        }
        Arrays.sort(kids);
        for (int i = 0; i < kids.length; i++) {
            File f = kids[i];
            String rel = relative(root, f);
            if (f.isDirectory()) {
                if (excluded(rel)) {
                    continue;
                }
                walk(f, root);
            } else {
                Group g = classify(rel);
                if (g != null) {
                    count(f, rel, g);
                }
            }
        }
    }

    private static String relative(File root, File f) {
        return f.getPath().substring(root.getPath().length() + 1).replace('\\', '/');
    }

    private static boolean excluded(String rel) {
        if (rel.indexOf('/') < 0 && EXCLUDED_TOP.contains(rel)) {
            return true;
        }
        return rel.equals("scripts/loc") || rel.endsWith("/.git");
    }

    private Group classify(String rel) {
        if (rel.endsWith(".java")) {
            if (rel.startsWith("src/common/")) {
                return appCommon;
            }
            if (rel.startsWith("src/server/")) {
                return appServer;
            }
            if (rel.startsWith("src/applet/")) {
                return appApplet;
            }
            if (rel.startsWith("tests/server/")) {
                return testServer;
            }
            if (rel.startsWith("tests/applet/")) {
                return testApplet;
            }
            return null;
        }
        if (rel.startsWith("database/") && rel.endsWith(".sql")) {
            return sql;
        }
        if (rel.startsWith("config/") || rel.startsWith("webapp/")) {
            return rel.endsWith(".xml") || rel.endsWith(".properties") || rel.endsWith(".html") ? config : null;
        }
        if (rel.equals("build.xml") || rel.startsWith("scripts/") || rel.startsWith("deploy-scripts/")) {
            return rel.endsWith(".cmd") || rel.endsWith(".xml") || rel.endsWith(".bat") ? scripts : null;
        }
        if (rel.equals("README.md") || rel.startsWith("docs/")) {
            return rel.endsWith(".md") || rel.endsWith(".html") ? docs : null;
        }
        return null;
    }

    private void count(File f, String rel, Group g) throws IOException {
        Entry e = new Entry(rel, g);
        BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        try {
            boolean inBlock = false;
            String line;
            while ((line = in.readLine()) != null) {
                e.physical++;
                if (line.trim().length() == 0) {
                    continue;
                }
                e.nonblank++;
                if ("java".equals(g.style)) {
                    LineState s = stripJava(line, inBlock);
                    inBlock = s.inBlock;
                    if (s.code) {
                        e.code++;
                    }
                } else if ("sql".equals(g.style)) {
                    if (!line.trim().startsWith("--")) {
                        e.code++;
                    }
                } else if ("script".equals(g.style)) {
                    String t = line.trim().toLowerCase();
                    if (rel.endsWith(".xml") || !(t.startsWith("rem ") || t.equals("rem") || t.startsWith("::"))) {
                        e.code++;
                    }
                } else {
                    e.code = e.nonblank;
                }
            }
        } finally {
            in.close();
        }
        g.files++;
        g.physical += e.physical;
        g.nonblank += e.nonblank;
        g.code += e.code;
        entries.add(e);
    }

    private static final class LineState {
        boolean inBlock;
        boolean code;
    }

    /** Removes comments from one Java line and reports whether any code remains. */
    static LineState stripJava(String line, boolean inBlock) {
        LineState s = new LineState();
        boolean block = inBlock;
        int i = 0;
        int n = line.length();
        while (i < n) {
            char ch = line.charAt(i);
            if (block) {
                if (ch == '*' && i + 1 < n && line.charAt(i + 1) == '/') {
                    block = false;
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (ch == '/' && i + 1 < n && line.charAt(i + 1) == '/') {
                break;
            }
            if (ch == '/' && i + 1 < n && line.charAt(i + 1) == '*') {
                block = true;
                i += 2;
                continue;
            }
            if (ch == '"' || ch == '\'') {
                s.code = true;
                i++;
                while (i < n && line.charAt(i) != ch) {
                    if (line.charAt(i) == '\\') {
                        i++;
                    }
                    i++;
                }
                i++;
                continue;
            }
            if (!Character.isWhitespace(ch)) {
                s.code = true;
            }
            i++;
        }
        s.inBlock = block;
        return s;
    }

    private String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("PropertyInsurance-JavaApplet line count (scripts/loc/CountLoc.java)\n");
        sb.append("Code lines = nonblank lines that are not comment-only (Java, SQL, scripts). Markup and\n");
        sb.append("documents have no comment rule, so their code figure equals their nonblank figure.\n\n");
        sb.append(String.format("%-62s %6s %9s %9s %9s%n", "Group", "files", "physical", "nonblank", "code"));
        long sFiles = 0;
        long sPhys = 0;
        long sNon = 0;
        long sCode = 0;
        long appCode = 0;
        long testCode = 0;
        for (Group g : groups) {
            sb.append(String.format("%-62s %6d %9d %9d %9d%n", g.name, Long.valueOf(g.files), Long.valueOf(g.physical),
                    Long.valueOf(g.nonblank), Long.valueOf(g.code)));
            if (g.source) {
                sFiles += g.files;
                sPhys += g.physical;
                sNon += g.nonblank;
                sCode += g.code;
                if (g.name.startsWith("Application")) {
                    appCode += g.code;
                } else {
                    testCode += g.code;
                }
            }
        }
        sb.append('\n');
        sb.append(String.format("%-62s %6d %9d %9d %9d%n", "JAVA SOURCE TOTAL (application + tests)", Long.valueOf(sFiles),
                Long.valueOf(sPhys), Long.valueOf(sNon), Long.valueOf(sCode)));
        sb.append(String.format("  of which application code lines: %d, test code lines: %d%n", Long.valueOf(appCode),
                Long.valueOf(testCode)));
        sb.append("Reference target: 8,500-11,500 nonblank, non-comment-only lines of application plus test code.\n\n");
        sb.append("Largest Java files by code lines:\n");
        List<Entry> java = new ArrayList<Entry>();
        for (Entry e : entries) {
            if (e.group.source) {
                java.add(e);
            }
        }
        Collections.sort(java, new java.util.Comparator<Entry>() {
            public int compare(Entry a, Entry b) {
                return a.code == b.code ? a.path.compareTo(b.path) : (a.code < b.code ? 1 : -1);
            }
        });
        for (int i = 0; i < java.size() && i < 15; i++) {
            Entry e = java.get(i);
            sb.append(String.format("  %5d  %s%n", Long.valueOf(e.code), e.path));
        }
        sb.append("\nPer file (path, physical, nonblank, code):\n");
        for (Entry e : entries) {
            sb.append(String.format("FILE\t%s\t%d\t%d\t%d%n", e.path, Long.valueOf(e.physical), Long.valueOf(e.nonblank),
                    Long.valueOf(e.code)));
        }
        return sb.toString();
    }
}
