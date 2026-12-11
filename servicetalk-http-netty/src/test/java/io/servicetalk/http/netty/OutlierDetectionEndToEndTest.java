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

import io.servicetalk.client.api.ConnectionFactory;
import io.servicetalk.client.api.ConnectionFactoryFilter;
import io.servicetalk.client.api.DefaultServiceDiscovererEvent;
import io.servicetalk.client.api.DelegatingConnectionFactory;
import io.servicetalk.client.api.NoActiveHostException;
import io.servicetalk.client.api.NoAvailableHostException;
import io.servicetalk.client.api.RetryableConnectException;
import io.servicetalk.client.api.ServiceDiscoverer;
import io.servicetalk.client.api.ServiceDiscovererEvent;
import io.servicetalk.concurrent.api.Completable;
import io.servicetalk.concurrent.api.CompositeCloseable;
import io.servicetalk.concurrent.api.Publisher;
import io.servicetalk.concurrent.api.Single;
import io.servicetalk.concurrent.api.TestExecutor;
import io.servicetalk.context.api.ContextMap;
import io.servicetalk.http.api.DefaultHttpLoadBalancerFactory;
import io.servicetalk.http.api.FilterableStreamingHttpConnection;
import io.servicetalk.http.api.FilterableStreamingHttpLoadBalancedConnection;
import io.servicetalk.http.api.HttpClient;
import io.servicetalk.http.api.HttpResponse;
import io.servicetalk.http.api.HttpResponseStatus;
import io.servicetalk.http.api.HttpService;
import io.servicetalk.loadbalancer.LoadBalancerObserver;
import io.servicetalk.loadbalancer.LoadBalancerObserverFactory;
import io.servicetalk.loadbalancer.LoadBalancers;
import io.servicetalk.loadbalancer.LoadBalancingPolicies;
import io.servicetalk.loadbalancer.OutlierDetectorConfig;
import io.servicetalk.transport.api.ExecutionStrategy;
import io.servicetalk.transport.api.ServerContext;
import io.servicetalk.transport.api.TransportObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.annotation.Nullable;

import static io.servicetalk.client.api.ServiceDiscovererEvent.Status.AVAILABLE;
import static io.servicetalk.concurrent.api.AsyncCloseables.newCompositeCloseable;
import static io.servicetalk.concurrent.api.Single.succeeded;
import static io.servicetalk.concurrent.internal.TestTimeoutConstants.DEFAULT_TIMEOUT_SECONDS;
import static io.servicetalk.http.api.HttpResponseStatus.INTERNAL_SERVER_ERROR;
import static io.servicetalk.http.api.HttpResponseStatus.NOT_FOUND;
import static io.servicetalk.http.api.HttpResponseStatus.OK;
import static io.servicetalk.http.api.HttpResponseStatus.TOO_MANY_REQUESTS;
import static io.servicetalk.http.netty.HttpProtocol.HTTP_1;
import static io.servicetalk.loadbalancer.OutlierDetectorConfigs.consecutiveConnectFailures;
import static io.servicetalk.transport.netty.internal.AddressUtils.localAddress;
import static java.net.InetAddress.getLoopbackAddress;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;

/**
 * Drives real HTTP traffic through {@code HttpRequestTracker} into the xDS outlier detector and asserts on the
 * load balancer's routing. The load balancer runs on a {@link TestExecutor}, so time stands still unless a test
 * advances it: an ejected host stays ejected, and the interval-based algorithms run only when a test asks.
 */
final class OutlierDetectionEndToEndTest {

    private static final int THRESHOLD = 3;

    private final TestExecutor lbExecutor = new TestExecutor();
    private final RecordingObserverFactory observer = new RecordingObserverFactory();
    private final BlockingQueue<TestHost> arrivals = new LinkedBlockingQueue<>();
    private final List<TestHost> hosts = new ArrayList<>();
    @Nullable
    private HttpClient client;

    @AfterEach
    void tearDown() throws Exception {
        final CompositeCloseable closeables = newCompositeCloseable();
        if (client != null) {
            closeables.append(client);
        }
        for (TestHost host : hosts) {
            if (host.server != null) {
                closeables.append(host.server);
            }
        }
        closeables.append(lbExecutor);
        closeables.close();
    }

