/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.proxyserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.FluentFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.inject.Inject;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.HttpClient;
import io.airlift.http.client.Request;
import io.airlift.http.client.ResponseHandler;
import io.airlift.http.client.StaticBodyGenerator;
import io.airlift.log.Logger;
import io.airlift.units.Duration;
import io.trino.gateway.ha.config.GatewayCookieConfigurationPropertiesProvider;
import io.trino.gateway.ha.config.HaGatewayConfiguration;
import io.trino.gateway.ha.config.ProxyResponseConfiguration;
import io.trino.gateway.ha.handler.ProxyUtils;
import io.trino.gateway.ha.handler.schema.RoutingDestination;
import io.trino.gateway.ha.router.GatewayCookie;
import io.trino.gateway.ha.router.OAuth2GatewayCookie;
import io.trino.gateway.ha.router.OAuth2RoutingStore;
import io.trino.gateway.ha.router.OAuth2RoutingUtils;
import io.trino.gateway.ha.router.QueryHistoryManager;
import io.trino.gateway.ha.router.RoutingManager;
import io.trino.gateway.ha.router.TrinoRequestUser;
import io.trino.gateway.proxyserver.ProxyResponseHandler.ProxyResponse;
import io.trino.gateway.proxyserver.extension.ProxyRequestInterceptor;
import io.trino.gateway.proxyserver.extension.TrinoPaginationHeadPeeker;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.net.HttpHeaders.CONNECTION;
import static com.google.common.net.HttpHeaders.CONTENT_LENGTH;
import static com.google.common.net.HttpHeaders.WWW_AUTHENTICATE;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static io.airlift.http.client.HeaderNames.VIA;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_FOR;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_HOST;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_PORT;
import static io.airlift.http.client.HeaderNames.X_FORWARDED_PROTO;
import static io.airlift.http.client.Request.Builder.prepareDelete;
import static io.airlift.http.client.Request.Builder.prepareGet;
import static io.airlift.http.client.Request.Builder.prepareHead;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.Request.Builder.preparePut;
import static io.airlift.http.client.StaticBodyGenerator.createStaticBodyGenerator;
import static io.airlift.jaxrs.AsyncResponseHandler.bindAsyncResponse;
import static io.trino.gateway.ha.handler.HttpUtils.TRINO_REQUEST_USER;
import static io.trino.gateway.ha.handler.ProxyUtils.SOURCE_HEADER;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN_TYPE;
import static jakarta.ws.rs.core.Response.Status.BAD_GATEWAY;
import static jakarta.ws.rs.core.Response.Status.INTERNAL_SERVER_ERROR;
import static jakarta.ws.rs.core.Response.Status.OK;
import static jakarta.ws.rs.core.Response.Status.SERVICE_UNAVAILABLE;
import static jakarta.ws.rs.core.Response.Status.UNAUTHORIZED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.Executors.newCachedThreadPool;

