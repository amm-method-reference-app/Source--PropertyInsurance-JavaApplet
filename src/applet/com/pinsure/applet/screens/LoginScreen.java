package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Form;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/** auth/login. The password field is wiped as soon as the request is sent and again when the response arrives. */
public final class LoginScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final Form form = new Form();
    private final JTextField username;
    private final JPasswordField password;
    private final JButton signIn = new JButton("Sign in");
    private final JLabel message = new JLabel(" ");

    public LoginScreen(PinsureApplet app) {
        super(app);
        username = form.text("username", "User name", true);
        password = form.password("password", "Password", true);
        signIn.setMnemonic('S');
        signIn.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                submit();
            }
        });
        JPanel box = new JPanel(new BorderLayout(8, 8));
        box.add(new JLabel("Pinsure property insurance - sign in"), BorderLayout.NORTH);
        box.add(form.panel(), BorderLayout.CENTER);
        JPanel south = new JPanel(new BorderLayout());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttons.add(signIn);
        south.add(buttons, BorderLayout.NORTH);
        south.add(message, BorderLayout.SOUTH);
        box.add(south, BorderLayout.SOUTH);
        JPanel center = new JPanel(new java.awt.GridBagLayout());
        center.add(box);
        add(center, BorderLayout.CENTER);
        Ui.defaultButton(form.panel(), signIn);
    }

    @Override
    public String title() {
        return "Sign in";
    }

    /** Shows the login form again, with the reason in the message line, and forgets the typed password. */
    public void reset(String reason) {
        password.setText("");
        form.clearErrors();
        message.setText(reason == null || reason.length() == 0 ? " " : reason);
        username.requestFocusInWindow();
    }

    private void submit() {
        Map<String, Object> values = form.collect();
        if (values == null) {
            message.setText("Enter the user name and the password.");
            return;
        }
        message.setText("Signing in...");
        password.setText("");
        app.api().submit("auth", "login", values, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                message.setText(" ");
                username.setText("");
                app.signedIn(data);
            }

            @Override
            public boolean failed(com.pinsure.applet.ApiFailure f) {
                // Wrong credentials (E_AUTH) and locked accounts (E_LOCKED) are expected outcomes of a sign-in:
                // show the server message here instead of a dialog and keep the login form.
                message.setText(f.getMessage());
                if (!f.getFields().isEmpty()) {
                    form.showFieldErrors(f.getFields());
                }
                return true;
            }
        }, signIn);
    }
}
