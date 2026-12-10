package dev.testanalytics.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

/**
 * Client live de Test Analytics pour la JVM, même contrat que les clients Python et
 * JavaScript (contrat live v1, guide d'intégration de votre instance). Un fil d'arrière-plan ouvre la session puis
 * envoie les événements par lots compressés chaque seconde ; à l'arrêt de la JVM, il envoie
 * RUN_FINISHED et les derniers événements (10 s au plus). Le live ne gêne jamais les tests :
 * toute erreur le désactive avec un avertissement, le rapport final fait foi.
 *
 * <p>Variables : TEST_ANALYTICS_LIVE=1, TEST_ANALYTICS_URL, TEST_ANALYTICS_API_KEY (sinon
 * `test-analytics login`), TEST_ANALYTICS_PROJECT, TEST_ANALYTICS_RUN_ID (sinon CI, sinon
 * identifiant local), TEST_ANALYTICS_BRANCH, TEST_ANALYTICS_BUILD_ID,
 * TEST_ANALYTICS_LIVE_SESSION_FILE.
 */
public final class LiveClient {
    static final String SESSION_FILE = ".test-analytics-live.json";
    private static final String[] RUN_ID_VARIABLES = {
        "TEST_ANALYTICS_RUN_ID", "CI_PIPELINE_ID", "GITHUB_RUN_ID", "BUILD_TAG", "BUILD_BUILDID",
    };
    private static final int BUFFER_MAX = 10_000;
    private static LiveClient shared;

    /** Envoi HTTP ; remplaçable dans les tests. */
    interface Transport {
        Response send(String method, String url, Map<String, String> headers, byte[] body) throws IOException;
    }

    static final class Response {
        final int status;
        final String body;
        final String retryAfter;

        Response(int status, String body, String retryAfter) {
            this.status = status;
            this.body = body;
            this.retryAfter = retryAfter;
        }
    }

    private final Map<String, String> env;
    private final Transport transport;
    private final String framework;
    private final String eventPrefix;
    private final String instance = hex(6);
    private final AtomicLong sequence = new AtomicLong();
    private final List<Map<String, Object>> buffer = new ArrayList<>();
    private final Object lock = new Object();
    final String url;
    final String key;
    final String runId;
    private volatile boolean enabled;
    private volatile boolean finishing;
    private volatile Integer expectedTotal;
    private String sessionId;
    private int batchSize = 200;
    private int failures;
    private Thread sender;

    LiveClient(Map<String, String> env, String framework, String prefix, Transport transport) {
        this.env = env;
        this.framework = framework;
        this.eventPrefix = prefix;
        this.transport = transport;
        boolean live = enabled(env.get("TEST_ANALYTICS_LIVE"));
        Map<String, String> saved = live ? cliConfig(env) : Collections.<String, String>emptyMap();
        this.url = trimSlash(first(env.get("TEST_ANALYTICS_URL"), saved.get("url")));
        this.key = first(env.get("TEST_ANALYTICS_API_KEY"), saved.get("api_key"));
        this.runId = live ? runIdOf(env) : null;
        this.enabled = live && url != null && key != null && runId != null;
    }

    /** Client unique de la JVM (Surefire relance les tests en échec dans la même JVM). */
    public static synchronized LiveClient shared(String framework, String prefix) {
        if (shared == null) {
            shared = new LiveClient(System.getenv(), framework, prefix, LiveClient::httpSend);
            shared.start();
            if (shared.enabled) {
                Runtime.getRuntime().addShutdownHook(new Thread(shared::finish, "test-analytics-live-finish"));
            }
        }
        return shared;
    }