    @SuppressWarnings("unused")
    private static Stream<Arguments> failureStatuses() {
        return Stream.of(HttpProtocol.values()).flatMap(protocol -> Stream.of(
                Arguments.of(protocol, INTERNAL_SERVER_ERROR), Arguments.of(protocol, TOO_MANY_REQUESTS)));
    }

    @ParameterizedTest(name = "{displayName} [{index}] protocol={0} status={1}")
    @MethodSource("failureStatuses")
    void consecutiveFailureResponsesEjectHost(HttpProtocol protocol, HttpResponseStatus status) throws Exception {
        final TestHost bad = startHost(protocol, respondWith(status));
        startHost(protocol, respondWith(OK));
        startClient(protocol, consecutive5xx().build());

        driveUntilReceived(bad, THRESHOLD);
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    @Test
    void clientErrorResponsesDoNotEject() throws Exception {
        final TestHost bad = startHost(HTTP_1, respondWith(NOT_FOUND));
        startHost(HTTP_1, respondWith(OK));
        startClient(HTTP_1, consecutive5xx().build());

        assertNeverEjected(bad);
    }

    @ParameterizedTest(name = "{displayName} [{index}] protocol={0}")
    @EnumSource(HttpProtocol.class)
    void transportErrorsEjectHost(HttpProtocol protocol) throws Exception {
        final TestHost bad = startHost(protocol, (ctx, request, responseFactory) ->
                ctx.closeAsync().concat(Single.never()));
        startHost(protocol, respondWith(OK));
        startClient(protocol, consecutive5xx().build());

        for (int i = 0; i < maxAttemptsToReach(THRESHOLD) && bad.requests.get() < THRESHOLD; i++) {
            try {
                send();
            } catch (ExecutionException expectedForRequestsToBadHost) {
                // The client may or may not retry the failed request on the healthy host.
            }
        }
        assertThat(bad.requests.get(), greaterThanOrEqualTo(THRESHOLD));
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    @ParameterizedTest(name = "{displayName} [{index}] protocol={0}")
    @EnumSource(HttpProtocol.class)
    void cancellationsEjectHost(HttpProtocol protocol) throws Exception {
        final TestHost bad = startHost(protocol, neverRespond());
        startHost(protocol, respondWith(OK));
        startClient(protocol, consecutive5xx().build());

        driveUntilCancelled(bad, THRESHOLD);
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    @Test
    void cancellationsDoNotEjectWhenCancellationIsNotError() throws Exception {
        final TestHost bad = startHost(HTTP_1, neverRespond());
        startHost(HTTP_1, respondWith(OK));
        startClient(HTTP_1, consecutive5xx().cancellationIsError(false).build());

        // Reaching the host again after THRESHOLD cancellations proves it was never ejected.
        driveUntilCancelled(bad, 2 * THRESHOLD);
        assertThat(observer.ejected, is(empty()));
    }

    @Test
    void connectFailuresEjectHost() throws Exception {
        final TestHost bad = refusingHost();
        startHost(HTTP_1, respondWith(OK));
        // Disable the L4 detector so only the xDS detector can eject the host.
        startClient(HTTP_1, consecutive5xx().failedConnectionsThreshold(-1).build());

        // Connect failures are retried on the healthy host, so these requests succeed.
        for (int i = 0; i < maxAttemptsToReach(THRESHOLD) && observer.ejected.isEmpty(); i++) {
            assertThat(send().status(), is(OK));
        }
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    @Test
    void noEjectionWhenConsecutive5xxNotEnforced() throws Exception {
        final TestHost bad = startHost(HTTP_1, respondWith(INTERNAL_SERVER_ERROR));
        startHost(HTTP_1, respondWith(OK));
        // Failure percentage keeps the xDS detector in place; frozen time means its interval never runs.
        startClient(HTTP_1, consecutive5xx()
                .enforcingConsecutive5xx(0)
                .enforcingFailurePercentage(100)
                .build());

        assertNeverEjected(bad);
    }

    @Test
    void noEjectionWhenMaxEjectionPercentageTooLowForPool() throws Exception {
        final TestHost bad = startHost(HTTP_1, respondWith(INTERNAL_SERVER_ERROR));
        startHost(HTTP_1, respondWith(OK));
        startClient(HTTP_1, consecutive5xx().maxEjectionPercentage(49).build());

        assertNeverEjected(bad);
    }

    @Test
    void alwaysEjectOneHostOverridesMaxEjectionPercentage() throws Exception {
        final TestHost bad = startHost(HTTP_1, respondWith(INTERNAL_SERVER_ERROR));
        startHost(HTTP_1, respondWith(OK));
        startClient(HTTP_1, consecutive5xx().maxEjectionPercentage(49).alwaysEjectOneHost(true).build());

        driveUntilReceived(bad, THRESHOLD);
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    @Test
    void ejectedHostRevivedAfterEjectionTime() throws Exception {
        final Duration ejectionTime = Duration.ofSeconds(5);
        final TestHost bad = startHost(HTTP_1, respondWith(INTERNAL_SERVER_ERROR));
        startHost(HTTP_1, respondWith(OK));
        startClient(HTTP_1, consecutive5xx()
                .baseEjectionTime(ejectionTime)
                .ejectionTimeJitter(Duration.ZERO)
                .build());

        driveUntilReceived(bad, THRESHOLD);
        awaitEjected(bad);
        assertRoutedAround(bad);

        lbExecutor.advanceTimeBy(ejectionTime.toNanos(), NANOSECONDS);
        driveUntilReceived(bad, THRESHOLD + 1);
        awaitRevived(bad);
    }

    @Test
    void failurePercentageEjectsHostAtDetectorInterval() throws Exception {
        final TestHost bad = startHost(HTTP_1, respondWith(INTERNAL_SERVER_ERROR));
        final TestHost good = startHost(HTTP_1, respondWith(OK));
        final OutlierDetectorConfig config = new OutlierDetectorConfig.Builder(consecutiveConnectFailures())
                .enforcingFailurePercentage(100)
                .failurePercentageMinimumHosts(2)
                .failurePercentageRequestVolume(THRESHOLD)
                .maxEjectionPercentage(50)
                .build();
        startClient(HTTP_1, config);

        driveUntilReceived(bad, THRESHOLD);
        driveUntilReceived(good, THRESHOLD);
        assertThat(observer.ejected, is(empty()));

        advanceToNextDetectorInterval(config);
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    @Test
    void successRateEjectsHostAtDetectorInterval() throws Exception {
        final TestHost bad = startHost(HTTP_1, respondWith(INTERNAL_SERVER_ERROR));
        final TestHost good1 = startHost(HTTP_1, respondWith(OK));
        final TestHost good2 = startHost(HTTP_1, respondWith(OK));
        // Success rates of {0, 1, 1} fall within the default 1.9 standard deviations, so tighten it to 1.
        final OutlierDetectorConfig config = new OutlierDetectorConfig.Builder(consecutiveConnectFailures())
                .enforcingSuccessRate(100)
                .successRateMinimumHosts(3)
                .successRateRequestVolume(THRESHOLD)
                .successRateStdevFactor(1000)
                .maxEjectionPercentage(34)
                .build();
        startClient(HTTP_1, config);

        driveUntilReceived(bad, THRESHOLD);
        driveUntilReceived(good1, THRESHOLD);
        driveUntilReceived(good2, THRESHOLD);
        assertThat(observer.ejected, is(empty()));

        advanceToNextDetectorInterval(config);
        awaitEjected(bad);
        assertRoutedAround(bad);
    }

    // `consecutiveConnectFailures()` is the base users start from; it zeroes `ewmaHalfLife`, which must not stop
    // request outcomes from reaching the detector.
    private static OutlierDetectorConfig.Builder consecutive5xx() {
        return new OutlierDetectorConfig.Builder(consecutiveConnectFailures())
                .enforcingConsecutive5xx(100)
                .consecutive5xx(THRESHOLD)
                .maxEjectionPercentage(50);
    }

    private static HttpService respondWith(HttpResponseStatus status) {
        return (ctx, request, responseFactory) -> succeeded(responseFactory.newResponse(status));
    }

    private static HttpService neverRespond() {
        return (ctx, request, responseFactory) -> Single.never();
    }

    private TestHost startHost(HttpProtocol protocol, HttpService behavior) throws Exception {
        final TestHost host = new TestHost();
        host.server = HttpServers.forAddress(localAddress(0))
                .protocols(protocol.config)
                .listenAndAwait((ctx, request, responseFactory) -> {
                    host.requests.incrementAndGet();
                    arrivals.add(host);
                    return behavior.handle(ctx, request, responseFactory);
                });
        host.address = (InetSocketAddress) host.server.listenAddress();
        hosts.add(host);
        return host;
    }

    // The client's connection factory fails every connect to this host, so no other socket can claim its address.
    private TestHost refusingHost() {
        final TestHost host = new TestHost();
        host.refusesConnections = true;
        host.address = new InetSocketAddress(getLoopbackAddress(), 0);
        hosts.add(host);
        return host;
    }

    private void startClient(HttpProtocol protocol, OutlierDetectorConfig config) {
        final List<InetSocketAddress> addresses = hosts.stream().map(host -> host.address).collect(toList());
        final Set<InetSocketAddress> refused = hosts.stream()
                .filter(host -> host.refusesConnections).map(host -> host.address).collect(toSet());
        client = HttpClients.forSingleAddress(new FixedServiceDiscoverer(addresses), "outlier-detection")
                .protocols(protocol.config)
                .appendConnectionFactoryFilter(new RefusingConnectionFactoryFilter(refused))
                .loadBalancerFactory(new DefaultHttpLoadBalancerFactory<>(
                        LoadBalancers.<InetSocketAddress, FilterableStreamingHttpLoadBalancedConnection>builder(
                                        "outlier-detection")
                                // P2C steers away from a failing host before it reaches a threshold.
                                .loadBalancingPolicy(LoadBalancingPolicies.roundRobin().build())
                                .outlierDetectorConfig(config)
                                .loadBalancerObserver(observer)
                                .backgroundExecutor(lbExecutor)
                                .build()))
                .build();
    }

    private HttpResponse send() throws Exception {
        assert client != null;
        return client.request(client.get("/")).toFuture().get();
    }

    private int maxAttemptsToReach(int count) {
        return (count + 1) * hosts.size();
    }

    private void driveUntilReceived(TestHost host, int count) throws Exception {
        for (int i = 0; i < maxAttemptsToReach(count) && host.requests.get() < count; i++) {
            send();
        }
        assertThat(host.requests.get(), greaterThanOrEqualTo(count));
    }

    private void driveUntilCancelled(TestHost neverResponds, int count) throws Exception {
        assert client != null;
        arrivals.clear();
        int cancelled = 0;
        for (int i = 0; i < maxAttemptsToReach(count) && cancelled < count; i++) {
            final Future<HttpResponse> response = client.request(client.get("/")).toFuture();
            if (arrivals.take() == neverResponds) {
                response.cancel(true);
                cancelled++;
            } else {
                assertThat(response.get().status(), is(OK));
            }
        }
        assertThat(cancelled, is(count));
    }

    // With time frozen an ejected host never returns, so reaching it twice the threshold proves it was never ejected.
    private void assertNeverEjected(TestHost host) throws Exception {
        driveUntilReceived(host, 2 * THRESHOLD);
        assertThat(observer.ejected, is(empty()));
    }

    // Half the test timeout, so a missing event fails this assertion rather than timing out the test.
    private void awaitEjected(TestHost host) throws InterruptedException {
        assertThat(observer.ejected.poll(DEFAULT_TIMEOUT_SECONDS / 2, SECONDS), is(host.address));
    }

    private void awaitRevived(TestHost host) throws InterruptedException {
        assertThat(observer.revived.poll(DEFAULT_TIMEOUT_SECONDS / 2, SECONDS), is(host.address));
    }

    private void assertRoutedAround(TestHost ejected) throws Exception {
        assert client != null;
        arrivals.clear();
        for (int i = 0; i < 2 * hosts.size(); i++) {
            final Future<HttpResponse> response = client.request(client.get("/")).toFuture();
            assertThat(arrivals.take(), is(not(sameInstance(ejected))));
            assertThat(response.get().status(), is(OK));
        }
    }

    private void advanceToNextDetectorInterval(OutlierDetectorConfig config) {
        lbExecutor.advanceTimeBy(
                config.failureDetectorInterval().plus(config.failureDetectorIntervalJitter()).toNanos(), NANOSECONDS);
    }

    private static final class TestHost {
        final AtomicInteger requests = new AtomicInteger();
        boolean refusesConnections;
        @Nullable
        ServerContext server;
        @Nullable
        InetSocketAddress address;
    }

    private static final class RefusingConnectionFactoryFilter
            implements ConnectionFactoryFilter<InetSocketAddress, FilterableStreamingHttpConnection> {
        private final Set<InetSocketAddress> refused;

        RefusingConnectionFactoryFilter(Set<InetSocketAddress> refused) {
            this.refused = refused;
        }

        @Override
        public ConnectionFactory<InetSocketAddress, FilterableStreamingHttpConnection> create(
                ConnectionFactory<InetSocketAddress, FilterableStreamingHttpConnection> original) {
            return new DelegatingConnectionFactory<InetSocketAddress, FilterableStreamingHttpConnection>(original) {
                @Override
                public Single<FilterableStreamingHttpConnection> newConnection(
                        InetSocketAddress address, @Nullable ContextMap context, @Nullable TransportObserver observer) {
                    return refused.contains(address) ?
                            Single.failed(new RetryableConnectException("Connection refused: " + address)) :
                            delegate().newConnection(address, context, observer);
                }
            };
        }

        @Override
        public ExecutionStrategy requiredOffloads() {
            return ExecutionStrategy.offloadNone();
        }
    }

    private static final class FixedServiceDiscoverer
            implements ServiceDiscoverer<String, InetSocketAddress, ServiceDiscovererEvent<InetSocketAddress>> {
        private final Collection<ServiceDiscovererEvent<InetSocketAddress>> events;

        FixedServiceDiscoverer(List<InetSocketAddress> addresses) {
            events = Collections.unmodifiableList(addresses.stream()
                    .<ServiceDiscovererEvent<InetSocketAddress>>map(
                            address -> new DefaultServiceDiscovererEvent<>(address, AVAILABLE))
                    .collect(toList()));
        }

        @Override
        public Publisher<Collection<ServiceDiscovererEvent<InetSocketAddress>>> discover(String address) {
            return Publisher.<Collection<ServiceDiscovererEvent<InetSocketAddress>>>from(events)
                    .concat(Publisher.never());
        }

        @Override
        public Completable onClose() {
            return Completable.completed();
        }

        @Override
        public Completable closeAsync() {
            return onClose();
        }
    }

    private static final class RecordingObserverFactory implements LoadBalancerObserverFactory {
        final BlockingQueue<Object> ejected = new LinkedBlockingQueue<>();
        final BlockingQueue<Object> revived = new LinkedBlockingQueue<>();

        @Override
        public LoadBalancerObserver newObserver(String lbDescription) {
            return new LoadBalancerObserver() {
                @Override
                public HostObserver hostObserver(Object resolvedAddress) {
                    return new HostObserver() {
                        @Override
                        public void onHostMarkedUnhealthy(@Nullable Throwable cause) {
                            ejected.add(resolvedAddress);
                        }

                        @Override
                        public void onHostRevived() {
                            revived.add(resolvedAddress);
                        }

                        @Override
                        public void onHostMarkedExpired(int connectionCount) {
                        }

                        @Override
                        public void onActiveHostRemoved(int connectionCount) {
                        }

                        @Override
                        public void onExpiredHostRevived(int connectionCount) {
                        }

                        @Override
                        public void onExpiredHostRemoved(int connectionCount) {
                        }
                    };
                }

                @Override
                public void onServiceDiscoveryEvent(Collection<? extends ServiceDiscovererEvent<?>> events) {
                }

                @Override
                public void onHostsUpdate(Collection<? extends Host> oldHosts, Collection<? extends Host> newHosts) {
                }

                @Override
                public void onNoAvailableHostException(NoAvailableHostException exception) {
                }

                @Override
                public void onNoActiveHostException(Collection<? extends Host> hosts,
                                                    NoActiveHostException exception) {
                }
            };
        }
    }
}
