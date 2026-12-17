/*
 * Copyright © 2026 Apple Inc. and the ServiceTalk project authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.servicetalk.http.netty;

import io.servicetalk.client.api.NoAvailableHostException;
import io.servicetalk.concurrent.api.Executor;
import io.servicetalk.concurrent.api.Publisher;
import io.servicetalk.concurrent.api.Single;
import io.servicetalk.concurrent.api.TestCompletable;
import io.servicetalk.concurrent.api.TestPublisher;
import io.servicetalk.http.api.BlockingHttpClient;
import io.servicetalk.http.api.FilterableStreamingHttpClient;
import io.servicetalk.http.api.HttpExecutionContext;
import io.servicetalk.http.api.HttpRequestMetaData;
import io.servicetalk.http.api.HttpResponseStatus;
import io.servicetalk.http.api.StreamingHttpRequest;
import io.servicetalk.http.api.StreamingHttpResponse;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.Builder;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.ContextAwareRetryingHttpClientFilter;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.HttpResponseException;
import io.servicetalk.transport.api.ServerContext;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

import static io.servicetalk.buffer.netty.BufferAllocators.DEFAULT_ALLOCATOR;
import static io.servicetalk.client.api.LoadBalancerReadyEvent.LOAD_BALANCER_READY_EVENT;
import static io.servicetalk.concurrent.api.Executors.immediate;
import static io.servicetalk.concurrent.internal.DeliberateException.DELIBERATE_EXCEPTION;
import static io.servicetalk.http.api.DefaultHttpHeadersFactory.INSTANCE;
import static io.servicetalk.http.api.HttpExecutionStrategies.offloadAll;
import static io.servicetalk.http.api.HttpHeaderNames.EXPECT;
import static io.servicetalk.http.api.HttpHeaderValues.CONTINUE;
import static io.servicetalk.http.api.HttpProtocolVersion.HTTP_1_1;
import static io.servicetalk.http.api.HttpRequestMethod.GET;
import static io.servicetalk.http.api.HttpResponseStatus.EXPECTATION_FAILED;
import static io.servicetalk.http.api.HttpResponseStatus.OK;
import static io.servicetalk.http.api.HttpResponseStatus.SERVICE_UNAVAILABLE;
import static io.servicetalk.http.api.HttpResponseStatus.TOO_MANY_REQUESTS;
import static io.servicetalk.http.api.StreamingHttpRequests.newRequest;
import static io.servicetalk.http.api.StreamingHttpResponses.newResponse;
import static io.servicetalk.http.netty.HttpClients.forSingleAddress;
import static io.servicetalk.http.netty.HttpServers.forAddress;
import static io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy.ofImmediate;
import static io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy.ofNoRetries;
import static io.servicetalk.transport.netty.internal.AddressUtils.localAddress;
import static io.servicetalk.transport.netty.internal.AddressUtils.serverHostAndPort;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.emptyArray;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RetryingHttpRequesterFilterRetryBudgetTest {

    private final Queue<Single<StreamingHttpResponse>> responses = new ConcurrentLinkedQueue<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final RecordingRetryBudget budget = new RecordingRetryBudget();
    private volatile boolean consumeRequestBody;

    private static final RetryingHttpRequesterFilter.RetryCallbacks THROWING_RETRY_DENIED =
            new RetryingHttpRequesterFilter.RetryCallbacks() {
                @Override
                public void beforeRetry(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                }

                @Override
                public void retryDenied(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                    throw new IllegalStateException("deliberate failure from retryDenied");
                }
            };

    @Test
    void requestSucceedsReportsSuccess() throws Exception {
        responses.add(Single.succeeded(response(OK)));
        request(newFilter(retryDeliberate(ofImmediate(3))));
        assertThat(budget.events, contains("newRequest", "onSuccess"));
    }

    @Test
    void retryableFailureAsksBudgetBeforeRetrying() throws Exception {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.succeeded(response(OK)));
        request(newFilter(retryDeliberate(ofImmediate(3))));
        assertThat(budget.events, contains("newRequest", "tryRetry(1)", "onSuccess"));
    }

    @Test
    void nonRetryableFailureDoesNotAskBudget() {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofNoRetries())));
        assertThat(budget.events, contains("newRequest"));
    }

    @Test
    void maxTotalRetriesExhaustedDoesNotAskBudget() {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofImmediate(3)).maxTotalRetries(1)));
        assertThat(budget.events, contains("newRequest", "tryRetry(1)"));
    }

    @Test
    void backOffPolicyRetriesExhaustedDoesNotAskBudget() {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofImmediate(1))));
        assertThat(budget.events, contains("newRequest", "tryRetry(1)"));
    }

    @Test
    void deniedRetryFailsWithCauseAndCallsRetryDenied() {
        budget.allowRetries = false;
        List<Integer> deniedRetryCounts = new ArrayList<>();
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        ExecutionException e = assertRequestFails(newFilter(retryDeliberate(ofImmediate(3))
                .onRequestRetry(new RetryingHttpRequesterFilter.RetryCallbacks() {
                    @Override
                    public void beforeRetry(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                    }

                    @Override
                    public void retryDenied(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                        deniedRetryCounts.add(retryCount);
                    }
                })));
        assertThat(e.getCause(), is(sameInstance(DELIBERATE_EXCEPTION)));
        assertThat(deniedRetryCounts, contains(1));
        assertThat(attempts.get(), is(1));
        assertThat(budget.events, contains("newRequest", "tryRetry(1)"));
    }

    @Test
    void retryDeniedThrowingStillFailsWithCause() {
        budget.allowRetries = false;
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        ExecutionException e = assertRequestFails(newFilter(retryDeliberate(ofImmediate(3))
                .onRequestRetry(THROWING_RETRY_DENIED)));
        assertThat(e.getCause(), is(sameInstance(DELIBERATE_EXCEPTION)));
        assertThat(e.getCause().getSuppressed(), is(emptyArray()));
    }

    @Test
    void retryDeniedThrowingStillReturnsOriginalResponse() throws Exception {
        budget.allowRetries = false;
        responses.add(Single.succeeded(response(SERVICE_UNAVAILABLE)));
        StreamingHttpResponse response = request(newFilter(retryServiceUnavailable()
                .onRequestRetry(THROWING_RETRY_DENIED)));
        assertThat(response.status(), is(SERVICE_UNAVAILABLE));
    }

    @Test
    void deniedRetryOfReturnedResponseIsNotSuccess() throws Exception {
        budget.allowRetries = false;
        responses.add(Single.succeeded(response(SERVICE_UNAVAILABLE)));
        StreamingHttpResponse response = request(newFilter(retryServiceUnavailable()));
        assertThat(response.status(), is(SERVICE_UNAVAILABLE));
        assertThat(budget.events, contains("newRequest", "tryRetry(1)"));
    }

    @Test
    void expectationFailedAfterPayloadBodySentDoesNotAskBudget() {
        consumeRequestBody = true;
        responses.add(Single.succeeded(response(EXPECTATION_FAILED)));
        StreamingHttpRequest request = newGet().payloadBody(Publisher.from(DEFAULT_ALLOCATOR.fromAscii("body")));
        request.headers().set(EXPECT, CONTINUE);
        ContextAwareRetryingHttpClientFilter filter = newFilter(new Builder()
                .retryExpectationFailed(true)
                .retryBudget(budget));
        ExecutionException e = assertThrows(ExecutionException.class, () -> filter.request(request).toFuture().get());
        assertThat(e.getCause(), instanceOf(ExpectationFailedException.class));
        assertThat(attempts.get(), is(1));
        assertThat(budget.events, contains("newRequest"));
    }

    @Test
    void tryRetryThrowingDeniesRetry() {
        budget.throwingHook = "tryRetry";
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        ExecutionException e = assertRequestFails(newFilter(retryDeliberate(ofImmediate(3))));
        assertThat(e.getCause(), is(sameInstance(DELIBERATE_EXCEPTION)));
        assertThat(attempts.get(), is(1));
    }

    @Test
    void onSuccessThrowingStillReturnsResponse() throws Exception {
        budget.throwingHook = "onSuccess";
        responses.add(Single.succeeded(response(OK)));
        assertThat(request(newFilter(retryDeliberate(ofImmediate(3)))).status(), is(OK));
        assertThat(budget.events, contains("newRequest", "onSuccess"));
    }

    @Test
    void newRequestThrowingRunsRequestWithoutBudget() throws Exception {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.succeeded(response(OK)));
        assertThat(request(newFilter(retryDeliberate(ofImmediate(3)).retryBudget(request -> {
            throw new IllegalStateException("deliberate");
        }))).status(), is(OK));
        assertThat(attempts.get(), is(2));
    }

    @Test
    void newRequestReturningNullRunsRequestWithoutBudget() throws Exception {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.succeeded(response(OK)));
        assertThat(request(newFilter(retryDeliberate(ofImmediate(3)).retryBudget(request -> null))).status(),
                is(OK));
        assertThat(attempts.get(), is(2));
    }

    @Test
    void loadBalancerWaitIsNotAnAttempt() throws Exception {
        TestPublisher<Object> lbEvents = new TestPublisher<>();
        Publisher<Object> replayLbEvents = lbEvents.replay(1);
        replayLbEvents.ignoreElements().subscribe();
        lbEvents.onNext(LOAD_BALANCER_READY_EVENT);
        ContextAwareRetryingHttpClientFilter filter = newFilter(retryDeliberate(ofImmediate(3)));
        filter.inject(replayLbEvents, new TestCompletable());
        responses.add(Single.failed(new NoAvailableHostException("deliberate")));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.succeeded(response(OK)));
        request(filter);
        assertThat(budget.events, contains("newRequest", "tryRetry(1)", "onSuccess"));
    }

    @Test
    void resubscribeTracksNewRequest() throws Exception {
        responses.add(Single.succeeded(response(OK)));
        responses.add(Single.succeeded(response(OK)));
        Single<StreamingHttpResponse> single = newFilter(retryDeliberate(ofImmediate(3))).request(newGet());
        single.toFuture().get();
        single.toFuture().get();
        assertThat(budget.events, contains("newRequest", "onSuccess", "newRequest", "onSuccess"));
    }

    @Test
    void retryBudgetSharedAcrossClients() throws Exception {
        RetryingHttpRequesterFilter filter = retryDeliberate(ofImmediate(3)).retryBudget(budget).build();
        responses.add(Single.succeeded(response(OK)));
        responses.add(Single.succeeded(response(OK)));
        request(newFilter(filter, immediate()));
        request(newFilter(filter, immediate()));
        assertThat(budget.events, contains("newRequest", "onSuccess", "newRequest", "onSuccess"));
    }

    @Test
    void tokenBucketDeniesRetriesAcrossRequestsOverRealServer() throws Exception {
        AtomicInteger serverRequests = new AtomicInteger();
        try (ServerContext server = forAddress(localAddress(0)).listenBlockingAndAwait((ctx, request, factory) -> {
                    serverRequests.incrementAndGet();
                    return factory.serviceUnavailable();
                });
             BlockingHttpClient client = forSingleAddress(serverHostAndPort(server))
                     .appendClientFilter(retryServerErrors()
                             .retryBudget(RetryBudgets.tokenBucket(14, (req, cause) -> 14))
                             .build())
                     .buildBlocking()) {
            assertThrows(HttpResponseException.class, () -> client.request(client.get("/")));
            assertThat(serverRequests.get(), is(2));

            assertThrows(HttpResponseException.class, () -> client.request(client.get("/")));
            assertThat(serverRequests.get(), is(3));
        }
    }

    @Test
    void tokenBucketRefundsRetryThatSucceedsOverRealServer() throws Exception {
        AtomicInteger serverRequests = new AtomicInteger();
        TokenBucketRetryBudget tokenBucket = (TokenBucketRetryBudget) RetryBudgets.tokenBucket();
        try (ServerContext server = forAddress(localAddress(0)).listenBlockingAndAwait((ctx, request, factory) ->
                    serverRequests.incrementAndGet() == 1 ? factory.newResponse(TOO_MANY_REQUESTS) : factory.ok());
             BlockingHttpClient client = forSingleAddress(serverHostAndPort(server))
                     .appendClientFilter(retryServerErrors().retryBudget(tokenBucket).build())
                     .buildBlocking()) {
            assertThat(client.request(client.get("/")).status(), is(OK));
            assertThat(serverRequests.get(), is(2));
            assertThat(tokenBucket.tokens(), is(500));
        }
    }

    private static Builder retryServerErrors() {
        return new Builder()
                .responseMapper(resp -> OK.equals(resp.status()) ? null : new HttpResponseException("failed", resp))
                .retryResponses((req, t) -> ofImmediate(3));
    }

    private Builder retryServiceUnavailable() {
        return new Builder()
                .responseMapper(resp -> SERVICE_UNAVAILABLE.equals(resp.status()) ?
                        new HttpResponseException("deliberate", resp) : null)
                .retryResponses((req, t) -> ofImmediate(3), true)
                .retryBudget(budget);
    }

    private Builder retryDeliberate(BackOffPolicy policy) {
        return new Builder()
                .retryOther((req, t) -> t == DELIBERATE_EXCEPTION ? policy : ofNoRetries())
                .retryBudget(budget);
    }

    private ContextAwareRetryingHttpClientFilter newFilter(Builder builder) {
        return newFilter(builder.build(), immediate());
    }

    private ContextAwareRetryingHttpClientFilter newFilter(RetryingHttpRequesterFilter filter, Executor executor) {
        FilterableStreamingHttpClient client = mock(FilterableStreamingHttpClient.class);
        HttpExecutionContext executionContext = mock(HttpExecutionContext.class);
        when(executionContext.executionStrategy()).thenReturn(offloadAll());
        when(executionContext.executor()).thenReturn(executor);
        when(client.executionContext()).thenReturn(executionContext);
        when(client.request(any(StreamingHttpRequest.class))).thenAnswer(invocation -> {
            attempts.incrementAndGet();
            if (consumeRequestBody) {
                invocation.<StreamingHttpRequest>getArgument(0).messageBody().ignoreElements().toFuture().get();
            }
            Single<StreamingHttpResponse> next = responses.poll();
            return next == null ? Single.failed(new AssertionError("Unexpected request attempt")) : next;
        });
        return (ContextAwareRetryingHttpClientFilter) filter.create(client);
    }

    private static StreamingHttpResponse request(ContextAwareRetryingHttpClientFilter filter) throws Exception {
        return filter.request(newGet()).toFuture().get();
    }

    private static ExecutionException assertRequestFails(ContextAwareRetryingHttpClientFilter filter) {
        return assertThrows(ExecutionException.class, () -> filter.request(newGet()).toFuture().get());
    }

    private static StreamingHttpRequest newGet() {
        return newRequest(GET, "/", HTTP_1_1, INSTANCE.newHeaders(), DEFAULT_ALLOCATOR, INSTANCE);
    }

    private static StreamingHttpResponse response(HttpResponseStatus status) {
        return newResponse(status, HTTP_1_1, INSTANCE.newHeaders(), DEFAULT_ALLOCATOR, INSTANCE);
    }

    private static final class RecordingRetryBudget implements RetryBudget {
        final Queue<String> events = new ConcurrentLinkedQueue<>();
        volatile boolean allowRetries = true;
        @Nullable
        volatile String throwingHook;

        @Override
        public RequestBudget newRequest(HttpRequestMetaData requestMetaData) {
            events.add("newRequest");
            return new RequestBudget() {
                @Override
                public boolean tryRetry(int attempt, Throwable cause) {
                    events.add("tryRetry(" + attempt + ")");
                    throwIfThrowingHook("tryRetry");
                    return allowRetries;
                }

                @Override
                public void onSuccess() {
                    events.add("onSuccess");
                    throwIfThrowingHook("onSuccess");
                }
            };
        }

        private void throwIfThrowingHook(String hook) {
            if (hook.equals(throwingHook)) {
                throw new IllegalStateException("deliberate failure from " + hook);
            }
        }
    }
}
