package com.xksystem.logistics.tms.production;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExceptionApprovalsTest {
    @Test
    void issueRuleSetIsCopiedAndCannotBeChangedByCaller() {
        var requested = new HashSet<>(Set.of("SYNTHETIC_TEST_ONLY_RULE"));
        var issue = new ExceptionApprovals.Issue(null, requested, "synthetic", Duration.ofHours(1));
        requested.clear();
        assertThat(issue.rules()).containsExactly("SYNTHETIC_TEST_ONLY_RULE");
        assertThatThrownBy(() -> issue.rules().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void approvalAuditRuleSetCannotBeMutated() {
        var rules = new HashSet<>(Set.of("SYNTHETIC_TEST_ONLY_RULE"));
        var approval = new ExceptionApprovals.Approval(UUID.randomUUID(), null, rules, "synthetic", UUID.randomUUID(),
                7, "synthetic-designation", "synthetic-whitelist", Instant.EPOCH, Instant.EPOCH.plusSeconds(1), "a".repeat(64));
        rules.clear();
        assertThat(approval.rules()).containsExactly("SYNTHETIC_TEST_ONLY_RULE");
        assertThatThrownBy(() -> approval.rules().add("OTHER")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(approval.approverAuthVersion()).isEqualTo(7);
    }

    @Test
    void policySnapshotCopiesDesignationAndTypedWhitelist() {
        UUID admin = UUID.randomUUID();
        var designated = new HashSet<>(Set.of(admin));
        var whitelist = new HashMap<String, ExceptionApprovalPolicy.RuleClass>();
        whitelist.put("SYNTHETIC_TEST_ONLY_RULE", ExceptionApprovalPolicy.RuleClass.INTERNAL);
        var snapshot = new ExceptionApprovalPolicy.Snapshot(true, "synthetic", "a".repeat(64), "designation", "whitelist", designated, whitelist);
        designated.clear();
        whitelist.clear();
        assertThat(snapshot.designatedAdmins()).containsExactly(admin);
        assertThat(snapshot.whitelist()).containsEntry("SYNTHETIC_TEST_ONLY_RULE", ExceptionApprovalPolicy.RuleClass.INTERNAL);
        assertThatThrownBy(() -> snapshot.designatedAdmins().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> snapshot.whitelist().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void nullPolicyCollectionsStayClosedRatherThanGrantingAnyoneOrAnyRule() {
        var snapshot = new ExceptionApprovalPolicy.Snapshot(false, null, null, null, null, null, null);
        assertThat(snapshot.confirmed()).isFalse();
        assertThat(snapshot.designatedAdmins()).isEmpty();
        assertThat(snapshot.whitelist()).isEmpty();
    }

    @Test
    void defaultFormalPolicyHasNoDesignationWhitelistOrVerifiedLegalQualification() {
        var policy = ExceptionApprovalPolicy.unconfirmed();
        assertThat(policy.snapshot().confirmed()).isFalse();
        assertThat(policy.snapshot().designatedAdmins()).isEmpty();
        assertThat(policy.snapshot().whitelist()).isEmpty();
        var assessment = policy.assess(null, null, null, null);
        assertThat(assessment.legal()).isEqualTo(ExceptionApprovalPolicy.Status.UNKNOWN);
        assertThat(assessment.safety()).isEqualTo(ExceptionApprovalPolicy.Status.UNKNOWN);
        assertThat(assessment.requiredQualification()).isEqualTo(ExceptionApprovalPolicy.Status.UNKNOWN);
        assertThat(assessment.violatedInternalRules()).isEmpty();
    }

    @Test
    void trustedAssessmentRuleSetIsCopied() {
        var rules = new HashSet<>(Set.of("SYNTHETIC_TEST_ONLY_RULE"));
        var assessment = new ExceptionApprovalPolicy.Assessment(ExceptionApprovalPolicy.Status.VERIFIED,
                ExceptionApprovalPolicy.Status.VERIFIED, ExceptionApprovalPolicy.Status.VERIFIED, rules);
        rules.clear();
        assertThat(assessment.violatedInternalRules()).containsExactly("SYNTHETIC_TEST_ONLY_RULE");
        assertThatThrownBy(() -> assessment.violatedInternalRules().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}
