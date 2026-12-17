package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.util.Map;

import javax.swing.JComboBox;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Detail;
import com.pinsure.applet.Form;
import com.pinsure.applet.FormDialog;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * customer/search, customer/get, customer/create, customer/update, customer/deactivate, property/list,
 * property/create, property/update.
 */
public final class CustomerScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel search;
    private final ListPanel properties;
    private final JTextArea detail = new JTextArea(10, 50);
    private Map<String, Object> customer;

    public CustomerScreen(PinsureApplet app) {
        super(app);
        Form criteria = new Form(3);
        criteria.text("lastName", "Last name", false);
        criteria.text("firstName", "First name", false);
        criteria.text("customerNo", "Customer no", false);
        criteria.text("postalCode", "Postal code", false);
        criteria.text("email", "Email", false);
        search = new ListPanel(app, "customer", "search", criteria, null,
                new String[] {"Customer no", "Last name", "First name", "City", "State", "Postal", "Risk tier", "Status"},
                new String[] {"customerNo", "lastName", "firstName", "city", "stateCode", "postalCode", "riskTier",
                    "statusCode"},
                "No customers match these criteria.");
        search.addButton(button("Open", 'O', new Runnable() {
            public void run() {
                open();
            }
        }));
        search.addButton(button("New customer", 'N', new Runnable() {
            public void run() {
                create();
            }
        }));
        search.addButton(button("Edit", 'E', new Runnable() {
            public void run() {
                edit();
            }
        }));
        search.addButton(button("Deactivate", 'D', new Runnable() {
            public void run() {
                deactivate();
            }
        }));

        properties = new ListPanel(app, "property", "list", null, null,
                new String[] {"Id", "Address", "City", "State", "Type", "Year", "Construction", "Replacement value"},
                new String[] {"propertyId", "addressLine1", "city", "stateCode", "propertyType", "yearBuilt",
                    "constructionType", "replacementValue"},
                "This customer has no properties.");
        properties.requireParent("Open a customer to list the properties.");
        properties.addButton(button("Add property", 'A', new Runnable() {
            public void run() {
                propertyDialog(null);
            }
        }));
        properties.addButton(button("Edit property", 'P', new Runnable() {
            public void run() {
                Map<String, Object> p = properties.selected();
                if (p == null) {
                    setStatus("Select a property first.");
                } else {
                    propertyDialog(p);
                }
            }
        }));
        detail.setEditable(false);
        detail.setText("Open a customer to see the details, policies and history.");

        JSplitPane lower = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, Ui.scroll(detail), properties);
        lower.setResizeWeight(0.45);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, search, lower);
        split.setResizeWeight(0.5);
        add(split, BorderLayout.CENTER);
    }

    @Override
    public String title() {
        return "Customers";
    }

    @Override
    public String permission() {
        return "CUSTOMER_VIEW";
    }

    private Integer selectedId() {
        Map<String, Object> row = search.selected();
        if (row == null) {
            setStatus("Select a customer in the result list first.");
            return null;
        }
        return Integer.valueOf(Ui.text(row.get("customerId")));
    }

    private void open() {
        Integer id = selectedId();
        if (id == null) {
            return;
        }
        load(id);
    }

    private void load(final Integer id) {
        setStatus("Loading customer...");
        call("customer", "get", args("customerId", id), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                customer = Ui.map(data, "customer");
                detail.setText(Detail.render(data));
                detail.setCaretPosition(0);
                setStatus("Customer " + Ui.text(customer.get("customerNo")) + " loaded.");
                loadProperties();
            }
        });
    }

    private void loadProperties() {
        if (customer == null) {
            return;
        }
        properties.clear();
        properties.setFixed(args("customerId", customer.get("customerId")));
        properties.search();
    }

    private Form customerForm() {
        Form f = new Form(2);
        f.text("firstName", "First name", true);
        f.text("lastName", "Last name", true);
        f.date("dateOfBirth", "Date of birth", true);
        f.integer("creditScore", "Credit score", true, 300, 850);
        f.text("addressLine1", "Address line 1", true);
        f.text("addressLine2", "Address line 2", false);
        f.text("city", "City", true);
        JComboBox state = f.combo("stateCode", "State", true, new JComboBox());
        lookups().states(state, false);
        f.text("postalCode", "Postal code", true);
        f.text("email", "Email", false);
        f.text("phone", "Phone", false);
        return f;
    }

    private void create() {
        FormDialog.open(app, this, "New customer", customerForm(), "customer", "create", null, "Create", true,
                new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        Map<String, Object> c = Ui.map(data, "customer");
                        setStatus("Customer " + Ui.text(c.get("customerNo")) + " created.");
                        FormDialog.showText(CustomerScreen.this, "Customer created", Detail.render(data));
                        load(Integer.valueOf(Ui.text(c.get("customerId"))));
                    }
                });
    }

    private void edit() {
        if (customer == null) {
            setStatus("Open a customer first.");
            return;
        }
        Form f = customerForm();
        f.fillFrom(customer);
        FormDialog.open(app, this, "Edit customer", f, "customer", "update",
                args("customerId", customer.get("customerId"), "rowVersion", customer.get("rowVersion")),
                "Save", new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        setStatus("Customer saved.");
                        load(Integer.valueOf(Ui.text(Ui.map(data, "customer").get("customerId"))));
                    }
                });
    }

    private void deactivate() {
        if (customer == null) {
            setStatus("Open a customer first.");
            return;
        }
        if (!Ui.confirm(this, "Deactivate customer " + Ui.text(customer.get("customerNo")) + "?")) {
            return;
        }
        final Object id = customer.get("customerId");
        act("Deactivate customer", "customer", "deactivate",
                args("customerId", id, "rowVersion", customer.get("rowVersion")), new Runnable() {
                    public void run() {
                        load(Integer.valueOf(Ui.text(id)));
                    }
                });
    }

    private void propertyDialog(Map<String, Object> existing) {
        if (customer == null) {
            setStatus("Open a customer first.");
            return;
        }
        Form f = new Form(2);
        f.text("addressLine1", "Address line 1", true);
        f.text("city", "City", true);
        JComboBox state = f.combo("stateCode", "State", true, new JComboBox());
        lookups().states(state, false);
        f.text("postalCode", "Postal code", true);
        JComboBox type = f.combo("propertyType", "Property type", true, new JComboBox());
        lookups().category(type, "PROPERTY_TYPE", false);
        f.integer("yearBuilt", "Year built", true, 1800, 2100);
        f.integer("squareFeet", "Square feet", true, 1, Integer.MAX_VALUE);
        f.integer("stories", "Stories", true, 1, 6);
        JComboBox cons = f.combo("constructionType", "Construction", true, new JComboBox());
        lookups().category(cons, "CONSTRUCTION", false);
        JComboBox roof = f.combo("roofType", "Roof type", true, new JComboBox());
        lookups().category(roof, "ROOF_TYPE", false);
        f.integer("roofYear", "Roof year", true, 1800, 2100);
        f.integer("protectionClass", "Protection class", true, 1, 10);
        JComboBox dev = f.combo("protectiveDevices", "Protective devices", true, new JComboBox());
        lookups().category(dev, "DEVICES", false);
        f.text("territoryCode", "Territory code", true);
        f.money("replacementValue", "Replacement value", true);
        f.integer("priorClaims5yr", "Prior claims (5 yr)", false, 0, 99);
        Runnable reload = new Runnable() {
            public void run() {
                loadProperties();
            }
        };
        if (existing == null) {
            formAct("Add property", f, "property", "create", args("customerId", customer.get("customerId")),
                    "Add", reload);
        } else {
            f.fillFrom(existing);
            formAct("Edit property", f, "property", "update", args("propertyId", existing.get("propertyId")),
                    "Save", reload);
        }
    }
}
