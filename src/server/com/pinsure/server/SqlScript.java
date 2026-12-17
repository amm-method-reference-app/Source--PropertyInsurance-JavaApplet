package com.pinsure.server;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs a .sql file: lines starting with "--" and blank lines are skipped, a statement ends at a line whose last
 * character is a semicolon. The semicolon is not sent to the database. The file must be UTF-8.
 */
public final class SqlScript {
    private SqlScript() {
    }

    public static List<String> statements(File file) throws IOException {
        List<String> out = new ArrayList<String>();
        BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
        try {
            StringBuilder cur = new StringBuilder();
            String line;
            while ((line = in.readLine()) != null) {
                String t = line.trim();
                if (t.length() == 0 || t.startsWith("--")) {
                    continue;
                }
                if (cur.length() > 0) {
                    cur.append('\n');
                }
                cur.append(line);
                if (t.endsWith(";")) {
                    String stmt = cur.toString().trim();
                    out.add(stmt.substring(0, stmt.length() - 1));
                    cur.setLength(0);
                }
            }
            if (cur.toString().trim().length() > 0) {
                throw new IOException("Unterminated statement at the end of " + file.getName());
            }
        } finally {
            in.close();
        }
        return out;
    }

    /** Executes every statement in one transaction; returns the number of statements run. */
    public static int run(Connection c, File file) throws IOException, SQLException {
        List<String> stmts = statements(file);
        Statement st = c.createStatement();
        try {
            for (int i = 0; i < stmts.size(); i++) {
                try {
                    st.execute(stmts.get(i));
                } catch (SQLException ex) {
                    String head = stmts.get(i).length() > 80 ? stmts.get(i).substring(0, 80) : stmts.get(i);
                    throw new SQLException(file.getName() + " statement " + (i + 1) + " failed (" + ex.getSQLState()
                            + "): " + ex.getMessage() + " in: " + head.replace('\n', ' '), ex.getSQLState(), ex);
                }
            }
        } finally {
            st.close();
        }
        c.commit();
        return stmts.size();
    }
}
