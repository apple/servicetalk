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
import io.servicetalk.concurrent.api.TestExecutor;
import io.servicetalk.concurrent.api.TestPublisher;
import io.servicetalk.concurrent.test.internal.TestSingleSubscriber;
import io.servicetalk.http.api.BlockingHttpClient;
import io.servicetalk.http.api.FilterableStreamingHttpClient;
import io.servicetalk.http.api.HttpExecutionContext;
import io.servicetalk.http.api.HttpRequestMetaData;
import io.servicetalk.http.api.HttpResponseStatus;
import io.servicetalk.http.api.StreamingHttpRequest;
import io.servicetalk.http.api.StreamingHttpResponse;
import io.servicetalk.http.netty.RetryBudget.RequestBudget;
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
import static io.servicetalk.concurrent.api.SourceAdapters.toSource;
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
import static io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy.ofConstantBackoffDeltaJitter;
import static io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy.ofImmediate;
import static io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy.ofNoRetries;
import static io.servicetalk.transport.netty.internal.AddressUtils.localAddress;
import static io.servicetalk.transport.netty.internal.AddressUtils.serverHostAndPort;
import static java.time.Duration.ZERO;
import static java.time.Duration.ofSeconds;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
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
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)", "onSuccess"));
    }

    @Test
    void nonRetryableFailureReportsAttemptWithoutTryRetry() {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofNoRetries())));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "onFailure"));
    }

    @Test
    void maxTotalRetriesExhaustedReportsLastAttemptWithoutTryRetry() {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofImmediate(3)).maxTotalRetries(1)));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)",
                "attemptFailed(2)", "onFailure"));
    }

    @Test
    void backOffPolicyRetriesExhaustedReportsLastAttemptWithoutTryRetry() {
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofImmediate(1))));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)",
                "attemptFailed(2)", "onFailure"));
    }

    @Test
    void deniedRetryFailsWithCauseAndCallsRetryDenied() {
        budget.allowRetries = false;
        List<Integer> deniedRetryCounts = new ArrayList<>();
        IllegalStateException cause = new IllegalStateException("deliberate");
        responses.add(Single.failed(cause));
        ExecutionException e = assertRequestFails(newFilter(new Builder()
                .retryOther((req, t) -> ofImmediate(3))
                .retryBudget(budget)
                .onRequestRetry(new RetryingHttpRequesterFilter.RetryCallbacks() {
                    @Override
                    public void beforeRetry(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                    }

                    @Override
                    public void retryDenied(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                        deniedRetryCounts.add(retryCount);
                    }
                })));
        assertThat(e.getCause(), is(sameInstance(cause)));
        assertThat(deniedRetryCounts, contains(1));
        assertThat(attempts.get(), is(1));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)", "onFailure"));
    }

    @Test
    void deniedRetryOfReturnedResponseReportsFailure() throws Exception {
        budget.allowRetries = false;
        responses.add(Single.succeeded(response(SERVICE_UNAVAILABLE)));
        StreamingHttpResponse response = request(newFilter(new Builder()
                .responseMapper(resp -> SERVICE_UNAVAILABLE.equals(resp.status()) ?
                        new HttpResponseException("deliberate", resp) : null)
                .retryResponses((req, t) -> ofImmediate(3), true)
                .retryBudget(budget)));
        assertThat(response.status(), is(SERVICE_UNAVAILABLE));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)", "onFailure"));
        assertThat(budget.failureCause, instanceOf(HttpResponseException.class));
    }

    @Test
    void expectationFailedAfterPayloadBodySentReportsAttemptWithoutTryRetry() {
        consumeRequestBody = true;
        responses.add(Single.succeeded(response(EXPECTATION_FAILED)));
        StreamingHttpRequest request = newGet().payloadBody(Publisher.from(DEFAULT_ALLOCATOR.fromAscii("body")));
        request.headers().set(EXPECT, CONTINUE);
        ContextAwareRetryingHttpClientFilter filter = newFilter(new Builder()
                .retryExpectationFailed(true)
                .retryBudget(budget));
        assertThrows(ExecutionException.class, () -> filter.request(request).toFuture().get());
        assertThat(attempts.get(), is(1));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "onFailure"));
    }

    @Test
    void cancelWhileFailureIsEvaluatedDoesNotReportDeniedRetry() {
        AtomicInteger deniedRetries = new AtomicInteger();
        ContextAwareRetryingHttpClientFilter filter = newFilter(retryDeliberate(ofImmediate(3))
                .onRequestRetry(new RetryingHttpRequesterFilter.RetryCallbacks() {
                    @Override
                    public void beforeRetry(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                    }

                    @Override
                    public void retryDenied(int retryCount, HttpRequestMetaData requestMetaData, Throwable cause) {
                        deniedRetries.incrementAndGet();
                    }
                }));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        TestSingleSubscriber<StreamingHttpResponse> subscriber = new TestSingleSubscriber<>();
        budget.onAttemptFailed = () -> subscriber.awaitSubscription().cancel();
        toSource(filter.request(newGet())).subscribe(subscriber);
        assertThat(deniedRetries.get(), is(0));
        assertThat(attempts.get(), is(1));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "onCancel"));
    }

    @Test
    void cancelDuringAllowedTryRetryIsReportedAfterItAndDoesNotRetry() {
        ContextAwareRetryingHttpClientFilter filter = newFilter(retryDeliberate(ofImmediate(3)));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        TestSingleSubscriber<StreamingHttpResponse> subscriber = new TestSingleSubscriber<>();
        budget.onTryRetry = () -> subscriber.awaitSubscription().cancel();
        toSource(filter.request(newGet())).subscribe(subscriber);
        assertThat(attempts.get(), is(1));
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)", "onCancel"));
    }

    @Test
    void tryRetryThrowingDeniesRetry() {
        RetryBudget throwing = request -> new RequestBudget() {
            @Override
            public boolean tryRetry(int attempt, Throwable cause) {
                throw new IllegalStateException("deliberate");
            }

            @Override
            public void onSuccess() {
            }

            @Override
            public void onFailure(Throwable cause) {
            }

            @Override
            public void onCancel() {
            }
        };
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        ExecutionException e = assertRequestFails(newFilter(retryDeliberate(ofImmediate(3))
                .retryBudget(throwing)));
        assertThat(e.getCause(), is(sameInstance(DELIBERATE_EXCEPTION)));
        assertThat(attempts.get(), is(1));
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
        assertThat(budget.events, contains("newRequest", "attemptFailed(1)", "tryRetry(1)", "onSuccess"));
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
    void cancelDuringBackoffReportsCancelAndReleasesRetry() {
        TestExecutor executor = new TestExecutor();
        ConcurrencyRetryBudget concurrency = new ConcurrencyRetryBudget(0, 1);
        ContextAwareRetryingHttpClientFilter filter = newFilter(
                retryDeliberate(ofConstantBackoffDeltaJitter(ofSeconds(1), ZERO, 3)).retryBudget(concurrency),
                executor);
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        TestSingleSubscriber<StreamingHttpResponse> subscriber = new TestSingleSubscriber<>();
        toSource(filter.request(newGet())).subscribe(subscriber);
        assertThat(concurrency.activeRetries.get(), is(1));

        subscriber.awaitSubscription().cancel();
        assertThat(concurrency.activeRetries.get(), is(0));
        assertThat(concurrency.activeRequests.get(), is(0));
        executor.advanceTimeBy(1, SECONDS);
        assertThat(attempts.get(), is(1));
    }

    @Test
    void concurrencyBudgetDeniesRetryBeyondLimitUntilRetryCompletes() throws Exception {
        TestExecutor executor = new TestExecutor();
        ConcurrencyRetryBudget concurrency = new ConcurrencyRetryBudget(0, 1);
        ContextAwareRetryingHttpClientFilter filter = newFilter(
                retryDeliberate(ofConstantBackoffDeltaJitter(ofSeconds(1), ZERO, 3)).retryBudget(concurrency),
                executor);
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        TestSingleSubscriber<StreamingHttpResponse> retried = new TestSingleSubscriber<>();
        toSource(filter.request(newGet())).subscribe(retried);

        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        TestSingleSubscriber<StreamingHttpResponse> denied = new TestSingleSubscriber<>();
        toSource(filter.request(newGet())).subscribe(denied);
        assertThat(denied.awaitOnError(), is(sameInstance(DELIBERATE_EXCEPTION)));

        responses.add(Single.succeeded(response(OK)));
        executor.advanceTimeBy(1, SECONDS);
        assertThat(retried.awaitOnSuccess().status(), is(OK));
        assertThat(concurrency.activeRetries.get(), is(0));
        assertThat(concurrency.activeRequests.get(), is(0));
    }

    @Test
    void concurrencyBudgetReleasesRetryWhenRetriedAttemptFails() {
        ConcurrencyRetryBudget concurrency = new ConcurrencyRetryBudget(0, 1);
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        responses.add(Single.failed(DELIBERATE_EXCEPTION));
        assertRequestFails(newFilter(retryDeliberate(ofImmediate(2)).retryBudget(concurrency)));
        assertThat(attempts.get(), is(3));
        assertThat(concurrency.activeRetries.get(), is(0));
        assertThat(concurrency.activeRequests.get(), is(0));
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

    private Builder retryDeliberate(BackOffPolicy policy) {
        return new Builder()
                .retryOther((req, t) -> t == DELIBERATE_EXCEPTION ? policy : ofNoRetries())
                .retryBudget(budget);
    }

    private ContextAwareRetryingHttpClientFilter newFilter(Builder builder) {
        return newFilter(builder.build(), immediate());
    }

    private ContextAwareRetryingHttpClientFilter newFilter(Builder builder, Executor executor) {
        return newFilter(builder.build(), executor);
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
        volatile Throwable failureCause;
        @Nullable
        volatile Runnable onAttemptFailed;
        @Nullable
        volatile Runnable onTryRetry;

        @Override
        public RequestBudget newRequest(HttpRequestMetaData requestMetaData) {
            events.add("newRequest");
            return new RequestBudget() {
                @Override
                public void attemptFailed(int attempt, Throwable cause) {
                    events.add("attemptFailed(" + attempt + ")");
                    Runnable hook = onAttemptFailed;
                    if (hook != null) {
                        hook.run();
                    }
                }

                @Override
                public boolean tryRetry(int attempt, Throwable cause) {
                    events.add("tryRetry(" + attempt + ")");
                    Runnable hook = onTryRetry;
                    if (hook != null) {
                        hook.run();
                    }
                    return allowRetries;
                }

                @Override
                public void onSuccess() {
                    events.add("onSuccess");
                }

                @Override
                public void onFailure(Throwable cause) {
                    failureCause = cause;
                    events.add("onFailure");
                }

                @Override
                public void onCancel() {
                    events.add("onCancel");
                }
            };
        }
    }

    /**
     * Active retries are limited to a fraction of active requests, but never below a minimum.
     * A granted retry stays active until the retried attempt fails or the request ends.
     */
    private static final class ConcurrencyRetryBudget implements RetryBudget {
        final AtomicInteger activeRequests = new AtomicInteger();
        final AtomicInteger activeRetries = new AtomicInteger();
        private final double budgetFraction;
        private final int minRetryConcurrency;

        ConcurrencyRetryBudget(double budgetFraction, int minRetryConcurrency) {
            this.budgetFraction = budgetFraction;
            this.minRetryConcurrency = minRetryConcurrency;
        }

        @Override
        public RequestBudget newRequest(HttpRequestMetaData requestMetaData) {
            activeRequests.incrementAndGet();
            return new RequestBudget() {
                private boolean holdsRetry;

                @Override
                public void attemptFailed(int attempt, Throwable cause) {
                    releaseRetry();
                }

                @Override
                public boolean tryRetry(int attempt, Throwable cause) {
                    int limit = Math.max(minRetryConcurrency, (int) (budgetFraction * activeRequests.get()));
                    for (;;) {
                        int current = activeRetries.get();
                        if (current >= limit) {
                            return false;
                        }
                        if (activeRetries.compareAndSet(current, current + 1)) {
                            holdsRetry = true;
                            return true;
                        }
                    }
                }

                @Override
                public void onSuccess() {
                    end();
                }

                @Override
                public void onFailure(Throwable cause) {
                    end();
                }

                @Override
                public void onCancel() {
                    end();
                }

                private void end() {
                    releaseRetry();
                    activeRequests.decrementAndGet();
                }

                private void releaseRetry() {
                    if (holdsRetry) {
                        holdsRetry = false;
                        activeRetries.decrementAndGet();
                    }
                }
            };
        }
    }
}