public class ProxyRequestHandler
{
    private static final Logger log = Logger.get(ProxyRequestHandler.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String PARTIAL_CANCEL_SEGMENT = "/partialCancel/";
    private static final HeaderName CONNECTION_HEADER = HeaderName.of(CONNECTION);
    private static final HeaderName CONTENT_LENGTH_HEADER = HeaderName.of(CONTENT_LENGTH);
    private static final HeaderName WWW_AUTHENTICATE_HEADER = HeaderName.of(WWW_AUTHENTICATE);
    private static final Splitter CONNECTION_OPTION_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
    private static final List<String> PRESERVED_HEADERS_TO_SKIP = List.of(
            "Accept-Encoding",
            "Host");
    // Hop-by-hop headers apply only to a single connection and must not be forwarded by a proxy (RFC 9110 section 7.6.1)
    private static final Set<String> HOP_BY_HOP_HEADERS = ImmutableSet.of(
            "connection",
            "keep-alive",
            "proxy-connection",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade");

    private final Duration asyncTimeout;
    private final ExecutorService executor = newCachedThreadPool(daemonThreadsNamed("proxy-%s"));
    // A streamed page blocks on the backend long-poll and on the client download, so it runs on a virtual thread
    private final ExecutorService pagingExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("proxy-page-", 0).factory());
    private final HttpClient httpClient;
    private final RoutingManager routingManager;
    private final QueryHistoryManager queryHistoryManager;
    private final OAuth2RoutingStore oauth2RoutingStore;
    private final boolean cookiesEnabled;
    private final boolean oauth2RoutingEnabled;
    private final boolean forwardedHeadersEnabled;
    private final List<String> statementPaths;
    private final boolean includeClusterInfoInResponse;
    private final ProxyResponseConfiguration proxyResponseConfiguration;
    private final ProxyRequestInterceptor interceptor;

    public ProxyRequestHandler(
            HttpClient httpClient,
            RoutingManager routingManager,
            QueryHistoryManager queryHistoryManager,
            OAuth2RoutingStore oauth2RoutingStore,
            HaGatewayConfiguration haGatewayConfiguration)
    {
        this(httpClient, routingManager, queryHistoryManager, oauth2RoutingStore, haGatewayConfiguration, ProxyRequestInterceptor.NOOP);
    }

    @Inject
    public ProxyRequestHandler(
            @ForProxy HttpClient httpClient,
            RoutingManager routingManager,
            QueryHistoryManager queryHistoryManager,
            OAuth2RoutingStore oauth2RoutingStore,
            HaGatewayConfiguration haGatewayConfiguration,
            ProxyRequestInterceptor interceptor)
    {
        this.httpClient = requireNonNull(httpClient, "httpClient is null");
        this.routingManager = requireNonNull(routingManager, "routingManager is null");
        this.queryHistoryManager = requireNonNull(queryHistoryManager, "queryHistoryManager is null");
        this.oauth2RoutingStore = requireNonNull(oauth2RoutingStore, "oauth2RoutingStore is null");
        cookiesEnabled = GatewayCookieConfigurationPropertiesProvider.getInstance().isEnabled();
        oauth2RoutingEnabled = haGatewayConfiguration.getRouting().isOauth2RoutingEnabled();
        asyncTimeout = haGatewayConfiguration.getRouting().getAsyncTimeout();
        forwardedHeadersEnabled = haGatewayConfiguration.getRouting().isForwardedHeadersEnabled();
        statementPaths = haGatewayConfiguration.getStatementPaths();
        this.includeClusterInfoInResponse = haGatewayConfiguration.isIncludeClusterHostInResponse();
        proxyResponseConfiguration = haGatewayConfiguration.getProxyResponseConfiguration();
        this.interceptor = requireNonNull(interceptor, "interceptor is null");
    }

    @PreDestroy
    public void shutdown()
    {
        executor.shutdownNow();
        pagingExecutor.shutdownNow();
    }

    public void deleteRequest(
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            RoutingDestination routingDestination)
    {
        Request.Builder request = prepareDelete();
        performRequest(routingDestination, servletRequest, asyncResponse, request);
    }

    public void getRequest(
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            RoutingDestination routingDestination)
    {
        Optional<String> queryId = statementQueryId(servletRequest.getRequestURI());
        if (queryId.isPresent()) {
            performStreamingPaginationGet(routingDestination, servletRequest, asyncResponse, queryId.get());
            return;
        }
        Request.Builder request = prepareGet();
        performRequest(routingDestination, servletRequest, asyncResponse, request);
    }

    public void postRequest(
            String statement,
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            RoutingDestination routingDestination)
    {
        Request.Builder request = preparePost()
                .setBodyGenerator(createStaticBodyGenerator(statement, UTF_8));
        performRequest(routingDestination, servletRequest, asyncResponse, request);
    }

    public void putRequest(
            String statement,
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            RoutingDestination routingDestination)
    {
        Request.Builder request = preparePut()
                .setBodyGenerator(createStaticBodyGenerator(statement, UTF_8));
        performRequest(routingDestination, servletRequest, asyncResponse, request);
    }

    public void headRequest(
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            RoutingDestination routingDestination)
    {
        Request.Builder request = prepareHead();
        performRequest(routingDestination, servletRequest, asyncResponse, request);
    }

    /**
     * Reports a statement submission that failed after routing and before it was forwarded, such as a signing failure.
     */
    public void submissionNotForwarded(HttpServletRequest servletRequest, RoutingDestination routingDestination, RuntimeException failure)
    {
        if (isStatementSubmission(servletRequest.getMethod(), servletRequest.getRequestURI())) {
            notifySubmitFailed(servletRequest, routingDestination, failure);
        }
    }

    private void performRequest(
            RoutingDestination routingDestination,
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            Request.Builder requestBuilder)
    {
        // Exactly one of onQuerySubmitted and onQuerySubmitFailed per submission
        AtomicBoolean submissionReported = new AtomicBoolean();
        boolean submission = isStatementSubmission(servletRequest.getMethod(), servletRequest.getRequestURI());
        HttpServletRequest callbackRequest = servletRequest;

        URI remoteUri;
        ImmutableList.Builder<NewCookie> cookieBuilder = ImmutableList.builder();
        Request request;
        String method;
        Optional<String> queryId;
        boolean cancel;
        FluentFuture<ProxyResponse> future;
        try {
            remoteUri = routingDestination.clusterUri();
            requestBuilder.setUri(remoteUri);

            setupRequestHeaders(servletRequest, requestBuilder);

            cookieBuilder.addAll(getOAuth2GatewayCookie(remoteUri, servletRequest));

            request = requestBuilder
                    .setFollowRedirects(false)
                    .build();

            method = request.getMethod();
            submission = isStatementSubmission(method, servletRequest.getRequestURI());
            queryId = submission ? Optional.empty() : statementQueryId(servletRequest.getRequestURI());
            cancel = queryId.isPresent() && HttpMethod.DELETE.equals(method) && !servletRequest.getRequestURI().contains(PARTIAL_CANCEL_SEGMENT);
            // Callbacks may run after the client was answered, so they get a copy of the request
            callbackRequest = submission || cancel ? DetachedServletRequest.of(servletRequest) : servletRequest;

            future = executeHttp(request);
        }
        catch (RuntimeException e) {
            if (submission && submissionReported.compareAndSet(false, true)) {
                notifySubmitFailed(callbackRequest, routingDestination, e);
            }
            throw e;
        }

        if (oauth2RoutingEnabled) {
            future = future.transform(response -> recordOAuth2Challenge(remoteUri, response), executor);
        }

        HttpServletRequest finalCallbackRequest = callbackRequest;
        if (submission) {
            TrinoRequestUser requestUser = (TrinoRequestUser) servletRequest.getAttribute(TRINO_REQUEST_USER);
            Optional<String> username = requestUser != null ? requestUser.getUser() : Optional.empty();
            future = future.transform(response -> handleStatementSubmission(finalCallbackRequest, request, response, username, routingDestination, submissionReported), executor);
            if (includeClusterInfoInResponse) {
                cookieBuilder.add(new NewCookie.Builder("trinoClusterHost").value(remoteUri.getHost()).build());
            }
        }
        else if (cancel) {
            // Only a cancel the backend confirmed ends the query; a refused one (wrong slug, unknown query) changes nothing
            String id = queryId.get();
            future = future.transform(response -> {
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    notifyQueryCanceled(finalCallbackRequest, id);
                }
                return response;
            }, executor);
        }
        else if (queryId.isPresent() && HttpMethod.HEAD.equals(method)) {
            String id = queryId.get();
            future = future.transform(response -> {
                if (response.statusCode() == OK.getStatusCode()) {
                    notifyHeartbeat(id);
                }
                return response;
            }, executor);
        }

        ListenableFuture<Response> responseFuture = future.transform(response -> buildResponse(response, cookieBuilder.build(), method.equals(HttpMethod.HEAD)), executor)
                .catching(ProxyException.class, e -> handleProxyException(request, e, routingDestination), executor);
        if (submission) {
            // A connection failure, a timeout or any other failure before the backend answered
            responseFuture.addListener(() -> {
                Optional<Throwable> failure = failureOf(responseFuture);
                if (failure.isPresent() && submissionReported.compareAndSet(false, true)) {
                    notifySubmitFailed(finalCallbackRequest, routingDestination, failure.get());
                }
            }, directExecutor());
        }
        setupAsyncResponse(asyncResponse, responseFuture);
    }

