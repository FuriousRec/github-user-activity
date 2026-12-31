import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_OUT)
class MainResultsTest {
    private static final String REPOS = "https://api.github.com/users/example/repos";
    private static final String EVENTS = "https://api.github.com/users/example/events?per_page=100";
    private static final String EVENT = """
            {"id":"1","type":"WatchEvent","repo":{"name":"example/project"},
             "created_at":"2026-11-24T12:00:00Z"}
            """;

    @Test
    void repositoryNetworkFailureStillDisplaysFetchedActivity() throws Exception {
        ScriptedClient client = new ScriptedClient(new IOException("connection reset"));
        String output = output(() -> display(client, activity(Map.of())));
        assertTrue(output.contains("Could not load repositories:"), output);
        assertActivity(output);
        assertEquals(1, client.requests.size());
    }

    @Test
    void repositoryTimeoutStillDisplaysFetchedActivity() throws Exception {
        ScriptedClient client = new ScriptedClient(new HttpTimeoutException("timed out"));
        String output = output(() -> display(client, activity(Map.of())));
        assertTrue(output.contains("Could not load repositories: GitHub request timed out."), output);
        assertActivity(output);
    }

    @Test
    void malformedLaterRepositoryPageDoesNotDiscardActivityOrClaimCompleteTotal() throws Exception {
        ScriptedClient client = new ScriptedClient(
                reply("[{\"id\":10,\"name\":\"first-repo\"}]", next(REPOS + "?page=2")),
                reply("not JSON", Map.of()));
        String output = output(() -> display(client, activity(Map.of())));
        assertTrue(output.contains("- first-repo"), output);
        assertTrue(output.contains("Could not load repositories:"), output);
        assertFalse(output.contains("Total public repositories:"), output);
        assertActivity(output);
        assertEquals(2, client.requests.size());
    }

    @Test
    void invalidRepositoryRecordDoesNotLeakPageOrClaimCompleteTotal() throws Exception {
        ScriptedClient client = new ScriptedClient(
                reply("[{\"id\":10,\"name\":\"first-repo\"}]", next(REPOS + "?page=2")),
                reply("[{\"id\":11,\"name\":\"rejected-repo\"},null]", Map.of()));
        String output = output(() -> display(client, activity(Map.of())));
        assertTrue(output.contains("- first-repo"), output);
        assertTrue(output.contains("Could not load repositories:"), output);
        assertFalse(output.contains("rejected-repo"), output);
        assertFalse(output.contains("Total public repositories:"), output);
        assertActivity(output);
    }

    @Test
    void untrustedRepositoryLinkIsNotRequestedAndActivityRemainsAvailable() throws Exception {
        ScriptedClient client = new ScriptedClient(
                reply("[{\"id\":10,\"name\":\"first-repo\"}]", next("https://untrusted.example/")));
        String output = output(() -> display(client, activity(Map.of())));
        assertTrue(output.contains("trusted https://api.github.com origin"), output);
        assertActivity(output);
        assertEquals(1, client.requests.size());
        assertFalse(output.contains("dummy-test-token"), output);
    }

    @Test
    void successfulRepositoryAndActivityPaginationStillShareRequestPolicy() throws Exception {
        String nextEvents = EVENTS + "&page=2";
        ScriptedClient client = new ScriptedClient(
                reply("[]", Map.of()),
                reply("[" + EVENT + ", {\"id\":\"2\",\"type\":\"WatchEvent\","
                        + "\"repo\":{\"name\":\"example/second\"}}]", Map.of()));
        String output = output(() -> display(client, activity(next(nextEvents))));
        assertTrue(output.contains("No public repositories found."), output);
        assertTrue(output.contains("Number of recent events: 2"), output);
        assertTrue(output.contains("Starred example/second"), output);
        assertEquals(List.of(REPOS + "?per_page=100", nextEvents),
                client.requests.stream().map(request -> request.uri().toString()).toList());
        for (HttpRequest request : client.requests) {
            assertEquals("Bearer dummy-test-token", request.headers().firstValue("Authorization").orElseThrow());
            assertEquals(GithubRequests.REQUEST_TIMEOUT, request.timeout().orElseThrow());
        }
        assertFalse(output.contains("dummy-test-token"), output);
    }

    @Test
    void repositoryInterruptionPropagatesWithoutContinuingActivity() throws Exception {
        ScriptedClient client = new ScriptedClient(new InterruptedException("cancelled"));
        String output = output(() -> assertThrows(InterruptedException.class,
                () -> display(client, activity(Map.of()))));
        assertFalse(output.contains("Recent public activity is available."), output);
        assertEquals(1, client.requests.size());
    }

