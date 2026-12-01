package io.github.authzenenforcer.examples.springbootmvc;

import io.github.authzenenforcer.core.auth.DpopSigner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;

/**
 * With the profile {@code dpop}, the PEP's tokens for the PDP are DPoP-bound (RFC 9449): the starter
 * sends a proof of this key with every token request and every request to the PDP, so that a stolen
 * token alone is useless. Defining the {@link DpopSigner} bean is all it takes; the client
 * registration stays the same, and Keycloak binds the token to the key when the token request
 * carries a proof.
 */
@Configuration(proxyBeanMethods = false)
@Profile("dpop")
class DpopKeyConfiguration {

    /**
     * Signs the proofs with ES256, with a key on P-256 that lives as long as the application. A new
     * key at every start keeps this example free of key files; the token request after a restart binds
     * the new token to the new key. In production, load the key from a keystore, or sign in an HSM or a
     * key management service, so that it never leaves it.
     */
    @Bean
    DpopSigner dpopSigner() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return DpopSigner.of(generator.generateKeyPair());
    }
}
