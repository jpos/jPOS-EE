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

import org.apache.hc.client5.http.auth.*;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.impl.DefaultRedirectStrategy;
import org.apache.hc.client5.http.impl.LaxRedirectStrategy;
import org.apache.hc.client5.http.impl.auth.*;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.protocol.RedirectStrategy;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.async.methods.*;

import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.*;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.http.nio.entity.AbstractBinAsyncEntityConsumer;
import org.apache.hc.core5.http.nio.ssl.TlsStrategy;
import org.apache.hc.core5.http.nio.support.AbstractAsyncResponseConsumer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.util.ByteArrayBuffer;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import org.jpos.core.Configurable;
import org.jpos.core.Configuration;
import org.jpos.core.ConfigurationException;
import org.jpos.transaction.AbortParticipant;
import org.jpos.transaction.Context;
import org.jpos.util.Destroyable;
import org.jpos.util.Log;

import javax.net.ssl.*;
import java.io.IOException;
import java.io.Serializable;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * jPOS-EE HttpQuery upgraded to Apache HttpComponents 5.5.
 * Behaviour and public surface remain identical to the original 4.x implementation.
 */
@SuppressWarnings("unused")
public class HttpQuery extends Log implements AbortParticipant, Configurable, Destroyable {
    /* ------------------------------------------------------------- constants */
    private static final String DEFAULT_MAX_CONNECTIONS = "25";
    private static final int    DEFAULT_CONNECT_TIMEOUT = 10_000; // ms
    private static final int    DEFAULT_TIMEOUT         = 15_000; // ms
    private static final int    DEFAULT_MAX_PER_ROUTE   = 5;       // HttpClient's default
    private static final int    DEFAULT_CONNECTION_REQUEST_TIMEOUT = 180_000; // ms, HttpClient's default

    /* -------------------------------------------------------------- cfg data */
    private Configuration cfg;

    private String   url;
    private String   contentType;
    private Header[] httpHeaders = new Header[0];

    private boolean responseOnError;
    private boolean preemptiveAuth;
    private int     connectTimeout;
    private int     timeout;

    /* ------------------------------------------- pool, retries and deadline */
    private int     maxConnections;
    private int     maxConnectionsPerRoute;
    private int     connectionRequestTimeout;
    private Integer retries;                 // null = HttpClient's default retry strategy
    private long    deadline;                // ms for the whole call, 0 = none

    /* --------------------------------------------- response, client, failures */
    private int     maxResponseSize;         // bytes, 0 = no limit
    private boolean cookies;
    private boolean systemProperties;
    private boolean urlFromContext;
    private HttpVersionPolicy versionPolicy; // null = HttpClient's default (negotiate)
    private String  logFailures;             // full, class or none
    private String  responseBytesName;       // null = raw response not stored
    private String  exceptionName;           // null = exception not stored

    /* -------------------------- context-variable names (same defaults) */
    private String urlName;
    private String paramsName;
    private String headersName;
    private String methodName;
    private String requestName;
    private String responseName;
    private String statusName;
    private String contentTypeName;
    private String trustAllCertsName;
    private String basicAuthenticationName;
    private String httpVersionName;
    private boolean ignoreNullRequest;

    /* ------------------------------------------------------- redirect policy */
    private RedirectStrategy redirectStrategy = DefaultRedirectStrategy.INSTANCE; // null = follow none

    /* ------------------------------------------------------------- clients */
    private CloseableHttpAsyncClient httpClient;          // regular TLS
    private CloseableHttpAsyncClient unsecureHttpClient;  // trust-all TLS
    private ScheduledThreadPoolExecutor deadlineTimer;    // only when 'deadline' is set

