package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Form;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/** auth/changePassword. Shown first when the account must change its password. */
public final class ChangePasswordScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final Form form = new Form();
    private final JPasswordField oldPassword;
    private final JPasswordField newPassword;
    private final JPasswordField confirm;
    private final JButton change = new JButton("Change password");
    private final JLabel info = new JLabel(" ");

    public ChangePasswordScreen(PinsureApplet app) {
        super(app);
        oldPassword = form.password("oldPassword", "Current password", true);
        newPassword = form.password("newPassword", "New password", true);
        confirm = new JPasswordField(16);
        form.component("Repeat the new password", confirm);
        change.setMnemonic('C');
        change.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                submit();
            }
        });
        JPanel box = new JPanel(new BorderLayout(8, 8));
        box.add(new JLabel("Change password"), BorderLayout.NORTH);
        box.add(form.panel(), BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttons.add(change);
        JPanel south = new JPanel(new BorderLayout());
        south.add(buttons, BorderLayout.NORTH);
        south.add(info, BorderLayout.SOUTH);
        box.add(south, BorderLayout.SOUTH);
        JPanel center = new JPanel(new java.awt.GridBagLayout());
        center.add(box);
        add(center, BorderLayout.CENTER);
        Ui.defaultButton(form.panel(), change);
    }

    @Override
    public String title() {
        return "Change password";
    }

    @Override
    public void onShow() {
        wipe();
        info.setText(app.session().mustChangePassword()
                ? "You must choose a new password before you can use the system." : " ");
    }

    private void wipe() {
        oldPassword.setText("");
        newPassword.setText("");
        confirm.setText("");
        form.clearErrors();
    }

    private void submit() {
        Map<String, Object> values = form.collect();
        if (values == null) {
            info.setText("Please correct the marked fields.");
            return;
        }
        if (!new String(confirm.getPassword()).equals(values.get("newPassword"))) {
            info.setText("The two new passwords are not the same.");
            return;
        }
        info.setText("Changing...");
        final boolean wasForced = app.session().mustChangePassword();
        wipe();
        app.api().submit("auth", "changePassword", values, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                info.setText("Password changed.");
                if (wasForced) {
                    app.passwordChanged();
                } else {
                    Ui.info(ChangePasswordScreen.this, "Change password",
                            "The password was changed. Other sessions of this user were ended.");
                }
            }

            @Override
            public boolean failed(com.pinsure.applet.ApiFailure f) {
                info.setText(f.getMessage());
                if (!f.getFields().isEmpty()) {
                    form.showFieldErrors(f.getFields());
                    return true;
                }
                return false;
            }
        }, change);
    }
}
