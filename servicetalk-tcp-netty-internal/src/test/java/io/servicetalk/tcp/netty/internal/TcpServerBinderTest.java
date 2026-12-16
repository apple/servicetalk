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

import io.servicetalk.transport.netty.internal.ChannelSet;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;

import static io.servicetalk.concurrent.api.Executors.immediate;
import static io.servicetalk.tcp.netty.internal.TcpServerBinder.acceptHandler;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;

class TcpServerBinderTest {

    private final EmbeddedChannel server = new EmbeddedChannel(acceptHandler(new ChannelSet(immediate())));

    @Test
    void closesInactiveConnectionBeforeRegistration() {
        NioSocketChannel child = new NioSocketChannel();
        try {
            assertThat(server.writeInbound(child), is(false));
            assertThat(child.isOpen(), is(false));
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
        } finally {
            child.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }
}
