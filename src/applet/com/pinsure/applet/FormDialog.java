package com.pinsure.applet;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dialog;
import java.awt.FlowLayout;
import java.awt.Frame;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.pinsure.common.ApiProtocol;

/**
 * Modal dialog that collects a {@link Form} and sends it to one API action. The dialog stays open when the server
 * rejects the input (field errors are shown next to the fields) and closes only when the server accepted it.
 */
public final class FormDialog {
    private FormDialog() {
    }

    private static JDialog newDialog(Component parent, String title) {
        Window w = parent == null ? null : SwingUtilities.getWindowAncestor(parent);
        if (w instanceof Frame) {
            return new JDialog((Frame) w, title, true);
        }
        if (w instanceof Dialog) {
            return new JDialog((Dialog) w, title, true);
        }
        return new JDialog((Frame) null, title, true);
    }

    /**
     * Opens the dialog.
     *
     * @param fixed   values always sent with the form values (for example the id of the selected row); may be null
     * @param okLabel text of the submit button
     * @param onDone  runs on the EDT with the response data after the server accepted the request
     */
    public static void open(PinsureApplet app, Component parent, String title, Form form, String module,
            String action, Map<String, Object> fixed, String okLabel, Callback onDone) {
        open(app, parent, title, form, module, action, fixed, okLabel, false, onDone);
    }

    /**
     * As {@link #open(PinsureApplet, Component, String, Form, String, String, Map, String, Callback)}. When
     * {@code offerForce} is true and the server answers E_DUPLICATE, the user is asked whether to create the record
     * anyway; a yes resends the same values with {@code force=true}.
     */
    public static void open(final PinsureApplet app, Component parent, String title, final Form form,
            final String module, final String action, final Map<String, Object> fixed, String okLabel,
            final boolean offerForce, final Callback onDone) {
        final JDialog dialog = newDialog(parent, title);
        final JLabel status = new JLabel(" ");
        final JButton ok = new JButton(okLabel);
        final JButton cancel = new JButton("Cancel");
        ok.setMnemonic(okLabel.charAt(0));

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(ok);
        buttons.add(cancel);
        JPanel south = new JPanel(new BorderLayout());
        south.add(status, BorderLayout.NORTH);
        south.add(buttons, BorderLayout.SOUTH);

        JPanel content = new JPanel(new BorderLayout(6, 6));
        content.setBorder(new EmptyBorder(10, 10, 10, 10));
        content.add(form.panel(), BorderLayout.CENTER);
        content.add(south, BorderLayout.SOUTH);
        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(ok);

        cancel.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                dialog.dispose();
            }
        });
        ok.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                Map<String, Object> values = form.collect();
                if (values == null) {
                    status.setText("Please correct the marked fields.");
                    return;
                }
                if (fixed != null) {
                    values.putAll(fixed);
                }
                send(app, dialog, form, module, action, values, status, ok, cancel, offerForce, onDone);
            }
        });
        dialog.pack();
        dialog.setLocationRelativeTo(parent);
        dialog.setVisible(true);
    }

    private static void send(final PinsureApplet app, final JDialog dialog, final Form form, final String module,
            final String action, final Map<String, Object> values, final JLabel status, final JButton ok,
            final JButton cancel, final boolean offerForce, final Callback onDone) {
        status.setText("Sending...");
        app.api().submit(module, action, values, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                dialog.dispose();
                if (onDone != null) {
                    onDone.success(data);
                }
            }

            @Override
            public boolean failed(ApiFailure f) {
                if (offerForce && ApiProtocol.E_DUPLICATE.equals(f.getCode())
                        && !Boolean.TRUE.equals(values.get("force"))) {
                    status.setText(" ");
                    if (Ui.confirm(dialog, f.getMessage() + "\n\nCreate the record anyway?")) {
                        Map<String, Object> again = new LinkedHashMap<String, Object>(values);
                        again.put("force", Boolean.TRUE);
                        send(app, dialog, form, module, action, again, status, ok, cancel, offerForce, onDone);
                    } else {
                        status.setText("Not created. Change the details or cancel.");
                    }
                    return true;
                }
                status.setText(f.getMessage());
                if (!f.getFields().isEmpty()) {
                    form.showFieldErrors(f.getFields());
                    return true;
                }
                // Other failures are shown by the applet; the dialog stays open so the user can retry.
                return false;
            }
        }, ok, cancel);
    }

    /** Shows read-only text (a server result) in a modal dialog with a Close button. */
    public static void showText(Component parent, String title, String text) {
        final JDialog dialog = newDialog(parent, title);
        JTextArea area = new JTextArea(text, 22, 70);
        area.setEditable(false);
        area.setCaretPosition(0);
        JButton close = new JButton("Close");
        close.setMnemonic('C');
        close.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                dialog.dispose();
            }
        });
        JPanel south = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        south.add(close);
        JPanel content = new JPanel(new BorderLayout(6, 6));
        content.setBorder(new EmptyBorder(10, 10, 10, 10));
        content.add(new JScrollPane(area), BorderLayout.CENTER);
        content.add(south, BorderLayout.SOUTH);
        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(close);
        dialog.pack();
        dialog.setLocationRelativeTo(parent);
        dialog.setVisible(true);
    }
}
