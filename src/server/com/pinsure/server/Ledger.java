package com.pinsure.server;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

/**
 * General ledger postings. The amount is signed from the company's point of view as documented in
 * docs/api-contract.md: PREMIUM_BILLED, PAYMENT, LATE_FEE, RECOVERY and CESSION are positive amounts, and the
 * reversing entry types (PAYMENT_RETURN, REFUND, CLAIM_VOID) are posted as positive amounts of their own type.
 */
public final class Ledger {
    public static final String PREMIUM_BILLED = "PREMIUM_BILLED";
    public static final String PAYMENT = "PAYMENT";
    public static final String PAYMENT_RETURN = "PAYMENT_RETURN";
    public static final String REFUND = "REFUND";
    public static final String LATE_FEE = "LATE_FEE";
    public static final String CLAIM_PAYMENT = "CLAIM_PAYMENT";
    public static final String CLAIM_VOID = "CLAIM_VOID";
    public static final String RECOVERY = "RECOVERY";
    public static final String COMMISSION = "COMMISSION";
    public static final String CESSION = "CESSION";

    private Ledger() {
    }

    public static void post(Connection c, Timestamp time, String entryType, Integer policyId, Integer claimId,
            BigDecimal amount, String refNo, String user) throws SQLException {
        Sql.update(c, "INSERT INTO LEDGER_ENTRY (ENTRY_TIME, ENTRY_TYPE, POLICY_ID, CLAIM_ID, AMOUNT, REF_NO, "
                + "CREATED_BY) VALUES (?,?,?,?,?,?,?)", time, entryType, policyId, claimId, amount, refNo, user);
    }

    /** Sum of one entry type for a policy (zero when none). */
    public static BigDecimal sumForPolicy(Connection c, int policyId, String entryType) throws SQLException {
        Object v = Sql.scalar(c, "SELECT SUM(AMOUNT) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = ?",
                Integer.valueOf(policyId), entryType);
        return v == null ? new BigDecimal("0.00") : (BigDecimal) v;
    }
}
