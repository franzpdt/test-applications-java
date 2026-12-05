package com.example.projectapi;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import com.example.projectapi.model.Project;
import com.example.projectapi.model.ProjectStatus;
import com.example.projectapi.repository.ProjectRepository;
import com.example.projectapi.wif.ColdPathTiming;
import com.example.projectapi.wif.WifCaller;
import com.example.projectapi.wif.WifConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class LambdaHandler implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final Logger log = LoggerFactory.getLogger(LambdaHandler.class);

    private static final ProjectRepository repository = new ProjectRepository();
    private static final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static volatile boolean wifCallerInitialised;
    private static WifCaller wifCaller;

    static {
        log.info("LambdaHandler — seeding {} projects", 5);
        repository.save(new Project("Phoenix", "Core platform rewrite", ProjectStatus.ACTIVE, "alice", Instant.now()));
        repository.save(new Project("Nightwatch", "Observability and alerting stack", ProjectStatus.ACTIVE, "bob", Instant.now()));
        repository.save(new Project("Glacier", "Long-term data archival service", ProjectStatus.ON_HOLD, "carol", Instant.now()));
        repository.save(new Project("Helix", "DNA sequencing data pipeline", ProjectStatus.COMPLETED, "dave", Instant.now()));
        repository.save(new Project("Ember", "Legacy monolith decommission", ProjectStatus.ARCHIVED, "alice", Instant.now()));
        log.info("LambdaHandler — seed complete");
    }

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        String method = event.getRequestContext().getHttp().getMethod();
        String path = event.getRawPath();
        Map<String, String> params = event.getQueryStringParameters();

        log.info("{} {} requestId={}", method, path, context.getAwsRequestId());

        try {
            if ("GET".equals(method)) {

                if ("/api/projects".equals(path)) {
                    List<Project> projects = repository.findAll();
                    log.info("GET /api/projects — returning {} project(s)", projects.size());
                    return ok(mapper.writeValueAsString(projects));
                }

                if (path.matches("/api/projects/\\d+")) {
                    long id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
                    log.info("GET /api/projects/{}", id);
                    Optional<Project> project = repository.findById(id);
                    if (project.isPresent()) {
                        log.info("GET /api/projects/{} — found: name='{}', status={}",
                                id, project.get().getName(), project.get().getStatus());
                        return ok(serialize(project.get()));
                    } else {
                        log.warn("GET /api/projects/{} — not found", id);
                        return response(404, "Not Found");
                    }
                }

                if ("/api/wif/call".equals(path)) {
                    return wifCall(params);
                }

                if ("/api/stress/memory".equals(path)) {
                    log.warn("GET /api/stress/memory — triggering unbounded OOM in background thread");
                    Thread t = new Thread(() -> {
                        log.warn("memory-stress (lambda) — allocating until OOM");
                        List<byte[]> sink = new ArrayList<>();
                        while (true) sink.add(new byte[10 * 1024 * 1024]);
                    });
                    t.setDaemon(false);
                    t.start();
                    return ok("OutOfMemoryError triggered in background thread");
                }

                if ("/api/stress/cpu".equals(path)) {
                    int duration = 60;
                    if (params != null && params.containsKey("duration")) {
                        duration = Math.min(300, Math.max(1, Integer.parseInt(params.get("duration"))));
                    }
                    int seconds = duration;
                    int threads = Runtime.getRuntime().availableProcessors();
                    log.info("GET /api/stress/cpu — duration={}s, threads={}", seconds, threads);

                    long deadlineMs = System.currentTimeMillis() + seconds * 1000L;
                    ExecutorService executor = Executors.newFixedThreadPool(threads);
                    for (int i = 0; i < threads; i++) {
                        executor.submit(() -> {
                            while (System.currentTimeMillis() < deadlineMs) {}
                        });
                    }
                    executor.shutdown();
                    try {
                        executor.awaitTermination(seconds + 5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    log.info("GET /api/stress/cpu — completed after {}s", seconds);
                    return ok("CPU stress completed after " + seconds + " second(s)");
                }
            }

            log.warn("{} {} — no route matched, returning 404", method, path);
            return response(404, "Not Found");

        } catch (Exception e) {
            log.error("{} {} — unhandled exception: {}", method, path, e.getMessage(), e);
            return response(500, "Internal Server Error: " + e.getMessage());
        }
    }

    /**
     * AWS outbound identity federation test: get a token from AWS STS, call the target service with it
     * and report what happened. Only available when WIF_TARGET_URL and WIF_AUDIENCES are set.
     * Query parameters: case (ok, none, tampered, expired, wrong-aud, long-duration, wrong-tag), alg (ES384, RS256).
     */
    private APIGatewayV2HTTPResponse wifCall(Map<String, String> params) throws Exception {
        WifCaller caller = wifCaller();
        if (caller == null) {
            log.warn("GET /api/wif/call — WIF_TARGET_URL / WIF_AUDIENCES not set, returning 404");
            return response(404, "Not Found");
        }
        WifCaller.Result result = caller.call(params == null ? null : params.get("case"),
                params == null ? null : params.get("alg"));
        return response(result.status(), serialize(result.body()));
    }

    private static WifCaller wifCaller() {
        if (!wifCallerInitialised) {
            synchronized (LambdaHandler.class) {
                if (!wifCallerInitialised) {
                    long start = System.nanoTime();
                    WifConfig config = WifConfig.fromEnvironment();
                    wifCaller = config == null ? null : WifCaller.fromEnvironment(config);
                    ColdPathTiming.recordCallerInit((System.nanoTime() - start) / 1_000_000);
                    wifCallerInitialised = true;
                }
            }
        }
        return wifCaller;
    }

    private String serialize(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.error("serialize — failed to serialize {}: {}", obj.getClass().getSimpleName(), e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }

    private APIGatewayV2HTTPResponse ok(String body) {
        return response(200, body);
    }

    private APIGatewayV2HTTPResponse response(int statusCode, String body) {
        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(statusCode)
                .withBody(body)
                .withHeaders(Map.of("Content-Type", "application/json"))
                .build();
    }
}
