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

import io.servicetalk.client.api.ConnectionFactoryFilter;
import io.servicetalk.client.api.DelegatingConnectionFactory;
import io.servicetalk.concurrent.api.Single;
import io.servicetalk.concurrent.api.test.StepVerifiers;
import io.servicetalk.context.api.ContextMap;
import io.servicetalk.http.api.FilterableStreamingHttpConnection;
import io.servicetalk.http.api.HttpServiceContext;
import io.servicetalk.http.api.ReservedStreamingHttpConnection;
import io.servicetalk.http.api.StreamingHttpConnection;
import io.servicetalk.http.api.StreamingHttpConnectionFilter;
import io.servicetalk.http.api.StreamingHttpRequest;
import io.servicetalk.http.api.StreamingHttpRequestFactory;
import io.servicetalk.http.api.StreamingHttpRequester;
import io.servicetalk.http.api.StreamingHttpResponse;
import io.servicetalk.http.api.StreamingHttpResponseFactory;
import io.servicetalk.http.api.StreamingHttpServiceFilter;
import io.servicetalk.http.netty.NettyHttp2ExceptionUtils.H2StreamResetException;
import io.servicetalk.transport.api.ConnectionInfo;
import io.servicetalk.transport.api.ConnectionObserver;
import io.servicetalk.transport.api.ConnectionObserver.DataObserver;
import io.servicetalk.transport.api.ConnectionObserver.MultiplexedObserver;
import io.servicetalk.transport.api.ConnectionObserver.ReadObserver;
import io.servicetalk.transport.api.ConnectionObserver.StreamObserver;
import io.servicetalk.transport.api.ExecutionStrategy;
import io.servicetalk.transport.api.TransportObserver;
import io.servicetalk.transport.netty.internal.NettyConnectionContext;
import io.servicetalk.transport.netty.internal.NoopTransportObserver;

import io.netty.channel.EventLoop;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

