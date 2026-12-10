package com.hurricache.recipes.r24;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Tenant data write protection: a tenant's records are writable only by that tenant.
 * Each tenant's record is owned via a WRITE lock with the tenant's client_id.
 * Knowing another tenant's key does not help: every write on a foreign record
 * is denied while the owner holds it (reads stay open under WRITE_LOCK).
 */
@Component
public class TenantWriteProtection implements Recipe {

    static final int TENANT_A = 1001;
    static final int TENANT_B = 1002;
    static final byte[] REC_A = Hc.b(System.getenv().getOrDefault("REC_A", "recipe:r24:tenant-a:balance"));
    static final byte[] REC_B = Hc.b(System.getenv().getOrDefault("REC_B", "recipe:r24:tenant-b:balance"));

    @Override
    public String id() {
        return "tenant-write-protection";
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(REC_A);
        hc.removeQuietly(REC_B);
        hc.create(REC_A, Variant.ofLong(0));
        hc.create(REC_B, Variant.ofLong(0));

        // each tenant takes ownership of its own record
        if (hc.lock(REC_A, 10, TENANT_A) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        if (hc.lock(REC_B, 10, TENANT_B) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }

        // a tenant writes its own record
        hc.add(REC_A, 100, TENANT_A);

        // knowing the other tenant's key does not help: writes are denied
        try {
            hc.add(REC_A, -50, TENANT_B);
            throw new AssertionError("tenant-b must not write tenant-a's record");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }
        try {
            hc.add(REC_B, 999, TENANT_A);
            throw new AssertionError("tenant-a must not write tenant-b's record");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        long a = hc.getLong(REC_A);
        long b = hc.getLong(REC_B);
        System.out.println("records: tenant-a=" + a + ", tenant-b=" + b);
        assert a == 100 && b == 0 : "protection broken: (" + a + ", " + b + ")";

        if (hc.unlock(REC_A, TENANT_A) != LockStatus.OK) {
            throw new AssertionError("cant unlock");
        }
        if (hc.unlock(REC_B, TENANT_B) != LockStatus.OK) {
            throw new AssertionError("cant unlock");
        }
        System.out.println("INVARIANT OK: cross-tenant writes denied; each tenant's data intact");
    }
}
