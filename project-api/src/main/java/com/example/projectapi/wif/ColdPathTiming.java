package com.example.projectapi.wif;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * Timing of the first (cold) call in an execution environment, to find out where the time of the first STS request goes.
 * <p>
 * The real call is not changed: its phases are only timed (setting up the caller, the token request as a whole and the
 * HTTP exchange inside it, the call to the target). <b>After</b> it, on the same cold invocation, a probe repeats the
 * network work on the now warm JVM: DNS lookup, TCP connect and TLS handshake to the STS endpoint (each timed on its
 * own), then the same token request through a <b>new</b> HTTP client (fresh connection, warm code) and once more through
 * the existing client (reused connection). Comparing the cold request with the fresh-connection one separates one-off JVM
 * and crypto setup from network and handshake cost. All values are logged once per environment as the stage
 * {@code cold.timing} and returned in the route's answer as {@code coldTiming}.
 */
public final class ColdPathTiming {

    private static final AtomicBoolean PENDING = new AtomicBoolean(true);
    private static final long CLASS_LOADED_NANOS = System.nanoTime();
    private static volatile long callerInitMillis = -1;

    private ColdPathTiming() {
    }

    /** True exactly once per execution environment (JVM): for the first call. */
    static boolean claimFirstCall() {
        return PENDING.getAndSet(false);
    }

    /** For tests: makes the next call the "first" again. */
    static void reset() {
        PENDING.set(true);
    }

    /** Set by the Lambda handler: how long building the caller (config, HTTP client, STS client, logger) took. */
    public static void recordCallerInit(long millis) {
        callerInitMillis = millis;
    }

    static long callerInitMillis() {
        return callerInitMillis;
    }

    /** Milliseconds since the JVM started (includes the Lambda init phase and the runtime's own start). */
    static long jvmUptimeMillis() {
        try {
            return ManagementFactory.getRuntimeMXBean().getUptime();
        } catch (Throwable t) {
            return -1;
        }
    }

    static long millisSinceClassLoad() {
        return (System.nanoTime() - CLASS_LOADED_NANOS) / 1_000_000;
    }

    /**
     * DNS, TCP and TLS to the endpoint, each timed on its own, on a plain socket (not the HTTP client). For an {@code http}
     * endpoint (tests) the TLS step is skipped.
     */
    static Map<String, Object> probeNetwork(URI endpoint) {
        Map<String, Object> out = new LinkedHashMap<>();
        String host = endpoint.getHost();
        boolean tls = "https".equals(endpoint.getScheme());
        int port = endpoint.getPort() != -1 ? endpoint.getPort() : (tls ? 443 : 80);
        out.put("host", host);
        try {
            long t0 = System.nanoTime();
            InetAddress address = InetAddress.getByName(host);
            long t1 = System.nanoTime();
            out.put("dns_ms", ms(t0, t1));
            out.put("address", address.getHostAddress());
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, port), 5000);
                long t2 = System.nanoTime();
                out.put("tcp_connect_ms", ms(t1, t2));
                if (tls) {
                    long c0 = System.nanoTime();
                    SSLContext context = SSLContext.getDefault();
                    long c1 = System.nanoTime();
                    out.put("ssl_context_ms", ms(c0, c1));
                    try (SSLSocket ssl = (SSLSocket) context.getSocketFactory().createSocket(socket, host, port, true)) {
                        SSLParameters params = ssl.getSSLParameters();
                        params.setEndpointIdentificationAlgorithm("HTTPS");
                        ssl.setSSLParameters(params);
                        ssl.startHandshake();
                        long c2 = System.nanoTime();
                        out.put("tls_handshake_ms", ms(c1, c2));
                        out.put("tls_protocol", ssl.getSession().getProtocol());
                        out.put("tls_cipher", ssl.getSession().getCipherSuite());
                    }
                }
            }
        } catch (Exception e) {
            out.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return out;
    }

    static long ms(long startNanos, long endNanos) {
        return (endNanos - startNanos) / 1_000_000;
    }
}