    private void performStreamingPaginationGet(
            RoutingDestination routingDestination,
            HttpServletRequest servletRequest,
            AsyncResponse asyncResponse,
            String queryId)
    {
        URI remoteUri = routingDestination.clusterUri();
        Request.Builder requestBuilder = prepareGet().setUri(remoteUri);
        setupRequestHeaders(servletRequest, requestBuilder);
        ImmutableList<NewCookie> cookies = getOAuth2GatewayCookie(remoteUri, servletRequest);
        Request request = requestBuilder.setFollowRedirects(false).build();

        asyncResponse.setTimeout(asyncTimeout.toMillis(), TimeUnit.MILLISECONDS);
        asyncResponse.setTimeoutHandler(ar -> ar.resume(Response
                .status(BAD_GATEWAY)
                .type(TEXT_PLAIN_TYPE)
                .entity("Request to remote Trino server timed out after " + asyncTimeout)
                .build()));

        pagingExecutor.execute(() -> {
            try {
                httpClient.execute(request, new StreamingPageHandler(asyncResponse, cookies, queryId));
            }
            catch (ProxyException e) {
                try {
                    handleProxyException(request, e, routingDestination);
                }
                catch (WebApplicationException webEx) {
                    asyncResponse.resume(webEx.getResponse());
                }
            }
            catch (RuntimeException e) {
                log.warn(e, "Unexpected error streaming pagination for query [%s]", queryId);
                asyncResponse.resume(Response.status(BAD_GATEWAY).type(TEXT_PLAIN_TYPE).entity(String.valueOf(e.getMessage())).build());
            }
        });
    }

