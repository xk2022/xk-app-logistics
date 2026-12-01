package com.xksystem.logistics.tms.production;

import java.util.Objects;

/** Draft identity only; no approved state or activation path exists. */
public record DraftPolicyVersion(String version, String sha256) {
    public DraftPolicyVersion {
        Objects.requireNonNull(version);
        Objects.requireNonNull(sha256);
        if (!version.matches("[A-Za-z0-9._-]{1,64}") || !sha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid draft policy identity");
    }
    public boolean active() { return false; }
}
