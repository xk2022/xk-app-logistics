package com.xksystem.logistics.upms;

import java.util.UUID;

/** Fresh ADMIN identity for approval audit; designation is a separate policy decision. */
public record ApprovalAdministrator(UUID id, long authVersion) {}
