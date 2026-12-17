package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.Component;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Detail;
import com.pinsure.applet.Form;
import com.pinsure.applet.FormDialog;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * admin/userList, userCreate, userUpdate, userUnlock, userResetPassword, roles, rolePermissionSave, configList,
 * configSave, lookupSave, auditSearch, errorSearch, jobs, jobHistory, jobRun, sysInfo. Each tab is built only when the
 * user holds the permission the server needs for its actions (ADMIN_USERS, ADMIN_CONFIG, AUDIT_VIEW, JOB_VIEW), and
 * the buttons that change data follow ADMIN_USERS, ADMIN_CONFIG and JOB_RUN. The server checks every call again.
 * A temporary password is shown once in a dialog; it is not logged, kept or written anywhere.
 */
public final class AdminScreen extends Screen {
    private static final long serialVersionUID = 1L;

    /** Role codes of the seed data, used only when the roles list has not been loaded yet. */
    private static final String[] DEFAULT_ROLES = {"ADMIN", "ADJUSTER", "AGENT", "AUDITOR", "BILLING", "CLAIMS_MGR",
        "UNDERWRITER"};

    private final JTabbedPane tabs = new JTabbedPane();
    private final Map<Component, Runnable> loaders = new HashMap<Component, Runnable>();
    private ListPanel users;
    private ListPanel roles;
    private ListPanel config;
    private ListPanel jobs;
    private ListPanel jobHistory;
    private final JTextArea system = new JTextArea(12, 60);
    private JButton loadSystem;

    public AdminScreen(PinsureApplet app) {
        super(app);
        if (session().hasPermission("ADMIN_USERS")) {
            buildUsers();
            buildRoles();
        }
        if (session().hasPermission("ADMIN_CONFIG")) {
            buildConfig();
            buildSystem();
        }
        if (session().hasPermission("AUDIT_VIEW")) {
            buildAudit();
            buildErrors();
        }
        if (session().hasPermission("JOB_VIEW")) {
            buildJobs();
        }
        tabs.addChangeListener(new ChangeListener() {
            public void stateChanged(ChangeEvent e) {
                loadSelected();
            }
        });
        add(tabs, BorderLayout.CENTER);
    }

    @Override
    public String title() {
        return "Administration";
    }

    @Override
    public boolean allowed(com.pinsure.applet.Session s) {
        return s.hasAnyPermission("ADMIN_USERS", "ADMIN_CONFIG", "AUDIT_VIEW", "JOB_VIEW");
    }

    @Override
    public void onShow() {
        if (tabs.getTabCount() == 0) {
            setStatus("Your role has no administration functions.");
            return;
        }
        loadSelected();
    }

    private void loadSelected() {
        Runnable r = loaders.get(tabs.getSelectedComponent());
        if (r != null) {
            r.run();
        }
    }

    private void addTab(String title, final Component c, final ListPanel loadOnShow) {
        tabs.addTab(title, c);
        if (loadOnShow != null) {
            loaders.put(c, new Runnable() {
                public void run() {
                    loadOnShow.search();
                }
            });
        }
    }

    // ------------------------------------------------------------------ users
    private void buildUsers() {
        users = new ListPanel(app, "admin", "userList", null, null,
                new String[] {"Id", "User name", "Name", "Email", "Status", "Roles"},
                new String[] {"userId", "username", "displayName", "email", "statusCode", "roles"},
                "No users.");
        users.addButton(button("New user", 'N', new Runnable() {
            public void run() {
                newUser();
            }
        }));
        users.addButton(button("Edit user", 'E', new Runnable() {
            public void run() {
                editUser();
            }
        }));
        final JButton[] unlock = new JButton[1];
        unlock[0] = button("Unlock", 'U', new Runnable() {
            public void run() {
                unlock(unlock[0]);
            }
        });
        users.addButton(unlock[0]);
        final JButton[] reset = new JButton[1];
        reset[0] = button("Reset password", 'R', new Runnable() {
            public void run() {
                resetPassword(reset[0]);
            }
        });
        users.addButton(reset[0]);
        addTab("Users", users, users);
    }

    private Map<String, Object> selectedUser() {
        Map<String, Object> row = users.selected();
        if (row == null) {
            setStatus("Select a user first.");
        }
        return row;
    }

    private String[] roleCodes() {
        List<Map<String, Object>> rows = roles == null ? new ArrayList<Map<String, Object>>()
                : Ui.list(roles.lastData(), "roles");
        if (rows.isEmpty()) {
            return DEFAULT_ROLES;
        }
        String[] out = new String[rows.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = Ui.text(rows.get(i).get("roleCode"));
        }
        return out;
    }

