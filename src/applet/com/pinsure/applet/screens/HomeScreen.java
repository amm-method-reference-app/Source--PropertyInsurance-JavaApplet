package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JTextArea;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Detail;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;

/**
 * Dashboard (dash/get, needs DASHBOARD) and the caller's notifications (notify/list and notify/read, any signed-in
 * user).
 */
public final class HomeScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final JTextArea dashboard = new JTextArea(8, 60);
    private final JButton refresh = new JButton("Refresh dashboard");
    private final NotificationPanel notices;

    public HomeScreen(PinsureApplet app) {
        super(app);
        dashboard.setEditable(false);
        dashboard.setText("Dashboard: not loaded yet.");
        refresh.setMnemonic('R');
        refresh.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                loadDashboard();
            }
        });
        notices = new NotificationPanel(app);
        JPanel top = new JPanel(new BorderLayout(4, 4));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        bar.add(refresh);
        top.add(bar, BorderLayout.NORTH);
        top.add(new javax.swing.JScrollPane(dashboard), BorderLayout.CENTER);
        add(top, BorderLayout.NORTH);
        add(notices, BorderLayout.CENTER);
    }

    @Override
    public String title() {
        return "Home";
    }

    @Override
    public void onShow() {
        notices.refresh();
        loadDashboard();
    }

    private void loadDashboard() {
        if (!session().hasPermission("DASHBOARD")) {
            dashboard.setText("Your role does not include the dashboard.");
            return;
        }
        setStatus("Loading the dashboard...");
        api().submit("dash", "get", Detail.args(), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                dashboard.setText(Detail.render(data));
                dashboard.setCaretPosition(0);
                setStatus("Dashboard loaded.");
            }
        }, refresh);
    }
}
