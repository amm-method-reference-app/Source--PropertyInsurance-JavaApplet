package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JTabbedPane;

import com.pinsure.applet.Form;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * task/list, task/create, task/complete, task/cancel and the caller's notifications (notify/list, notify/read).
 * The scope ALL is offered only to users who hold ADMIN_USERS or CLAIM_ASSIGN; the server checks it again.
 */
public final class TaskScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel tasks;
    private final NotificationPanel notices;
    private final JButton create;
    private final JButton complete;
    private final JButton cancel;

    public TaskScreen(PinsureApplet app) {
        super(app);
        Form f = new Form(3);
        if (session().hasAnyPermission("ADMIN_USERS", "CLAIM_ASSIGN")) {
            f.combo("scope", "Scope", true, "MINE", "ALL");
        }
        f.combo("status", "Status", false, "OPEN", "DONE", "CANCELLED");
        f.combo("kind", "Kind", false, "TASK", "DIARY");
        tasks = new ListPanel(app, "task", "list", f, null,
                new String[] {"Id", "Kind", "Title", "Due", "Priority", "Status", "Assigned to", "Record", "Record id",
                    "Created by"},
                new String[] {"taskId", "taskKind", "title", "dueDate", "priority", "statusCode", "assignedTo",
                    "entityType", "entityId", "createdBy"},
                "No tasks match these criteria.");
        create = button("New task", 'N', new Runnable() {
            public void run() {
                newTask();
            }
        });
        complete = button("Complete", 'C', new Runnable() {
            public void run() {
                change("complete", "Complete task", "complete");
            }
        });
        cancel = button("Cancel task", 'L', new Runnable() {
            public void run() {
                change("cancel", "Cancel task", "cancel");
            }
        });
        tasks.addButton(create);
        tasks.addButton(complete);
        tasks.addButton(cancel);
        notices = new NotificationPanel(app);

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Tasks and diary", tasks);
        tabs.addTab("Notifications", notices);
        add(tabs, BorderLayout.CENTER);
    }

    @Override
    public String title() {
        return "Tasks";
    }

    @Override
    public String permission() {
        return "TASK_USE";
    }

    @Override
    public void onShow() {
        tasks.search();
        notices.refresh();
    }

    private Runnable reload() {
        return new Runnable() {
            public void run() {
                tasks.search();
            }
        };
    }

    private void newTask() {
        Form f = new Form(2);
        f.combo("taskKind", "Kind", true, "TASK", "DIARY");
        f.text("title", "Title", true);
        f.text("assignedTo", "Assign to (username)", true);
        f.set("assignedTo", session().username());
        f.date("dueDate", "Due", true);
        f.combo("priority", "Priority", true, "LOW", "NORMAL", "HIGH");
        f.set("priority", "NORMAL");
        f.combo("entityType", "Record type", false, "CUSTOMER", "POLICY", "CLAIM");
        f.integer("entityId", "Record id", false, 1, Integer.MAX_VALUE);
        f.area("description", "Description", false);
        formAct("New task", f, "task", "create", null, "Create", reload());
    }

    private void change(String action, String title, String verb) {
        Map<String, Object> row = tasks.selected();
        if (row == null) {
            setStatus("Select a task first.");
            return;
        }
        if (!Ui.confirm(this, "Do you want to " + verb + " task " + Ui.text(row.get("taskId")) + " ("
                + Ui.text(row.get("title")) + ")?")) {
            return;
        }
        act(title, "task", action, args("taskId", row.get("taskId")), reload(), complete, cancel);
    }
}
