package group.esploro.regulus.identity.crypto;

import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;

/**
 * Ed25519 signing for {@link KeyProvider} handles whose material is an
 * in-process JCA key ({@link PrivateKey} for {@link SigningKey},
 * {@link PublicKey} for {@link VerificationKey}).
 *
 * <p>Remote key providers (KMS, Vault transit) hand out handles they can sign
 * with themselves and are not consumed through this class; the A2A signer and
 * the audit chain use it for the default JCA provider.
 */
public final class Ed25519 {

    public static final String ALGORITHM = "Ed25519";

    private static final String JCA_ALGORITHM = "Ed25519";

    private Ed25519() {
    }

    /** Wraps a JCA private key as a {@link SigningKey} handle. */
    public static SigningKey signingKey(String keyId, PrivateKey key) {
        return new SigningKey.Handle(keyId, ALGORITHM, key);
    }

    /** Wraps a JCA public key as a {@link VerificationKey} handle. */
    public static VerificationKey verificationKey(String keyId, PublicKey key) {
        return new VerificationKey.Handle(keyId, ALGORITHM, key);
    }

    /**
     * Produces an Ed25519 signature over {@code message}.
     *
     * @throws IllegalArgumentException if the handle does not carry a JCA {@link PrivateKey}
     * @throws IllegalStateException if the key cannot be used with Ed25519
     */
    public static byte[] sign(SigningKey key, byte[] message) {
        if (key instanceof SigningKey.Handle handle && handle.material() instanceof PrivateKey privateKey) {
            return sign(privateKey, message);
        }
        throw new IllegalArgumentException(
                "Signing key '" + key.keyId() + "' does not carry a JCA PrivateKey");
    }

    /**
     * Verifies an Ed25519 signature over {@code message}.
     *
     * @return {@code false} when the handle does not carry a JCA {@link PublicKey} or the
     *         signature is invalid; never throws for a malformed signature
     * @throws IllegalStateException if the key cannot be used with Ed25519
     */
    public static boolean verify(VerificationKey key, byte[] message, byte[] signature) {
        if (!(key instanceof VerificationKey.Handle handle)
                || !(handle.material() instanceof PublicKey publicKey)) {
            return false;
        }
        return verify(publicKey, message, signature);
    }

    static byte[] sign(PrivateKey key, byte[] message) {
        try {
            Signature signer = Signature.getInstance(JCA_ALGORITHM);
            signer.initSign(key);
            signer.update(message);
            return signer.sign();
        } catch (NoSuchAlgorithmException | InvalidKeyException | SignatureException e) {
            throw new IllegalStateException("Ed25519 signing failed", e);
        }
    }

    static boolean verify(PublicKey key, byte[] message, byte[] signature) {
        try {
            Signature verifier = Signature.getInstance(JCA_ALGORITHM);
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(signature);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Ed25519 verification unavailable", e);
        } catch (SignatureException e) {
            return false;
        }
    }
}
