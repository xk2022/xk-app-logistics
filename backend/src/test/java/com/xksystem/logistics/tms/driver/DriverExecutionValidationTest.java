package com.xksystem.logistics.tms.driver;

import static org.junit.jupiter.api.Assertions.*;
import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.driver.DriverExecutionDtos.Action;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DriverExecutionValidationTest {
    private static byte[] bytes(String value){return value.getBytes(StandardCharsets.UTF_8);}
    @Test void acknowledgementRequiresExactlyTheVersionFields(){
        var valid=DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":0}"),Action.ACK);
        assertEquals(1,valid.expectedGeneration());assertEquals(0,valid.expectedExecutionVersion());
        assertThrows(DriverExecutionFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1}"),Action.ACK));
    }
    @Test void suppliedServerTimeAndReleaseAuthorityAreRejected(){
        assertThrows(DriverExecutionFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":0,\"occurredAt\":\"2026-12-03T00:00:00Z\"}"),Action.ACK));
        assertThrows(DriverExecutionFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":3,\"confirmSafeRelease\":true}"),Action.SUBMIT));
    }
    @Test void duplicateFieldsAndMalformedUtf8AreRejected(){
        assertThrows(TmsFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedGeneration\":2,\"expectedExecutionVersion\":0}"),Action.ACK));
        assertThrows(TmsFailure.class,()->DriverExecutionValidation.command(new byte[]{(byte)0xc3,0x28},Action.ACK));
    }
    @Test void unsafeOrFractionalVersionsNeverRoundToAValidVersion(){
        assertThrows(TmsFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":9007199254740992,\"expectedExecutionVersion\":0}"),Action.ACK));
        assertThrows(TmsFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":0.1}"),Action.ACK));
        assertThrows(TmsFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":-1,\"expectedExecutionVersion\":0}"),Action.ACK));
    }
    @Test void canonicalObjectOrderDoesNotChangeSuccessfulIntentIdentity(){
        var a=DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":0}"),Action.ACK);
        var b=DriverExecutionValidation.command(bytes("{\"expectedExecutionVersion\":0.0,\"expectedGeneration\":1e0}"),Action.ACK);
        assertEquals(a.hash(),b.hash());
    }
    @Test void acceptedAuditReasonRetainsItsOriginalWhitespaceAndUnicode(){
        String reason="  e\u0301\n原始異常  ";
        var value=DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":1,\"reason\":\"  e\\u0301\\n原始異常  \",\"photoIds\":[]}"),Action.REPORT_EXCEPTION);
        assertEquals(reason,value.reason());
        assertThrows(DriverExecutionFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":1,\"reason\":\" \",\"photoIds\":[]}"),Action.REPORT_EXCEPTION));
    }
    @Test void duplicatePhotoSelectionCannotManufactureARequiredSet(){
        String id="10000000-0000-4000-8000-000000000001";
        assertThrows(DriverExecutionFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":0,\"photoIds\":[\""+id+"\",\""+id+"\"]}"),Action.DEPART));
        var empty=DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":0,\"photoIds\":[]}"),Action.DEPART);
        assertTrue(empty.photoIds().isEmpty()); // Presence is enforced by the transaction against durable verified metadata.
    }
    @Test void supplementRequiresItsOwnCaseAndRequestVersionIdentity(){
        String id="10000000-0000-4000-8000-000000000001",request="20000000-0000-4000-8000-000000000001";
        var value=DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":3,\"expectedCaseVersion\":1,\"exceptionId\":\""+id+"\",\"requestId\":\""+request+"\",\"reason\":\"補件\",\"photoIds\":[]}"),Action.SUPPLEMENT);
        assertEquals(UUID.fromString(id),value.exceptionId());assertEquals(UUID.fromString(request),value.requestId());assertEquals(1L,value.expectedCaseVersion().longValue());
        assertThrows(DriverExecutionFailure.class,()->DriverExecutionValidation.command(bytes("{\"expectedGeneration\":1,\"expectedExecutionVersion\":3,\"reason\":\"補件\",\"photoIds\":[]}"),Action.SUPPLEMENT));
    }
}
