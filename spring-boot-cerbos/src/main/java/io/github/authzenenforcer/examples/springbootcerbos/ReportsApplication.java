package io.github.authzenenforcer.examples.springbootcerbos;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * A report service built for Cerbos as the PDP. Single reports are enforced through AuthZEN, with
 * the starter; listing uses Cerbos's query plans, which AuthZEN does not have. See
 * {@link ReportController}.
 */
@SpringBootApplication
public class ReportsApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReportsApplication.class, args);
    }

    /**
     * Spring Security only authenticates callers by their access token; whether a caller may do
     * something, Cerbos decides through the starter, which answers callers without a token with 401.
     */
    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // Requests with an Authorization header cannot come from a browser on its own, so they
                // need no CSRF token; any other request still does
                // NOSONAR on the next line: java:S4502, safe for the reason above
                .csrf(csrf -> csrf.ignoringRequestMatchers(request -> request.getHeader("Authorization") != null)) // NOSONAR
                .build();
    }
}
