package com.pinsure.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads modules and jobs by class name. A class that cannot be loaded is not silently ignored: it is listed by
 * {@link #problems()} so startup can refuse to run and a test can assert that nothing is missing.
 */
public final class ModuleRegistry {
    public static final String[] MODULE_CLASSES = {
        "com.pinsure.server.auth.AuthModule",
        "com.pinsure.server.lookup.LookupModule",
        "com.pinsure.server.customer.CustomerModule",
        "com.pinsure.server.customer.PropertyModule",
        "com.pinsure.server.policy.PolicyModule",
        "com.pinsure.server.uw.UwModule",
        "com.pinsure.server.claim.ClaimModule",
        "com.pinsure.server.claim.SubroModule",
        "com.pinsure.server.billing.BillingModule",
        "com.pinsure.server.billing.CommModule",
        "com.pinsure.server.reins.ReinsModule",
        "com.pinsure.server.docs.DocModule",
        "com.pinsure.server.docs.CorrModule",
        "com.pinsure.server.workflow.TaskModule",
        "com.pinsure.server.workflow.NotifyModule",
        "com.pinsure.server.report.ReportModule",
        "com.pinsure.server.admin.AdminModule",
        "com.pinsure.server.dash.DashModule"
    };

    public static final String[] JOB_CLASSES = {
        "com.pinsure.server.jobs.RenewalJob",
        "com.pinsure.server.jobs.ExpirationJob",
        "com.pinsure.server.jobs.FraudScoringJob",
        "com.pinsure.server.jobs.PaymentJob",
        "com.pinsure.server.jobs.ReserveReviewJob",
        "com.pinsure.server.jobs.ReinsuranceJob"
    };

    private final Map<String, Module> modules = new LinkedHashMap<String, Module>();
    private final Map<String, Job> jobs = new LinkedHashMap<String, Job>();
    private final List<String> problems = new ArrayList<String>();

    public ModuleRegistry() {
        for (int i = 0; i < MODULE_CLASSES.length; i++) {
            Object o = instantiate(MODULE_CLASSES[i]);
            if (o instanceof Module) {
                Module m = (Module) o;
                modules.put(m.name(), m);
            } else if (o != null) {
                problems.add(MODULE_CLASSES[i] + " does not implement Module");
            }
        }
        for (int i = 0; i < JOB_CLASSES.length; i++) {
            Object o = instantiate(JOB_CLASSES[i]);
            if (o instanceof Job) {
                Job j = (Job) o;
                jobs.put(j.name(), j);
            } else if (o != null) {
                problems.add(JOB_CLASSES[i] + " does not implement Job");
            }
        }
    }

    private Object instantiate(String className) {
        try {
            return Class.forName(className).newInstance();
        } catch (ClassNotFoundException ex) {
            problems.add("missing class " + className);
        } catch (Exception ex) {
            problems.add("cannot create " + className + ": " + ex);
        }
        return null;
    }

    public Map<String, Module> modules() {
        return modules;
    }

    public Map<String, Job> jobs() {
        return jobs;
    }

    /** Empty when every listed module and job loaded. */
    public List<String> problems() {
        return problems;
    }
}
