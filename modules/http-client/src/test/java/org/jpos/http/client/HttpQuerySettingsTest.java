/*
 * jPOS Project [http://jpos.org]
 * Copyright (C) 2000-2026 jPOS Software SRL
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.jpos.http.client;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.jpos.core.ConfigurationException;
import org.jpos.core.SimpleConfiguration;
import org.jpos.transaction.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.jpos.transaction.TransactionConstants.ABORTED;
import static org.jpos.transaction.TransactionConstants.PREPARED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The settings of HttpQuery that change what goes over the wire, against a local upstream.
 * Each setting is tested next to the behaviour without it, which must not change.
 */
public class HttpQuerySettingsTest {
    private final List<HttpServer> servers = new ArrayList<>();
    private final List<HttpQuery> queries = new ArrayList<>();

    @AfterEach
    public void tearDown() {
        queries.forEach(HttpQuery::destroy);
        servers.forEach(s -> s.stop(0));
    }

    @Test
    public void testRetriesDisabled() throws Exception {
        for (int status : new int[] { 503, 429 }) {
            AtomicInteger hits = new AtomicInteger();
            HttpServer upstream = upstream(status(status, hits));
            Context ctx = post(url(upstream));
            assertEquals(PREPARED, run(query("retries", "0"), ctx));
            assertEquals(Integer.valueOf(status), ctx.get("HTTP_STATUS"));
            assertEquals(1, hits.get(), "upstream must see one request on " + status);
        }
    }

    @Test
    public void testRetriesDefault() throws Exception {
        for (int status : new int[] { 503, 429 }) {
            AtomicInteger hits = new AtomicInteger();
            HttpServer upstream = upstream(status(status, hits));
            Context ctx = post(url(upstream));
            assertEquals(PREPARED, run(query(), ctx));
            assertEquals(Integer.valueOf(status), ctx.get("HTTP_STATUS"));
            assertEquals(2, hits.get(), "HttpClient's default sends the POST again on " + status);
        }
    }

    @Test
    public void testRedirectNone() throws Exception {
        AtomicInteger targetHits = new AtomicInteger();
        HttpServer target = upstream(status(200, targetHits));
        HttpServer upstream = upstream(redirect(url(target)));
        Context ctx = post(url(upstream));
        assertEquals(PREPARED, run(query("redirect-strategy", "none"), ctx));
        assertEquals(Integer.valueOf(307), ctx.get("HTTP_STATUS"));
        assertEquals(0, targetHits.get(), "the Location host must see no request");
    }

    @Test
    public void testRedirectDefault() throws Exception {
        AtomicInteger targetHits = new AtomicInteger();
        HttpServer target = upstream(status(200, targetHits));
        HttpServer upstream = upstream(redirect(url(target)));
        Context ctx = post(url(upstream));
        assertEquals(PREPARED, run(query(), ctx));
        assertEquals(Integer.valueOf(200), ctx.get("HTTP_STATUS"));
        assertEquals(1, targetHits.get(), "the default strategy sends the POST to the Location host");
    }

