package dev.testanalytics.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.TestExecutionResult;
import org.opentest4j.AssertionFailedError;

class LiveClientTest {
    /** Map.of de Java 9, pour des tests qui tournent aussi sur Java 8. */
    @SuppressWarnings("unchecked")
    static <V> Map<String, V> map(Object... keysAndValues) {
        Map<String, V> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) map.put((String) keysAndValues[i], (V) keysAndValues[i + 1]);
        return map;
    }

    @TempDir
    Path tmp;

    private Map<String, String> env() {
        Map<String, String> env = new HashMap<>();
        env.put("TEST_ANALYTICS_LIVE", "1");
        env.put("TEST_ANALYTICS_URL", "https://ta.example/");
        env.put("TEST_ANALYTICS_API_KEY", "ta_AbCdEfGh_secret");
        env.put("TEST_ANALYTICS_PROJECT", "p-1");
        env.put("CI_PIPELINE_ID", "777");
        env.put("TEST_ANALYTICS_LIVE_SESSION_FILE", tmp.resolve("live.json").toString());
        env.put("TEST_ANALYTICS_CONFIG", tmp.resolve("absent.json").toString());
        return env;
    }

    static final class Platform implements LiveClient.Transport {
        final List<String> urls = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        int status = 200;

        @Override
        public LiveClient.Response send(String method, String url, Map<String, String> headers, byte[] body) throws IOException {
            urls.add(method + " " + url);
            if (body != null) {
                bodies.add("gzip".equals(headers.get("Content-Encoding"))
                    ? LiveClient.readAll(new GZIPInputStream(new ByteArrayInputStream(body)))
                    : new String(body, StandardCharsets.UTF_8));
            }
            if (url.endsWith("/live-sessions")) return new LiveClient.Response(status, "{\"id\":\"s-1\",\"max_batch_events\":500}", null);
            return new LiveClient.Response(status, "{}", null);
        }
    }

    @Test
    void the_real_http_client_talks_to_a_server() throws Exception {
        com.sun.net.httpserver.HttpServer server =
            com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<String>());
        server.createContext("/", exchange -> {
            byte[] body = LiveClient.readAll(exchange.getRequestBody()).getBytes(StandardCharsets.UTF_8);
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                + exchange.getRequestHeaders().getFirst("Authorization") + " "
                + exchange.getRequestHeaders().getFirst("Content-Encoding") + " " + body.length);
            boolean opening = exchange.getRequestURI().getPath().endsWith("/live-sessions");
            byte[] reply = (opening ? "{\"id\":\"s-9\",\"max_batch_events\":500}" : "{}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "1");
            exchange.sendResponseHeaders(opening ? 201 : 202, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            Map<String, String> env = env();
            env.put("TEST_ANALYTICS_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            LiveClient client = new LiveClient(env, "JUNIT", "ju", LiveClient::httpSend);
            client.start();
            client.push("TEST_FINISHED", map("test", map("name", "paie", "status", "PASSED")));
            client.finish();

            LiveClient.Response refused = LiveClient.httpSend(
                "GET", "http://127.0.0.1:" + server.getAddress().getPort() + "/x", map(), null);
            assertEquals(202, refused.status);
            assertEquals("1", refused.retryAfter);
            assertTrue(seen.get(0).startsWith("POST /api/v1/projects/p-1/live-sessions Bearer ta_AbCdEfGh_secret null "));
            assertTrue(seen.stream().anyMatch(line -> line.startsWith("POST /api/v1/live-sessions/s-9/events Bearer ta_AbCdEfGh_secret gzip ")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void events_are_sent_in_gzip_batches_then_run_finished() throws IOException {
        Platform platform = new Platform();
        LiveClient client = new LiveClient(env(), "JUNIT", "ju", platform);
        client.expectedTotal(2);
        client.start();
        client.push("TEST_FINISHED", map("test", map("name", "paie", "status", "PASSED", "attempt_no", 1)));
        client.finish();

        assertEquals("POST https://ta.example/api/v1/projects/p-1/live-sessions", platform.urls.get(0));
        assertTrue(platform.bodies.get(0).contains("\"external_run_id\":\"777\""));
        String events = String.join("", platform.bodies.subList(1, platform.bodies.size()));
        assertTrue(events.contains("\"schema_version\":1"));
        assertTrue(events.contains("\"type\":\"TEST_FINISHED\""));
        assertTrue(events.contains("\"type\":\"RUN_FINISHED\",\"expected_total\":2"));
        String file = new String(Files.readAllBytes(tmp.resolve("live.json")), StandardCharsets.UTF_8);
        assertEquals("s-1", Json.field(file, "live_session_id"));
        assertEquals("777", Json.field(file, "external_run_id"));
    }

    @Test
    void a_refused_opening_disables_the_client_and_removes_a_stale_file() throws IOException {
        Files.write(tmp.resolve("live.json"), "{\"live_session_id\":\"ancienne\"}".getBytes(StandardCharsets.UTF_8));
        Platform platform = new Platform();
        platform.status = 403;
        LiveClient client = new LiveClient(env(), "JUNIT", "ju", platform);

        assertFalse(client.open());
        client.push("TEST_FINISHED", map("test", map("name", "t")));
        assertFalse(client.isEnabled());
        assertTrue(client.pending().isEmpty());
        assertFalse(Files.exists(tmp.resolve("live.json")));
    }

    @Test
    void without_live_nothing_is_sent() {
        Map<String, String> env = env();
        env.remove("TEST_ANALYTICS_LIVE");
        Platform platform = new Platform();
        LiveClient client = new LiveClient(env, "JUNIT", "ju", platform);
        client.start();
        client.push("TEST_FINISHED", map("test", map("name", "t")));
        client.finish();

        assertFalse(client.isEnabled());
        assertTrue(platform.urls.isEmpty());
    }

    @Test
    void a_local_run_gets_its_own_id_and_reads_the_login_configuration() throws IOException {
        Map<String, String> env = env();
        env.remove("CI_PIPELINE_ID");
        env.remove("TEST_ANALYTICS_URL");
        env.remove("TEST_ANALYTICS_API_KEY");
        Path config = tmp.resolve("config.json");
        Files.write(config, "{\"url\": \"https://poste.example\", \"api_key\": \"ta_AbCdEfGh_k\"}".getBytes(StandardCharsets.UTF_8));
        env.put("TEST_ANALYTICS_CONFIG", config.toString());

        LiveClient client = new LiveClient(env, "TESTNG", "tng", new Platform());

        assertTrue(client.runId.startsWith("local-"));
        assertEquals("https://poste.example", client.url);
        assertEquals("ta_AbCdEfGh_k", client.key);
        assertEquals("777-2", LiveClient.runIdOf(map("GITHUB_RUN_ID", "777", "GITHUB_RUN_ATTEMPT", "2")));
        assertEquals("mine", LiveClient.runIdOf(map("TEST_ANALYTICS_RUN_ID", "mine", "GITHUB_RUN_ATTEMPT", "2")));
    }

    @Test
    void json_escapes_text_and_skips_null_fields() {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("name", "a \"b\"\n");
        value.put("skip", null);
        value.put("suite_path", java.util.Collections.singletonList("x"));
        assertEquals("{\"name\":\"a \\\"b\\\"\\n\",\"suite_path\":[\"x\"]}", Json.write(value));
        assertEquals("a \"b\"", Json.field("{\"name\": \"a \\\"b\\\"\"}", "name"));
        assertEquals("500", Json.field("{\"max_batch_events\": 500}", "max_batch_events"));
    }

    @Test
    void junit_statuses_follow_surefire() {
        assertEquals("PASSED", TestAnalyticsJUnitListener.status(TestExecutionResult.successful()));
        assertEquals("FAILED", TestAnalyticsJUnitListener.status(TestExecutionResult.failed(new AssertionFailedError("x"))));
        assertEquals("ERROR", TestAnalyticsJUnitListener.status(TestExecutionResult.failed(new IllegalStateException("x"))));
        assertEquals("SKIPPED", TestAnalyticsJUnitListener.status(TestExecutionResult.aborted(null)));
    }

    @Test
    void a_failing_callback_never_reaches_the_tests() {
        LiveClient.guard(() -> {
            throw new NoClassDefFoundError("org/junit/platform/launcher/TestExecutionListener");
        });
    }
}
