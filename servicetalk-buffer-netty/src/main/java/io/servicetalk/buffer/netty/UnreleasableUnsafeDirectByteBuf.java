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
import io.netty.buffer.UnpooledUnsafeDirectByteBuf;
import io.netty.util.internal.CleanableDirectBuffer;

import java.nio.ByteBuffer;
import javax.annotation.Nullable;

import static io.servicetalk.buffer.netty.UnreleasableDirectByteBuf.HAS_CLEANABLE_DIRECT_BUFFER;
import static io.servicetalk.buffer.netty.UnreleasableDirectByteBuf.allocateInitialDirectBuffer;
import static io.servicetalk.buffer.netty.UnreleasableDirectByteBuf.tryFreeDirect;

class UnreleasableUnsafeDirectByteBuf extends UnpooledUnsafeDirectByteBuf {

    UnreleasableUnsafeDirectByteBuf(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        super(alloc, initialCapacity, maxCapacity);
        retainOnceForUnreleasable();
    }

    UnreleasableUnsafeDirectByteBuf(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity) {
        // Use the ByteBuffer constructor so Netty 4.2+ does not account the allocation against
        // PlatformDependent.usedDirectMemory(), which would never be decremented because release() is a no-op.
        super(alloc, initialBuffer, maxCapacity);
        retainOnceForUnreleasable();
    }

    private void retainOnceForUnreleasable() {
        // ServiceTalk buffers are unreleasable. There are some optimizations in Netty which use `refCnt() > 1` to
        // judge if a ByteBuf maybe shared, and if not shared Netty may assume it is safe to make changes to the
        // underlying storage (e.g. write reallocation, compact data in place) of the ByteBuf which may lead to
        // visibility issues across threads and data corruption. We retain() here to imply the ByteBuf maybe shared and
        // these optimizations are not safe.
        super.retain();
    }

    static UnreleasableUnsafeDirectByteBuf newInstance(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        if (!HAS_CLEANABLE_DIRECT_BUFFER) {
            return new UnreleasableUnsafeDirectByteBuf(alloc, initialCapacity, maxCapacity);
        }
        ByteBuffer initialBuffer = allocateInitialDirectBuffer(alloc, initialCapacity, maxCapacity);
        UnreleasableUnsafeDirectByteBuf buf = new Netty42(alloc, initialBuffer, maxCapacity, true);
        buf.writerIndex(0);
        return buf;
    }

    static UnreleasableUnsafeDirectByteBuf newInstance(ByteBufAllocator alloc, ByteBuffer initialBuffer,
                                                       int maxCapacity) {
        return HAS_CLEANABLE_DIRECT_BUFFER ?
                new Netty42(alloc, initialBuffer, maxCapacity, false) :
                new UnreleasableUnsafeDirectByteBuf(alloc, initialBuffer, maxCapacity);
    }

    ByteBuffer newDirectByteBuffer(int initialCapacity) {
        return ByteBuffer.allocateDirect(initialCapacity);
    }

    @Override
    @SuppressWarnings("deprecation") // Required for Netty 4.1.x initial allocation and capacity(int) resizing.
    protected final ByteBuffer allocateDirect(int initialCapacity) {
        return newDirectByteBuffer(initialCapacity);
    }

    @Override
    @SuppressWarnings("deprecation") // Required for Netty 4.1.x capacity(int) resizing.
    protected final void freeDirect(ByteBuffer buffer) {
        tryFreeDirect(buffer);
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
    static class Netty42 extends UnreleasableUnsafeDirectByteBuf {

        @Nullable
        private ByteBuffer ownedInitialBuffer;

        Netty42(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity, boolean ownsInitialBuffer) {
            super(alloc, initialBuffer, maxCapacity);
            this.ownedInitialBuffer = ownsInitialBuffer ? initialBuffer : null;
        }

        @Override
        protected final CleanableDirectBuffer allocateDirectBuffer(int initialCapacity) {
            return new UnaccountedDirectBuffer(newDirectByteBuffer(initialCapacity));
        }

        @Override
        public final ByteBuf capacity(int newCapacity) {
            ByteBuffer initialToFree = ownedInitialBuffer;
            if (initialToFree != null && newCapacity != capacity()) {
                super.capacity(newCapacity);
                // Clear and free only after super.capacity() succeeds so failed resizes leave this buffer intact.
                ownedInitialBuffer = null;
                tryFreeDirect(initialToFree);
                return this;
            }
            return super.capacity(newCapacity);
        }
    }
}
