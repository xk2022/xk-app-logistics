package com.xksystem.logistics.tms.driver.photo;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Informational minimum-calendar-period review only. The caller supplies the
 * closure date; this class never invents a closure event or a customer timezone.
 * Calendar rounding, legal hold, named deletion approval and backup lifecycle
 * still require formal approval. There is no automatic deletion capability.
 */
public final class DriverPhotoRetention {
    public enum LegalHold { UNKNOWN, ACTIVE, CLEAR }
    public enum Reason {
        NO_CLOSURE_DATE, MINIMUM_PERIOD_NOT_ELAPSED, LEGAL_HOLD_UNKNOWN, LEGAL_HOLD_ACTIVE,
        BACKUP_LIFECYCLE_UNAPPROVED, DELETION_APPROVAL_MISSING,
        FORMAL_CALENDAR_POLICY_UNAPPROVED, AUTOMATIC_DELETION_NOT_AVAILABLE
    }
    public record Decision(LocalDate earliestReviewDate, boolean minimumPeriodElapsed,
                           boolean deletionAllowed, Set<Reason> reasons) {
        public Decision {
            if (deletionAllowed) throw new IllegalArgumentException("Photo deletion is not available");
            reasons = Set.copyOf(reasons);
        }
    }

    private DriverPhotoRetention() {}

    public static Decision review(LocalDate closureDate, LocalDate today, LegalHold legalHold,
            boolean backupLifecycleApproved, boolean deletionApproved) {
        Objects.requireNonNull(today);
        Objects.requireNonNull(legalHold);
        var reasons = new LinkedHashSet<Reason>();
        LocalDate earliest = closureDate == null ? null : closureDate.plusYears(3);
        boolean elapsed = earliest != null && !today.isBefore(earliest);
        if (closureDate == null) reasons.add(Reason.NO_CLOSURE_DATE);
        else if (!elapsed) reasons.add(Reason.MINIMUM_PERIOD_NOT_ELAPSED);
        if (legalHold == LegalHold.UNKNOWN) reasons.add(Reason.LEGAL_HOLD_UNKNOWN);
        if (legalHold == LegalHold.ACTIVE) reasons.add(Reason.LEGAL_HOLD_ACTIVE);
        if (!backupLifecycleApproved) reasons.add(Reason.BACKUP_LIFECYCLE_UNAPPROVED);
        if (!deletionApproved) reasons.add(Reason.DELETION_APPROVAL_MISSING);
        reasons.add(Reason.FORMAL_CALENDAR_POLICY_UNAPPROVED);
        reasons.add(Reason.AUTOMATIC_DELETION_NOT_AVAILABLE);
        return new Decision(earliest, elapsed, false, reasons);
    }
}
