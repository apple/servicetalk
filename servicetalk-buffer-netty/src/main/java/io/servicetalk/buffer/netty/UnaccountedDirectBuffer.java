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
package io.servicetalk.buffer.netty;

import io.netty.util.internal.CleanableDirectBuffer;
import io.netty.util.internal.PlatformDependent;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;

import static io.servicetalk.buffer.netty.UnreleasableDirectByteBuf.tryFreeDirect;

/**
 * A {@link CleanableDirectBuffer} wrapper around a direct {@link ByteBuffer} that does not increment Netty's
 * direct-memory counter. ServiceTalk buffers are unreleasable, so {@link #clean()} is never invoked via
 * {@code release()} (JVM GC reclaims the final buffer), while {@code capacity(int)} resizes can still invoke
 * {@link #clean()} to reclaim abandoned intermediate buffers eagerly when the platform supports it.
 * <p>
 * Only loaded when running on Netty 4.2+.
 */
final class UnaccountedDirectBuffer implements CleanableDirectBuffer {

    private static final boolean HAS_DIRECT_BYTE_BUFFER_ADDRESS = hasDirectByteBufferAddressMethod();

    private final ByteBuffer buffer;

    UnaccountedDirectBuffer(ByteBuffer buffer) {
        this.buffer = buffer;
    }

    @Override
    public ByteBuffer buffer() {
        return buffer;
    }

    @Override
    public void clean() {
        tryFreeDirect(buffer);
    }

    @Override
    public boolean hasMemoryAddress() {
        return hasMemoryAddress(buffer);
    }

    @Override
    public long memoryAddress() {
        return PlatformDependent.directBufferAddress(buffer);
    }

    static boolean hasMemoryAddress(ByteBuffer buffer) {
        return HAS_DIRECT_BYTE_BUFFER_ADDRESS ?
                PlatformDependent.hasDirectByteBufferAddress(buffer) : PlatformDependent.hasUnsafe();
    }

    private static boolean hasDirectByteBufferAddressMethod() {
        // Use MethodHandles.Lookup rather than Class.getMethod() because PlatformDependent declares JDK 9+
        // (VarHandle) methods that cause Class.getDeclaredMethods() to throw NoClassDefFoundError on JDK 8.
        try {
            MethodHandles.publicLookup().findStatic(PlatformDependent.class, "hasDirectByteBufferAddress",
                    MethodType.methodType(boolean.class, ByteBuffer.class));
            return true;
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            return false;
        }
    }
}
