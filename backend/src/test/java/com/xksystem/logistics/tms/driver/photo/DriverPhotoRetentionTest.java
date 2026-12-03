package com.xksystem.logistics.tms.driver.photo;

import static org.assertj.core.api.Assertions.*;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class DriverPhotoRetentionTest {
    @Test void closureIsRequiredAndUploadDateCannotReplaceIt() {
        var review = DriverPhotoRetention.review(null, LocalDate.of(2040, 1, 1), DriverPhotoRetention.LegalHold.CLEAR, true, true);
        assertThat(review.earliestReviewDate()).isNull(); assertThat(review.minimumPeriodElapsed()).isFalse();
        assertThat(review.deletionAllowed()).isFalse(); assertThat(review.reasons()).contains(DriverPhotoRetention.Reason.NO_CLOSURE_DATE);
    }

    @Test void threeCalendarYearsRunFromExplicitClosureDateNotUploadOrExecutionDate() {
        var closed = LocalDate.of(2026, 12, 3);
        var before = DriverPhotoRetention.review(closed, LocalDate.of(2029, 12, 2), DriverPhotoRetention.LegalHold.CLEAR, true, true);
        var boundary = DriverPhotoRetention.review(closed, LocalDate.of(2029, 12, 3), DriverPhotoRetention.LegalHold.CLEAR, true, true);
        assertThat(before.earliestReviewDate()).isEqualTo(LocalDate.of(2029, 12, 3));
        assertThat(before.minimumPeriodElapsed()).isFalse(); assertThat(boundary.minimumPeriodElapsed()).isTrue();
        assertThat(before.deletionAllowed()).isFalse(); assertThat(boundary.deletionAllowed()).isFalse();
    }

    @Test void unknownLegalHoldAndBackupLifecycleRequirePreservationAfterMinimum() {
        var review = DriverPhotoRetention.review(LocalDate.of(2020, 1, 1), LocalDate.of(2030, 1, 1),
                DriverPhotoRetention.LegalHold.UNKNOWN, false, false);
        assertThat(review.minimumPeriodElapsed()).isTrue(); assertThat(review.deletionAllowed()).isFalse();
        assertThat(review.reasons()).contains(DriverPhotoRetention.Reason.LEGAL_HOLD_UNKNOWN,
                DriverPhotoRetention.Reason.BACKUP_LIFECYCLE_UNAPPROVED, DriverPhotoRetention.Reason.DELETION_APPROVAL_MISSING);
    }

    @Test void legalHoldOverridesEveryOtherReviewCondition() {
        var review = DriverPhotoRetention.review(LocalDate.of(2020, 1, 1), LocalDate.of(2030, 1, 1),
                DriverPhotoRetention.LegalHold.ACTIVE, true, true);
        assertThat(review.deletionAllowed()).isFalse(); assertThat(review.reasons()).contains(DriverPhotoRetention.Reason.LEGAL_HOLD_ACTIVE);
    }

    @Test void calendarReviewDoesNotApproveLeapRoundingTimezoneOrADeletionOperation() {
        var review = DriverPhotoRetention.review(LocalDate.of(2024, 2, 29), LocalDate.of(2040, 1, 1),
                DriverPhotoRetention.LegalHold.CLEAR, true, true);
        assertThat(review.minimumPeriodElapsed()).isTrue(); assertThat(review.deletionAllowed()).isFalse();
        assertThat(review.reasons()).contains(DriverPhotoRetention.Reason.FORMAL_CALENDAR_POLICY_UNAPPROVED,
                DriverPhotoRetention.Reason.AUTOMATIC_DELETION_NOT_AVAILABLE);
        assertThatThrownBy(() -> review.reasons().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new DriverPhotoRetention.Decision(review.earliestReviewDate(), true, true, java.util.Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
