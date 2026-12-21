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

import io.servicetalk.buffer.api.Buffer;
import io.servicetalk.concurrent.api.Publisher;
import io.servicetalk.http.api.BlockingHttpClient;
import io.servicetalk.http.api.Http2Exception;
import io.servicetalk.http.api.HttpClient;
import io.servicetalk.http.api.HttpResponse;
import io.servicetalk.transport.api.ServerContext;
import io.servicetalk.transport.netty.internal.EventLoopAwareNettyIoExecutor;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static io.servicetalk.concurrent.api.Single.succeeded;
import static io.servicetalk.concurrent.internal.TestTimeoutConstants.DEFAULT_TIMEOUT_SECONDS;
import static io.servicetalk.http.api.HttpResponseStatus.OK;
import static io.servicetalk.http.netty.H2PriorKnowledgeFeatureParityTest.bindH2Server;
import static io.servicetalk.http.netty.HttpProtocol.HTTP_1;
import static io.servicetalk.http.netty.HttpProtocol.HTTP_2;
import static io.servicetalk.transport.netty.internal.AddressUtils.localAddress;
import static io.servicetalk.transport.netty.internal.AddressUtils.serverHostAndPort;
import static io.servicetalk.transport.netty.internal.CloseUtils.safeSync;
import static io.servicetalk.transport.netty.internal.NettyIoExecutors.createIoExecutor;
import static java.net.InetAddress.getLoopbackAddress;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.function.UnaryOperator.identity;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SwitchingProtocolsTest {

    private static final int SOCKET_TIMEOUT_MS = (int) SECONDS.toMillis(DEFAULT_TIMEOUT_SECONDS);

    @SuppressWarnings("deprecation")
    @ParameterizedTest(name = "{displayName} [{index}] protocol={0}")
    @EnumSource(HttpProtocol.class)
    void serverFailsSwitchingProtocolsResponse(HttpProtocol protocol) throws Exception {
        CountDownLatch payloadCancelled = new CountDownLatch(1);
        try (ServerContext serverContext = HttpServers.forAddress(localAddress(0))
                .protocols(protocol.config)
                .listenStreamingAndAwait((ctx, request, responseFactory) -> succeeded(
                        responseFactory.switchingProtocols().payloadBody(Publisher.<Buffer>never()
                                .whenCancel(payloadCancelled::countDown))));
             BlockingHttpClient client = HttpClients.forSingleAddress(serverHostAndPort(serverContext))
                     .protocols(protocol.config)
                     .buildBlocking()) {
            assertThrows(IOException.class, () -> client.request(client.get("/")));
            payloadCancelled.await();
        }
    }

    @Test
    void h1ClientFailsSwitchingProtocolsAndClosesConnection() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, getLoopbackAddress());
             HttpClient client = HttpClients.forSingleAddress(serverHostAndPort(server.getLocalSocketAddress()))
                     .protocols(HTTP_1.config)
                     .build()) {
            server.setSoTimeout(SOCKET_TIMEOUT_MS);
            Future<HttpResponse> response = client.request(client.get("/")).toFuture();
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(SOCKET_TIMEOUT_MS);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
                assertThat(in.readLine(), startsWith("GET / "));
                socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\nConnection: Upgrade\r\n\r\nnot http").getBytes(US_ASCII));
                socket.getOutputStream().flush();

                ExecutionException e = assertThrows(ExecutionException.class, response::get);
                assertThat(e.getCause().getMessage(), startsWith("Received 101 (Switching Protocols)"));
                assertClosedByPeer(socket);
            }
        }
    }

    @Test
    void h2ClientResetsSwitchingProtocolsStreamAndKeepsConnection() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        BlockingQueue<Long> resetCodes = new LinkedBlockingQueue<>();
        EventLoopAwareNettyIoExecutor serverIoExecutor = createIoExecutor(1, "server-io");
        Channel serverChannel = null;
        try {
            serverChannel = bindH2Server(serverIoExecutor.eventLoopGroup(),
                    new SwitchingProtocolsH2Handler(resetCodes),
                    parentPipeline -> connections.incrementAndGet(), identity());
            try (BlockingHttpClient client = HttpClients.forSingleAddress(
                            serverHostAndPort(serverChannel.localAddress()))
                    .protocols(HTTP_2.config)
                    .buildBlocking()) {
                Http2Exception e = assertThrows(Http2Exception.class, () -> client.request(client.get("/upgrade")));
                assertThat(e.getMessage(), startsWith("Received 101 (Switching Protocols)"));
                assertThat(resetCodes.take(), is(Http2Error.PROTOCOL_ERROR.code()));

                assertThat(client.request(client.get("/")).status(), is(OK));
                assertThat(connections.get(), is(1));
            }
        } finally {
            if (serverChannel != null) {
                safeSync(serverChannel.close());
            }
            serverIoExecutor.closeAsync().toFuture().get();
        }
    }

    private static void assertClosedByPeer(Socket socket) throws IOException {
        try {
            assertThat(socket.getInputStream().read(), is(-1));
        } catch (SocketException connectionReset) {
            // The peer closed with unread bytes in its receive buffer, so the kernel sent RST instead of FIN.
        }
    }

    @Sharable
    private static final class SwitchingProtocolsH2Handler extends ChannelInboundHandlerAdapter {
        private final BlockingQueue<Long> resetCodes;

        SwitchingProtocolsH2Handler(BlockingQueue<Long> resetCodes) {
            this.resetCodes = resetCodes;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof Http2HeadersFrame) {
                boolean upgrade = "/upgrade".contentEquals(((Http2HeadersFrame) msg).headers().path());
                ctx.writeAndFlush(new DefaultHttp2HeadersFrame(
                        new DefaultHttp2Headers().status(upgrade ? "101" : "200"), !upgrade));
            }
            ReferenceCountUtil.release(msg);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt instanceof Http2ResetFrame) {
                resetCodes.add(((Http2ResetFrame) evt).errorCode());
            }
            ctx.fireUserEventTriggered(evt);
        }
    }
}