    /* ========================================================================
                                  PARTICIPANT
       ===================================================================== */
    @Override
    public int prepare(long id, Serializable o) {
        Context ctx = (Context) o;

        SimpleHttpRequest req = buildRequest(ctx);
        if (req == null)
            return ignoreNullRequest ? PREPARED | NO_JOIN | READONLY : FAIL;

        addHeaders(ctx, req);

        /* per-request HTTP version (default 1.1) */
        String ver = ctx.getString(httpVersionName);
        if (ver != null && !ver.isEmpty() && ver.startsWith("1.")) {
            String[] mm = ver.split("\\.");
            req.setVersion(new HttpVersion(
              Integer.parseInt(mm[0]),
              mm.length > 1 ? Integer.parseInt(mm[1]) : 0));
        }

        /* execution context */
        HttpClientContext httpCtx = HttpClientContext.create();

        // ── Basic / pre-emptive auth ───────────────────────────────────────
        String ba = ctx.get(basicAuthenticationName);
        if (ba != null && ba.contains(":")) {
            String[] c = ba.split(":", 2);
            var cp = new BasicCredentialsProvider();
            cp.setCredentials(
              new AuthScope(null, -1),                      // any host/port
              new UsernamePasswordCredentials(c[0], c[1].toCharArray()));
            httpCtx.setCredentialsProvider(cp);

            if (preemptiveAuth) {
                URI uri = null;
                try {
                    uri = req.getUri();
                } catch (URISyntaxException e) {
                    throw new RuntimeException(e);
                }
                AuthCache cache = new BasicAuthCache();
                cache.put(new HttpHost(uri.getScheme(), uri.getHost(), uri.getPort()),
                  new BasicScheme());
                httpCtx.setAuthCache(cache);
            }
        }

        boolean trustAll = "true".equals(ctx.getString(trustAllCertsName, "false"));
        AtomicReference<ScheduledFuture<?>> timer = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        FutureCallback<SimpleHttpResponse> callback = new FutureCallback<>() {
            @Override
            public void completed(SimpleHttpResponse rsp) {
                disarm(timer);
                int sc = rsp.getCode();
                boolean include = (sc == HttpStatus.SC_OK ||
                  sc == HttpStatus.SC_CREATED ||
                  responseOnError);
                if (include && rsp.getBody() != null) {
                    ctx.put(responseName, rsp.getBodyText());
                    if (responseBytesName != null)
                        ctx.put(responseBytesName, rsp.getBodyBytes());
                }
                ctx.put(statusName, sc);          // always last
                ctx.resume(PREPARED);
            }
            @Override
            public void failed(Exception ex) {
                disarm(timer);
                if (exceptionName != null)
                    ctx.put(exceptionName, ex);
                switch (logFailures) {
                    case "full"  -> ctx.log(ex);
                    case "class" -> ctx.log(ex.getClass().getName());
                    default      -> { }
                }
                ctx.resume(ABORTED);
            }
            @Override
            public void cancelled() {
                disarm(timer);
                if (expired.get())
                    ctx.log("HttpQuery: deadline of " + deadline + " ms exceeded");
                if (exceptionName != null) {
                    ctx.put(exceptionName, expired.get()
                      ? new TimeoutException("deadline of " + deadline + " ms exceeded")
                      : new CancellationException("call cancelled"));
                }
                ctx.resume(ABORTED);
            }
        };

        CloseableHttpAsyncClient client = getHttpClient(trustAll);
        Future<SimpleHttpResponse> call = maxResponseSize > 0
          ? client.execute(SimpleRequestProducer.create(req), new LimitedResponseConsumer(maxResponseSize), httpCtx, callback)
          : client.execute(req, httpCtx, callback);

        if (deadline > 0) {
            /* cancelling the call closes the exchange and ends in cancelled() above */
            timer.set(getDeadlineTimer().schedule(() -> {
                expired.set(true);
                call.cancel(true);
            }, deadline, TimeUnit.MILLISECONDS));
            if (call.isDone())
                disarm(timer);
        }

        return PREPARED | PAUSE | NO_JOIN | READONLY;
    }

    @Override
    public int prepareForAbort(long id, Serializable o) {
        return cfg.getBoolean("on-abort", false) ? prepare(id, o) : PREPARED;
    }

