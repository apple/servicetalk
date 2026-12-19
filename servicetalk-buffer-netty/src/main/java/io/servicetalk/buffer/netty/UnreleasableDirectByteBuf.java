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
import io.netty.util.internal.PlatformDependent;

import java.nio.ByteBuffer;
import javax.annotation.Nullable;

import static java.util.Objects.requireNonNull;

class UnreleasableDirectByteBuf extends UnpooledDirectByteBuf {

    // FIXME: 0.43 - remove after dropping support for Netty 4.1.x
    static final boolean HAS_CLEANABLE_DIRECT_BUFFER = hasCleanableDirectBuffer();

    // Starts optimistic and is cleared by the first unsupported free. Do not probe with a direct allocation here: it
    // can throw OutOfMemoryError and leave this class permanently uninitialized.
    // Netty's NOOP cleaner returns without throwing, so platforms that use it are excluded upfront.
    private static volatile boolean canFreeDirectBuffer = !(PlatformDependent.isAndroid() ||
            (PlatformDependent.javaVersion() >= 9 && !PlatformDependent.hasUnsafe()));

    UnreleasableDirectByteBuf(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        super(alloc, initialCapacity, maxCapacity);
        retainOnceForUnreleasable();
    }

    UnreleasableDirectByteBuf(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity) {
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

    static UnreleasableDirectByteBuf newInstance(ByteBufAllocator alloc, int initialCapacity, int maxCapacity) {
        // Unaccounted buffers are only safe when replaced buffers can be freed eagerly on resize. Otherwise (for
        // example JDK 24+ without Unsafe, where Netty uses CleanerJava24Linker or CleanerJava25) keep Netty's own
        // allocation so resizes still reclaim intermediate buffers, as before this change.
        if (!HAS_CLEANABLE_DIRECT_BUFFER || !canFreeDirectBuffer) {
            return new UnreleasableDirectByteBuf(alloc, initialCapacity, maxCapacity);
        }
        ByteBuffer initialBuffer = allocateInitialDirectBuffer(alloc, initialCapacity, maxCapacity);
        UnreleasableDirectByteBuf buf = new Netty42(alloc, initialBuffer, maxCapacity, true);
        buf.writerIndex(0);
        return buf;
    }

    static UnreleasableDirectByteBuf newInstance(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity) {
        return HAS_CLEANABLE_DIRECT_BUFFER && canFreeDirectBuffer ?
                new Netty42(alloc, initialBuffer, maxCapacity, false) :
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

    static boolean canFreeDirectBuffer() {
        return canFreeDirectBuffer;
    }

    static void tryFreeDirect(ByteBuffer buffer) {
        if (!canFreeDirectBuffer) {
            return;
        }
        try {
            PlatformDependent.freeDirectBuffer(buffer);
        } catch (UnsupportedOperationException ignored) {
            // CleanerJava24Linker / CleanerJava25 do not support arbitrary ByteBuffer instances, leave them to the GC.
            canFreeDirectBuffer = false;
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
    private static final class Netty42 extends UnreleasableDirectByteBuf {

        @Nullable
        private ByteBuffer ownedInitialBuffer;
        @Nullable
        private ByteBuffer initialDirectBuffer;

        Netty42(ByteBufAllocator alloc, ByteBuffer initialBuffer, int maxCapacity, boolean ownsInitialBuffer) {
            super(alloc, initialBuffer, maxCapacity);
            this.ownedInitialBuffer = ownsInitialBuffer ? initialBuffer : null;
            // Slice caller-supplied buffers so later caller position mutations do not affect directBufferAddress().
            this.initialDirectBuffer = ownsInitialBuffer ? initialBuffer : initialBuffer.slice();
        }

        @Override
        protected CleanableDirectBuffer allocateDirectBuffer(int initialCapacity) {
            // canFreeDirectBuffer can turn false at runtime (first unsupported free). From then on use Netty's
            // allocation, which its cleaner can free on the next resize.
            return canFreeDirectBuffer ?
                    new UnaccountedDirectBuffer(ByteBuffer.allocateDirect(initialCapacity)) :
                    super.allocateDirectBuffer(initialCapacity);
        }

        @Override
        public ByteBuf capacity(int newCapacity) {
            if (newCapacity != capacity() && (ownedInitialBuffer != null || initialDirectBuffer != null)) {
                ByteBuffer initialToFree = ownedInitialBuffer;
                super.capacity(newCapacity);
                // Clear references only after super.capacity() succeeds so failed resizes leave this buffer intact.
                ownedInitialBuffer = null;
                initialDirectBuffer = null;
                if (initialToFree != null) {
                    // Netty 4.2's ByteBuffer constructor sets doNotFree=true, so super.capacity() did not free the
                    // initial buffer that ServiceTalk allocated for newBuffer(). Reclaim it eagerly here.
                    tryFreeDirect(initialToFree);
                }
                return this;
            }
            return super.capacity(newCapacity);
        }

        @Override
        public boolean hasMemoryAddress() {
            if (super.hasMemoryAddress()) {
                return true;
            }
            // Netty 4.2.11..4.2.13 only checks `cleanable != null` in UnpooledDirectByteBuf.hasMemoryAddress(),
            // which is false before the first resize when constructed via the ByteBuffer constructor.
            ByteBuffer initial = initialDirectBuffer;
            return initial != null && UnaccountedDirectBuffer.hasMemoryAddress(initial);
        }

        @Override
        public long memoryAddress() {
            ensureAccessible();
            if (super.hasMemoryAddress()) {
                return super.memoryAddress();
            }
            ByteBuffer initial = initialDirectBuffer;
            if (initial != null && UnaccountedDirectBuffer.hasMemoryAddress(initial)) {
                return PlatformDependent.directBufferAddress(initial);
            }
            throw new UnsupportedOperationException();
        }
    }
}
