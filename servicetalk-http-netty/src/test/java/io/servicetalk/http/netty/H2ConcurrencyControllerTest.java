/*
 * Copyright © 2021-2026 Apple Inc. and the ServiceTalk project authors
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

import io.servicetalk.client.api.ConnectionLimitReachedException;
import io.servicetalk.client.api.LimitingConnectionFactoryFilter;
import io.servicetalk.client.api.TransportObserverConnectionFactoryFilter;
import io.servicetalk.concurrent.Cancellable;
import io.servicetalk.concurrent.SingleSource;
import io.servicetalk.concurrent.api.Single;
import io.servicetalk.http.api.HttpClient;
import io.servicetalk.http.api.HttpExecutionStrategy;
import io.servicetalk.http.api.HttpResponse;
import io.servicetalk.http.api.ReservedHttpConnection;
import io.servicetalk.http.api.SingleAddressHttpClientBuilder;
import io.servicetalk.http.api.StreamingHttpClient;
import io.servicetalk.http.api.StreamingHttpConnectionFilter;
import io.servicetalk.http.api.StreamingHttpRequest;
import io.servicetalk.http.api.StreamingHttpResponse;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy;
import io.servicetalk.transport.api.ConnectionInfo;
import io.servicetalk.transport.api.ConnectionObserver;
import io.servicetalk.transport.api.ConnectionObserver.MultiplexedObserver;
import io.servicetalk.transport.api.ConnectionObserver.StreamObserver;
import io.servicetalk.transport.api.HostAndPort;
import io.servicetalk.transport.api.TransportObserver;
import io.servicetalk.transport.netty.internal.ExecutionContextExtension;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http2.DefaultHttp2SettingsFrame;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2StreamChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.annotation.Nullable;

import static io.netty.handler.codec.http2.Http2CodecUtil.MAX_UNSIGNED_INT;
import static io.servicetalk.concurrent.api.BlockingUtils.blockingInvocation;
import static io.servicetalk.concurrent.api.Publisher.range;
import static io.servicetalk.http.api.HttpExecutionStrategies.customStrategyBuilder;
import static io.servicetalk.http.api.HttpExecutionStrategies.defaultStrategy;
import static io.servicetalk.http.api.HttpExecutionStrategies.offloadAll;
import static io.servicetalk.http.api.HttpExecutionStrategies.offloadNone;
import static io.servicetalk.http.api.HttpResponseStatus.OK;
import static io.servicetalk.http.netty.AbstractStreamingHttpConnection.MAX_CONCURRENCY_NO_OFFLOADING;
import static io.servicetalk.http.netty.BuilderUtils.newClientBuilder;
import static io.servicetalk.http.netty.H2PriorKnowledgeFeatureParityTest.EchoHttp2Handler;
import static io.servicetalk.http.netty.H2PriorKnowledgeFeatureParityTest.bindH2Server;
import static io.servicetalk.http.netty.HttpProtocol.HTTP_2;
import static io.servicetalk.http.netty.HttpProtocolConfigs.h2;
import static io.servicetalk.transport.api.HostAndPort.of;
import static io.servicetalk.transport.netty.internal.CloseUtils.safeSync;
import static io.servicetalk.transport.netty.internal.NettyIoExecutors.createIoExecutor;
import static java.lang.Integer.parseInt;
import static java.time.Duration.ofMillis;
import static java.util.Arrays.asList;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Named.named;

class H2ConcurrencyControllerTest {

    private static final int N_ITERATIONS = 3;
    private static final int STEP = 4;
    private static final int REPEATED_TEST_ITERATIONS = 16;

    @RegisterExtension
    static final ExecutionContextExtension CLIENT_CTX =
        ExecutionContextExtension.cached("client-io", "client-executor")
                .setClassLevel(true);

    private final CountDownLatch[] latches = new CountDownLatch[N_ITERATIONS];
    private final AtomicReference<Channel> serverParentChannel = new AtomicReference<>();
    private final AtomicInteger serverConnections = new AtomicInteger();
    private final AtomicBoolean alwaysEcho = new AtomicBoolean(false);
    @Nullable
    private EventLoopGroup serverEventLoopGroup;
    @Nullable
    private Channel serverAcceptorChannel;
    @Nullable
    private HostAndPort serverAddress;

    private void setUp(long maxConcurrentStreams) throws Exception {
        serverEventLoopGroup = createIoExecutor(1, "server-io").eventLoopGroup();
        for (int i = 0; i < N_ITERATIONS; i++) {
            latches[i] = new CountDownLatch(1);
        }
        AtomicBoolean secondAndMore = new AtomicBoolean();
        serverAcceptorChannel = bindH2Server(serverEventLoopGroup, new ChannelInitializer<Http2StreamChannel>() {
            @Override
            protected void initChannel(Http2StreamChannel ch) {
                // Respond only for the first request which is used to propagate MAX_CONCURRENT_STREAMS_VALUE
                if (alwaysEcho.get() || secondAndMore.compareAndSet(false, true)) {
                    ch.pipeline().addLast(new EchoHttp2Handler());
                } else {
                    // Do not respond to any subsequent requests, only release the associated latch to notify the client
                    // that server received the request.
                    ch.pipeline().addLast(new SimpleChannelInboundHandler<Http2HeadersFrame>() {
                        @Override
                        protected void channelRead0(final ChannelHandlerContext ctx, final Http2HeadersFrame msg) {
                            String path = msg.headers().path().toString();
                            int i = parseInt(path.substring(1));
                            latches[i].countDown();
                        }
                    });
                }
            }
        },
        parentPipeline -> {
            serverConnections.incrementAndGet();
            serverParentChannel.set(parentPipeline.channel());
        },
        h2Builder -> {
            h2Builder.initialSettings().maxConcurrentStreams(maxConcurrentStreams);
            return h2Builder;
        });

        serverAddress = of((InetSocketAddress) serverAcceptorChannel.localAddress());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (serverAcceptorChannel != null) {
            safeSync(serverAcceptorChannel.close());
        }
        if (serverEventLoopGroup != null) {
            safeSync(serverEventLoopGroup.shutdownGracefully(0, 0, MILLISECONDS));
        }
    }

    @RepeatedTest(REPEATED_TEST_ITERATIONS)
    void noMaxActiveStreamsViolatedErrorAfterCancel() throws Exception {
        int serverMaxConcurrentStreams = 1;
        setUp(serverMaxConcurrentStreams);
        assertThat(serverAddress, is(notNullValue()));
        try (HttpClient client = configureSingleConnection(newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2),
                // The deferred cancel holds the only slot ~100ms, so wait for it rather than spin.
                BackOffPolicy.ofConstantBackoffFullJitter(ofMillis(10), 128))
                .appendConnectionFilter(connection -> new StreamingHttpConnectionFilter(connection) {
                    @Override
                    public Single<StreamingHttpResponse> request(StreamingHttpRequest request) {
                        return delegate().request(request)
                                .liftSync(subscriber -> new SingleSource.Subscriber<StreamingHttpResponse>() {
                                    @Override
                                    public void onSubscribe(final Cancellable cancellable) {
                                        // Defer the cancel() signal to let the test thread start a new request
                                        subscriber.onSubscribe(() -> CLIENT_CTX.executor()
                                                .schedule(cancellable::cancel, ofMillis(100)));
                                    }

                                    @Override
                                    public void onSuccess(@Nullable final StreamingHttpResponse result) {
                                        subscriber.onSuccess(result);
                                    }

                                    @Override
                                    public void onError(final Throwable t) {
                                        subscriber.onError(t);
                                    }
                                });
                    }
                })
                .protocols(HTTP_2.config)
                .build()) {

            BlockingQueue<Integer> maxConcurrentStreams = new LinkedBlockingDeque<>();
            try (ReservedHttpConnection connection = client.reserveConnection(client.get("/")).map(conn -> {
                conn.transportEventStream(MAX_CONCURRENCY_NO_OFFLOADING)
                        .forEach(event -> maxConcurrentStreams.add(event.event()));
                return conn;
            }).toFuture().get()) {
                awaitMaxConcurrentStreamsSettingsUpdate(connection, maxConcurrentStreams,
                        serverMaxConcurrentStreams);
                connection.releaseAsync().toFuture().get();

                BlockingQueue<Throwable> exceptions = new LinkedBlockingDeque<>();
                for (int i = 0; i < N_ITERATIONS; i++) {
                    final int idx = i;
                    Cancellable cancellable = client.request(client.get("/" + i))
                        .whenOnError(exceptions::add)
                        .afterFinally(latches[idx]::countDown)
                        .subscribe(__ -> { /* response is not expected */ });
                    latches[i].await();
                    cancellable.cancel();
                }
                assertThat(exceptions, is(empty()));
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]: max={0} peer={1}")
    @CsvSource({"2, 10", "10, 2", "5, 5", "200, 300"})
    void maxConcurrentOutgoingStreamsCapsPeerLimit(int maxConcurrentOutgoingStreams, long peerMaxConcurrentStreams)
            throws Exception {
        alwaysEcho.set(true);
        setUp(peerMaxConcurrentStreams);
        assertThat(serverAddress, is(notNullValue()));
        try (HttpClient client = newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2)
                .protocols(h2().maxConcurrentOutgoingStreams(maxConcurrentOutgoingStreams).build())
                .build()) {
            BlockingQueue<Integer> maxConcurrentStreams = new LinkedBlockingDeque<>();
            try (ReservedHttpConnection connection = client.reserveConnection(client.get("/")).map(conn -> {
                conn.transportEventStream(MAX_CONCURRENCY_NO_OFFLOADING)
                        .forEach(event -> maxConcurrentStreams.add(event.event()));
                return conn;
            }).toFuture().get()) {
                int expected = (int) Math.min(maxConcurrentOutgoingStreams, peerMaxConcurrentStreams);
                awaitMaxConcurrentStreamsSettingsUpdate(connection, maxConcurrentStreams, expected);
                List<Integer> later = new ArrayList<>();
                maxConcurrentStreams.drainTo(later);
                assertThat(later, everyItem(is(expected)));
            }
        }
    }

    @Test
    void maxConcurrentOutgoingStreamsSpreadsRequestsOverConnections() throws Exception {
        setUp(100);
        assertThat(serverAddress, is(notNullValue()));
        List<Cancellable> heldRequests = new ArrayList<>();
        try (HttpClient client = newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2)
                .protocols(h2().maxConcurrentOutgoingStreams(2).build())
                .build()) {
            // The server answers only the first request, which syncs the peer's settings.
            assertThat(client.request(client.get("/")).toFuture().get().status(), is(OK));
            for (int i = 0; i < N_ITERATIONS; i++) {
                heldRequests.add(client.request(client.get("/" + i)).subscribe(__ -> { }));
                latches[i].await();
            }
            assertThat(serverConnections.get(), is(2));
        } finally {
            heldRequests.forEach(Cancellable::cancel);
        }
    }

    @Test
    void noMaxActiveStreamsViolatedErrorAfterCancelWhileConnectionUnwritable() throws Exception {
        bindStallingH2Server();
        CountDownLatch clientUnwritable = new CountDownLatch(1);
        Semaphore streamsClosed = new Semaphore(0);
        try (HttpClient client = newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2)
                .appendConnectionFactoryFilter(new TransportObserverConnectionFactoryFilter<>(
                        writabilityAndStreamClosedObserver(clientUnwritable, streamsClosed)))
                .protocols(HTTP_2.config)
                .build()) {
            cancelRequestWhileConnectionUnwritable(client, clientUnwritable, streamsClosed);

            assertThat(client.request(client.get("/")).toFuture().get().status(), is(OK));
        }
    }

    @Test
    void cancelWhileConnectionUnwritableReleasesStreamSlotOnce() throws Exception {
        bindStallingH2Server();
        CountDownLatch clientUnwritable = new CountDownLatch(1);
        Semaphore streamsClosed = new Semaphore(0);
        try (HttpClient client = configureSingleConnection(newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2)
                        .appendConnectionFactoryFilter(new TransportObserverConnectionFactoryFilter<>(
                                writabilityAndStreamClosedObserver(clientUnwritable, streamsClosed))),
                // Bounded so that a slot that is never released fails the test instead of hanging it.
                BackOffPolicy.ofConstantBackoffFullJitter(ofMillis(10), 500))
                .protocols(HTTP_2.config)
                .build()) {
            cancelRequestWhileConnectionUnwritable(client, clientUnwritable, streamsClosed);

            Future<HttpResponse> waitingForSlot = client.request(client.get("/")).toFuture();
            final Channel stalledServerParent = serverParentChannel.get();
            assertThat(stalledServerParent, is(notNullValue()));
            stalledServerParent.config().setAutoRead(true);
            assertThat(waitingForSlot.get().status(), is(OK));
            // A second release of the cancelled stream's slot would leave the connection looking reserved.
            assertThat(client.request(client.get("/")).toFuture().get().status(), is(OK));
            assertThat(serverConnections.get(), is(1));
        }
    }

    // The first connection echoes all streams but its second, on which it stops reading.
    private void bindStallingH2Server() throws Exception {
        serverEventLoopGroup = createIoExecutor(1, "server-io").eventLoopGroup();
        AtomicInteger firstConnectionStreams = new AtomicInteger();
        serverAcceptorChannel = bindH2Server(serverEventLoopGroup, new ChannelInitializer<Http2StreamChannel>() {
            @Override
            protected void initChannel(Http2StreamChannel ch) {
                if (ch.parent() == serverParentChannel.get() && firstConnectionStreams.incrementAndGet() == 2) {
                    // Stop reading so the client's request body backs up the socket and the client goes unwritable.
                    ch.parent().config().setAutoRead(false);
                } else {
                    ch.pipeline().addLast(new EchoHttp2Handler());
                }
            }
        },
        parentPipeline -> {
            serverConnections.incrementAndGet();
            if (serverParentChannel.compareAndSet(null, parentPipeline.channel())) {
                // Http2ConnectionHandler keeps reading while auto-read is off, so swallow those reads.
                parentPipeline.addFirst(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void read(ChannelHandlerContext ctx) {
                        if (ctx.channel().config().isAutoRead()) {
                            ctx.read();
                        }
                    }
                });
            }
        },
        h2Builder -> {
            // A window large enough that the socket, not h2 flow control, is what stops the request body.
            h2Builder.initialSettings().maxConcurrentStreams(1).initialWindowSize(1 << 26);
            return h2Builder;
        });
        serverAddress = of((InetSocketAddress) serverAcceptorChannel.localAddress());
    }

    private static TransportObserver writabilityAndStreamClosedObserver(CountDownLatch clientUnwritable,
                                                                        Semaphore streamsClosed) {
        return (localAddress, remoteAddress) -> new ConnectionObserver() {
            @Override
            public void connectionWritabilityChanged(boolean isWritable) {
                if (!isWritable) {
                    clientUnwritable.countDown();
                }
            }

            @Override
            public MultiplexedObserver multiplexedConnectionEstablished(ConnectionInfo info) {
                return new MultiplexedObserver() {
                    @Override
                    public StreamObserver onNewStream() {
                        return new StreamObserver() {
                            @Override
                            public void streamClosed(Throwable error) {
                                streamsClosed.release();
                            }

                            @Override
                            public void streamClosed() {
                                streamsClosed.release();
                            }
                        };
                    }
                };
            }
        };
    }

    // Leaves the first connection's only stream held by a cancelled request whose RST_STREAM is queued behind the
    // unwritable socket.
    private static void cancelRequestWhileConnectionUnwritable(HttpClient client, CountDownLatch clientUnwritable,
                                                               Semaphore streamsClosed) throws Exception {
        BlockingQueue<Integer> maxConcurrentStreams = new LinkedBlockingDeque<>();
        ReservedHttpConnection connection = client.reserveConnection(client.get("/")).map(conn -> {
            conn.transportEventStream(MAX_CONCURRENCY_NO_OFFLOADING)
                    .forEach(event -> maxConcurrentStreams.add(event.event()));
            return conn;
        }).toFuture().get();
        awaitMaxConcurrentStreamsSettingsUpdate(connection, maxConcurrentStreams, 1);
        connection.releaseAsync().toFuture().get();
        streamsClosed.acquire();

        StreamingHttpClient streamingClient = client.asStreamingClient();
        byte[] chunk = new byte[16 * 1024];
        Cancellable stalledRequest = streamingClient.request(streamingClient.post("/")
                        .payloadBody(range(0, Integer.MAX_VALUE)
                                .map(__ -> CLIENT_CTX.bufferAllocator().wrap(chunk))))
                .subscribe(__ -> { /* response is not expected */ });
        clientUnwritable.await();
        stalledRequest.cancel();
        streamsClosed.acquire();
    }

    // Pins the client to a single connection so the concurrency controller (not a second, not-yet-settings-synced
    // connection) is what's under test. A request that can't get the in-use connection's only slot fails with
    // {@link ConnectionLimitReachedException} and is retried with {@code limitReachedBackoff}; real stream errors are
    // never retried, so a genuine "max concurrent streams violated" still reaches the assertion.
    private static SingleAddressHttpClientBuilder<HostAndPort, InetSocketAddress> configureSingleConnection(
            SingleAddressHttpClientBuilder<HostAndPort, InetSocketAddress> builder, BackOffPolicy limitReachedBackoff) {
        return builder
                .appendConnectionFactoryFilter(LimitingConnectionFactoryFilter.withMax(1))
                .appendClientFilter(new RetryingHttpRequesterFilter.Builder()
                        .maxTotalRetries(Integer.MAX_VALUE)
                        .retryRetryableExceptions((metaData, e) -> e instanceof ConnectionLimitReachedException ?
                                limitReachedBackoff : BackOffPolicy.ofNoRetries())
                        .build());
    }

    private static List<Arguments> params() {
        List<Arguments> params = new ArrayList<>();
        for (Named<HttpExecutionStrategy> strategy : asList(
                named("defaultStrategy", defaultStrategy()),
                named("offloadNone", offloadNone()),
                named("offloadAll", offloadAll()),
                named("offloadEvents", customStrategyBuilder().offloadEvent().build()))) {
            // Use index to repeat the test. RepeatedTest can not be used simultaneously with ParameterizedTest.
            for (int i = 1; i <= REPEATED_TEST_ITERATIONS; ++i) {
                params.add(Arguments.of(strategy, i));
            }
        }
        return params;
    }

    @ParameterizedTest(name = "{displayName} [{index}] strategy={0}, repetition {1} of " + REPEATED_TEST_ITERATIONS)
    @MethodSource("params")
    void noMaxActiveStreamsViolatedErrorWhenLimitIncreases(HttpExecutionStrategy strategy,
                @SuppressWarnings("unused") int repetition) throws Exception {
        noMaxActiveStreamsViolatedErrorWhenLimitChanges(true, strategy);
    }

    @ParameterizedTest(name = "{displayName} [{index}] strategy={0}, repetition {1} of " + REPEATED_TEST_ITERATIONS)
    @MethodSource("params")
    void noMaxActiveStreamsViolatedErrorWhenLimitDecreases(HttpExecutionStrategy strategy,
                @SuppressWarnings("unused") int repetition) throws Exception {
        noMaxActiveStreamsViolatedErrorWhenLimitChanges(false, strategy);
    }

    private void noMaxActiveStreamsViolatedErrorWhenLimitChanges(boolean increase,
                                                                 HttpExecutionStrategy strategy) throws Exception {
        int serverMaxConcurrentStreams = 1;
        setUp(serverMaxConcurrentStreams);
        alwaysEcho.set(true);   // server should always respond
        assertThat(serverAddress, is(notNullValue()));
        try (HttpClient client = configureSingleConnection(newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2)
                .executionStrategy(strategy),
                // Spin to densely probe the limit-change race; echoed streams free the slot near-instantly.
                BackOffPolicy.ofImmediate(128))
                .protocols(HTTP_2.config)
                .build()) {

            BlockingQueue<Integer> maxConcurrentStreams = new LinkedBlockingDeque<>();
            try (ReservedHttpConnection connection = client.reserveConnection(client.get("/")).map(conn -> {
                conn.transportEventStream(MAX_CONCURRENCY_NO_OFFLOADING)
                        .forEach(event -> maxConcurrentStreams.add(event.event()));
                return conn;
            }).toFuture().get()) {
                awaitMaxConcurrentStreamsSettingsUpdate(connection, maxConcurrentStreams,
                        serverMaxConcurrentStreams);
                connection.releaseAsync().toFuture().get();

                final Channel serverParentChannel = this.serverParentChannel.get();
                assertThat(serverParentChannel, is(notNullValue()));

                int newConcurrency = increase ? 0 : ((N_ITERATIONS + 1) * STEP);
                if (!increase) {
                    serverParentChannel.writeAndFlush(
                            new DefaultHttp2SettingsFrame(new Http2Settings().maxConcurrentStreams(newConcurrency)));
                    awaitMaxConcurrentStreamsSettingsUpdate(maxConcurrentStreams, newConcurrency);
                }
                final int nRequests = 16;
                for (int i = 0; i < N_ITERATIONS; i++) {
                    // Run multiple parallel requests every time the limit changes:
                    List<Single<HttpResponse>> asyncResponses = new ArrayList<>(nRequests);
                    for (int j = 0; j < nRequests; j++) {
                        asyncResponses.add(client.request(client.get("/" + j)));
                    }
                    newConcurrency += increase ? STEP : -STEP;
                    serverParentChannel.writeAndFlush(
                            new DefaultHttp2SettingsFrame(new Http2Settings().maxConcurrentStreams(newConcurrency)));
                    List<Object> responses = asyncResponses.parallelStream().map(s -> {
                        try {
                            return blockingInvocation(s);
                        } catch (Exception e) {
                            return e;
                        }
                    }).collect(Collectors.toList());
                    for (Object maybeResponse : responses) {
                        // We expect requests to either complete or fail with ConnectionLimitReachedException
                        if (maybeResponse instanceof HttpResponse) {
                            assertThat(((HttpResponse) maybeResponse).status(), is(OK));
                        } else {
                            assertThat(maybeResponse, is(instanceOf(ConnectionLimitReachedException.class)));
                        }
                    }
                }
            }
        }
    }

    @Test
    void maxActiveStreamsOutsideIntRange() throws Exception {
        setUp(MAX_UNSIGNED_INT);
        assertThat(serverAddress, is(notNullValue()));
        assertThat(MAX_UNSIGNED_INT, is(greaterThan((long) Integer.MAX_VALUE)));
        try (HttpClient client = newClientBuilder(serverAddress, CLIENT_CTX, HTTP_2)
                .protocols(HTTP_2.config)
                .build()) {

            BlockingQueue<Integer> maxConcurrentStreams = new LinkedBlockingDeque<>();
            try (ReservedHttpConnection connection = client.reserveConnection(client.get("/")).map(conn -> {
                conn.transportEventStream(MAX_CONCURRENCY_NO_OFFLOADING)
                        .forEach(event -> maxConcurrentStreams.add(event.event()));
                return conn;
            }).toFuture().get()) {
                // The value is expected to be adjusted to avoid int overflow
                awaitMaxConcurrentStreamsSettingsUpdate(connection, maxConcurrentStreams, Integer.MAX_VALUE);
            }
        }
    }

    private static void awaitMaxConcurrentStreamsSettingsUpdate(ReservedHttpConnection connection,
                BlockingQueue<Integer> maxConcurrentStreams, int expectedValue) throws Exception {
        // In some cases preface and initial settings won't be sent until after we make the first request.
        HttpResponse response = connection.request(connection.get("/")).toFuture().get();
        assertThat(response.status(), is(OK));
        awaitMaxConcurrentStreamsSettingsUpdate(maxConcurrentStreams, expectedValue);
    }

    private static void awaitMaxConcurrentStreamsSettingsUpdate(BlockingQueue<Integer> maxConcurrentStreams,
                                                                int expectedValue) throws Exception {
        int value;
        do {
            value = maxConcurrentStreams.take();
        } while (value != expectedValue);
    }
}
