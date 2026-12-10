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
                    ? new String(new GZIPInputStream(new ByteArrayInputStream(body)).readAllBytes(), StandardCharsets.UTF_8)
                    : new String(body, StandardCharsets.UTF_8));
            }
            if (url.endsWith("/live-sessions")) return new LiveClient.Response(status, "{\"id\":\"s-1\",\"max_batch_events\":500}", null);
            return new LiveClient.Response(status, "{}", null);
        }
    }

    @Test
    void events_are_sent_in_gzip_batches_then_run_finished() throws IOException {
        Platform platform = new Platform();
        LiveClient client = new LiveClient(env(), "JUNIT", "ju", platform);
        client.expectedTotal(2);
        client.start();
        client.push("TEST_FINISHED", Map.of("test", Map.of("name", "paie", "status", "PASSED", "attempt_no", 1)));
        client.finish();

        assertEquals("POST https://ta.example/api/v1/projects/p-1/live-sessions", platform.urls.get(0));
        assertTrue(platform.bodies.get(0).contains("\"external_run_id\":\"777\""));
        String events = String.join("", platform.bodies.subList(1, platform.bodies.size()));
        assertTrue(events.contains("\"schema_version\":1"));
        assertTrue(events.contains("\"type\":\"TEST_FINISHED\""));
        assertTrue(events.contains("\"type\":\"RUN_FINISHED\",\"expected_total\":2"));
        String file = Files.readString(tmp.resolve("live.json"));
        assertEquals("s-1", Json.field(file, "live_session_id"));
        assertEquals("777", Json.field(file, "external_run_id"));
    }

    @Test
    void a_refused_opening_disables_the_client_and_removes_a_stale_file() throws IOException {
        Files.writeString(tmp.resolve("live.json"), "{\"live_session_id\":\"ancienne\"}");
        Platform platform = new Platform();
        platform.status = 403;
        LiveClient client = new LiveClient(env(), "JUNIT", "ju", platform);

        assertFalse(client.open());
        client.push("TEST_FINISHED", Map.of("test", Map.of("name", "t")));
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
        client.push("TEST_FINISHED", Map.of("test", Map.of("name", "t")));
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
        Files.writeString(config, "{\"url\": \"https://poste.example\", \"api_key\": \"ta_AbCdEfGh_k\"}");
        env.put("TEST_ANALYTICS_CONFIG", config.toString());

        LiveClient client = new LiveClient(env, "TESTNG", "tng", new Platform());

        assertTrue(client.runId.startsWith("local-"));
        assertEquals("https://poste.example", client.url);
        assertEquals("ta_AbCdEfGh_k", client.key);
        assertEquals("777-2", LiveClient.runIdOf(Map.of("GITHUB_RUN_ID", "777", "GITHUB_RUN_ATTEMPT", "2")));
        assertEquals("mine", LiveClient.runIdOf(Map.of("TEST_ANALYTICS_RUN_ID", "mine", "GITHUB_RUN_ATTEMPT", "2")));
    }

    @Test
    void json_escapes_text_and_skips_null_fields() {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("name", "a \"b\"\n");
        value.put("skip", null);
        value.put("suite_path", List.of("x"));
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
