package com.book.user;

import com.book.user.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** Catalog tests explicitly operate as tenant 1; security tests use their own scopes. */
public abstract class TenantAwareTest {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.springframework.jdbc.core.JdbcTemplate storageLockFixture;
    private TenantContext.Scope tenant;
    @BeforeEach protected void beginTrustedTestTenant() {
        tenant = TenantContext.use(1L,1L,false);
        // Catalog-only JPA slices omit the JDBC account schema used by upload/storage locks.
        if(storageLockFixture!=null) {
            storageLockFixture.execute("CREATE TABLE IF NOT EXISTS users(user_id BIGINT PRIMARY KEY)");
            storageLockFixture.update("INSERT INTO users(user_id) SELECT 1 WHERE NOT EXISTS(SELECT 1 FROM users WHERE user_id=1)");
        }
    }
    @AfterEach protected void endTrustedTestTenant() { if (tenant != null) tenant.close(); }
}
