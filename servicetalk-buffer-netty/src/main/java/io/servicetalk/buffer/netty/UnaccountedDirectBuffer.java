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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;

import static io.servicetalk.buffer.netty.UnreleasableDirectByteBuf.canFreeDirectBuffer;
import static io.servicetalk.buffer.netty.UnreleasableDirectByteBuf.tryFreeDirect;
import static java.lang.invoke.MethodType.methodType;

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
    private final long memoryAddress;
    @Nullable
    private final Object cleanable;

    UnaccountedDirectBuffer(ByteBuffer buffer) {
        this.buffer = buffer;
        this.memoryAddress = 0L;
        this.cleanable = null;
    }

    UnaccountedDirectBuffer(ByteBuffer buffer, long memoryAddress, Object cleanable) {
        this.buffer = buffer;
        this.memoryAddress = memoryAddress;
        this.cleanable = cleanable;
    }

    /**
     * Allocates a direct buffer for a {@code capacity(int)} resize without incrementing Netty's direct-memory counter.
     * On JDK 22+ where {@link PlatformDependent#freeDirectBuffer(ByteBuffer)} is unavailable (for example when Netty
     * does not use {@code Unsafe}), allocates via a shared {@code java.lang.foreign.Arena} with a {@code Cleaner}
     * safety net so intermediate resize buffers are reclaimed immediately on subsequent resizes and the final buffer is
     * still reclaimed by GC without requiring {@code --enable-native-access}.
     */
    static CleanableDirectBuffer allocateResizable(int initialCapacity) {
        if (initialCapacity > 0 && !canFreeDirectBuffer() && SharedArenaSupport.IS_SUPPORTED) {
            return SharedArenaSupport.allocate(initialCapacity);
        }
        return new UnaccountedDirectBuffer(ByteBuffer.allocateDirect(initialCapacity));
    }

    static boolean usesSharedArenaForResize() {
        return !canFreeDirectBuffer() && SharedArenaSupport.IS_SUPPORTED;
    }

    static long reservedArenaMemory() {
        return SharedArenaSupport.RESERVED_MEMORY.get();
    }

    @Override
    public ByteBuffer buffer() {
        return buffer;
    }

    @Override
    public void clean() {
        if (cleanable != null) {
            SharedArenaSupport.invokeClean(cleanable);
        } else {
            tryFreeDirect(buffer);
        }
    }

    @Override
    public boolean hasMemoryAddress() {
        return hasMemoryAddress(buffer);
    }

    @Override
    public long memoryAddress() {
        return cleanable != null ? memoryAddress : PlatformDependent.directBufferAddress(buffer);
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

    /**
     * Lazily binds public JDK 22+ {@code java.lang.foreign.Arena} and JDK 9+ {@code java.lang.ref.Cleaner} methods via
     * {@link MethodHandle}s so this class remains Java 8 bytecode compatible and performs no off-heap allocation in
     * {@code <clinit>}.
     */
    private static final class SharedArenaSupport {

        private static final int MAX_GC_RETRY_SHIFTS = 8; // 1 + 2 + 4 + ... + 128 = 255 ms max wait
        // Use JVM's -XX:MaxDirectMemorySize (independent of -Dio.netty.maxDirectMemory) so GC-managed resized
        // ServiceTalk buffers stay decoupled from Netty's direct-memory limit.
        private static final long MAX_DIRECT_MEMORY = PlatformDependent.estimateMaxDirectMemory();
        static final AtomicLong RESERVED_MEMORY = new AtomicLong();

        @Nullable
        private static final MethodHandle ARENA_OF_SHARED;
        @Nullable
        private static final MethodHandle ARENA_ALLOCATE;
        @Nullable
        private static final MethodHandle ARENA_CLOSE;
        @Nullable
        private static final MethodHandle SEGMENT_AS_BYTE_BUFFER;
        @Nullable
        private static final MethodHandle SEGMENT_ADDRESS;
        @Nullable
        private static final MethodHandle CLEANER_CREATE;
        @Nullable
        private static final MethodHandle CLEANER_REGISTER;
        @Nullable
        private static final MethodHandle CLEANABLE_CLEAN;

        static final boolean IS_SUPPORTED;

        static {
            MethodHandle arenaOfShared = null;
            MethodHandle arenaAllocate = null;
            MethodHandle arenaClose = null;
            MethodHandle segmentAsByteBuffer = null;
            MethodHandle segmentAddress = null;
            MethodHandle cleanerCreate = null;
            MethodHandle cleanerRegister = null;
            MethodHandle cleanableClean = null;
            boolean supported = false;
            if (!PlatformDependent.isAndroid() && PlatformDependent.javaVersion() >= 22) {
                try {
                    MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                    Class<?> arenaClass = Class.forName("java.lang.foreign.Arena");
                    Class<?> segmentClass = Class.forName("java.lang.foreign.MemorySegment");
                    Class<?> cleanerClass = Class.forName("java.lang.ref.Cleaner");
                    Class<?> cleanableClass = Class.forName("java.lang.ref.Cleaner$Cleanable");

                    arenaOfShared = lookup.findStatic(arenaClass, "ofShared", methodType(arenaClass))
                            .asType(methodType(Object.class));
                    arenaAllocate = lookup.findVirtual(arenaClass, "allocate", methodType(segmentClass, long.class))
                            .asType(methodType(Object.class, Object.class, long.class));
                    arenaClose = lookup.findVirtual(arenaClass, "close", methodType(void.class))
                            .asType(methodType(void.class, Object.class));
                    segmentAsByteBuffer = lookup.findVirtual(segmentClass, "asByteBuffer", methodType(ByteBuffer.class))
                            .asType(methodType(ByteBuffer.class, Object.class));
                    segmentAddress = lookup.findVirtual(segmentClass, "address", methodType(long.class))
                            .asType(methodType(long.class, Object.class));
                    cleanerCreate = lookup.findStatic(cleanerClass, "create", methodType(cleanerClass))
                            .asType(methodType(Object.class));
                    cleanerRegister = lookup.findVirtual(cleanerClass, "register",
                                    methodType(cleanableClass, Object.class, Runnable.class))
                            .asType(methodType(Object.class, Object.class, Object.class, Runnable.class));
                    cleanableClean = lookup.findVirtual(cleanableClass, "clean", methodType(void.class))
                            .asType(methodType(void.class, Object.class));
                    supported = true;
                } catch (Throwable ignored) {
                    // Fall back to ByteBuffer.allocateDirect().
                }
            }
            ARENA_OF_SHARED = arenaOfShared;
            ARENA_ALLOCATE = arenaAllocate;
            ARENA_CLOSE = arenaClose;
            SEGMENT_AS_BYTE_BUFFER = segmentAsByteBuffer;
            SEGMENT_ADDRESS = segmentAddress;
            CLEANER_CREATE = cleanerCreate;
            CLEANER_REGISTER = cleanerRegister;
            CLEANABLE_CLEAN = cleanableClean;
            IS_SUPPORTED = supported;
        }

        private SharedArenaSupport() {
            // No instances.
        }

        private static final class CleanerHolder {
            static final Object CLEANER = createCleaner();

            private static Object createCleaner() {
                try {
                    assert CLEANER_CREATE != null;
                    return CLEANER_CREATE.invokeExact();
                } catch (Throwable t) {
                    if (t instanceof Error) {
                        throw (Error) t;
                    }
                    if (t instanceof RuntimeException) {
                        throw (RuntimeException) t;
                    }
                    throw new IllegalStateException("Failed to create java.lang.ref.Cleaner", t);
                }
            }
        }

        static CleanableDirectBuffer allocate(int size) {
            reserveMemory(size);
            Object arena = null;
            Object cleanable = null;
            try {
                assert ARENA_OF_SHARED != null && ARENA_ALLOCATE != null
                        && SEGMENT_AS_BYTE_BUFFER != null && SEGMENT_ADDRESS != null
                        && CLEANER_REGISTER != null;
                arena = ARENA_OF_SHARED.invokeExact();
                Object segment = ARENA_ALLOCATE.invokeExact(arena, (long) size);
                ByteBuffer buffer = (ByteBuffer) SEGMENT_AS_BYTE_BUFFER.invokeExact(segment);
                long address = (long) SEGMENT_ADDRESS.invokeExact(segment);
                // Register on `segment` (not `buffer`): DirectByteBuffer.slice()/duplicate()/asReadOnlyBuffer() and
                // typed views all retain `segment`, while `arena` holds no reference to `segment`. Thus `arena` remains
                // open while any ByteBuffer view is reachable and is closed automatically on GC if not eagerly cleaned
                // on resize. (Note: MemorySegment.ofBuffer(ByteBuffer) retains only segment.scope(), so callers using
                // FFM directly must keep the ByteBuffer or Buffer reachable.)
                cleanable = CLEANER_REGISTER.invokeExact(
                        CleanerHolder.CLEANER, segment, (Runnable) new ArenaReleaseAction(arena, size));
                return new UnaccountedDirectBuffer(buffer, address, cleanable);
            } catch (Throwable t) {
                if (cleanable != null) {
                    invokeClean(cleanable);
                } else {
                    if (arena != null) {
                        closeArenaQuietly(arena);
                    }
                    RESERVED_MEMORY.addAndGet(-size);
                }
                if (t instanceof Error) {
                    throw (Error) t;
                }
                if (t instanceof RuntimeException) {
                    throw (RuntimeException) t;
                }
                throw new IllegalStateException("Failed to allocate direct buffer via Arena", t);
            }
        }

        private static void reserveMemory(int size) {
            if (tryReserve(size)) {
                return;
            }
            // Mirror java.nio.Bits.reserveMemory: trigger GC so unreachable Arena-backed buffers can be cleaned.
            System.gc();
            boolean interrupted = false;
            try {
                long sleepMs = 1L;
                for (int i = 0; i < MAX_GC_RETRY_SHIFTS; i++) {
                    if (tryReserve(size)) {
                        return;
                    }
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException e) {
                        // Mirror java.nio.Bits.reserveMemory: record interruption and continue waiting for Cleaner.
                        interrupted = true;
                    }
                    sleepMs <<= 1;
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (tryReserve(size)) {
                return;
            }
            throw new OutOfMemoryError("Cannot reserve " + size + " bytes of direct buffer memory (allocated: " +
                    RESERVED_MEMORY.get() + ", limit: " + MAX_DIRECT_MEMORY + ')');
        }

        private static boolean tryReserve(int size) {
            long limit = MAX_DIRECT_MEMORY;
            if (limit <= 0) {
                RESERVED_MEMORY.addAndGet(size);
                return true;
            }
            for (;;) {
                long current = RESERVED_MEMORY.get();
                if (size > limit - current) {
                    return false;
                }
                if (RESERVED_MEMORY.compareAndSet(current, current + size)) {
                    return true;
                }
            }
        }

        private static void invokeClean(Object cleanable) {
            try {
                assert CLEANABLE_CLEAN != null;
                CLEANABLE_CLEAN.invokeExact(cleanable);
            } catch (Throwable t) {
                if (t instanceof Error) {
                    throw (Error) t;
                }
                if (t instanceof RuntimeException) {
                    throw (RuntimeException) t;
                }
                throw new IllegalStateException("Failed to clean Arena-backed direct buffer", t);
            }
        }

        private static void closeArenaQuietly(Object arena) {
            try {
                assert ARENA_CLOSE != null;
                ARENA_CLOSE.invokeExact(arena);
            } catch (Throwable ignored) {
                // Best-effort cleanup on allocation failure.
            }
        }

        private static final class ArenaReleaseAction implements Runnable {
            private final Object arena;
            private final int size;

            ArenaReleaseAction(Object arena, int size) {
                this.arena = arena;
                this.size = size;
            }

            @Override
            public void run() {
                try {
                    assert ARENA_CLOSE != null;
                    ARENA_CLOSE.invokeExact(arena);
                } catch (Throwable t) {
                    // UnpooledDirectByteBuf.setByteBuffer() calls clean() before swapping fields; swallowing non-Error
                    // failures avoids aborting capacity(int) mid-transition while still releasing the reservation.
                    if (t instanceof Error) {
                        throw (Error) t;
                    }
                } finally {
                    RESERVED_MEMORY.addAndGet(-size);
                }
            }
        }
    }
}
