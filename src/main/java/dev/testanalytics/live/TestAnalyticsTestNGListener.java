package dev.testanalytics.live;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.testng.IExecutionListener;
import org.testng.ITestListener;
import org.testng.ITestResult;

/**
 * Listener TestNG du live de Test Analytics, découvert par ServiceLoader dès que le jar est sur
 * le classpath de test (ou déclaré par `listener` / `@Listeners`) ; inerte sans
 * TEST_ANALYTICS_LIVE=1. Qualifié avec Maven Surefire 3.5 + TestNG 7.10 : l'identité envoyée est
 * celle des rapports Surefire (suite et classname = classe, nom = méthode,
 * `methode[p1, p2](N)` pour la N-ième ligne d'un data provider ; toute exception est un échec,
 * comme dans ces rapports). Un essai relancé par un IRetryAnalyzer est un essai de plus du même
 * test ; `enabled = false`, absent des rapports, n'est pas envoyé.
 */
public class TestAnalyticsTestNGListener implements ITestListener, IExecutionListener {
    private final LiveClient client;
    private final Map<String, Integer> attempts = new ConcurrentHashMap<>();
    private final Set<String> seen = ConcurrentHashMap.newKeySet();

    public TestAnalyticsTestNGListener() {
        this(LiveClient.shared("TESTNG", "tng"));
    }

    TestAnalyticsTestNGListener(LiveClient client) {
        this.client = client;
    }

    @Override
    public void onTestStart(ITestResult result) {
        if (!client.isEnabled()) return;
        LiveClient.guard(() -> {
            Map<String, Object> test = identity(result);
            test.put("attempt_no", attempts.merge(key(test), 1, Integer::sum));
            test.put("worker_id", LiveClient.worker());
            client.push("TEST_STARTED", Collections.singletonMap("test", test));
        });
    }

    @Override
    public void onTestSuccess(ITestResult result) {
        finished(result, "PASSED");
    }

    @Override
    public void onTestFailure(ITestResult result) {
        finished(result, "FAILED");
    }

    @Override
    public void onTestFailedButWithinSuccessPercentage(ITestResult result) {
        finished(result, "PASSED");
    }

    @Override
    public void onTestSkipped(ITestResult result) {
        // Essai en échec que l'IRetryAnalyzer relance : TestNG le signale comme sauté.
        if (result.wasRetried()) {
            finished(result, "FAILED");
        } else {
            finished(result, "SKIPPED");
        }
    }

    @Override
    public void onExecutionFinish() {
        if (!seen.isEmpty()) client.expectedTotal(seen.size());
    }

    private void finished(ITestResult result, String status) {
        if (!client.isEnabled()) return;
        LiveClient.guard(() -> {
            Map<String, Object> test = identity(result);
            String key = key(test);
            // Test sauté sans avoir démarré (dépendance en échec) : premier essai.
            test.put("attempt_no", attempts.computeIfAbsent(key, k -> 1));
            seen.add(key);
            test.put("status", status);
            long duration = result.getEndMillis() - result.getStartMillis();
            if (duration >= 0 && result.getStartMillis() > 0) test.put("duration_ms", duration);
            test.put("worker_id", LiveClient.worker());
            client.push("TEST_FINISHED", Collections.singletonMap("test", test));
        });
    }

    /** Nom et suite du rapport Surefire. */
    static Map<String, Object> identity(ITestResult result) {
        String className = result.getTestClass().getRealClass().getName();
        String name = result.getName();
        Object[] parameters = result.getParameters();
        if (parameters != null && parameters.length > 0) {
            // Comme Surefire : N = invocation en cours de la méthode, lue dans ce même rappel.
            name += Arrays.toString(parameters) + "(" + result.getMethod().getCurrentInvocationCount() + ")";
        }
        Map<String, Object> test = new LinkedHashMap<>();
        test.put("name", name.length() > 500 ? name.substring(0, 500) : name);
        test.put("classname", className);
        test.put("suite_path", Collections.singletonList(className));
        return test;
    }

    private static String key(Map<String, Object> test) {
        return test.get("classname") + "#" + test.get("name");
    }
}