    @Test
    public void testPoolLimitAndConnectionRequestTimeout() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer upstream = upstream(slow(1500, hits));
        HttpQuery query = query(
          "max-connections-per-route", "5",
          "connection-request-timeout", "200");
        int[] results = runConcurrently(query, url(upstream), 6);
        assertEquals(5, count(results, PREPARED));
        assertEquals(1, count(results, ABORTED), "the sixth request must be aborted");
        Thread.sleep(500); // a request sent late would show up here
        assertEquals(5, hits.get(), "the sixth request must never be sent");
    }

    /**
     * The pool reports an expired connection request only when a connection is released,
     * so the deadline is what ends the wait on time.
     */
    @Test
    public void testPoolWaitEndsAtDeadline() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer upstream = upstream(slow(3000, hits));
        HttpQuery query = query(
          "max-connections-per-route", "5",
          "connection-request-timeout", "200",
          "deadline", "1000");
        long start = System.nanoTime();
        int[] results = runConcurrently(query, url(upstream), 6);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(6, count(results, ABORTED));
        assertTrue(elapsed >= 1000 && elapsed < 2500, "all six end at the deadline, took " + elapsed + " ms");
        Thread.sleep(500); // a request sent late would show up here
        assertEquals(5, hits.get(), "the sixth request must never be sent");
    }

    @Test
    public void testPoolSizeIsConfigurable() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        HttpServer upstream = upstream(slow(1000, hits, peak));
        int[] results = runConcurrently(query("max-connections-per-route", "6"), url(upstream), 6);
        assertEquals(6, count(results, PREPARED));
        assertEquals(6, peak.get(), "six requests must be in flight at once");
    }

    @Test
    public void testPoolDefault() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        HttpServer upstream = upstream(slow(1000, hits, peak));
        int[] results = runConcurrently(query(), url(upstream), 6);
        assertEquals(6, count(results, PREPARED), "the sixth request waits and is then sent");
        assertEquals(6, hits.get());
        assertEquals(5, peak.get(), "the default limit per route is 5");
    }

    @Test
    public void testDeadline() throws Exception {
        HttpServer upstream = upstream(trickle(5000));
        Context ctx = post(url(upstream));
        long start = System.nanoTime();
        assertEquals(ABORTED, run(query("deadline", "500"), ctx));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsed >= 500 && elapsed < 2000, "aborted at the deadline, took " + elapsed + " ms");
        assertNull(ctx.get("HTTP_STATUS"));
    }

    @Test
    public void testDeadlineNotReached() throws Exception {
        HttpServer upstream = upstream(trickle(300));
        Context ctx = post(url(upstream));
        assertEquals(PREPARED, run(query("deadline", "5000"), ctx));
        assertEquals(Integer.valueOf(200), ctx.get("HTTP_STATUS"));
    }

    @Test
    public void testNoDeadlineByDefault() throws Exception {
        HttpServer upstream = upstream(trickle(1500));
        Context ctx = post(url(upstream));
        assertEquals(PREPARED, run(query(), ctx));
        assertEquals(Integer.valueOf(200), ctx.get("HTTP_STATUS"));
    }

    @Test
    public void testBadValues() {
        String[][] bad = {
          { "retries", "-1" }, { "retries", "x" },
          { "redirect-strategy", "never" },
          { "max-connections", "0" }, { "max-connections-per-route", "0" },
          { "connection-request-timeout", "-1" }, { "deadline", "-1" },
          { "max-response-size", "-1" }, { "log-failures", "some" },
          { "http-version-policy", "http3" },
          { "url-from-context", "false" } // needs 'url'
        };
        for (String[] kv : bad)
            assertThrows(ConfigurationException.class, () -> query(kv[0], kv[1]), kv[0] + "=" + kv[1]);
    }

    @Test
    public void testMaxResponseSize() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer upstream = upstream(body(new byte[11], hits));
        Context ctx = get(url(upstream));
        assertEquals(ABORTED, run(query("max-response-size", "10", "exceptionName", "HTTP_EXCEPTION"), ctx));
        assertNull(ctx.get("HTTP_STATUS"));
        assertNull(ctx.get("HTTP_RESPONSE"));
        assertInstanceOf(HttpQuery.ResponseTooLongException.class, ctx.get("HTTP_EXCEPTION"));
        assertEquals(1, hits.get(), "the request must not be sent again");
    }

    @Test
    public void testMaxResponseSizeOnStreamedResponse() throws Exception {
        HttpServer upstream = upstream(trickle(5000));
        long start = System.nanoTime();
        assertEquals(ABORTED, run(query("max-response-size", "5"), post(url(upstream))));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsed < 2000, "fails at the sixth byte, took " + elapsed + " ms");
    }

    @Test
    public void testMaxResponseSizeNotReached() throws Exception {
        HttpServer upstream = upstream(body("0123456789".getBytes(), new AtomicInteger()));
        Context ctx = get(url(upstream));
        assertEquals(PREPARED, run(query("max-response-size", "10"), ctx));
        assertEquals(Integer.valueOf(200), ctx.get("HTTP_STATUS"));
        assertEquals("0123456789", ctx.getString("HTTP_RESPONSE"));
    }

    @Test
    public void testBytesInAndOut() throws Exception {
        byte[] payload = { 0, (byte) 0xff, (byte) 0xfe, 0x0d, 0x0a, (byte) 0x80, 0x7f };
        AtomicReference<String> contentType = new AtomicReference<>();
        HttpServer upstream = upstream(ex -> {
            contentType.set(ex.getRequestHeaders().getFirst("Content-Type"));
            byte[] b = ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        Context ctx = post(url(upstream));
        ctx.put("HTTP_REQUEST", payload);
        ctx.put("HTTP_CONTENT_TYPE", "application/octet-stream");
        assertEquals(PREPARED, run(query("responseBytesName", "HTTP_RESPONSE_BYTES"), ctx));
        assertArrayEquals(payload, ctx.get("HTTP_RESPONSE_BYTES"), "bytes must pass through unchanged");
        assertEquals("application/octet-stream", contentType.get());
    }

    @Test
    public void testResponseBytesNotStoredByDefault() throws Exception {
        HttpServer upstream = upstream(body("hello".getBytes(), new AtomicInteger()));
        Context ctx = get(url(upstream));
        assertEquals(PREPARED, run(query(), ctx));
        assertEquals("hello", ctx.getString("HTTP_RESPONSE"));
        assertEquals(List.of("HTTP_URL", "HTTP_METHOD", "HTTP_RESPONSE", "HTTP_STATUS").stream().sorted().toList(),
          ctx.getMap().keySet().stream().map(Object::toString).sorted().toList());
    }

    @Test
    public void testCookies() throws Exception {
        for (boolean enabled : new boolean[] { true, false }) {
            List<String> seen = new ArrayList<>();
            HttpServer upstream = upstream(ex -> {
                seen.add(String.valueOf(ex.getRequestHeaders().getFirst("Cookie")));
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().add("Set-Cookie", "session=abc; Path=/");
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            HttpQuery q = enabled ? query() : query("cookies", "false");
            run(q, get(url(upstream)));
            run(q, get(url(upstream)));
            assertEquals(List.of("null", enabled ? "session=abc" : "null"), seen, "cookies=" + enabled);
        }
    }

    @Test
    public void testSystemProperties() throws Exception {
        String old = System.getProperty("http.agent");
        System.setProperty("http.agent", "agent-from-system-property");
        try {
            AtomicReference<String> agent = new AtomicReference<>();
            HttpServer upstream = upstream(ex -> {
                agent.set(ex.getRequestHeaders().getFirst("User-Agent"));
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            run(query(), get(url(upstream)));
            assertEquals("agent-from-system-property", agent.get());
            run(query("system-properties", "false"), get(url(upstream)));
            assertNotEquals("agent-from-system-property", agent.get());
        } finally {
            if (old == null) System.clearProperty("http.agent");
            else System.setProperty("http.agent", old);
        }
    }

    /** The upstream speaks HTTP/1.1 only, so a client pinned to HTTP/2 cannot complete the call. */
    @Test
    public void testHttpVersionPolicy() throws Exception {
        HttpServer upstream = upstream(status(200, new AtomicInteger()));
        Context ctx = get(url(upstream));
        assertEquals(PREPARED, run(query("http-version-policy", "http1"), ctx));
        assertEquals(Integer.valueOf(200), ctx.get("HTTP_STATUS"));
        assertEquals(ABORTED, run(query("http-version-policy", "http2", "timeout", "2000"), get(url(upstream))));
    }

    @Test
    public void testExceptionNameAndLogFailures() throws Exception {
        String closed = "http://localhost:" + closedPort() + "/pay";

        Context ctx = post(closed);
        assertEquals(ABORTED, run(query(), ctx));
        assertEquals(1, logged(ctx).size());
        assertInstanceOf(Exception.class, logged(ctx).get(0), "the default logs the exception");
        assertTrue(ctx.getMap().values().stream().noneMatch(v -> v instanceof Exception),
          "the exception is not stored by default");

        ctx = post(closed);
        assertEquals(ABORTED, run(query("log-failures", "class", "exceptionName", ".HTTP_EXCEPTION"), ctx));
        Exception ex = ctx.get(".HTTP_EXCEPTION");
        assertInstanceOf(IOException.class, ex);
        assertEquals(List.of(ex.getClass().getName()), logged(ctx));

        ctx = post(closed);
        assertEquals(ABORTED, run(query("log-failures", "none", "exceptionName", ".HTTP_EXCEPTION"), ctx));
        assertInstanceOf(IOException.class, ctx.get(".HTTP_EXCEPTION"));
        assertTrue(logged(ctx).isEmpty());
    }

    @Test
    public void testExceptionNameAtDeadline() throws Exception {
        HttpServer upstream = upstream(trickle(5000));
        Context ctx = post(url(upstream));
        assertEquals(ABORTED, run(query("deadline", "300", "exceptionName", ".HTTP_EXCEPTION"), ctx));
        assertInstanceOf(TimeoutException.class, ctx.get(".HTTP_EXCEPTION"));
    }

    @Test
    public void testUrlFromContext() throws Exception {
        AtomicInteger configuredHits = new AtomicInteger();
        AtomicInteger contextHits = new AtomicInteger();
        HttpServer configured = upstream(status(200, configuredHits));
        HttpServer fromContext = upstream(status(200, contextHits));

        run(query("url", url(configured)), post(url(fromContext)));
        assertEquals(List.of(0, 1), List.of(configuredHits.get(), contextHits.get()), "HTTP_URL wins by default");

        run(query("url", url(configured), "url-from-context", "false"), post(url(fromContext)));
        assertEquals(List.of(1, 1), List.of(configuredHits.get(), contextHits.get()), "HTTP_URL must be ignored");
    }

    /* ---------------------------------------------------------------- helpers */
    private HttpQuery query(String... props) throws ConfigurationException {
        Properties p = new Properties();
        for (int i = 0; i < props.length; i += 2)
            p.setProperty(props[i], props[i + 1]);
        HttpQuery q = new HttpQuery();
        queries.add(q);
        q.setConfiguration(new SimpleConfiguration(p));
        return q;
    }

    private Context post(String url) {
        Context ctx = new Context();
        ctx.put("HTTP_URL", url);
        ctx.put("HTTP_METHOD", "POST");
        ctx.put("HTTP_REQUEST", "{\"amount\":100}");
        return ctx;
    }

    private Context get(String url) {
        Context ctx = new Context();
        ctx.put("HTTP_URL", url);
        ctx.put("HTTP_METHOD", "GET");
        return ctx;
    }

    private List<Object> logged(Context ctx) {
        return new ArrayList<>(ctx.getLogEvent().getPayLoad());
    }

    private int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private HttpHandler body(byte[] body, AtomicInteger hits) {
        return ex -> {
            hits.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        };
    }

    /** Runs the participant the way the TransactionManager does, and returns what it resumes with. */
    private int run(HttpQuery q, Context ctx) throws Exception {
        return start(q, ctx).get(20, TimeUnit.SECONDS);
    }

    private Future<Integer> start(HttpQuery q, Context ctx) {
        Future<Integer> paused = ctx.pause();
        q.prepare(1L, ctx);
        return paused;
    }

    private int[] runConcurrently(HttpQuery q, String url, int n) throws Exception {
        List<Future<Integer>> paused = new ArrayList<>();
        for (int i = 0; i < n; i++)
            paused.add(start(q, post(url)));
        int[] results = new int[n];
        for (int i = 0; i < n; i++)
            results[i] = paused.get(i).get(20, TimeUnit.SECONDS);
        return results;
    }

    private int count(int[] results, int value) {
        int c = 0;
        for (int r : results)
            if (r == value) c++;
        return c;
    }

    private HttpServer upstream(HttpHandler handler) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "upstream");
            t.setDaemon(true);
            return t;
        }));
        s.createContext("/", handler);
        s.start();
        servers.add(s);
        return s;
    }

    private String url(HttpServer s) {
        return "http://localhost:" + s.getAddress().getPort() + "/pay";
    }

    private HttpHandler status(int status, AtomicInteger hits) {
        return ex -> {
            hits.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(status, -1);
            ex.close();
        };
    }

    private HttpHandler redirect(String location) {
        return ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Location", location);
            ex.sendResponseHeaders(307, -1);
            ex.close();
        };
    }

    private HttpHandler slow(long millis, AtomicInteger hits) {
        return slow(millis, hits, new AtomicInteger());
    }

    private HttpHandler slow(long millis, AtomicInteger hits, AtomicInteger peak) {
        AtomicInteger inFlight = new AtomicInteger();
        return ex -> {
            hits.incrementAndGet();
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            ex.getRequestBody().readAllBytes();
            sleep(millis);
            inFlight.decrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        };
    }

    /** Answers 200 at once, then sends one byte every 50 ms: the response timeout never fires. */
    private HttpHandler trickle(long millis) {
        return ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                for (long sent = 0; sent < millis; sent += 50) {
                    os.write('.');
                    os.flush();
                    sleep(50);
                }
            } catch (IOException ignored) {
                // the client went away
            }
        };
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
