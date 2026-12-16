/*
 * Copyright © 2018-2026 Apple Inc. and the ServiceTalk project authors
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
package io.servicetalk.buffer.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.UnpooledDirectByteBuf;
import io.netty.util.internal.CleanableDirectBuffer;

import java.nio.ByteBuffer;

import static java.util.Objects.requireNonNull;

class UnreleasableDirectByteBuf extends UnpooledDirectByteBuf {

    // FIXME: 0.43 - remove after dropping support for Netty 4.1.x
    static final boolean HAS_CLEANABLE_DIRECT_BUFFER = hasCleanableDirectBuffer();

    UnreleasableDirectByteBuf(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity) {
        // Use the ByteBuffer constructor so Netty 4.2+ does not account the allocation against
        // PlatformDependent.usedDirectMemory(), which would never be decremented because release() is a no-op.
        super(alloc, initialBuffer, maxCapacity);
        // ServiceTalk buffers are unreleasable. There are some optimizations in Netty which use `refCnt() > 1` to
        // judge if a ByteBuf maybe shared, and if not shared Netty may assume it is safe to make changes to the
        // underlying storage (e.g. write reallocation, compact data in place) of the ByteBuf which may lead to
        // visibility issues across threads and data corruption. We retain() here to imply the ByteBuf maybe shared and
        // these optimizations are not safe.
        super.retain();
    }

    static UnreleasableDirectByteBuf newInstance(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        ByteBuffer initialBuffer = allocateInitialDirectBuffer(alloc, initialCapacity, maxCapacity);
        UnreleasableDirectByteBuf buf = newInstance(alloc, initialBuffer, maxCapacity);
        buf.writerIndex(0);
        return buf;
    }

    static UnreleasableDirectByteBuf newInstance(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity) {
        return HAS_CLEANABLE_DIRECT_BUFFER ?
                new Netty42(alloc, initialBuffer, maxCapacity) :
                new UnreleasableDirectByteBuf(alloc, initialBuffer, maxCapacity);
    }

    static ByteBuffer allocateInitialDirectBuffer(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        validateInitialCapacities(alloc, initialCapacity, maxCapacity);
        return ByteBuffer.allocateDirect(initialCapacity);
    }

    static void validateInitialCapacities(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        requireNonNull(alloc, "alloc");
        if (initialCapacity < 0) {
            throw new IllegalArgumentException("initialCapacity: " + initialCapacity + " (expected: >= 0)");
        }
        if (maxCapacity < 0) {
            throw new IllegalArgumentException("maxCapacity: " + maxCapacity + " (expected: >= 0)");
        }
        if (initialCapacity > maxCapacity) {
            throw new IllegalArgumentException(
                    "initialCapacity(" + initialCapacity + ") > maxCapacity(" + maxCapacity + ')');
        }
    }

    private static boolean hasCleanableDirectBuffer() {
        try {
            Class.forName("io.netty.util.internal.CleanableDirectBuffer", false,
                    UnpooledDirectByteBuf.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    @Override
    @SuppressWarnings("deprecation") // Required for Netty 4.1.x capacity(int) resizing.
    protected final void freeDirect(ByteBuffer buffer) {
        // No-op: JVM GC reclaims direct ByteBuffers (matching Netty 4.2 UncleanableDirectBuffer.clean()).
    }

    @Override
    public final ByteBuf retain(int increment) {
        return this;
    }

    @Override
    public final ByteBuf retain() {
        return this;
    }

    @Override
    public final ByteBuf touch() {
        return this;
    }

    @Override
    public final ByteBuf touch(Object hint) {
        return this;
    }

    @Override
    public final boolean release() {
        return false;
    }

    @Override
    public final boolean release(int decrement) {
        return false;
    }

    // FIXME: 0.43 - remove after dropping support for Netty 4.1.x
    // Defer loading of CleanableDirectBuffer so this package remains compatible with Netty 4.1.x at runtime.
    private static final class Netty42 extends UnreleasableDirectByteBuf {

        Netty42(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity) {
            super(alloc, initialBuffer, maxCapacity);
        }

        @Override
        protected CleanableDirectBuffer allocateDirectBuffer(int initialCapacity) {
            return new UncleanableDirectBuffer(ByteBuffer.allocateDirect(initialCapacity));
        }
    }
}