    /**
     * Streams one page from the backend to the client: reads the first 4KB to tell whether the page is final, then
     * copies the rest in 32KB chunks, so a page is never held in memory as a whole.
     */
    private final class StreamingPageHandler
            implements ResponseHandler<Void, RuntimeException>
    {
        private final AsyncResponse asyncResponse;
        private final ImmutableList<NewCookie> cookies;
        private final String queryId;

        private StreamingPageHandler(AsyncResponse asyncResponse, ImmutableList<NewCookie> cookies, String queryId)
        {
            this.asyncResponse = asyncResponse;
            this.cookies = cookies;
            this.queryId = queryId;
        }

        @Override
        public Void handleException(Request request, Exception exception)
        {
            throw new ProxyException("Request to remote Trino server failed", exception);
        }

        @Override
        public Void handle(Request request, io.airlift.http.client.Response upstreamResponse)
        {
            int statusCode = upstreamResponse.getStatusCode();
            long maxBytes = proxyResponseConfiguration.getResponseSize().toBytes();
            try {
                InputStream input = upstreamResponse.getInputStream();
                long declaredLength = declaredContentLength(upstreamResponse);
                if (declaredLength > maxBytes) {
                    // Refuse before anything is sent, so the client gets a clean error instead of a cut-off body
                    closeQuietly(input);
                    asyncResponse.resume(Response.status(BAD_GATEWAY)
                            .type(TEXT_PLAIN_TYPE)
                            .entity("Response exceeds configured responseSize " + proxyResponseConfiguration.getResponseSize())
                            .build());
                    return null;
                }

                byte[] head = new byte[TrinoPaginationHeadPeeker.HEAD_PEEK_BYTES];
                int headLen = 0;
                while (headLen < head.length) {
                    int n = input.read(head, headLen, head.length - headLen);
                    if (n == -1) {
                        break;
                    }
                    headLen += n;
                }
                // Only a 200 page says anything about the query; an error status (busy, auth, wrong slug) does not
                Optional<Boolean> hasNextUri = (statusCode == OK.getStatusCode())
                        ? TrinoPaginationHeadPeeker.peekHasNextUri(head, headLen)
                        : Optional.empty();
                notifyPage(queryId, hasNextUri, statusCode);

                int nextByte = (headLen == head.length) ? input.read() : -1;
                if (nextByte == -1) {
                    byte[] smallBody = Arrays.copyOf(head, headLen);
                    asyncResponse.resume(buildStreamingHeaders(
                            Response.status(statusCode).entity(smallBody),
                            upstreamResponse.getHeaders(),
                            cookies).build());
                    return null;
                }

                int finalHeadLen = headLen;
                int firstOverflowByte = nextByte;
                CountDownLatch streamDone = new CountDownLatch(1);
                StreamingOutput streamEntity = output -> {
                    try {
                        long written = finalHeadLen + 1L;
                        output.write(head, 0, finalHeadLen);
                        output.write(firstOverflowByte);
                        byte[] chunk = new byte[32768];
                        int n;
                        while ((n = input.read(chunk)) != -1) {
                            written += n;
                            if (written > maxBytes) {
                                throw new IOException("Response exceeds configured responseSize " + proxyResponseConfiguration.getResponseSize());
                            }
                            output.write(chunk, 0, n);
                        }
                        output.flush();
                    }
                    finally {
                        streamDone.countDown();
                    }
                };
                // Also released when the response ends without the entity being written
                asyncResponse.register((CompletionCallback) _ -> streamDone.countDown());
                boolean resumed = asyncResponse.resume(buildStreamingHeaders(
                        Response.status(statusCode).entity(streamEntity),
                        upstreamResponse.getHeaders(),
                        cookies).build());
                if (!resumed) {
                    // The client was already answered (timeout or disconnect): drop the backend response now
                    // instead of holding its connection while waiting for a write that never comes
                    closeQuietly(input);
                    return null;
                }
                // Jersey writes the entity while resume() runs; this wait only matters for a container that writes later
                if (!streamDone.await(asyncTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    log.warn("Streaming pagination response for query [%s] timed out waiting for client drain", queryId);
                    closeQuietly(input);
                }
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            catch (IOException e) {
                throw new ProxyException("Failed streaming response from remote server", e);
            }
            return null;
        }
    }

    private static long declaredContentLength(io.airlift.http.client.Response response)
    {
        List<String> values = response.getHeaders().get(CONTENT_LENGTH_HEADER);
        if (values.isEmpty()) {
            return -1;
        }
        try {
            return Long.parseLong(values.getFirst().trim());
        }
        catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void closeQuietly(InputStream input)
    {
        try {
            input.close();
        }
        catch (IOException | RuntimeException e) {
            log.debug(e, "Closing a backend response stream failed");
        }
    }

    private static Set<String> connectionOptions(com.google.common.collect.ListMultimap<HeaderName, String> headers)
    {
        List<String> values = headers.get(CONNECTION_HEADER);
        if (values.isEmpty()) {
            return Set.of();
        }
        return values.stream()
                .flatMap(CONNECTION_OPTION_SPLITTER::splitToStream)
                .map(option -> option.toLowerCase(Locale.ENGLISH))
                .collect(toImmutableSet());
    }

    private static Response.ResponseBuilder buildStreamingHeaders(
            Response.ResponseBuilder builder,
            com.google.common.collect.ListMultimap<HeaderName, String> headers,
            ImmutableList<NewCookie> cookies)
    {
        Set<String> connectionOptions = connectionOptions(headers);
        headers.forEach((headerName, value) -> {
            String name = headerName.toString().toLowerCase(Locale.ENGLISH);
            boolean skip = HOP_BY_HOP_HEADERS.contains(name)
                    || (!connectionOptions.isEmpty() && connectionOptions.contains(name))
                    || name.equals("content-length");
            if (!skip) {
                builder.header(headerName.toString(), value);
            }
        });
        cookies.forEach(builder::cookie);
        return builder;
    }

    private ProxyResponse handleStatementSubmission(
            HttpServletRequest callbackRequest,
            Request request,
            ProxyResponse response,
            Optional<String> username,
            RoutingDestination routingDestination,
            AtomicBoolean submissionReported)
    {
        // Parse the submission answer once and share queryId between query-history recording and interceptor callbacks
        SubmissionAnswer answer = SubmissionAnswer.of(response);
        ProxyResponse result = interceptor.shouldRecordQueryHistory(routingDestination)
                ? recordBackendForQueryId(request, response, username, routingDestination, answer.queryId())
                : response;
        if (submissionReported.compareAndSet(false, true)) {
            try {
                interceptor.onQuerySubmitted(callbackRequest, routingDestination, response.statusCode(), answer.queryId(), answer.hasNextUri());
            }
            catch (RuntimeException e) {
                // The backend has the query; the client must still get its answer
                log.warn(e, "Interceptor failed handling the answer to query [%s]", answer.queryId().orElse(""));
            }
        }
        return result;
    }

    /**
     * The query id of a submission's answer, and whether the answer is final: a 200 whose body has no {@code nextUri}.
     */
    @VisibleForTesting
    record SubmissionAnswer(Optional<String> queryId, Optional<Boolean> hasNextUri)
    {
        private static final SubmissionAnswer UNKNOWN = new SubmissionAnswer(Optional.empty(), Optional.empty());

        static SubmissionAnswer of(ProxyResponse response)
        {
            if (response.statusCode() != OK.getStatusCode()) {
                return UNKNOWN;
            }
            JsonNode root;
            try {
                root = OBJECT_MAPPER.readTree(response.body());
            }
            catch (IOException e) {
                return UNKNOWN;
            }
            if (root == null || !root.isObject()) {
                return UNKNOWN;
            }
            JsonNode id = root.get("id");
            JsonNode nextUri = root.get("nextUri");
            return new SubmissionAnswer(
                    id != null && id.isTextual() && !id.asText().isBlank() ? Optional.of(id.asText()) : Optional.empty(),
                    Optional.of(nextUri != null && nextUri.isTextual() && !nextUri.asText().isBlank()));
        }
    }

    private void notifySubmitFailed(HttpServletRequest callbackRequest, RoutingDestination routingDestination, Throwable failure)
    {
        try {
            interceptor.onQuerySubmitFailed(callbackRequest, Optional.of(routingDestination), failureStatus(failure), failure);
        }
        catch (RuntimeException e) {
            log.warn(e, "Interceptor failed handling a submission that got no backend answer");
        }
    }

    private void notifyPage(String queryId, Optional<Boolean> hasNextUri, int statusCode)
    {
        try {
            interceptor.onPaginationHeadPeek(queryId, hasNextUri, statusCode);
        }
        catch (RuntimeException e) {
            log.warn(e, "Interceptor failed handling a page of query [%s]", queryId);
        }
    }

    private void notifyHeartbeat(String queryId)
    {
        try {
            interceptor.onQueryHeartbeat(queryId);
        }
        catch (RuntimeException e) {
            log.warn(e, "Interceptor failed handling a heartbeat of query [%s]", queryId);
        }
    }

    private void notifyQueryCanceled(HttpServletRequest callbackRequest, String queryId)
    {
        try {
            interceptor.onQueryCanceled(callbackRequest, queryId);
        }
        catch (RuntimeException e) {
            log.warn(e, "Interceptor failed handling the cancel of query [%s]", queryId);
        }
    }

    // Why a finished future has no response: its failure, a cancellation (the client timed out), or empty when it has one
    private static Optional<Throwable> failureOf(ListenableFuture<?> future)
    {
        try {
            Futures.getDone(future);
            return Optional.empty();
        }
        catch (ExecutionException e) {
            return Optional.of(e.getCause() != null ? e.getCause() : e);
        }
        catch (CancellationException e) {
            return Optional.of(e);
        }
    }

    /**
     * The status the client got for a request that failed: the error's own response, 502 for a timeout
     * (the timeout answer), else 500.
     */
    @VisibleForTesting
    static int failureStatus(Throwable failure)
    {
        if (failure instanceof WebApplicationException e && e.getResponse() != null) {
            return e.getResponse().getStatus();
        }
        if (failure instanceof CancellationException) {
            return BAD_GATEWAY.getStatusCode();
        }
        return INTERNAL_SERVER_ERROR.getStatusCode();
    }

    private boolean isStatementSubmission(String method, String path)
    {
        if (!HttpMethod.POST.equals(method) || path == null) {
            return false;
        }
        for (String statementPath : statementPaths) {
            if (path.startsWith(statementPath)) {
                return true;
            }
        }
        return false;
    }

    // The query a statement-path request acts on, read from the path only: a query string cannot point callbacks elsewhere
    private Optional<String> statementQueryId(String path)
    {
        if (path == null) {
            return Optional.empty();
        }
        for (String statementPath : statementPaths) {
            if (path.startsWith(statementPath)) {
                return ProxyUtils.extractQueryIdIfPresent(path, null, statementPaths);
            }
        }
        return Optional.empty();
    }

    private ImmutableList<NewCookie> getOAuth2GatewayCookie(URI remoteUri, HttpServletRequest servletRequest)
    {
        if (cookiesEnabled) {
            if (remoteUri.getPath().startsWith(OAuth2GatewayCookie.OAUTH2_PATH)
                    && !(servletRequest.getCookies() != null
                    && Arrays.stream(servletRequest.getCookies()).anyMatch(c -> c.getName().equals(OAuth2GatewayCookie.NAME)))) {
                GatewayCookie oauth2Cookie = new OAuth2GatewayCookie(getRemoteTarget(remoteUri));
                return ImmutableList.of(oauth2Cookie.toNewCookie());
            }
            else if (servletRequest.getCookies() != null) {
                return Arrays.stream(servletRequest.getCookies())
                        .filter(c -> c.getName().startsWith(GatewayCookie.PREFIX))
                        .map(GatewayCookie::fromCookie)
                        .filter(c -> !c.isValid() || c.matchesDeletePath(remoteUri.getPath()))
                        .map(GatewayCookie::toNewCookie)
                        .map(newCookie -> new NewCookie.Builder(newCookie).value("delete").maxAge(0).build())
                        .collect(toImmutableList());
            }
        }
        return ImmutableList.of();
    }

    private static String getRemoteTarget(URI remoteUri)
    {
        return "%s://%s".formatted(remoteUri.getScheme(), remoteUri.getAuthority());
    }

    private Response buildResponse(ProxyResponse response, ImmutableList<NewCookie> cookie, boolean headRequest)
    {
        Response.ResponseBuilder builder = Response.status(response.statusCode()).entity(response.body());
        // The body is re-framed from the buffered entity, so the backend's framing headers
        // no longer describe it. Forwarding them produces responses with a stale Content-Length
        // or with both Content-Length and Transfer-Encoding, which strict clients reject.
        // A HEAD response has no body, so its Content-Length is the size of the resource and is kept.
        // Headers named in the Connection header are hop-by-hop as well (RFC 9110 section 7.6.1).
        Set<String> connectionOptions = connectionOptions(response.headers());
        response.headers().forEach((headerName, value) -> {
            String name = headerName.toString().toLowerCase(Locale.ENGLISH);
            boolean skip = HOP_BY_HOP_HEADERS.contains(name)
                    || (!connectionOptions.isEmpty() && connectionOptions.contains(name))
                    || (name.equals("content-length") && !headRequest);
            if (!skip) {
                builder.header(headerName.toString(), value);
            }
        });
        cookie.forEach(builder::cookie);
        return builder.build();
    }

    private void setupAsyncResponse(AsyncResponse asyncResponse, ListenableFuture<Response> future)
    {
        bindAsyncResponse(asyncResponse, future, executor)
                .withTimeout(asyncTimeout, () -> Response
                        .status(BAD_GATEWAY)
                        .type(TEXT_PLAIN_TYPE)
                        .entity("Request to remote Trino server timed out after" + asyncTimeout)
                        .build());
    }

    private FluentFuture<ProxyResponse> executeHttp(Request request)
    {
        return FluentFuture.from(httpClient.executeAsync(request, new ProxyResponseHandler(proxyResponseConfiguration)));
    }

    @VisibleForTesting
    Response handleProxyException(Request request, ProxyException e, RoutingDestination routingDestination)
    {
        Optional<String> inactiveBackend = findInactiveUnhealthyBackendName(routingDestination.clusterHost());
        if (inactiveBackend.isPresent()) {
            log.debug(e, "Proxy request failed, backend is inactive and unreachable: %s %s", request.getMethod(), redactUriForLog(request.getUri()));
            throw serviceUnavailable("Backend cluster %s is inactive and unreachable".formatted(inactiveBackend.get()));
        }
        log.warn(e, "Proxy request failed: %s %s", request.getMethod(), redactUriForLog(request.getUri()));
        throw badRequest(e.getMessage());
    }

    private Optional<String> findInactiveUnhealthyBackendName(String clusterHost)
    {
        try {
            return routingManager.findInactiveUnhealthyBackendName(clusterHost);
        }
        catch (RuntimeException e) {
            log.warn(e, "Failed to look up backend state for %s", clusterHost);
            return Optional.empty();
        }
    }

    /**
     * Redacts the OAuth2 handshake id ({@code authId}, {@code authIdHash}, {@code state}) from the
     * URI. The backend URI has the {@code proxyTo} base path before Trino's own path, so
     * {@link OAuth2RoutingUtils#redactForLog} matches the OAuth2 segments anywhere in the path.
     */
    @VisibleForTesting
    static String redactUriForLog(URI uri)
    {
        return "%s://%s%s".formatted(uri.getScheme(), uri.getAuthority(), OAuth2RoutingUtils.redactForLog(uri.getPath(), uri.getQuery()));
    }

    private static WebApplicationException serviceUnavailable(String message)
    {
        return new WebApplicationException(
                Response.status(SERVICE_UNAVAILABLE)
                        .type(TEXT_PLAIN_TYPE)
                        .entity(message)
                        .build());
    }

    private static WebApplicationException badRequest(String message)
    {
        throw new WebApplicationException(
                Response.status(Response.Status.BAD_GATEWAY)
                        .type(TEXT_PLAIN_TYPE)
                        .entity(message)
                        .build());
    }

    @VisibleForTesting
    ProxyResponse recordBackendForQueryId(
            Request request,
            ProxyResponse response,
            Optional<String> username,
            RoutingDestination routingDestination)
    {
        return recordBackendForQueryId(request, response, username, routingDestination, SubmissionAnswer.of(response).queryId());
    }

    private ProxyResponse recordBackendForQueryId(
            Request request,
            ProxyResponse response,
            Optional<String> username,
            RoutingDestination routingDestination,
            Optional<String> parsedQueryId)
    {
        if (log.isDebugEnabled()) {
            log.debug("For Request [%s] got Response [%s]", redactUriForLog(request.getUri()), response.bodyForLogging());
        }

        QueryHistoryManager.QueryDetail queryDetail = getQueryDetailsFromRequest(request, username);
        // Follow-up requests append their own statement path to the configured proxyTo, including its base path.
        queryDetail.setBackendUrl(routingDestination.clusterHost());

        if (log.isDebugEnabled()) {
            log.debug("Extracting proxy destination : [%s] for request : [%s]", queryDetail.getBackendUrl(), redactUriForLog(request.getUri()));
        }

        if (response.statusCode() == OK.getStatusCode()) {
            if (parsedQueryId.isPresent()) {
                String queryId = parsedQueryId.get();
                queryDetail.setQueryId(queryId);
                routingManager.setBackendForQueryId(queryId, queryDetail.getBackendUrl());
                routingManager.setRoutingGroupForQueryId(queryId, routingDestination.routingGroup());
                routingManager.setExternalUrlForQueryId(queryId, routingDestination.externalUrl());
                log.debug("QueryId [%s] mapped with proxy [%s]", queryId, queryDetail.getBackendUrl());
            }
            else {
                log.error("Failed to get QueryId from response [%s] , Status code [%s]", response.bodyForLogging(), response.statusCode());
            }
        }
        else {
            log.error("Non OK HTTP Status code with response [%s] , Status code [%s], user: [%s]", response.bodyForLogging(), response.statusCode(), username.orElse(null));
        }
        queryDetail.setRoutingGroup(routingDestination.routingGroup());
        queryDetail.setExternalUrl(routingDestination.externalUrl());
        try {
            queryHistoryManager.submitQueryDetail(queryDetail);
        }
        catch (RuntimeException e) {
            // Query history is best effort. The backend has already accepted the query, so failing
            // here would hide a running query from the client and invite a duplicate resubmission.
            log.warn(e, "Failed to record query history for query [%s]", queryDetail.getQueryId());
        }
        return response;
    }

    /**
     * Pins the Trino OAuth2 token-exchange handshake to this backend. The minting coordinator
     * advertises the {@code authId} inside the {@code WWW-Authenticate} challenge of its {@code 401}
     * ({@code x_token_server}); recording the derived pin key here lets every later request of the
     * handshake (poll, initiate, and callback) be routed back here. See {@link OAuth2RoutingUtils}.
     */
    ProxyResponse recordOAuth2Challenge(URI remoteUri, ProxyResponse response)
    {
        // Inert unless the feature is enabled. performRequest only wires this transform in when
        // enabled, but guarding here too keeps the write path self-contained so the dark-launch
        // (disabled-by-default) guarantee holds regardless of how the method is reached.
        if (!oauth2RoutingEnabled || response.statusCode() != UNAUTHORIZED.getStatusCode()) {
            return response;
        }
        Optional<String> pinKey = response.headers().get(WWW_AUTHENTICATE_HEADER).stream()
                .flatMap(header -> OAuth2RoutingUtils.pinKeyFromChallenge(header).stream())
                .findFirst();
        if (pinKey.isEmpty()) {
            return response;
        }
        String backend = getRemoteTarget(remoteUri);
        if (oauth2RoutingStore.setBackend(pinKey.get(), backend)) {
            log.debug("Pinned an OAuth2 handshake to backend [%s]", backend);
        }
        return response;
    }

    public static QueryHistoryManager.QueryDetail getQueryDetailsFromRequest(Request request, Optional<String> username)
    {
        QueryHistoryManager.QueryDetail queryDetail = new QueryHistoryManager.QueryDetail();
        queryDetail.setBackendUrl(getRemoteTarget(request.getUri()));
        queryDetail.setCaptureTime(System.currentTimeMillis());
        username.ifPresent(queryDetail::setUser);
        queryDetail.setSource(request.getHeader(SOURCE_HEADER));

        String queryText = new String(((StaticBodyGenerator) request.getBodyGenerator()).getBody(), UTF_8);
        queryDetail.setQueryText(queryText);
        return queryDetail;
    }

    private void setupRequestHeaders(HttpServletRequest servletRequest, Request.Builder requestBuilder)
    {
        Enumeration<String> headerNames = servletRequest.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String name = headerNames.nextElement();
                if (shouldForwardHeader(name)) {
                    HeaderName headerName = HeaderName.of(name);
                    Enumeration<String> values = servletRequest.getHeaders(name);
                    if (values != null) {
                        while (values.hasMoreElements()) {
                            requestBuilder.addHeader(headerName, values.nextElement());
                        }
                    }
                }
            }
        }

        requestBuilder.addHeader(VIA, servletRequest.getProtocol() + " TrinoGateway");

        if (forwardedHeadersEnabled) {
            addForwardedHeaders(servletRequest, requestBuilder);
        }
    }

    private static boolean isForwardedHeader(String name)
    {
        return name.regionMatches(true, 0, "X-Forwarded-", 0, 12)
                || name.equalsIgnoreCase("Forwarded");
    }

    // TODO: decide what else should and shouldn't be forwarded
    private boolean shouldForwardHeader(String name)
    {
        for (String headerToSkip : PRESERVED_HEADERS_TO_SKIP) {
            if (name.equalsIgnoreCase(headerToSkip)) {
                return false;
            }
        }
        if (isForwardedHeader(name) && !forwardedHeadersEnabled) {
            return false;
        }
        return true;
    }

    private static void addForwardedHeaders(HttpServletRequest servletRequest, Request.Builder requestBuilder)
    {
        requestBuilder.addHeader(X_FORWARDED_FOR, servletRequest.getRemoteAddr());
        requestBuilder.addHeader(X_FORWARDED_PROTO, servletRequest.getScheme());
        requestBuilder.addHeader(X_FORWARDED_PORT, String.valueOf(servletRequest.getServerPort()));
        String serverName = servletRequest.getServerName();
        if (serverName != null) {
            requestBuilder.addHeader(X_FORWARDED_HOST, serverName);
        }
    }
}