    /** Role codes from a user row; the server sends a list of codes, a list of role rows is accepted too. */
    static List<String> codesOf(Object value) {
        List<String> out = new ArrayList<String>();
        if (value instanceof List) {
            for (Object o : (List<?>) value) {
                if (o instanceof Map) {
                    Object code = ((Map<?, ?>) o).get("roleCode");
                    if (code != null) {
                        out.add(String.valueOf(code));
                    }
                } else if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        }
        return out;
    }

    private void newUser() {
        Form f = new Form();
        f.text("username", "User name", true);
        f.text("displayName", "Display name", true);
        f.text("email", "Email", false);
        CodeChooser chooser = new CodeChooser(roleCodes(), "Choose at least one role.");
        f.component("roles", "Roles", chooser.component(), chooser);
        FormDialog.open(app, this, "New user", f, "admin", "userCreate", null, "Create", new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus("User created.");
                showTemporaryPassword("User created", data);
                users.search();
            }
        });
    }

    private void editUser() {
        Map<String, Object> row = selectedUser();
        if (row == null) {
            return;
        }
        Form f = new Form();
        f.text("displayName", "Display name", true);
        f.text("email", "Email", false);
        f.combo("statusCode", "Status", true, "ACTIVE", "LOCKED", "DISABLED");
        CodeChooser chooser = new CodeChooser(roleCodes(), "Choose at least one role.");
        f.component("roles", "Roles", chooser.component(), chooser);
        f.fillFrom(row);
        chooser.select(codesOf(row.get("roles")));
        formAct("Edit user " + Ui.text(row.get("username")), f, "admin", "userUpdate",
                args("userId", row.get("userId")), "Save", new Runnable() {
                    public void run() {
                        users.search();
                    }
                });
    }

    private void unlock(JButton trigger) {
        Map<String, Object> row = selectedUser();
        if (row == null) {
            return;
        }
        act("Unlock user " + Ui.text(row.get("username")), "admin", "userUnlock", args("userId", row.get("userId")),
                new Runnable() {
                    public void run() {
                        users.search();
                    }
                }, trigger);
    }

    private void resetPassword(JButton trigger) {
        Map<String, Object> row = selectedUser();
        if (row == null) {
            return;
        }
        if (!Ui.confirm(this, "Reset the password of " + Ui.text(row.get("username"))
                + "? A new temporary password will be shown once.")) {
            return;
        }
        call("admin", "userResetPassword", args("userId", row.get("userId")), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus("Password reset.");
                showTemporaryPassword("Password reset", data);
                users.search();
            }
        }, trigger);
    }

    /** Shows the temporary password once. It goes only to this dialog: no log, no field, no clipboard. */
    private void showTemporaryPassword(String title, Map<String, Object> data) {
        FormDialog.showText(this, title, "Note the temporary password now. It is not shown again, and the user must "
                + "change it at the first sign-in.\n\n" + Detail.render(data));
    }

    // ------------------------------------------------------------------ roles
    private void buildRoles() {
        roles = new ListPanel(app, "admin", "roles", null, null,
                new String[] {"Role", "Name", "Permissions"}, new String[] {"roleCode", "roleName", "permissions"},
                "No roles.");
        roles.setRowsKey("roles");
        roles.addButton(button("Edit permissions", 'P', new Runnable() {
            public void run() {
                editPermissions();
            }
        }));
        addTab("Roles", roles, roles);
    }

    private void editPermissions() {
        Map<String, Object> row = roles.selected();
        if (row == null) {
            setStatus("Select a role first.");
            return;
        }
        List<String> all = Ui.strings(roles.lastData(), "permissions");
        if (all.isEmpty()) {
            setStatus("The permission list was not loaded. Refresh the roles first.");
            return;
        }
        CodeChooser chooser = new CodeChooser(all.toArray(new String[all.size()]), "Choose at least one permission.");
        chooser.select(codesOf(row.get("permissions")));
        Form f = new Form();
        f.component("permissions", "Permissions of " + Ui.text(row.get("roleCode")), chooser.component(), chooser);
        formAct("Permissions of role " + Ui.text(row.get("roleCode")), f, "admin", "rolePermissionSave",
                args("roleCode", row.get("roleCode")), "Save", new Runnable() {
                    public void run() {
                        roles.search();
                    }
                });
    }

    // ------------------------------------------------------------------ configuration and lookups
    private void buildConfig() {
        config = new ListPanel(app, "admin", "configList", null, null,
                new String[] {"Key", "Value", "Description"},
                new String[] {"configKey", "configValue", "description"}, "No settings.");
        config.addButton(button("Change value", 'C', new Runnable() {
            public void run() {
                changeConfig();
            }
        }));
        config.addButton(button("Lookup value...", 'L', new Runnable() {
            public void run() {
                lookupValue();
            }
        }));
        addTab("Settings", config, config);
    }

    private void changeConfig() {
        Map<String, Object> row = config.selected();
        if (row == null) {
            setStatus("Select a setting first.");
            return;
        }
        Form f = new Form();
        f.text("configValue", "Value for " + Ui.text(row.get("configKey")), true);
        f.set("configValue", row.get("configValue"));
        formAct("Change setting", f, "admin", "configSave", args("configKey", row.get("configKey")), "Save",
                new Runnable() {
                    public void run() {
                        config.search();
                    }
                });
    }

    private void lookupValue() {
        Form f = new Form(2);
        f.text("category", "Category", true);
        f.text("lookupCode", "Code", true);
        f.text("label", "Label", true);
        f.integer("sortOrder", "Sort order", false, 0, 9999);
        f.flag("activeFlag", "Active");
        f.set("activeFlag", "1");
        formAct("Add or change a lookup value", f, "admin", "lookupSave", null, "Save", null);
    }

    // ------------------------------------------------------------------ audit and errors
    private void buildAudit() {
        Form f = new Form(3);
        f.text("username", "User", false);
        f.text("actionCode", "Action", false);
        f.text("entityType", "Record type", false);
        f.text("entityId", "Record id", false);
        f.combo("outcome", "Outcome", false, "SUCCESS", "DENIED", "FAILURE");
        f.date("fromDate", "From", false);
        f.date("toDate", "To", false);
        ListPanel audit = new ListPanel(app, "admin", "auditSearch", f, null,
                new String[] {"Time", "User", "Action", "Record type", "Record id", "Outcome", "Detail",
                    "Correlation id"},
                new String[] {"eventTime", "username", "actionCode", "entityType", "entityId", "outcome", "detail",
                    "correlationId"},
                "No audit entries match these criteria.");
        addTab("Audit", audit, null);
    }

    private void buildErrors() {
        Form f = new Form(3);
        f.date("fromDate", "From", false);
        f.date("toDate", "To", false);
        f.text("source", "Source", false);
        ListPanel errors = new ListPanel(app, "admin", "errorSearch", f, null,
                new String[] {"Time", "Source", "Message", "User", "Correlation id"},
                new String[] {"eventTime", "sourceName", "messageText", "username", "correlationId"},
                "No errors match these criteria.");
        addTab("Errors", errors, null);
    }

    // ------------------------------------------------------------------ jobs
    private void buildJobs() {
        jobs = new ListPanel(app, "admin", "jobs", null, null,
                new String[] {"Job", "Description", "Schedule", "Last run"},
                new String[] {"name", "description", "schedule", "lastRun"}, "No jobs are registered.");
        jobs.setRowsKey("jobs");
        jobHistory = new ListPanel(app, "admin", "jobHistory", null, null,
                new String[] {"Run", "Job", "Started", "Finished", "Status", "Read", "Ok", "Failed", "Message",
                    "By"},
                new String[] {"runId", "jobName", "startedAt", "finishedAt", "statusCode", "itemsRead", "itemsOk",
                    "itemsFailed", "messageText", "triggeredBy"},
                "This job has not run yet.");
        jobHistory.requireParent("Select a job and press History.");
        jobs.addButton(button("History", 'H', new Runnable() {
            public void run() {
                Map<String, Object> row = jobs.selected();
                if (row == null) {
                    setStatus("Select a job first.");
                    return;
                }
                jobHistory.setFixed(args("jobName", row.get("name")));
                jobHistory.search();
            }
        }));
        final JButton[] run = new JButton[1];
        run[0] = button("Run now", 'R', new Runnable() {
            public void run() {
                runJob(run[0]);
            }
        });
        run[0].setEnabled(session().hasPermission("JOB_RUN"));
        jobs.addButton(run[0]);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, jobs, jobHistory);
        split.setResizeWeight(0.5);
        addTab("Jobs", split, jobs);
    }

    private void runJob(JButton trigger) {
        Map<String, Object> row = jobs.selected();
        if (row == null) {
            setStatus("Select a job first.");
            return;
        }
        if (!Ui.confirm(this, "Run job " + Ui.text(row.get("name")) + " now? It runs on the server and may take a "
                + "while.")) {
            return;
        }
        final Object name = row.get("name");
        act("Job " + Ui.text(name), "admin", "jobRun", args("jobName", name), new Runnable() {
            public void run() {
                jobs.search();
                jobHistory.setFixed(args("jobName", name));
                jobHistory.search();
            }
        }, trigger);
    }

    // ------------------------------------------------------------------ system information
    private void buildSystem() {
        system.setEditable(false);
        system.setText("Press Load to read the server information.");
        loadSystem = button("Load", 'L', new Runnable() {
            public void run() {
                call("admin", "sysInfo", args(), new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        system.setText(Detail.render(data));
                        system.setCaretPosition(0);
                        setStatus("System information loaded.");
                    }
                }, loadSystem);
            }
        });
        javax.swing.JPanel p = new javax.swing.JPanel(new BorderLayout(4, 4));
        javax.swing.JPanel bar = new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT));
        bar.add(loadSystem);
        p.add(bar, BorderLayout.NORTH);
        p.add(Ui.scroll(system), BorderLayout.CENTER);
        addTab("System", p, null);
    }
}
