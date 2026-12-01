package io.github.authzenenforcer.examples.springbootwebflux;

import io.github.authzenenforcer.core.auth.DpopSigner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.InvalidAlgorithmParameterException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.ECGenParameterSpec;

/**
 * The key of the PEP's DPoP-bound tokens (RFC 9449), with the profile {@code dpop}. The starter's
 * reactive OAuth 2.0 client sends a proof of it with every token request, and the client with every
 * request to the PDP, so that the token is useless without the key. Nothing else changes: the
 * registration {@code pdp} stays, and Keycloak binds the token when the token request carries a proof.
 */
@Configuration(proxyBeanMethods = false)
@Profile("dpop")
class ReactiveDpopKeys {

    /**
     * An EC key on P-256 for ES256 proofs, created at startup and never written anywhere: a restart
     * means a new key and, with the next token request, a new token bound to it. A production
     * application keeps its key in a keystore, an HSM or a key management service instead. With the
     * key in memory, a proof is a quick signature on the calling thread; a signer that calls a remote
     * service overrides {@code signAsync}, so that no thread of the event loop waits for it.
     */
    @Bean
    DpopSigner pepProofKey() throws NoSuchAlgorithmException, InvalidAlgorithmParameterException {
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = ec.generateKeyPair();
        return DpopSigner.of(pair);
    }
}
