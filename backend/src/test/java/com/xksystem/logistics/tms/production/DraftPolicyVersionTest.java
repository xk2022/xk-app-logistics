package com.xksystem.logistics.tms.production;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class DraftPolicyVersionTest {
    @Test void identityCannotActivatePolicy() {
        assertFalse(new DraftPolicyVersion("draft-1", "a".repeat(64)).active());
        assertThrows(IllegalArgumentException.class, () -> new DraftPolicyVersion("", "a".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new DraftPolicyVersion("draft-1", "bad"));
    }
}
