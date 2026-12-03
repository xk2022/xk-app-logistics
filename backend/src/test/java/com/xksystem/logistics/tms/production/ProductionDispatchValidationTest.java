package com.xksystem.logistics.tms.production;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.TmsValidation;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class ProductionDispatchValidationTest {
    private static final String DRIVER = UUID.randomUUID().toString();
    private static final String MAIN = UUID.randomUUID().toString();
    private static final String VALID = "{\"expectedGeneration\":0,\"driverId\":\"" + DRIVER
            + "\",\"mainVehicleId\":\"" + MAIN + "\",\"trailerId\":null,\"policyVersion\":\"SYNTHETIC_TEST_ONLY_V1\",\"approvalId\":null}";

    @Test void D05_U01_explicitNullableTrailerAndApprovalRemainAdoptedContract() {
        var command = parse(VALID, ProductionDispatches.Action.ASSIGN);
        assertThat(command.driverId()).isEqualTo(UUID.fromString(DRIVER));
        assertThat(command.mainVehicleId()).isEqualTo(UUID.fromString(MAIN));
        assertThat(command.trailerId()).isNull();
        assertThat(command.approvalId()).isNull();
        assertThat(command.expectedGeneration()).isZero();
    }

    @Test void D05_U02_missingExplicitNullsAndUnexpectedClientGrantsReject() {
        for (String field : List.of("trailerId", "approvalId", "policyVersion", "driverId", "expectedGeneration")) {
            var node = (ObjectNode) TmsValidation.parse(VALID.getBytes(StandardCharsets.UTF_8));
            node.remove(field);
            assertThatThrownBy(() -> ProductionDispatchValidation.command(node, ProductionDispatches.Action.ASSIGN))
                    .isInstanceOf(TmsFailure.class);
        }
        for (String extra : List.of("recommended", "eligible", "qualification", "policyDigest", "reason")) {
            var node = (ObjectNode) TmsValidation.parse(VALID.getBytes(StandardCharsets.UTF_8));
            node.put(extra, true);
            assertThatThrownBy(() -> ProductionDispatchValidation.command(node, ProductionDispatches.Action.ASSIGN))
                    .isInstanceOf(TmsFailure.class);
        }
    }

    @Test void D05_U03_strictUtf8DuplicateTrailingAndUnpairedSurrogateReject() {
        for (byte[] raw : List.of(new byte[] {(byte) 0xc3, 0x28},
                (VALID + " {}").getBytes(StandardCharsets.UTF_8),
                VALID.replace("\"expectedGeneration\":0", "\"expectedGeneration\":0,\"expectedGeneration\":1").getBytes(StandardCharsets.UTF_8),
                VALID.replace("SYNTHETIC_TEST_ONLY_V1", "\\ud800").getBytes(StandardCharsets.UTF_8))) {
            assertThatThrownBy(() -> ProductionDispatchValidation.command(TmsValidation.parse(raw), ProductionDispatches.Action.ASSIGN))
                    .isInstanceOf(TmsFailure.class);
        }
    }

    @Test void D05_U04_generationAndIdentityBoundsNeverRoundIntoValidCommands() {
        for (String value : List.of("-1", "0.1", "9007199254740992", "null", "\"0\"")) {
            assertThatThrownBy(() -> parse(VALID.replace("\"expectedGeneration\":0", "\"expectedGeneration\":" + value), ProductionDispatches.Action.ASSIGN))
                    .isInstanceOf(TmsFailure.class);
        }
        assertThatThrownBy(() -> parse(VALID.replace("\"trailerId\":null", "\"trailerId\":\"" + MAIN + "\""), ProductionDispatches.Action.ASSIGN))
                .isInstanceOf(TmsFailure.class);
        assertThatThrownBy(() -> parse(VALID.replace(DRIVER, "1-1-1-1-1"), ProductionDispatches.Action.ASSIGN))
                .isInstanceOf(TmsFailure.class);
    }

    @Test void D05_U05_reassignRequiresReasonAndRevokeDoesNotAcceptClientPolicyOrApproval() {
        assertThatThrownBy(() -> parse(VALID, ProductionDispatches.Action.REASSIGN)).isInstanceOf(TmsFailure.class);
        var reassign = parse(VALID.substring(0, VALID.length() - 1) + ",\"reason\":\" synthetic reason \"}", ProductionDispatches.Action.REASSIGN);
        assertThat(reassign.reason()).isEqualTo("synthetic reason");
        var revoke = parse("{\"expectedGeneration\":1,\"reason\":\"synthetic revoke\"}", ProductionDispatches.Action.REVOKE);
        assertThat(revoke.policyVersion()).isNull();
        for (String extra : List.of("\"policyVersion\":\"V1\"", "\"approvalId\":null", "\"driverId\":\"" + DRIVER + "\"")) {
            assertThatThrownBy(() -> parse("{\"expectedGeneration\":1,\"reason\":\"synthetic revoke\"," + extra + "}", ProductionDispatches.Action.REVOKE))
                    .isInstanceOf(TmsFailure.class);
        }
    }

    @Test void D05_U06_defaultRulesNeverGrantAnyQualification() {
        var rules = ProductionDispatchRules.unconfirmed();
        assertThat(rules.snapshot().ready()).isFalse();
        assertThat(rules.snapshot().version()).isNull();
        var assessment = rules.assess(null, null, null, null);
        assertThat(assessment.legal()).isEqualTo(ExceptionApprovalPolicy.Status.UNKNOWN);
        assertThat(assessment.safety()).isEqualTo(ExceptionApprovalPolicy.Status.UNKNOWN);
        assertThat(assessment.requiredQualification()).isEqualTo(ExceptionApprovalPolicy.Status.UNKNOWN);
    }

    private static ProductionDispatches.Command parse(String raw, ProductionDispatches.Action action) {
        return ProductionDispatchValidation.command(TmsValidation.parse(raw.getBytes(StandardCharsets.UTF_8)), action);
    }
}
