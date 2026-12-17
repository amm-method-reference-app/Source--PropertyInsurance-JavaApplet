package com.pinsure.applet;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.FlowLayout;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.swing.JApplet;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EtchedBorder;

import com.pinsure.applet.screens.AdminScreen;
import com.pinsure.applet.screens.BillingScreen;
import com.pinsure.applet.screens.ChangePasswordScreen;
import com.pinsure.applet.screens.ClaimScreen;
import com.pinsure.applet.screens.CommissionScreen;
import com.pinsure.applet.screens.CustomerScreen;
import com.pinsure.applet.screens.DocumentScreen;
import com.pinsure.applet.screens.HomeScreen;
import com.pinsure.applet.screens.LoginScreen;
import com.pinsure.applet.screens.PolicyScreen;
import com.pinsure.applet.screens.ReinsuranceScreen;
import com.pinsure.applet.screens.ReportScreen;
import com.pinsure.applet.screens.TaskScreen;
import com.pinsure.applet.screens.UnderwritingScreen;
import com.pinsure.common.ApiProtocol;

/**
 * Applet entry point: card layout of screens, navigation menu and a status bar (signed-in user, idle time, server
 * reachability). It extends JApplet (a java.applet.Applet) because the menu bar needs a root pane.
 * The session token lives only in {@link Session}, in memory.
 */
public class PinsureApplet extends JApplet implements ClientListener {
    private static final long serialVersionUID = 1L;
    private static final String LOGIN_CARD = "login";

    private ApiClient api;
    private final Session session = new Session();
    private Lookups lookups;

    private final CardLayout cardLayout = new CardLayout();
    private final JPanel cards = new JPanel(cardLayout);
    private final JLabel userLabel = new JLabel("Not signed in");
    private final JLabel idleLabel = new JLabel(" ");
    private final JLabel busyLabel = new JLabel(" ");
    private final JLabel serverLabel = new JLabel("Server: not contacted yet");
    private final List<Screen> screens = new ArrayList<Screen>();
    private LoginScreen loginScreen;
    private Screen current;
    private Timer idleTimer;
    private int busyDepth;

    @Override
    public void init() {
        try {
            SwingUtilities.invokeAndWait(new Runnable() {
                public void run() {
                    build();
                }
            });
        } catch (Exception ex) {
            // The applet viewer shows the console; the user sees an empty applet only if the EDT itself failed.
            System.err.println("Pinsure applet could not start: " + ex);
        }
    }

    @Override
    public void start() {
        if (idleTimer != null) {
            idleTimer.start();
        }
    }

    @Override
    public void stop() {
        if (idleTimer != null) {
            idleTimer.stop();
        }
    }

    @Override
    public void destroy() {
        endSessionQuietly();
    }

