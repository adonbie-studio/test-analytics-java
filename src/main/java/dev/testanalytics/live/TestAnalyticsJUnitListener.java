package dev.testanalytics.live;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Listener JUnit Platform (JUnit 5) du live de Test Analytics, découvert par ServiceLoader dès
 * que le jar est sur le classpath de test ; inerte sans TEST_ANALYTICS_LIVE=1. Qualifié avec
 * Maven Surefire 3.5 + JUnit 5.11 : l'identité envoyée est celle des rapports Surefire (suite et
 * classname = classe, nom = méthode, `methode(int, String)[N]` pour la N-ième invocation d'un
 * test paramétré ; @DisplayName ignoré, comme Surefire). Une relance de Surefire
 * (rerunFailingTestsCount) est un essai de plus du même test.
 */
public class TestAnalyticsJUnitListener implements TestExecutionListener {
    // Partagés par la JVM : chaque relance de Surefire crée un nouveau listener.
    private static final Map<String, Integer> ATTEMPTS = new ConcurrentHashMap<>();
    private final Map<String, Integer> attempts;
    private final Map<String, Long> started = new ConcurrentHashMap<>();
    private final LiveClient client;
    private TestPlan plan;

    public TestAnalyticsJUnitListener() {
        this(LiveClient.shared("JUNIT", "ju"), ATTEMPTS);
    }

    TestAnalyticsJUnitListener(LiveClient client, Map<String, Integer> attempts) {
        this.client = client;
        this.attempts = attempts;
    }

    @Override
    public void testPlanExecutionStarted(TestPlan testPlan) {
        LiveClient.guard(() -> {
            // Relance de Surefire : un nouveau plan dans la même JVM ; le total reste le premier.
            if (client.isEnabled() && attempts.isEmpty()) {
                client.expectedTotal((int) testPlan.countTestIdentifiers(TestIdentifier::isTest));
            }
            plan = testPlan;
        });
    }

    @Override
    public void executionStarted(TestIdentifier id) {
        LiveClient.guard(() -> {
            if (!id.isTest() || !client.isEnabled()) return;
            Map<String, Object> test = identity(id);
            if (test == null) return;
            int attempt = attempts.merge(id.getUniqueId(), 1, Integer::sum);
            started.put(id.getUniqueId(), System.nanoTime());
            test.put("attempt_no", attempt);
            test.put("worker_id", LiveClient.worker());
            client.push("TEST_STARTED", Collections.singletonMap("test", test));
        });
    }

    @Override
    public void executionSkipped(TestIdentifier id, String reason) {
        LiveClient.guard(() -> {
            if (!client.isEnabled()) return;
            if (!id.isTest()) {
                // Classe @Disabled : Surefire rapporte chacun de ses tests comme sauté.
                if (plan != null) plan.getDescendants(id).stream().filter(TestIdentifier::isTest).forEach(t -> executionSkipped(t, reason));
                return;
            }
            Map<String, Object> test = identity(id);
            if (test == null) return;
            test.put("attempt_no", attempts.merge(id.getUniqueId(), 1, Integer::sum));
            test.put("status", "SKIPPED");
            client.push("TEST_FINISHED", Collections.singletonMap("test", test));
        });
    }

    @Override
    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        LiveClient.guard(() -> {
            if (!id.isTest() || !client.isEnabled()) return;
            Map<String, Object> test = identity(id);
            if (test == null) return;
            test.put("attempt_no", attempts.getOrDefault(id.getUniqueId(), 1));
            test.put("status", status(result));
            Long since = started.remove(id.getUniqueId());
            if (since != null) test.put("duration_ms", (System.nanoTime() - since) / 1_000_000);
            test.put("worker_id", LiveClient.worker());
            client.push("TEST_FINISHED", Collections.singletonMap("test", test));
        });
    }

    /** Statut comme Surefire : AssertionError = échec, autre exception = erreur, abandon = sauté. */
    static String status(TestExecutionResult result) {
        switch (result.getStatus()) {
            case SUCCESSFUL:
                return "PASSED";
            case ABORTED:
                return "SKIPPED";
            default:
                return result.getThrowable().filter(t -> t instanceof AssertionError).isPresent() ? "FAILED" : "ERROR";
        }
    }

    /** Nom et suite du rapport Surefire ; null pour une source qui n'est pas une méthode. */
    static Map<String, Object> identity(TestIdentifier id) {
        Optional<MethodSource> source = id.getSource().filter(MethodSource.class::isInstance).map(MethodSource.class::cast);
        if (!source.isPresent()) return null;
        MethodSource method = source.get();
        String name = method.getMethodName();
        if (isInvocation(id)) {
            name += "(" + simpleTypes(method.getMethodParameterTypes()) + ")[" + invocationIndex(id) + "]";
        }
        Map<String, Object> test = new LinkedHashMap<>();
        test.put("name", name);
        test.put("classname", method.getClassName());
        test.put("suite_path", Collections.singletonList(method.getClassName()));
        return test;
    }

    private static boolean isInvocation(TestIdentifier id) {
        return id.getUniqueId().matches(".*/\\[[a-z-]*invocation:#\\d+\\]$");
    }

    private static String invocationIndex(TestIdentifier id) {
        String uid = id.getUniqueId();
        return uid.substring(uid.lastIndexOf('#') + 1, uid.length() - 1);
    }

    private static String simpleTypes(String types) {
        if (types == null || types.isEmpty()) return "";
        return Arrays.stream(types.split(","))
            .map(String::trim)
            .map(t -> t.substring(t.lastIndexOf('.') + 1))
            .collect(Collectors.joining(", "));
    }

}
