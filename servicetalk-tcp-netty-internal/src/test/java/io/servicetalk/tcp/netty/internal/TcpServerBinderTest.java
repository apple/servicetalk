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
package io.servicetalk.tcp.netty.internal;

import io.servicetalk.transport.api.TransportObserver;
import io.servicetalk.transport.netty.internal.ChannelSet;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;

import static io.servicetalk.concurrent.api.Executors.immediate;
import static io.servicetalk.tcp.netty.internal.TcpServerBinder.acceptHandler;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class TcpServerBinderTest {

    private final TransportObserver observer = mock(TransportObserver.class);
    private final EmbeddedChannel server = new EmbeddedChannel(acceptHandler(new ChannelSet(immediate()), observer));

    @ParameterizedTest(name = "{displayName} [{index}] {arguments}")
    @ValueSource(booleans = {true, false})
    void reportsAndDiscardsInactiveConnection(boolean addressesKnown) {
        InetSocketAddress local = addressesKnown ? new InetSocketAddress(8080) : null;
        InetSocketAddress remote = addressesKnown ? new InetSocketAddress(12_345) : null;
        NioSocketChannel child = new NioSocketChannel() {
            @Override
            public InetSocketAddress localAddress() {
                return local;
            }

            @Override
            public InetSocketAddress remoteAddress() {
                return remote;
            }
        };
        try {
            assertThat(server.writeInbound(child), is(false));
            assertThat(child.isOpen(), is(false));
            verify(observer).onInactiveConnectionAccepted(local, remote);
            verifyNoMoreInteractions(observer);
        } finally {
            if (child.isOpen()) {
                child.unsafe().closeForcibly();
            }
            server.finishAndReleaseAll();
        }
    }

    @Test
    void forwardsActiveConnection() {
        EmbeddedChannel child = new EmbeddedChannel();
        try {
            assertThat(server.writeInbound(child), is(true));
            assertThat(server.<Channel>readInbound(), is(sameInstance(child)));
            verifyNoInteractions(observer);
        } finally {
            child.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }
}
