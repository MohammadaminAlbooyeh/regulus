package group.esploro.regulus.adk.a2a.signing;

import java.util.Set;

/**
 * What one verification key may assert.
 *
 * @param tenantIds  tenants the key may sign for; empty only when {@code allTenants} is set
 * @param allTenants explicit opt-in: the key may sign for any tenant
 * @param adapterIds identity adapters the key may claim; empty means any adapter
 */
public record KeyBinding(Set<String> tenantIds, boolean allTenants, Set<String> adapterIds) {

    public KeyBinding {
        tenantIds = Set.copyOf(tenantIds);
        adapterIds = Set.copyOf(adapterIds);
        if (allTenants != tenantIds.isEmpty()) {
            throw new IllegalArgumentException("a key binding needs either tenant ids or allTenants, not both");
        }
    }

    /** Binds a key to the given tenants; at least one is required. */
    public static KeyBinding tenants(String... tenantIds) {
        return new KeyBinding(Set.of(tenantIds), false, Set.of());
    }

    /**
     * Lets a key sign for <em>every</em> tenant. Tenant isolation then rests entirely on the key
     * holder, so use this only for a peer you trust with all of them.
     */
    public static KeyBinding anyTenant() {
        return new KeyBinding(Set.of(), true, Set.of());
    }

    /** A copy of this binding that also limits the identity adapters the key may claim. */
    public KeyBinding onlyAdapters(String... adapters) {
        if (adapters.length == 0) {
            throw new IllegalArgumentException("onlyAdapters needs at least one adapter id");
        }
        return new KeyBinding(tenantIds, allTenants, Set.of(adapters));
    }

    boolean allowsTenant(String tenantId) {
        return allTenants || tenantIds.contains(tenantId);
    }

    boolean allowsAdapter(String adapterId) {
        return adapterIds.isEmpty() || adapterIds.contains(adapterId);
    }
}