    /* ========================================================================
                                CONFIGURABLE
       ===================================================================== */
    @Override
    public void setConfiguration(Configuration cfg) throws ConfigurationException {
        this.cfg = cfg;

        url             = cfg.get("url");
        contentType     = cfg.get("contentType", "application/json");
        responseOnError = cfg.getBoolean("responseBodyOnError", false);
        connectTimeout  = cfg.getInt("connect-timeout", DEFAULT_CONNECT_TIMEOUT);
        timeout         = cfg.getInt("timeout", DEFAULT_TIMEOUT);

        /* context-variable names (defaults match original) */
        urlName          = cfg.get("urlName", "HTTP_URL");
        httpVersionName  = cfg.get("httpVersionName", "HTTP_VERSION");
        methodName       = cfg.get("methodName", "HTTP_METHOD");
        paramsName       = cfg.get("paramsName", "HTTP_PARAMS");
        requestName      = cfg.get("requestName", "HTTP_REQUEST");
        contentTypeName  = cfg.get("contentTypeName", "HTTP_CONTENT_TYPE");
        responseName     = cfg.get("responseName", "HTTP_RESPONSE");
        statusName       = cfg.get("responseStatusName", "HTTP_STATUS");
        ignoreNullRequest= cfg.getBoolean("ignoreNullRequest", false);

        preemptiveAuth          = cfg.getBoolean("preemptiveAuth", false);
        basicAuthenticationName = cfg.get("basicAuthenticationName", ".HTTP_BASIC_AUTHENTICATION");
        trustAllCertsName       = cfg.get("trustAllCerts", "HTTP_TRUST_ALL_CERTS");

        headersName = cfg.get("headersName", "HTTP_HEADERS");

        /* fixed headers from cfg */
        String[] h = cfg.getAll("httpHeader");
        httpHeaders = new Header[h.length];
        for (int i = 0; i < h.length; i++) {
            int p = h[i].indexOf(':');
            if (p < 0)
                throw new ConfigurationException("Bad HTTP header '" + h[i] + '\'');
            httpHeaders[i] = new BasicHeader(
              h[i].substring(0, p).trim(),
              h[i].substring(p + 1).trim());
        }

        /* redirect strategy */
        String rs = cfg.get("redirect-strategy", "default");
        redirectStrategy = switch (rs) {
            case "lax"     -> LaxRedirectStrategy.INSTANCE;
            case "default" -> DefaultRedirectStrategy.INSTANCE;
            case "none"    -> null;
            default -> throw new ConfigurationException(
              "'redirect-strategy' must be 'default', 'lax' or 'none'");
        };

        /* retries: unset keeps HttpClient's default strategy, 0 disables automatic retries */
        String r = cfg.get("retries", null);
        retries = r == null ? null : Integer.valueOf(parseInt("retries", r, 0));

        /* connection pool */
        maxConnections = parseInt("max-connections",
          cfg.get("max-connections", DEFAULT_MAX_CONNECTIONS), 1);
        maxConnectionsPerRoute = parseInt("max-connections-per-route",
          cfg.get("max-connections-per-route", Integer.toString(DEFAULT_MAX_PER_ROUTE)), 1);
        connectionRequestTimeout = parseInt("connection-request-timeout",
          cfg.get("connection-request-timeout", Integer.toString(DEFAULT_CONNECTION_REQUEST_TIMEOUT)), 0);

        /* deadline for the whole call, 0 = none */
        deadline = parseInt("deadline", cfg.get("deadline", "0"), 0);

        /* response size limit in bytes, 0 = none */
        maxResponseSize = parseInt("max-response-size", cfg.get("max-response-size", "0"), 0);

        /* raw response and failure cause, stored only when a name is given */
        responseBytesName = cfg.get("responseBytesName", null);
        exceptionName     = cfg.get("exceptionName", null);

        logFailures = cfg.get("log-failures", "full");
        if (!List.of("full", "class", "none").contains(logFailures))
            throw new ConfigurationException("'log-failures' must be 'full', 'class' or 'none'");

        cookies          = cfg.getBoolean("cookies", true);
        systemProperties = cfg.getBoolean("system-properties", true);

        versionPolicy = switch (cfg.get("http-version-policy", "negotiate")) {
            case "negotiate" -> null;
            case "http1"     -> HttpVersionPolicy.FORCE_HTTP_1;
            case "http2"     -> HttpVersionPolicy.FORCE_HTTP_2;
            default -> throw new ConfigurationException(
              "'http-version-policy' must be 'negotiate', 'http1' or 'http2'");
        };

        urlFromContext = cfg.getBoolean("url-from-context", true);
        if (!urlFromContext && (url == null || url.isEmpty()))
            throw new ConfigurationException("'url-from-context=false' requires 'url'");

        /* global pool size (legacy property retained) */
        String max = Optional.ofNullable(System.getProperty("http.maxConnections"))
          .orElseGet(() -> cfg.get("maxConnections", DEFAULT_MAX_CONNECTIONS));
        System.setProperty("http.maxConnections", max.trim());
        try { Integer.parseInt(max.trim()); }
        catch (NumberFormatException nfe) {
            throw new ConfigurationException("Bad value for maxConnections: " + max);
        }
    }

    /* ========================================================================
                               INTERNAL HELPERS
       ===================================================================== */
    private static int parseInt(String name, String value, int min) throws ConfigurationException {
        try {
            int i = Integer.parseInt(value.trim());
            if (i >= min)
                return i;
        } catch (NumberFormatException ignored) { }
        throw new ConfigurationException(
          "Bad value for " + name + ": '" + value + "' (must be an integer >= " + min + ")");
    }

