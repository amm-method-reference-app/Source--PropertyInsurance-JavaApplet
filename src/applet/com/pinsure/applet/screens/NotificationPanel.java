package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.util.Map;

import javax.swing.JButton;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Form;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * The caller's notifications: notify/list (own rows only, optionally unread only) and notify/read (one notification
 * or all of them). Used by the home screen and the task screen; it is not a menu item.
 */
final class NotificationPanel extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel list;
    private final JButton markOne;
    private final JButton markAll;

    NotificationPanel(PinsureApplet app) {
        super(app);
        Form f = new Form(2);
        f.check("unreadOnly", "Unread only");
        list = new ListPanel(app, "notify", "list", f, null,
                new String[] {"Date", "Subject", "Message", "Read"},
                new String[] {"createdAt", "subjectText", "bodyText", "readFlag"}, "No notifications.");
        markOne = button("Mark read", 'M', new Runnable() {
            public void run() {
                Map<String, Object> row = list.selected();
                if (row == null) {
                    setStatus("Select a notification first.");
                    return;
                }
                markRead(args("notificationId", row.get("notificationId")), markOne);
            }
        });
        markAll = button("Mark all read", 'A', new Runnable() {
            public void run() {
                markRead(args("all", Boolean.TRUE), markAll);
            }
        });
        list.addButton(markOne);
        list.addButton(markAll);
        add(list, BorderLayout.CENTER);
    }

    @Override
    public String title() {
        return "Notifications";
    }

    /** Loads the list from the server. */
    void refresh() {
        list.search();
    }

    private void markRead(Map<String, Object> body, JButton trigger) {
        call("notify", "read", body, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus(Ui.text(data.get("updated")) + " notification(s) marked read.");
                list.search();
            }
        }, trigger);
    }
}