    static boolean enabled(String value) {
        return value != null && (value.equalsIgnoreCase("1") || value.equalsIgnoreCase("true") || value.equalsIgnoreCase("yes"));
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void expectedTotal(int total) {
        this.expectedTotal = total;
    }

    /** Ouvre la session en arrière-plan : les événements reçus d'ici là attendent. */
    void start() {
        if (!enabled) return;
        sender = new Thread(this::loop, "test-analytics-live");
        sender.setDaemon(true);
        sender.start();
    }

    public void push(String type, Map<String, Object> extra) {
        if (!enabled) return;
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_id", eventPrefix + "-" + instance + "-" + sequence.incrementAndGet());
        event.put("type", type);
        event.putAll(extra);
        synchronized (lock) {
            if (buffer.size() >= BUFFER_MAX) buffer.remove(0);
            buffer.add(event);
        }
    }

    /** Envoie RUN_FINISHED et vide le tampon, 10 s au plus ; appelé à l'arrêt de la JVM. */
    public void finish() {
        if (!enabled || finishing) return;
        Map<String, Object> extra = new LinkedHashMap<>();
        if (expectedTotal != null) extra.put("expected_total", expectedTotal);
        push("RUN_FINISHED", extra);
        finishing = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        try {
            if (sender != null) sender.join(TimeUnit.SECONDS.toMillis(10));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void loop() {
        if (!open()) return;
        while (enabled) {
            flush();
            if (finishing) {
                flush();
                return;
            }
            synchronized (lock) {
                try {
                    if (!finishing) lock.wait(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    boolean open() {
        Path file = sessionFile();
        try {
            String project = env.get("TEST_ANALYTICS_PROJECT");
            if (project == null || project.isEmpty()) {
                project = Json.field(call("GET", "/api/v1/api-keys/current", null).body, "project_id");
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("external_run_id", runId);
            body.put("framework", framework);
            body.put("branch", blankToNull(env.get("TEST_ANALYTICS_BRANCH")));
            body.put("build_id", blankToNull(env.get("TEST_ANALYTICS_BUILD_ID")));
            Response opened = call("POST", "/api/v1/projects/" + project + "/live-sessions",
                Json.write(body).getBytes(StandardCharsets.UTF_8));
            sessionId = Json.field(opened.body, "id");
            String max = Json.field(opened.body, "max_batch_events");
            if (max != null) batchSize = Math.min(200, Integer.parseInt(max));
            if (file != null) {
                Map<String, Object> content = new LinkedHashMap<>();
                content.put("live_session_id", sessionId);
                content.put("external_run_id", runId);
                try {
                    Files.write(file, Json.write(content).getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // fichier facultatif
                }
            }
            return sessionId != null;
        } catch (IOException | RuntimeException error) {
            disable("ouverture de la session live impossible (" + error.getMessage() + ")");
            // Pas de session pour cette exécution : un ancien fichier ne doit rien rattacher.
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // fichier facultatif
                }
            }
            return false;
        }
    }

    void flush() {
        while (enabled) {
            List<Map<String, Object>> batch;
            synchronized (lock) {
                if (buffer.isEmpty()) return;
                batch = new ArrayList<>(buffer.subList(0, Math.min(batchSize, buffer.size())));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("schema_version", 1);
            body.put("events", batch);
            try {
                call("POST", "/api/v1/live-sessions/" + sessionId + "/events", gzip(Json.write(body)));
                synchronized (lock) {
                    buffer.subList(0, batch.size()).clear();
                }
                failures = 0;
            } catch (Refused error) {
                disable(error.getMessage());
            } catch (IOException | RuntimeException error) {
                if (++failures >= 5) disable(error.getMessage());
                return;
            }
        }
    }

    private static final class Refused extends IOException {
        Refused(String message) {
            super(message);
        }
    }

    private Response call(String method, String route, byte[] body) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + key);
        if (body != null) headers.put("Content-Type", "application/json");
        if (route.endsWith("/events")) headers.put("Content-Encoding", "gzip");
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Response response = transport.send(method, url + route, headers, body);
                if (response.status < 400) return response;
                if (response.status != 429 && response.status < 500) {
                    throw new Refused("refusé (HTTP " + response.status + ")");
                }
                last = new IOException("HTTP " + response.status);
                long wait = response.retryAfter != null ? Math.min(10, parseLong(response.retryAfter)) * 1000 : 0;
                sleep(wait > 0 ? wait : backoff(attempt));
                continue;
            } catch (Refused error) {
                throw error;
            } catch (IOException error) {
                last = error;
            }
            if (attempt < 2) sleep(backoff(attempt));
        }
        throw last;
    }

    private void disable(String reason) {
        if (enabled) {
            System.err.println("Live Test Analytics désactivé : " + reason + " ; le rapport final suffit.");
        }
        enabled = false;
        synchronized (lock) {
            buffer.clear();
        }
    }

    List<Map<String, Object>> pending() {
        synchronized (lock) {
            return new ArrayList<>(buffer);
        }
    }

    private Path sessionFile() {
        String name = env.containsKey("TEST_ANALYTICS_LIVE_SESSION_FILE") ? env.get("TEST_ANALYTICS_LIVE_SESSION_FILE") : SESSION_FILE;
        return name == null || name.isEmpty() ? null : Paths.get(name);
    }

    /** Exécute un rappel de listener : une erreur de l'adaptateur ne fait jamais échouer les tests. */
    static void guard(Runnable callback) {
        try {
            callback.run();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable error) {
            if (shared != null && shared.enabled) shared.disable("erreur de l'adaptateur (" + error + ")");
        }
    }

    /** Fil d'exécution du test, borné à la taille du contrat. */
    static String worker() {
        String name = Thread.currentThread().getName();
        return name.length() > 100 ? name.substring(0, 100) : name;
    }

    // --- Identifiant d'exécution et configuration, comme les clients Python et JavaScript ---

    static String runIdOf(Map<String, String> env) {
        for (String name : RUN_ID_VARIABLES) {
            String value = env.get(name);
            if (value != null && !value.isEmpty()) {
                if (env.get("GITHUB_RUN_ATTEMPT") != null && !name.equals("TEST_ANALYTICS_RUN_ID")) {
                    return value + "-" + env.get("GITHUB_RUN_ATTEMPT");
                }
                return value;
            }
        }
        if (enabled(env.get("TEST_ANALYTICS_LIVE_RESUME"))) {
            String file = env.getOrDefault("TEST_ANALYTICS_LIVE_SESSION_FILE", SESSION_FILE);
            try {
                String resumed = Json.field(read(Paths.get(file)), "external_run_id");
                if (resumed != null) return resumed;
            } catch (IOException | RuntimeException ignored) {
                // pas de fichier : nouvelle exécution
            }
        }
        return localRunId();
    }

    /** Exécution locale (poste, sans CI) : machine, heure UTC, aléa. */
    static String localRunId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            host = "poste";
        }
        host = host.replaceAll("[^A-Za-z0-9_-]", "-");
        host = host.substring(0, Math.min(40, host.length()));
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        return "local-" + (host.isEmpty() ? "poste" : host) + "-" + stamp + "-" + hex(3);
    }

    /** Configuration de `test-analytics login` (même fichier que la CLI). */
    static Map<String, String> cliConfig(Map<String, String> env) {
        String explicit = env.get("TEST_ANALYTICS_CONFIG");
        Path file;
        if (explicit != null && !explicit.isEmpty()) {
            file = Paths.get(explicit);
        } else {
            String base = System.getProperty("os.name", "").startsWith("Windows") && env.get("APPDATA") != null
                ? env.get("APPDATA")
                : first(env.get("XDG_CONFIG_HOME"), Paths.get(System.getProperty("user.home"), ".config").toString());
            file = Paths.get(base, "test-analytics", "config.json");
        }
        try {
            String json = read(file);
            Map<String, String> config = new LinkedHashMap<>();
            String url = Json.field(json, "url");
            String key = Json.field(json, "api_key");
            if (url != null) config.put("url", url);
            if (key != null) config.put("api_key", key);
            return config;
        } catch (IOException | RuntimeException e) {
            return Collections.emptyMap();
        }
    }

    // --- Outils ---

    // HttpURLConnection (Java 8+) : HTTP/1.1, que tous les serveurs acceptent en clair.
    static Response httpSend(String method, String url, Map<String, String> headers, byte[] body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(2000);
            connection.setRequestMethod(method);
            for (Map.Entry<String, String> header : headers.entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                connection.getOutputStream().write(body);
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new Response(status, stream == null ? "" : readAll(stream), connection.getHeaderField("Retry-After"));
        } finally {
            connection.disconnect();
        }
    }

    static String readAll(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
            zip.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static long backoff(int attempt) {
        return (long) (Math.min(4000, 250L << attempt) * (0.5 + Math.random()));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String hex(int bytes) {
        byte[] random = new byte[bytes];
        new SecureRandom().nextBytes(random);
        StringBuilder out = new StringBuilder();
        for (byte b : random) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static String first(String a, String b) {
        return a != null && !a.isEmpty() ? a : b;
    }

    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String trimSlash(String value) {
        return value == null ? null : value.replaceAll("/+$", "");
    }
}
