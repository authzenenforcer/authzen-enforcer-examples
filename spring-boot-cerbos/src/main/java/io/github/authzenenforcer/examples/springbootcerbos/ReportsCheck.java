package io.github.authzenenforcer.examples.springbootcerbos;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls the application's own endpoints as the users of the realm once it has started, prints the
 * status of every call and the reports of every list, and exits: with status 1 if one differs from
 * the expected one, so that it doubles as a check in CI. Runs only with {@code --example.check=true}.
 *
 * <p>Its last part reads every report as every user, to show that a list, filtered with a query plan
 * of Cerbos, holds exactly the reports that the AuthZEN decisions about single reports permit.
 *
 * <p>The users sign in with the password grant of the public client {@code documents-cli}, which
 * the realm has for this check only. A real client would use the authorization code flow.
 */
@Component
@ConditionalOnProperty(name = "example.check", havingValue = "true")
class ReportsCheck implements ApplicationRunner {

    private static final List<String> USERS = List.of("alice", "bob", "carol", "dave");

    private final ConfigurableApplicationContext context;
    private final Environment environment;
    private final RestClient tokens;
    private final String userClientId;
    private final Map<String, String> userTokens = new HashMap<>();
    private String password;
    private RestClient api;

    ReportsCheck(ConfigurableApplicationContext context, Environment environment,
            @Value("${example.token-url}") String tokenUrl, @Value("${example.user-client-id}") String userClientId) {
        this.context = context;
        this.environment = environment;
        this.tokens = RestClient.create(tokenUrl);
        this.userClientId = userClientId;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        password = System.getenv("EXAMPLE_USER_PASSWORD");
        if (password == null || password.isEmpty()) {
            System.err.println("Set EXAMPLE_USER_PASSWORD to the password of the realm's users");
            exit(2);
            return;
        }
        // Known once the web server has started
        api = RestClient.create("http://127.0.0.1:" + environment.getProperty("local.server.port"));
        int unexpected = 0;
        System.out.println();
        System.out.println("A report, decided by Cerbos on its classification and owner");
        unexpected += expectRead("bob, an editor, reads the internal Q3 forecast", "bob", "q3-forecast", 200);
        unexpected += expectRead("bob reads his own confidential draft", "bob", "bob-draft", 200);
        unexpected += expectRead("bob reads carol's confidential notes", "bob", "carol-notes", 403);
        unexpected += expectRead("carol, a viewer, reads alice's confidential board minutes", "carol",
                "board-minutes", 403);
        unexpected += expectRead("dave (hr) reads the public annual summary", "dave", "annual-summary", 403);
        unexpected += expectRead("erin, who has no role, reads the public annual summary", "erin", "annual-summary",
                403);
        unexpected += expectRead("alice, an admin, reads carol's confidential notes", "alice", "carol-notes", 200);
        // Denied by the application before Cerbos is asked, with the status of a denial
        unexpected += expectRead("alice reads a report that does not exist", "alice", "no-such-report", 403);
        unexpected += expectRead("an anonymous caller reads the annual summary", null, "annual-summary", 401);
        unexpected += expectRetitle("bob retitles his own Q3 forecast", "bob", "q3-forecast", 200);
        unexpected += expectRetitle("bob retitles alice's annual summary", "bob", "annual-summary", 403);
        unexpected += expectRetitle("carol, a viewer, retitles her own notes", "carol", "carol-notes", 403);
        unexpected += expectRetitle("alice retitles carol's notes", "alice", "carol-notes", 200);
        System.out.println();
        System.out.println("The report collection, filtered with query plans of Cerbos");
        unexpected += expectCreate("carol, a viewer, creates a report", "carol", 403);
        String created = create("bob");
        unexpected += created == null ? 1 : 0;
        unexpected += expectStatus(api.get().uri("/reports").header("Authorization", "Bearer " + token("erin")),
                "erin, who has no role, lists the reports", 403);
        unexpected += expectStatus(api.get().uri("/reports"), "an anonymous caller lists the reports", 401);
        List<String> everyReport = new ArrayList<>(List.of("annual-summary", "board-minutes", "bob-draft",
                "carol-notes", "q3-forecast"));
        List<String> bobs = new ArrayList<>(List.of("annual-summary", "bob-draft", "q3-forecast"));
        if (created != null) {
            everyReport.add(created);
            bobs.add(created);
        }
        Map<String, List<String>> lists = new HashMap<>();
        unexpected += expectList("alice, an admin (the plan lets every report through)", "alice", everyReport, lists);
        unexpected += expectList("bob, an editor (a condition: not confidential, or his own)", "bob", bobs, lists);
        unexpected += expectList("carol, a viewer (a condition: not confidential, or her own)", "carol",
                List.of("annual-summary", "carol-notes", "q3-forecast"), lists);
        unexpected += expectList("dave, hr (the plan lets no report through)", "dave", List.of(), lists);
        System.out.println();
        System.out.println("Lists and single reads agree");
        unexpected += expectAgreement(everyReport, lists);
        System.out.println();
        if (unexpected > 0) {
            System.out.printf("%d status(es) or list(s) differ from the expected ones.%n", unexpected);
            exit(1);
            return;
        }
        System.out.println("All statuses and lists are as expected.");
        exit(0);
    }