    @Test
    void activityTransportAndMalformedPagesRetainFetchedEvents() throws Exception {
        for (Object failure : List.of(new IOException("connection reset"),
                new HttpTimeoutException("timed out"), reply("not JSON", Map.of()),
                reply("{}", Map.of()), reply("[{\"id\":\"bad-page\"},null]", Map.of()))) {
            ScriptedClient client = new ScriptedClient(reply("[]", Map.of()), failure);
            String output = output(() -> display(client, activity(next(EVENTS + "&page=2"))));
            assertPartialActivity(output, 1);
            assertTrue(output.contains("Could not load activity:"), output);
            assertFalse(output.contains("Could not load repositories:"), output);
            assertEquals(2, client.requests.size());
        }
    }

    @Test
    void activityHttpFailuresRetainFetchedEventsAndSpecificGuidance() throws Exception {
        for (int status : new int[] {401, 403, 429, 500}) {
            Map<String, List<String>> headers = status == 429
                    ? Map.of("Retry-After", List.of("60")) : Map.of();
            ScriptedClient client = new ScriptedClient(reply("[]", Map.of()),
                    new Reply("{}", headers, status));
            String output = output(() -> display(client, activity(next(EVENTS + "&page=2"))));
            assertPartialActivity(output, 1);
            if (status == 401) assertTrue(output.contains("GitHub rejected GITHUB_TOKEN"), output);
            if (status == 429) assertTrue(output.contains("try again in 60 seconds"), output);
            if (status == 403 || status == 500) {
                assertTrue(output.contains("Status code: " + status), output);
            }
        }
    }

    @Test
    void invalidResetTimestampCannotDiscardFetchedActivity() throws Exception {
        Map<String, List<String>> invalidReset = Map.of(
                "X-RateLimit-Remaining", List.of("0"),
                "X-RateLimit-Reset", List.of(Long.toString(Long.MAX_VALUE)));
        for (int status : new int[] {403, 429}) {
            ScriptedClient repositoryFailure = new ScriptedClient(new Reply("{}", invalidReset, status));
            String repositoryOutput = output(() -> display(repositoryFailure, activity(Map.of())));
            assertTrue(repositoryOutput.contains("Could not load repositories:"), repositoryOutput);
            assertTrue(repositoryOutput.contains("rate limit reached. Please try again later."), repositoryOutput);
            assertActivity(repositoryOutput);
            assertFalse(repositoryOutput.contains("dummy-test-token"), repositoryOutput);

            ScriptedClient activityFailure = new ScriptedClient(reply("[]", Map.of()),
                    new Reply("{}", invalidReset, status));
            String activityOutput = output(() -> display(activityFailure, activity(next(EVENTS + "&page=2"))));
            assertTrue(activityOutput.contains("Could not load activity:"), activityOutput);
            assertTrue(activityOutput.contains("rate limit reached. Please try again later."), activityOutput);
            assertPartialActivity(activityOutput, 1);
            assertEquals(2, activityFailure.requests.size());
        }
    }

    @Test
    void unsafeAndCyclicActivityLinksRetainEventsWithoutAnotherRequest() throws Exception {
        for (String url : List.of("https://untrusted.example/", EVENTS)) {
            ScriptedClient client = new ScriptedClient(reply("[]", Map.of()));
            String output = output(() -> display(client, activity(next(url))));
            assertPartialActivity(output, 1);
            assertEquals(1, client.requests.size()); // repository request only
            assertTrue(output.contains(url.equals(EVENTS) ? "pagination cycle"
                    : "trusted https://api.github.com origin"), output);
        }
    }

    @Test
    void partialActivityPreservesDeduplicationAcrossSuccessfulPages() throws Exception {
        ScriptedClient client = new ScriptedClient(reply("[]", Map.of()),
                reply("[" + EVENT + ", {\"id\":\"2\",\"type\":\"WatchEvent\","
                        + "\"repo\":{\"name\":\"example/second\"}}]", next(EVENTS + "&page=3")),
                new IOException("third page failed"));
        String output = output(() -> display(client, activity(next(EVENTS + "&page=2"))));
        assertPartialActivity(output, 2);
        assertEquals(1, output.split("Starred example/project", -1).length - 1);
        assertTrue(output.contains("Starred example/second"), output);
        assertEquals(3, client.requests.size());
    }

    @Test
    void malformedInitialActivityDoesNotClaimThereAreNoEvents() throws Exception {
        ScriptedClient client = new ScriptedClient(reply("[]", Map.of()));
        String output = output(() -> display(client,
                new Response(GithubRequests.get(EVENTS), "not JSON", Map.of(), 200)));
        assertTrue(output.contains("Could not load activity:"), output);
        assertFalse(output.contains("No recent public activity found."), output);
        assertFalse(output.contains("Number of"), output);
    }

