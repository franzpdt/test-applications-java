package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The whole flow with real AWS STS and a local stand-in for the target service (which just answers 200 or,
 * without an Authorization header, 401). Needs an account with outbound identity federation enabled and
 * credentials in the environment. Run with:
 * <pre>
 * eval "$(aws configure export-credentials --format env)"
 * AWS_REGION=us-east-1 WIF_LIVE_TEST=true [WIF_CAPTURE_DIR=/dir] ./gradlew test --tests '*WifCallerLiveTest*' --rerun-tasks -i
 * </pre>
 * Use {@code -Dlogback.configurationFile=src/lambda/resources/logback.xml} (via JAVA_TOOL_OPTIONS) to see
 * the log lines as the Lambda writes them.
 */
class WifCallerLiveTest {

    /** Runs one case; with WIF_CAPTURE_DIR the route's JSON response is written to response-<name>.json. */
    private static Map<String, Object> run(WifCaller caller, String testCase, String alg, String name) throws Exception {
        Map<String, Object> body = caller.call(testCase, alg).body();
        String dir = System.getenv("WIF_CAPTURE_DIR");
        if (dir != null) {
            Path path = Path.of(dir);
            Files.createDirectories(path);
            Files.writeString(path.resolve("response-" + name + ".json"),
                    new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(body) + "\n");
        }
        return body;
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "WIF_LIVE_TEST", matches = "true")
    void flowAgainstRealStsAndALocalTarget() throws Exception {
        HttpServer target = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        target.createContext("/", exchange -> {
            boolean bearer = exchange.getRequestHeaders().getFirst("Authorization") != null;
            byte[] body = (bearer ? "{\"note\":\"local stand-in for the EC2 validator, token not checked\"}"
                    : "{\"error\":\"missing bearer token\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(bearer ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        target.start();
        try {
            Map<String, String> tags = new LinkedHashMap<>();
            tags.put("tenant", "tenant-a");
            tags.put("app", "project-api-wif");
            WifConfig config = new WifConfig("http://localhost:" + target.getAddress().getPort(),
                    List.of("example:tenant-a", "https://tenant-a.example.com"), 120, tags, "ES384");
            WifCaller caller = WifCaller.fromEnvironment(config);

            assertThat(run(caller, "ok", null, "ok-es384").get("result")).isEqualTo("ok");
            assertThat(run(caller, "ok", "RS256", "ok-rs256").get("result")).isEqualTo("ok");
            assertThat(run(caller, "tampered", null, "tampered").get("result")).isEqualTo("ok"); // stand-in does not check
            assertThat(run(caller, "none", null, "none").get("result")).isEqualTo("rejected-by-target");
        } finally {
            target.stop(0);
        }
    }
}