    /**
     * Reads every report as every user: a report the user's list holds must be readable, and any
     * other report must be denied. The query plan and the decisions come from the same policy.
     */
    private int expectAgreement(List<String> everyReport, Map<String, List<String>> lists) {
        int unexpected = 0;
        for (String user : USERS) {
            List<String> listed = lists.get(user);
            if (listed == null) {
                // Its list already differs from the expected one
                continue;
            }
            int read = 0;
            int denied = 0;
            List<String> disagreeing = new ArrayList<>();
            for (String id : everyReport) {
                int status = status(api.get().uri("/reports/{id}", id).header("Authorization", "Bearer " + token(user)));
                if (status == 200) {
                    read++;
                }
                if (status == 403) {
                    denied++;
                }
                if (status != (listed.contains(id) ? 200 : 403)) {
                    disagreeing.add(id + " " + status);
                }
            }
            String mark = disagreeing.isEmpty() ? "" : "   <-- disagree with the list: " + disagreeing;
            System.out.printf("  %-5s reads %d report(s), %d listed; %d denied%s%n", user, read, listed.size(), denied,
                    mark);
            unexpected += disagreeing.size();
        }
        return unexpected;
    }

    private int expectRead(String description, String user, String id, int expected) {
        RestClient.RequestHeadersSpec<?> request = api.get().uri("/reports/{id}", id);
        if (user != null) {
            request.header("Authorization", "Bearer " + token(user));
        }
        return expectStatus(request, description, expected);
    }

    private int expectRetitle(String description, String user, String id, int expected) {
        return expectStatus(api.put().uri("/reports/{id}", id)
                .header("Authorization", "Bearer " + token(user))
                .contentType(MediaType.TEXT_PLAIN)
                .body("Retitled by " + user), description, expected);
    }

    private int expectCreate(String description, String user, int expected) {
        return expectStatus(newReport(user), description, expected);
    }

    /** Creates a confidential report as the user, which only the user and the admins may read. */
    private String create(String user) {
        Created created = newReport(user).exchange((sent, response) -> {
            int status = response.getStatusCode().value();
            return new Created(status, status == 201 ? response.bodyTo(String.class) : null);
        });
        String description = user + ", an editor, creates a confidential report";
        if (created.status() != 201 || created.id() == null) {
            System.out.printf("  %d %s   <-- expected 201%n", created.status(), description);
            return null;
        }
        System.out.printf("  %d %s: %s%n", created.status(), description, created.id());
        return created.id();
    }

    private record Created(int status, String id) {
    }

    private RestClient.RequestBodySpec newReport(String user) {
        return api.post().uri("/reports")
                .header("Authorization", "Bearer " + token(user))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("title", "Written by " + user, "classification", "confidential"));
    }

    /** Lists the reports as the user and compares the listed ids, in order, with the expected ones. */
    private int expectList(String description, String user, List<String> expected, Map<String, List<String>> lists) {
        Listed listed = api.get().uri("/reports")
                .header("Authorization", "Bearer " + token(user))
                .exchange((sent, response) -> {
                    int status = response.getStatusCode().value();
                    return new Listed(status, status == 200 ? ids(response.bodyTo(List.class)) : null);
                });
        boolean asExpected = listed.status() == 200 && expected.equals(listed.ids());
        String mark = asExpected ? "" : "   <-- expected 200 " + expected;
        System.out.printf("  %d %s lists %s%s%n", listed.status(), description, listed.ids(), mark);
        if (asExpected) {
            lists.put(user, listed.ids());
        }
        return asExpected ? 0 : 1;
    }

    private record Listed(int status, List<String> ids) {
    }

    private static List<String> ids(List<?> reports) {
        if (reports == null) {
            return List.of();
        }
        return reports.stream()
                .map(report -> report instanceof Map<?, ?> map ? String.valueOf(map.get("id")) : String.valueOf(report))
                .toList();
    }

    private int expectStatus(RestClient.RequestHeadersSpec<?> request, String description, int expected) {
        int status = status(request);
        String mark = status == expected ? "" : "   <-- expected " + expected;
        System.out.printf("  %d %s%s%n", status, description, mark);
        return status == expected ? 0 : 1;
    }

    private static int status(RestClient.RequestHeadersSpec<?> request) {
        return request.exchange((sent, response) -> response.getStatusCode().value());
    }

    private String token(String user) {
        return userTokens.computeIfAbsent(user, name -> {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("grant_type", "password");
            form.add("client_id", userClientId);
            form.add("username", name);
            form.add("password", password);
            Map<?, ?> response = tokens.post()
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(Map.class);
            if (response == null || !(response.get("access_token") instanceof String token)) {
                throw new IllegalStateException("The token endpoint answered without a token for " + name);
            }
            return token;
        });
    }

    private void exit(int status) {
        System.exit(SpringApplication.exit(context, () -> status));
    }
}