    @Test
    void activityInterruptionPropagatesWithoutRenderingPartialResults() throws Exception {
        ScriptedClient client = new ScriptedClient(reply("[]", Map.of()),
                new InterruptedException("cancelled"));
        String output = output(() -> assertThrows(InterruptedException.class,
                () -> display(client, activity(next(EVENTS + "&page=2")))));
        assertFalse(output.contains("Starred example/project"), output);
        assertFalse(output.contains("Number of fetched events"), output);
        assertEquals(2, client.requests.size());
    }

    @Test
    void rendersCommentActivityThroughTheCompleteOutputFlow() throws Exception {
        ScriptedClient client = new ScriptedClient(reply("[]", Map.of()));
        String comment = "[{\"id\":\"9\",\"type\":\"IssueCommentEvent\","
                + "\"repo\":{\"name\":\"example/project\"},\"payload\":{\"action\":\"created\","
                + "\"issue\":{\"number\":42,\"pull_request\":{}}}}]";
        String output = output(() -> display(client,
                new Response(GithubRequests.get(EVENTS), comment, Map.of(), 200)));
        assertTrue(output.contains("Number of recent events: 1"), output);
        assertTrue(output.contains("Commented on pull request #42 in example/project"), output);
        assertFalse(output.contains("Performed IssueCommentEvent"), output);
    }

    private static void assertPartialActivity(String output, int count) {
        assertTrue(output.contains("Partial recent public activity is available."), output);
        assertTrue(output.contains("Number of fetched events (incomplete): " + count), output);
        assertTrue(output.contains("Starred example/project"), output);
        assertFalse(output.contains("Number of recent events:"), output);
        assertFalse(output.contains("No recent public activity found."), output);
        assertFalse(output.contains("dummy-test-token"), output);
    }

    private static void display(ScriptedClient client, HttpResponse<String> activity) throws Exception {
        Main.displayResults(client, activity, REPOS, "example", "dummy-test-token");
    }

    private static void assertActivity(String output) {
        assertTrue(output.contains("Number of recent events: 1"), output);
        assertTrue(output.contains("Starred example/project"), output);
    }

    private static HttpResponse<String> activity(Map<String, List<String>> headers) {
        return new Response(GithubRequests.get(EVENTS), "[" + EVENT + "]", headers, 200);
    }

    private static Map<String, List<String>> next(String url) {
        return Map.of("Link", List.of("<" + url + ">; type=application/json; rel=\"next\""));
    }

    private static Reply reply(String body, Map<String, List<String>> headers) {
        return new Reply(body, headers, 200);
    }

    private static String output(ThrowingAction action) throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            action.run();
        } finally {
            System.setOut(original);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @FunctionalInterface private interface ThrowingAction { void run() throws Exception; }
    private record Reply(String body, Map<String, List<String>> headers, int status) { }

    private record Response(HttpRequest request, String body,
            Map<String, List<String>> headerValues, int statusCode) implements HttpResponse<String> {
        public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        public HttpHeaders headers() { return HttpHeaders.of(headerValues, (name, value) -> true); }
        public Optional<SSLSession> sslSession() { return Optional.empty(); }
        public URI uri() { return request.uri(); }
        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    /** Scripted transport: no sockets, live API calls or credentials are used. */
    private static final class ScriptedClient extends HttpClient {
        final Deque<Object> steps;
        final List<HttpRequest> requests = new ArrayList<>();
        ScriptedClient(Object... steps) { this.steps = new ArrayDeque<>(List.of(steps)); }

        @Override @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            requests.add(request);
            if (steps.isEmpty()) throw new AssertionError("Unexpected request: " + request.uri());
            Object step = steps.removeFirst();
            if (step instanceof IOException failure) throw failure;
            if (step instanceof InterruptedException failure) throw failure;
            Reply reply = (Reply) step;
            return (HttpResponse<T>) new Response(request, reply.body(), reply.headers(), reply.status());
        }
        public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        public Optional<Duration> connectTimeout() { return Optional.empty(); }
        public Redirect followRedirects() { return Redirect.NEVER; }
        public Optional<Authenticator> authenticator() { return Optional.empty(); }
        public Optional<ProxySelector> proxy() { return Optional.empty(); }
        public Version version() { return Version.HTTP_1_1; }
        public Optional<Executor> executor() { return Optional.empty(); }
        public SSLParameters sslParameters() { return new SSLParameters(); }
        public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler) { throw new UnsupportedOperationException(); }
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push)
                { throw new UnsupportedOperationException(); }
    }
}
