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

/**
 * A {@link CleanableDirectBuffer} wrapper around a GC-managed direct {@link ByteBuffer} whose {@link #clean()} is a
 * no-op. ServiceTalk buffers are unreleasable and rely on the JVM GC to reclaim direct memory without incrementing
 * Netty's direct memory counter.
 * <p>
 * Only loaded when running on Netty 4.2+.
 */
final class UncleanableDirectBuffer implements CleanableDirectBuffer {

    private static final boolean HAS_DIRECT_BYTE_BUFFER_ADDRESS = hasDirectByteBufferAddressMethod();

    private final ByteBuffer buffer;

    UncleanableDirectBuffer(ByteBuffer buffer) {
        this.buffer = buffer;
    }

    @Override
    public ByteBuffer buffer() {
        return buffer;
    }

    @Override
    public void clean() {
        // No-op: JVM GC reclaims the underlying direct ByteBuffer.
    }

    @Override
    public boolean hasMemoryAddress() {
        return HAS_DIRECT_BYTE_BUFFER_ADDRESS ?
                PlatformDependent.hasDirectByteBufferAddress(buffer) : PlatformDependent.hasUnsafe();
    }

    @Override
    public long memoryAddress() {
        return PlatformDependent.directBufferAddress(buffer);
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