    private static void disarm(AtomicReference<ScheduledFuture<?>> timer) {
        ScheduledFuture<?> t = timer.get();
        if (t != null)
            t.cancel(false);
    }

    private synchronized ScheduledThreadPoolExecutor getDeadlineTimer() {
        if (deadlineTimer == null) {
            deadlineTimer = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "HttpQuery-deadline");
                t.setDaemon(true);
                return t;
            });
            deadlineTimer.setRemoveOnCancelPolicy(true);
        }
        return deadlineTimer;
    }

    private SimpleHttpRequest buildRequest(Context ctx) {
        String url   = getURL(ctx);
        String m     = ctx.getString(methodName, "GET");
        Object raw   = ctx.get(requestName);
        String body  = raw instanceof byte[] ? null : ctx.getString(requestName);
        ContentType ct = getContentType(ctx);

        SimpleRequestBuilder b = switch (m) {
            case "POST"   -> SimpleRequestBuilder.post(url);
            case "PUT"    -> SimpleRequestBuilder.put(url);
            case "PATCH"  -> SimpleRequestBuilder.patch(url);
            case "DELETE" -> SimpleRequestBuilder.delete(url);
            case "GET"    -> SimpleRequestBuilder.get(url);
            default -> { ctx.log("Invalid HTTP method: " + m); yield null; }
        };
        if (b == null) return null;

        if (body != null && !body.isEmpty() &&
          ("POST".equals(m) || "PUT".equals(m) || "PATCH".equals(m))) {
            b.setBody(body, ct);
        }
        /* bytes go out unchanged, so no charset is added to the content type */
        if (raw instanceof byte[] bytes && bytes.length > 0 &&
          ("POST".equals(m) || "PUT".equals(m) || "PATCH".equals(m))) {
            b.setBody(bytes, ContentType.parse(ctx.get(contentTypeName, contentType)));
        }
        return b.build();
    }

    private String getURL(Context ctx) {
        StringBuilder sb = new StringBuilder(urlFromContext ? ctx.getString(urlName, url) : url);
        String params = ctx.getString(paramsName, "");
        if (!params.isEmpty()) sb.append('?').append(params);
        return sb.toString();
    }

    private ContentType getContentType(Context ctx) {
        String mime = ctx.get(contentTypeName, contentType);
        return cfg.getBoolean("no-charset")
          ? ContentType.parse(mime)
          : ContentType.create(mime, StandardCharsets.UTF_8);
    }

    /** Add fixed cfg headers first, then any runtime overrides. */
    @SuppressWarnings("unchecked")
    private void addHeaders(Context ctx, SimpleHttpRequest req) {
        req.setHeaders(httpHeaders);

        Object hObj = ctx.get(headersName);
        if (hObj == null) return;

        if (hObj instanceof Map<?,?> map) {
            map.forEach((k, v) -> req.setHeader(k.toString(), v.toString()));
            return;
        }

        List<String> list;
        if (hObj instanceof String[] arr)      list = Arrays.asList(arr);
        else if (hObj instanceof List<?> l)    list = (List<String>) l;
        else {
            ctx.log("HTTP_HEADERS is not String[], List<String> or Map<String,String>");
            return;
        }

        for (String h : list) {
            int p = h.indexOf(':');
            if (p < 0) { ctx.log("Bad HTTP header '" + h + '\''); continue; }
            req.setHeader(h.substring(0, p).trim(), h.substring(p + 1).trim());
        }
    }

    /* -----------------------------------------------------------------------
                                HTTP CLIENT FACTORY
       -------------------------------------------------------------------- */
    private synchronized CloseableHttpAsyncClient getHttpClient(boolean trustAll) {
        if (trustAll) {
            if (unsecureHttpClient == null) {
                unsecureHttpClient = createBuilder(true).build();
                unsecureHttpClient.start();
            }
            return unsecureHttpClient;
        }
        if (httpClient == null) {
            httpClient = createBuilder(false).build();
            httpClient.start();
        }
        return httpClient;
    }

    private HttpAsyncClientBuilder createBuilder(boolean trustAll) {
        RequestConfig defaults = RequestConfig.custom()
          .setConnectTimeout(Timeout.ofMilliseconds(connectTimeout))
          .setResponseTimeout(Timeout.ofMilliseconds(timeout))
          .setConnectionRequestTimeout(Timeout.ofMilliseconds(connectionRequestTimeout))
          .build();

        HttpAsyncClientBuilder b = HttpAsyncClients.custom()
          .setDefaultRequestConfig(defaults);

        if (systemProperties)
            b.useSystemProperties();
        if (!cookies)
            b.disableCookieManagement();

        if (redirectStrategy != null)
            b.setRedirectStrategy(redirectStrategy);
        else
            b.disableRedirectHandling();

        if (retries != null) {
            if (retries == 0)
                b.disableAutomaticRetries();
            else
                b.setRetryStrategy(new DefaultHttpRequestRetryStrategy(retries, TimeValue.ofSeconds(1)));
        }

        /* The pool is always built here so that the limits below reach it.
           useSystemProperties() keeps the TLS setup the client builder would choose. */
        PoolingAsyncClientConnectionManagerBuilder pool =
          PoolingAsyncClientConnectionManagerBuilder.create()
            .setMaxConnTotal(maxConnections)
            .setMaxConnPerRoute(maxConnectionsPerRoute);

        TlsStrategy tls = null;
        if (trustAll) {
            SSLContext sc = buildTrustAllContext();
            if (sc != null) {
                tls = ClientTlsStrategyBuilder.create()
                  .setSslContext(sc)
                  // Preserve the explicitly requested trust-all mode with handshake-time verification.
                  .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
                  .setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                  .build();
            }
        }
        if (tls != null)
            pool.setTlsStrategy(tls);
        else if (systemProperties)
            pool.useSystemProperties();

        if (versionPolicy != null)
            pool.setDefaultTlsConfig(TlsConfig.custom().setVersionPolicy(versionPolicy).build());

        return b.setConnectionManager(pool.build());
    }

    private SSLContext buildTrustAllContext() {
        try {
            TrustManager[] tm = { new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, tm, new SecureRandom());
            return sc;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            warn(e); return null;
        }
    }

    /* ========================================================================
                              RESPONSE SIZE LIMIT
       ===================================================================== */
    /**
     * The response was longer than <code>max-response-size</code>. The connection is closed
     * without reading the rest, and HttpClient does not send the request again.
     */
    public static class ResponseTooLongException extends ConnectionClosedException {
        public ResponseTooLongException(int max) {
            super("Response is longer than max-response-size (" + max + " bytes)");
        }
    }

    /** Same result as HttpClient's SimpleResponseConsumer, but fails once the body passes the limit. */
    private static final class LimitedResponseConsumer extends AbstractAsyncResponseConsumer<SimpleHttpResponse, byte[]> {
        LimitedResponseConsumer(int max) {
            super(new LimitedEntityConsumer(max));
        }
        @Override
        public void informationResponse(HttpResponse response, HttpContext context) { }
        @Override
        protected SimpleHttpResponse buildResult(HttpResponse response, byte[] entity, ContentType contentType) {
            SimpleHttpResponse rsp = SimpleHttpResponse.copy(response);
            if (entity != null)
                rsp.setBody(entity, contentType);
            return rsp;
        }
    }

    private static final class LimitedEntityConsumer extends AbstractBinAsyncEntityConsumer<byte[]> {
        private final int max;
        private final ByteArrayBuffer buffer = new ByteArrayBuffer(1024);

        LimitedEntityConsumer(int max) {
            this.max = max;
        }
        @Override protected void streamStart(ContentType contentType) { }
        @Override protected int capacityIncrement() { return Integer.MAX_VALUE; }
        @Override
        protected void data(ByteBuffer src, boolean endOfStream) throws IOException {
            if (src == null)
                return;
            if (src.remaining() > max - buffer.length())
                throw new ResponseTooLongException(max);
            buffer.append(src);
        }
        @Override protected byte[] generateContent() { return buffer.toByteArray(); }
        @Override public void releaseResources() { buffer.clear(); }
    }

    /* ========================================================================
                                   DESTROYABLE
       ===================================================================== */
    @Override
    public void destroy() {
        closeQuiet(httpClient);       httpClient = null;
        closeQuiet(unsecureHttpClient); unsecureHttpClient = null;
        synchronized (this) {
            if (deadlineTimer != null) {
                deadlineTimer.shutdownNow();
                deadlineTimer = null;
            }
        }
    }
    private void closeQuiet(CloseableHttpAsyncClient c) {
        if (c != null) {
            try { c.close(); } catch (IOException ex) { warn(ex); }
        }
    }
}