import static io.servicetalk.concurrent.api.Publisher.from;
import static io.servicetalk.concurrent.api.Single.defer;
import static io.servicetalk.concurrent.api.Single.failed;
import static io.servicetalk.concurrent.internal.TestTimeoutConstants.DEFAULT_TIMEOUT_SECONDS;
import static io.servicetalk.http.api.HttpProtocolVersion.HTTP_2_0;
import static io.servicetalk.http.api.HttpResponseStatus.OK;
import static io.servicetalk.http.api.HttpSerializers.appSerializerUtf8FixLen;
import static io.servicetalk.http.netty.AbstractNettyHttpServerTest.ExecutorSupplier.CACHED;
import static io.servicetalk.http.netty.AbstractNettyHttpServerTest.ExecutorSupplier.CACHED_SERVER;
import static io.servicetalk.http.netty.HttpProtocol.HTTP_2;
import static io.servicetalk.http.netty.TestServiceStreaming.SVC_ECHO;
import static io.servicetalk.transport.api.IoThreadFactory.IoThread.currentThreadIsIoThread;
import static io.servicetalk.utils.internal.ThrowableUtils.throwException;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class H2ResponseCancelTest extends AbstractNettyHttpServerTest {

    private static final String PARAM = "param";

    private final CountDownLatch firstRequestReceivedLatch = new CountDownLatch(1);
    private final CountDownLatch secondRequestReceivedLatch = new CountDownLatch(1);

    private final CountDownLatch firstResponseLatch = new CountDownLatch(1);
    private final CountDownLatch secondResponseLatch = new CountDownLatch(1);

    private final AtomicInteger newConnectionsCounter = new AtomicInteger();

    private volatile boolean subscribeResponseReadLate;

    @SuppressWarnings("PMD.ConstructorCallsOverridableMethod")
    H2ResponseCancelTest() {
        protocol(HTTP_2.config);
        serviceFilterFactory(service -> new StreamingHttpServiceFilter(service) {
            @Override
            public Single<StreamingHttpResponse> handle(HttpServiceContext ctx, StreamingHttpRequest request,
                                                        StreamingHttpResponseFactory responseFactory) {
                try {
                    if ("first".equals(request.queryParameter(PARAM))) {
                        firstRequestReceivedLatch.countDown();
                        firstResponseLatch.await();
                    }
                    if ("second".equals(request.queryParameter(PARAM))) {
                        secondRequestReceivedLatch.countDown();
                        secondResponseLatch.await();
                    }
                    if ("close".equals(request.queryParameter(PARAM))) {
                        ctx.closeAsync().toFuture().get();
                    }
                } catch (Exception e) {
                    return failed(e);
                }
                return delegate().handle(ctx, request, responseFactory);
            }
        });
        connectionFactoryFilter(ConnectionFactoryFilter.withStrategy(
                factory -> new DelegatingConnectionFactory<InetSocketAddress,
                        FilterableStreamingHttpConnection>(factory) {
                    @Override
                    public Single<FilterableStreamingHttpConnection> newConnection(InetSocketAddress inetSocketAddress,
                            @Nullable ContextMap context, @Nullable TransportObserver observer) {
                        return defer(() -> {
                            newConnectionsCounter.incrementAndGet();
                            return delegate().newConnection(inetSocketAddress, context, observer);
                        });
                    }
                }, ExecutionStrategy.offloadNone()));
        connectionFilterFactory(connection -> new StreamingHttpConnectionFilter(connection) {
            @Override
            public Single<StreamingHttpResponse> request(StreamingHttpRequest request) {
                if (!subscribeResponseReadLate) {
                    return delegate().request(request);
                }
                // The stream finishes opening while the caller thread is still subscribing.
                EventLoop eventLoop = ((NettyConnectionContext) connectionContext()).nettyChannel().eventLoop();
                return delegate().request(request).whenOnSubscribe(__ -> {
                    if (!eventLoop.inEventLoop()) {
                        eventLoop.submit(() -> { }).syncUninterruptibly();
                    }
                });
            }
        });
        transportObserver(holdReadSubscribeUntilStreamClosed(), NoopTransportObserver.INSTANCE);
        setUp(CACHED, CACHED_SERVER);
    }

    @Test
    void testClient() throws Exception {
        // Release existing connection to avoid creating unexpected number of new h2 connections because of randomness
        // in RRLB (it may randomly pick the reserved connection until all attempts are taken).
        ((ReservedStreamingHttpConnection) streamingHttpConnection()).releaseAsync().toFuture().get();

        int connectionsBefore = newConnectionsCounter.get();
        requestCancellationResetsStreamButNotParentConnection(streamingHttpClient());
        int connectionsAfter = newConnectionsCounter.get();
        assertThat("Client unexpectedly created more connections instead of reusing the existing one",
                connectionsAfter, is(connectionsBefore));
    }

    @Test
    void testConnection() throws Exception {
        StreamingHttpConnection connection = streamingHttpConnection();
        AtomicBoolean connectionClosed = new AtomicBoolean();
        connection.onClose().whenFinally(() -> connectionClosed.set(true)).subscribe();

        requestCancellationResetsStreamButNotParentConnection(connection);
        assertThat("Connection closed unexpectedly", connectionClosed.get(), is(false));
    }

    @Test
    void testServerClosesStreamNotConnection() throws Exception {
        StreamingHttpConnection connection = streamingHttpConnection();
        AtomicBoolean connectionClosed = new AtomicBoolean();
        connection.onClose().whenFinally(() -> connectionClosed.set(true)).subscribe();

        ExecutionException e = assertThrows(ExecutionException.class,
                () -> makeRequest(newRequest(connection, "close")));
        assertThat(e.getCause(), instanceOf(H2StreamResetException.class));

        // Mak sure we can use the same connection for future requests:
        assertSerializedResponse(makeRequest(newRequest(connection, "ok")), HTTP_2_0, OK, "ok");
        assertThat("Connection closed unexpectedly", connectionClosed.get(), is(false));
    }

    @Test
    void testServerClosesStreamBeforeResponseReadSubscribed() throws Exception {
        subscribeResponseReadLate = true;
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> makeRequest(newRequest(streamingHttpConnection(), "close")));
        assertThat(e.getCause(), instanceOf(H2StreamResetException.class));
    }

    private void requestCancellationResetsStreamButNotParentConnection(StreamingHttpRequester requester)
            throws Exception {

        BlockingQueue<StreamingHttpResponse> responses = new LinkedBlockingDeque<>();
        requester.request(newRequest(requester, "first")).subscribe(responses::add);
        firstRequestReceivedLatch.await();

        StepVerifiers.create(requester.request(newRequest(requester, "second"))
                        .whenOnSuccess(responses::add)) // Add response to the queue to verify that we never receive it
                .then(() -> {
                    try {
                        secondRequestReceivedLatch.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throwException(e);
                    }
                })
                .thenCancel()
                .verify();

        assertThat("Unexpected responses", responses, is(empty()));
        firstResponseLatch.countDown();

        assertSerializedResponse(responses.take(), HTTP_2_0, OK, "first");
        // Make sure we can use the same connection for future requests:
        assertSerializedResponse(makeRequest(newRequest(requester, "third")), HTTP_2_0, OK, "third");
    }

    private TransportObserver holdReadSubscribeUntilStreamClosed() {
        MultiplexedObserver multiplexedObserver = new MultiplexedObserver() {
            @Override
            public StreamObserver onNewStream() {
                CountDownLatch streamClosed = new CountDownLatch(1);
                return new StreamObserver() {
                    @Override
                    public DataObserver streamEstablished() {
                        return new DataObserver() {
                            @Override
                            public ReadObserver onNewRead() {
                                if (subscribeResponseReadLate && !currentThreadIsIoThread()) {
                                    try {
                                        streamClosed.await(DEFAULT_TIMEOUT_SECONDS, SECONDS);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }
                                return DataObserver.super.onNewRead();
                            }
                        };
                    }

                    @Override
                    public void streamClosed(Throwable error) {
                        streamClosed.countDown();
                    }

                    @Override
                    public void streamClosed() {
                        streamClosed.countDown();
                    }
                };
            }
        };
        return (localAddress, remoteAddress) -> new ConnectionObserver() {
            @Override
            public MultiplexedObserver multiplexedConnectionEstablished(ConnectionInfo info) {
                return multiplexedObserver;
            }
        };
    }

    private static StreamingHttpRequest newRequest(StreamingHttpRequestFactory requestFactory, String param) {
        return requestFactory.post(SVC_ECHO)
                .addQueryParameter(PARAM, param)
                .payloadBody(from(param), appSerializerUtf8FixLen());
    }
}
