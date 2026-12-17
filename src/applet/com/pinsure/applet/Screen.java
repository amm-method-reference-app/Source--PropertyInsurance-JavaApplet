package com.pinsure.applet;

import java.awt.BorderLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.border.EmptyBorder;

/**
 * Base class of every screen. A screen builds its own content in the CENTER area; the status line at the bottom
 * shows the last server result or error for that screen. Screens never fabricate results: every button calls one
 * API action through {@link #call} and shows what the server returned.
 */
public abstract class Screen extends JPanel {
    private static final long serialVersionUID = 1L;

    protected final PinsureApplet app;
    private final JLabel status = new JLabel(" ");

    protected Screen(PinsureApplet app) {
        super(new BorderLayout(6, 6));
        this.app = app;
        setBorder(new EmptyBorder(8, 8, 8, 8));
        add(status, BorderLayout.SOUTH);
    }

    /** Menu and window title. */
    public abstract String title();

    /** Permission that controls menu visibility; null means any signed-in user. The server still checks it. */
    public String permission() {
        return null;
    }

    /** Menu visibility for the given session. */
    public boolean allowed(Session s) {
        String p = permission();
        return p == null || s.hasPermission(p);
    }

    /** Called each time the screen is shown. Screens load their first data here, never in the constructor. */
    public void onShow() {
    }

    protected final ApiClient api() {
        return app.api();
    }

    protected final Session session() {
        return app.session();
    }

    protected final Lookups lookups() {
        return app.lookups();
    }

    protected final void setStatus(String text) {
        status.setText(text == null || text.length() == 0 ? " " : text);
    }

    /** Sends one API action. The given components are disabled until the response arrives. */
    protected final void call(String module, String action, Map<String, Object> body, Callback cb,
            JComponent... disable) {
        api().submit(module, action, body, cb, disable);
    }

    /** A button whose click runs the given code on the EDT. */
    protected final JButton button(String text, char mnemonic, final Runnable r) {
        JButton b = new JButton(text);
        if (mnemonic != 0) {
            b.setMnemonic(mnemonic);
        }
        b.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                r.run();
            }
        });
        return b;
    }

    /**
     * Sends one action with no form. On success the server's full response is shown in a dialog titled {@code title}
     * and {@code after} runs (typically a reload). Failures go to the applet's error dialog.
     */
    protected final void act(final String title, String module, String action, Map<String, Object> body,
            final Runnable after, JComponent... disable) {
        api().submit(module, action, body, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus(title + ": done.");
                FormDialog.showText(Screen.this, title, Detail.render(data));
                if (after != null) {
                    after.run();
                }
            }
        }, disable);
    }

    /**
     * Opens a dialog for a form and sends it to one action. The dialog closes when the server accepts the input;
     * the server's response is then shown and {@code after} runs.
     */
    protected final void formAct(final String title, Form form, String module, String action,
            Map<String, Object> fixed, String okLabel, final Runnable after) {
        FormDialog.open(app, this, title, form, module, action, fixed, okLabel, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus(title + ": done.");
                FormDialog.showText(Screen.this, title, Detail.render(data));
                if (after != null) {
                    after.run();
                }
            }
        });
    }

    /** The row map of the selected table row, or null with a status message when no row is selected. */
    protected final Map<String, Object> selectedRow(JTable table, RowTableModel model) {
        int r = table.getSelectedRow();
        Map<String, Object> row = r < 0 ? null : model.rowAt(table.convertRowIndexToModel(r));
        if (row == null) {
            setStatus("Select a row in the table first.");
        }
        return row;
    }

    /** Builds a request body from alternating names and values; null values are left out. */
    protected static Map<String, Object> args(Object... kv) {
        return Detail.args(kv);
    }
}
