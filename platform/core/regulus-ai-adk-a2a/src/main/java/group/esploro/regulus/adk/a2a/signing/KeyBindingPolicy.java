package group.esploro.regulus.adk.a2a.signing;

import java.util.Map;
import java.util.Optional;

/**
 * Says what each verification key may assert. A valid signature proves which key signed a
 * request, not that the key holder may speak for the tenant named in it, so
 * {@link HttpMessageSignatureSigner#verify} also checks the caller against the key's binding.
 *
 * <p>A key without a binding is rejected. This is kept apart from
 * {@link group.esploro.regulus.identity.crypto.KeyProvider}, which only deals in key material.
 */
@FunctionalInterface
public interface KeyBindingPolicy {

    /** The binding for {@code keyId}, or empty if the key may not assert anything. */
    Optional<KeyBinding> bindingFor(String keyId);

    /** A fixed set of bindings, keyed by key id. The map is copied. */
    static KeyBindingPolicy of(Map<String, KeyBinding> bindings) {
        Map<String, KeyBinding> copy = Map.copyOf(bindings);
        return keyId -> Optional.ofNullable(copy.get(keyId));
    }
}