    // ------------------------------------------------------------------ construction
    private void build() {
        setLayout(new BorderLayout());
        URL base = getCodeBase();
        try {
            api = new ApiClient(ApiClient.baseUrlFor(base), session);
        } catch (IllegalArgumentException ex) {
            add(new JLabel("This applet must be opened from the Pinsure server over http (" + ex.getMessage() + ")."),
                    BorderLayout.CENTER);
            return;
        }
        api.setListener(this);
        lookups = new Lookups(api);

        JPanel status = new JPanel(new FlowLayout(FlowLayout.LEFT, 18, 2));
        status.setBorder(new EtchedBorder());
        status.add(userLabel);
        status.add(idleLabel);
        status.add(serverLabel);
        status.add(busyLabel);
        add(cards, BorderLayout.CENTER);
        add(status, BorderLayout.SOUTH);

        loginScreen = new LoginScreen(this);
        cards.add(loginScreen, LOGIN_CARD);
        showLogin(null);

        idleTimer = new Timer(30000, new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                checkIdle();
            }
        });
        idleTimer.setInitialDelay(30000);
    }

    // ------------------------------------------------------------------ accessors for screens
    public ApiClient api() {
        return api;
    }

    public Session session() {
        return session;
    }

    public Lookups lookups() {
        return lookups;
    }

    // ------------------------------------------------------------------ sign in and out
    /** Called by the login screen with the auth/login data. Builds the menu and the screens for this user. */
    public void signedIn(Map<String, Object> data) {
        Object token = data.get("token");
        Object idle = data.get("idleMinutes");
        Map<String, Object> user = Ui.map(data, "user");
        int idleMinutes = idle instanceof Number ? ((Number) idle).intValue() : 0;
        session.start(token == null ? null : String.valueOf(token), idleMinutes, user, System.currentTimeMillis());
        lookups = new Lookups(api);
        buildScreens();
        updateUserLabel();
        if (session.mustChangePassword()) {
            show(findScreen(ChangePasswordScreen.class));
        } else {
            Screen first = findScreen(HomeScreen.class);
            show(first != null && first.allowed(session) ? first : firstAllowed());
        }
    }

    /** Called after auth/changePassword succeeded: refresh the user from the server, then open the home screen. */
    public void passwordChanged() {
        api.submit("auth", "me", Detail.args(), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                Object idle = data.get("idleMinutes");
                session.updateUser(Ui.map(data, "user"), idle instanceof Number ? ((Number) idle).intValue() : 0,
                        System.currentTimeMillis());
                buildScreens();
                updateUserLabel();
                Screen home = findScreen(HomeScreen.class);
                show(home != null && home.allowed(session) ? home : firstAllowed());
            }
        });
    }

    /** Signs out through auth/logout. The token is dropped whether or not the server could be told. */
    public void signOut() {
        api.submit("auth", "logout", Detail.args(), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                session.clear();
                showLogin("You have been signed out.");
            }

            @Override
            public boolean failed(ApiFailure f) {
                session.clear();
                showLogin("Signed out on this computer. The server could not confirm it: " + f.getMessage());
                return true;
            }
        });
    }

    private void endSessionQuietly() {
        if (idleTimer != null) {
            idleTimer.stop();
        }
        final String token = session.token();
        if (token != null && api != null) {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try {
                        api.call("auth", "logout", Detail.args());
                    } catch (RuntimeException ex) {
                        // The server expires the session by itself; nothing more to do while closing.
                    }
                }
            }, "pinsure-logout");
            t.setDaemon(true);
            t.start();
            try {
                t.join(3000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        session.clear();
    }

    private void showLogin(String message) {
        for (int i = 0; i < screens.size(); i++) {
            cards.remove(screens.get(i));
        }
        screens.clear();
        current = null;
        setJMenuBar(null);
        updateUserLabel();
        loginScreen.reset(message);
        cardLayout.show(cards, LOGIN_CARD);
        validate();
        repaint();
    }

    // ------------------------------------------------------------------ screens and menu
    private void buildScreens() {
        for (int i = 0; i < screens.size(); i++) {
            cards.remove(screens.get(i));
        }
        screens.clear();
        screens.add(new HomeScreen(this));
        screens.add(new CustomerScreen(this));
        screens.add(new PolicyScreen(this));
        screens.add(new UnderwritingScreen(this));
        screens.add(new ClaimScreen(this));
        screens.add(new BillingScreen(this));
        screens.add(new CommissionScreen(this));
        screens.add(new ReinsuranceScreen(this));
        screens.add(new DocumentScreen(this));
        screens.add(new TaskScreen(this));
        screens.add(new ReportScreen(this));
        screens.add(new AdminScreen(this));
        screens.add(new ChangePasswordScreen(this));
        for (int i = 0; i < screens.size(); i++) {
            cards.add(screens.get(i), screens.get(i).getClass().getName());
        }
        setJMenuBar(buildMenu());
        validate();
    }

    private JMenuBar buildMenu() {
        JMenuBar bar = new JMenuBar();
        boolean locked = session.mustChangePassword();

        JMenu file = new JMenu("File");
        file.setMnemonic(KeyEvent.VK_F);
        addItem(file, HomeScreen.class, KeyEvent.VK_H, locked);
        addItem(file, ChangePasswordScreen.class, KeyEvent.VK_P, false);
        JMenuItem out = new JMenuItem("Sign out");
        out.setMnemonic(KeyEvent.VK_S);
        out.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                signOut();
            }
        });
        file.add(out);
        bar.add(file);

        JMenu business = new JMenu("Policies");
        business.setMnemonic(KeyEvent.VK_O);
        addItem(business, CustomerScreen.class, KeyEvent.VK_C, locked);
        addItem(business, PolicyScreen.class, KeyEvent.VK_P, locked);
        addItem(business, UnderwritingScreen.class, KeyEvent.VK_U, locked);
        bar.add(business);

        JMenu claims = new JMenu("Claims");
        claims.setMnemonic(KeyEvent.VK_L);
        addItem(claims, ClaimScreen.class, KeyEvent.VK_C, locked);
        bar.add(claims);

        JMenu finance = new JMenu("Finance");
        finance.setMnemonic(KeyEvent.VK_I);
        addItem(finance, BillingScreen.class, KeyEvent.VK_B, locked);
        addItem(finance, CommissionScreen.class, KeyEvent.VK_C, locked);
        addItem(finance, ReinsuranceScreen.class, KeyEvent.VK_R, locked);
        bar.add(finance);

        JMenu work = new JMenu("Work");
        work.setMnemonic(KeyEvent.VK_W);
        addItem(work, DocumentScreen.class, KeyEvent.VK_D, locked);
        addItem(work, TaskScreen.class, KeyEvent.VK_T, locked);
        addItem(work, ReportScreen.class, KeyEvent.VK_R, locked);
        bar.add(work);

        JMenu admin = new JMenu("Admin");
        admin.setMnemonic(KeyEvent.VK_A);
        addItem(admin, AdminScreen.class, KeyEvent.VK_A, locked);
        bar.add(admin);

        // A menu with no visible item (the user holds none of its permissions) is not shown.
        for (int i = bar.getMenuCount() - 1; i >= 0; i--) {
            if (bar.getMenu(i).getItemCount() == 0) {
                bar.remove(i);
            }
        }
        return bar;
    }

    private void addItem(JMenu menu, Class<? extends Screen> type, int mnemonic, boolean lockedOut) {
        final Screen s = findScreen(type);
        if (s == null || !s.allowed(session) || lockedOut) {
            return;
        }
        JMenuItem item = new JMenuItem(s.title());
        item.setMnemonic(mnemonic);
        item.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                show(s);
            }
        });
        menu.add(item);
    }

    private Screen findScreen(Class<? extends Screen> type) {
        for (int i = 0; i < screens.size(); i++) {
            if (type.isInstance(screens.get(i))) {
                return screens.get(i);
            }
        }
        return null;
    }

    private Screen firstAllowed() {
        for (int i = 0; i < screens.size(); i++) {
            Screen s = screens.get(i);
            if (s.allowed(session) && !(s instanceof ChangePasswordScreen)) {
                return s;
            }
        }
        return findScreen(ChangePasswordScreen.class);
    }

    private void show(Screen s) {
        if (s == null) {
            return;
        }
        current = s;
        cardLayout.show(cards, s.getClass().getName());
        s.onShow();
    }

    // ------------------------------------------------------------------ status bar
    private void updateUserLabel() {
        if (session.isSignedIn()) {
            userLabel.setText("Signed in: " + session.displayName() + " (" + session.username() + ")");
            idleLabel.setText("Idle: 0 of " + session.idleMinutes() + " min");
        } else {
            userLabel.setText("Not signed in");
            idleLabel.setText(" ");
        }
    }

    private void checkIdle() {
        if (!session.isSignedIn()) {
            return;
        }
        long idle = session.idleMinutesElapsed(System.currentTimeMillis());
        idleLabel.setText("Idle: " + idle + " of " + session.idleMinutes() + " min");
        if (idle >= session.idleMinutes()) {
            session.clear();
            showLogin("Your session timed out after " + idle + " idle minutes. Please sign in again.");
        }
    }

    // ------------------------------------------------------------------ ClientListener (all on the EDT)
    public void busyChanged(boolean busy) {
        busyLabel.setText(busy ? "Working..." : " ");
        setCursor(busy ? Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR) : Cursor.getDefaultCursor());
    }

    public void reachabilityChanged(boolean reachable) {
        serverLabel.setText(reachable ? "Server: reachable" : "Server: NOT reachable");
        if (session.isSignedIn()) {
            idleLabel.setText("Idle: 0 of " + session.idleMinutes() + " min");
        }
    }

    public void sessionEnded(String message) {
        showLogin(message);
    }

    public void showFailure(ApiFailure f) {
        Component parent = activeWindow();
        JOptionPane.showMessageDialog(parent, f.getMessage() + codeSuffix(f), titleFor(f.getCode()),
                JOptionPane.ERROR_MESSAGE);
    }

    private Component activeWindow() {
        Window w = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
        return w != null ? w : this;
    }

    private static String codeSuffix(ApiFailure f) {
        String c = f.getCode();
        if (ApiFailure.E_NETWORK.equals(c) || ApiFailure.E_BAD_RESPONSE.equals(c)) {
            return "";
        }
        return "\n(" + c + ")";
    }

    static String titleFor(String code) {
        if (ApiProtocol.E_DENIED.equals(code)) {
            return "Not permitted";
        }
        if (ApiProtocol.E_LOCKED.equals(code)) {
            return "Account locked";
        }
        if (ApiProtocol.E_VALIDATION.equals(code)) {
            return "Please check the input";
        }
        if (ApiProtocol.E_NOT_FOUND.equals(code)) {
            return "Not found";
        }
        if (ApiProtocol.E_CONFLICT.equals(code)) {
            return "Changed by someone else";
        }
        if (ApiProtocol.E_DUPLICATE.equals(code)) {
            return "Duplicate";
        }
        if (ApiProtocol.E_STATE.equals(code) || ApiProtocol.E_LIMIT.equals(code)
                || ApiProtocol.E_MORATORIUM.equals(code)) {
            return "Not allowed now";
        }
        if (ApiProtocol.E_INTERNAL.equals(code)) {
            return "Server error";
        }
        if (ApiFailure.E_NETWORK.equals(code)) {
            return "Server not reachable";
        }
        return "Pinsure";
    }
}
