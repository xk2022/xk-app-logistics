package com.xksystem.logistics.upms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xksystem.logistics.support.UpmsTestData;
import com.xksystem.logistics.upms.internal.UpmsService;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** New approval authority port checks against an isolated, synthetic PostgreSQL database. */
@Testcontainers
@SpringBootTest
class ExceptionApproverAuthorizationIT {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(
            "postgres:17.12-bookworm@sha256:1eff563f6c868b9b433566e9f3cf6e5c79fbd3b95bf70ec7277d376cdbfc50d7")
            .asCompatibleSubstituteFor("postgres")).withStartupAttempts(3).withDatabaseName("xk_logistics_e2e");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PasswordEncoder encoder;
    @Autowired UpmsAuthorization authorization;
    @Autowired UpmsService service;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void isolateSyntheticAccounts() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("xk_logistics_e2e");
        var tables=jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' "
                + "AND tablename NOT IN ('flyway_schema_history','upms_lock','adm_dict_category','adm_dict_item') "
                + "ORDER BY tablename", String.class);
        for (String table : tables) assertThat(table).matches("[a-z_]+");
        jdbc.execute("TRUNCATE TABLE " + String.join(",", tables.stream().map(t -> "logistics." + t).toList()) + " CASCADE");
    }

    @Test
    void approvalIdentityCarriesAuthenticationVersionInsteadOfOptimisticVersion() throws Exception {
        UUID id=account("ADMIN", false);
        jdbc.update("UPDATE logistics.upms_account SET auth_version=7,version=41 WHERE id=?", id);
        var issued=write().execute(status -> authorization.requireExceptionApproverForWrite(principal(id, 7)));
        var stored=write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 7));
        assertThat(issued).isEqualTo(new ApprovalAdministrator(id, 7));
        assertThat(stored).isEqualTo(issued);
        assertThat(jdbc.queryForObject("SELECT version FROM logistics.upms_account WHERE id=?", Long.class, id)).isEqualTo(41);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.upms_audit", Long.class)).isZero();
    }

    @Test
    void authorityPortsRejectMissingAndReadOnlyTransactions() throws Exception {
        UUID id=account("ADMIN", false);
        assertThatThrownBy(() -> authorization.requireExceptionApproverForWrite(principal(id, 0)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> authorization.requireStoredExceptionApproverForWrite(id, 0))
                .isInstanceOf(IllegalTransactionStateException.class);
        var readOnly=write();
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.execute(status -> authorization.requireExceptionApproverForWrite(principal(id, 0))))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> readOnly.execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)).id()).isEqualTo(id);
    }

    @Test
    void issuingRequiresCurrentEnabledAdminWithNoForcedPasswordChange() throws Exception {
        for (String role : List.of("DISPATCHER", "DRIVER")) {
            UUID id=account(role, false);
            assertThatThrownBy(() -> write().execute(status -> authorization.requireExceptionApproverForWrite(principal(id, 0))))
                    .isInstanceOf(UpmsException.class);
        }
        UUID temporary=account("ADMIN", true);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireExceptionApproverForWrite(principal(temporary, 0))))
                .isInstanceOf(UpmsException.class);
        UUID disabled=account("ADMIN", false);
        jdbc.update("UPDATE logistics.upms_account SET enabled=false WHERE id=?", disabled);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireExceptionApproverForWrite(principal(disabled, 0))))
                .isInstanceOf(UpmsException.class);
        UUID changed=account("ADMIN", false);
        jdbc.update("UPDATE logistics.upms_account SET auth_version=1 WHERE id=?", changed);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireExceptionApproverForWrite(principal(changed, 0))))
                .isInstanceOf(UpmsException.class);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireExceptionApproverForWrite(null)))
                .isInstanceOf(UpmsException.class);
    }

    @Test
    void storedApproverMustStillBeAnEnabledAdminWithoutPasswordChangeRestriction() throws Exception {
        UUID id=account("ADMIN", false);
        assertThat(write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)).id()).isEqualTo(id);
        for (String role : List.of("DISPATCHER", "DRIVER")) {
            jdbc.update("UPDATE logistics.upms_account SET role=? WHERE id=?", role, id);
            assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)))
                    .isInstanceOf(UpmsException.class);
        }
        jdbc.update("UPDATE logistics.upms_account SET role='ADMIN',enabled=false WHERE id=?", id);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)))
                .isInstanceOf(UpmsException.class);
        jdbc.update("UPDATE logistics.upms_account SET enabled=true,must_change_password=true,temporary_password_expires_at=now()+interval '1 hour' WHERE id=?", id);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)))
                .isInstanceOf(UpmsException.class);
    }

    @Test
    void storedApproverRejectsRevokedAuthenticationAndInvalidIdentityWithoutAConstructedSession() throws Exception {
        UUID id=account("ADMIN", false);
        jdbc.update("UPDATE logistics.upms_account SET auth_version=5 WHERE id=?", id);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 0)))
                .isInstanceOf(UpmsException.class);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(UUID.randomUUID(), 0)))
                .isInstanceOf(UpmsException.class);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(null, 0)))
                .isInstanceOf(UpmsException.class);
        assertThatThrownBy(() -> write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, -1)))
                .isInstanceOf(UpmsException.class);
        ApprovalAdministrator current = write().execute(status -> authorization.requireStoredExceptionApproverForWrite(id, 5));
        assertThat(current).isEqualTo(new ApprovalAdministrator(id, 5));
    }

    @Test
    void managedEarlierAccountSnapshotCannotRetainRevokedApprovalAuthority() throws Exception {
        UUID id=account("ADMIN", false);
        assertThatThrownBy(() -> write().execute(status -> {
            assertThat(service.current(principal(id, 0)).role()).isEqualTo(AccountRole.ADMIN);
            jdbc.update("UPDATE logistics.upms_account SET auth_version=1 WHERE id=?", id);
            return authorization.requireStoredExceptionApproverForWrite(id, 0);
        })).isInstanceOf(UpmsException.class);
        assertThatThrownBy(() -> write().execute(status -> {
            assertThat(service.current(principal(id, 0)).role()).isEqualTo(AccountRole.ADMIN);
            jdbc.update("UPDATE logistics.upms_account SET role='DISPATCHER' WHERE id=?", id);
            return authorization.requireExceptionApproverForWrite(principal(id, 0));
        })).isInstanceOf(UpmsException.class);
        assertThat(jdbc.queryForObject("SELECT role FROM logistics.upms_account WHERE id=?", String.class, id)).isEqualTo("ADMIN");
        assertThat(jdbc.queryForObject("SELECT auth_version FROM logistics.upms_account WHERE id=?", Long.class, id)).isZero();
    }

    private TransactionTemplate write() { return new TransactionTemplate(transactions); }

    private UUID account(String role, boolean temporary) throws Exception {
        try (var connection=dataSource.getConnection()) {
            return UpmsTestData.insert(connection, encoder, "d04-" + UUID.randomUUID(), role,
                    UpmsTestData.password(), temporary, Instant.now());
        }
    }

    private SessionPrincipal principal(UUID id, long authVersion) {
        Instant now=Instant.now();
        return new SessionPrincipal(id, authVersion, now, now);
    }
}
