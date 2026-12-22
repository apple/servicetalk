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

import io.servicetalk.buffer.api.Buffer;
import io.servicetalk.buffer.api.BufferAllocator;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import javax.annotation.Nullable;

import static io.servicetalk.buffer.netty.BufferAllocators.DEFAULT_ALLOCATOR;
import static io.servicetalk.buffer.netty.BufferAllocators.PREFER_DIRECT_ALLOCATOR;
import static io.servicetalk.buffer.netty.BufferAllocators.PREFER_HEAP_ALLOCATOR;
import static java.util.Arrays.asList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class BufferAllocatorsTest {

    private static final String TEST_NAME_FORMAT = "{index}: allocator = {0}";

    @SuppressWarnings("unused")
    private static List<Arguments> allocators() {
        return asList(arguments(named("DEFAULT_ALLOCATOR", DEFAULT_ALLOCATOR)),
                arguments(named("PREFER_DIRECT_ALLOCATOR", PREFER_DIRECT_ALLOCATOR)),
                arguments(named("PREFER_HEAP_ALLOCATOR", PREFER_HEAP_ALLOCATOR)));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewBuffer(BufferAllocator allocator) {
        assertBuffer(allocator, allocator.newBuffer());
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewBufferDirect(BufferAllocator allocator) {
        assertBuffer(allocator.newBuffer(true), true);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewBufferHeap(BufferAllocator allocator) {
        assertBuffer(allocator.newBuffer(false), false);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewCompositeBuffer(BufferAllocator allocator) {
        assertBufferIsUnreleasable(allocator.newCompositeBuffer());
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testReadOnlyDirectBuffer(BufferAllocator allocator) {
        Buffer wrapped = allocator.wrap(ByteBuffer.allocateDirect(16).asReadOnlyBuffer());
        assertBuffer(wrapped, true);
        assertThat(wrapped.isReadOnly(), is(true));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testWrapDirectByteBufferThenMakeItReadOnly(BufferAllocator allocator) {
        Buffer wrapped = allocator.wrap(ByteBuffer.allocateDirect(16)).asReadOnly();
        assertBuffer(wrapped, true);
        assertThat(wrapped.isReadOnly(), is(true));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testReadOnlyHeapBuffer(BufferAllocator allocator) {
        Buffer wrapped = allocator.wrap(ByteBuffer.allocate(16).asReadOnlyBuffer());
        assertBuffer(wrapped, false);
        assertThat(wrapped.isReadOnly(), is(true));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testWrapHeapByteBufferThenMakeItReadOnly(BufferAllocator allocator) {
        Buffer wrapped = allocator.wrap(ByteBuffer.allocate(16)).asReadOnly();
        assertBuffer(wrapped, false);
        assertThat(wrapped.isReadOnly(), is(true));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testWrapByteArray(BufferAllocator allocator) {
        byte[] array = new byte[16];
        ThreadLocalRandom.current().nextBytes(array);
        Buffer wrapped = allocator.wrap(array);
        assertBuffer(wrapped, false);
        assertThat(wrapped.isReadOnly(), is(false));
        assertThat(wrapped.readableBytes(), is(equalTo(array.length)));
        byte[] dst = new byte[array.length];
        wrapped.readBytes(dst);
        assertThat(wrapped.readableBytes(), is(0));
        assertThat(dst, is(equalTo(array)));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testWrapPartialByteArray(BufferAllocator allocator) {
        byte[] array = new byte[16];
        ThreadLocalRandom.current().nextBytes(array);
        int newLength = array.length - 4;
        Buffer wrapped = allocator.wrap(array, 2, newLength);
        assertBuffer(wrapped, false);
        assertThat(wrapped.isReadOnly(), is(false));
        assertThat(wrapped.readableBytes(), is(equalTo(newLength)));
        assertThat(wrapped.readerIndex(), is(0));
        assertThat(wrapped.writerIndex(), is(equalTo(newLength)));
        byte[] dst = new byte[array.length];
        wrapped.readBytes(dst, 0, newLength);
        assertThat(wrapped.readableBytes(), is(0));
        for (int i = 0, j = 2; i < newLength; i++, j++) {
            assertThat("Mismatch at index: " + i, dst[i], is(equalTo(array[j])));
        }
        for (int i = newLength; i < array.length; i++) {
            assertThat("Mismatch at index: " + i, dst[i], is((byte) 0));
        }
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testWrapPartialByteArrayWithIllegalArguments(BufferAllocator allocator) {
        byte[] array = new byte[16];
        assertThrows(IndexOutOfBoundsException.class, () -> allocator.wrap(array, -1, array.length));
        assertThrows(IndexOutOfBoundsException.class, () -> allocator.wrap(array, array.length + 1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> allocator.wrap(array, 2, array.length + 1));
        assertThrows(IllegalArgumentException.class, () -> allocator.wrap(array, 2, -1));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewCompositeBufferWithSingleComponent(BufferAllocator allocator) {
        assertBufferIsUnreleasable(allocator.newCompositeBuffer()
                .addBuffer(allocator.fromAscii("test")));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewCompositeBufferWithMultipleComponents(BufferAllocator allocator) {
        assertBufferIsUnreleasable(allocator.newCompositeBuffer()
                .addBuffer(allocator.fromAscii("test1"))
                .addBuffer(allocator.fromAscii("test2"))
                .addBuffer(allocator.fromAscii("test3")));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testNewConsolidatedCompositeBufferWithMultipleComponents(BufferAllocator allocator) {
        assertBufferIsUnreleasable(allocator.newCompositeBuffer()
                .addBuffer(allocator.fromAscii("test1"))
                .addBuffer(allocator.fromAscii("test2"))
                .addBuffer(allocator.fromAscii("test3"))
                .consolidate());
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromAscii(BufferAllocator allocator) {
        assertBuffer(allocator, allocator.fromAscii("test"));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromAsciiDirect(BufferAllocator allocator) {
        assertBuffer(allocator.fromAscii("test", true), true);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromAsciiHeap(BufferAllocator allocator) {
        assertBuffer(allocator.fromAscii("test", false), false);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromUtf8(BufferAllocator allocator) {
        assertBuffer(allocator, allocator.fromUtf8("test"));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromUtf8Direct(BufferAllocator allocator) {
        assertBuffer(allocator.fromUtf8("test", true), true);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromUtf8Heap(BufferAllocator allocator) {
        assertBuffer(allocator.fromUtf8("test", false), false);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromSequence(BufferAllocator allocator) {
        assertBuffer(allocator, allocator.fromSequence("test", StandardCharsets.US_ASCII));
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromSequenceDirect(BufferAllocator allocator) {
        assertBuffer(allocator.fromSequence("test", StandardCharsets.US_ASCII, true), true);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void testFromSequenceHeap(BufferAllocator allocator) {
        assertBuffer(allocator.fromSequence("test", StandardCharsets.US_ASCII, false), false);
    }

    @ParameterizedTest(name = TEST_NAME_FORMAT)
    @MethodSource("allocators")
    void directBufferDoesNotIncrementNettyDirectMemoryCounter(BufferAllocator allocator) {
        long before = PlatformDependent.usedDirectMemory();
        Buffer buffer = allocator.newBuffer(16 * 1024, true);
        assertBuffer(buffer, true);
        assertThat(buffer.readableBytes(), is(0));
        assertThat(buffer.capacity(), is(16 * 1024));
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        // Growing and shrinking capacity multiple times must not increment Netty's direct memory counter.
        buffer.writeInt(42);
        buffer.ensureWritable(32 * 1024);
        assertThat(buffer.readInt(), is(42));
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        ByteBuf byteBuf = BufferUtils.toByteBuf(buffer);
        byteBuf.capacity(8 * 1024);
        assertThat(byteBuf.capacity(), is(8 * 1024));
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        byteBuf.capacity(24 * 1024);
        assertThat(byteBuf.capacity(), is(24 * 1024));
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        // Encoding and copying direct buffers must also not increment Netty's direct memory counter.
        Buffer utf8 = allocator.fromUtf8("hello", true);
        assertBuffer(utf8, true);
        Buffer utf16 = allocator.fromSequence("hello", StandardCharsets.UTF_16, true);
        assertBuffer(utf16, true);
        assertBuffer(buffer.copy(), true);
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        // Wrapping a direct ByteBuffer with non-zero position, limit < capacity, and LITTLE_ENDIAN order, then
        // shrinking capacity must preserve content, keep the caller's ByteBuffer intact, and preserve addressability.
        ByteBuffer raw = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN);
        raw.putInt(0x11223344);
        raw.putInt(0x55667788);
        raw.position(4).limit(16);
        Buffer wrapped = allocator.wrap(raw);
        assertBuffer(wrapped, true);
        assertThat(wrapped.readableBytes(), is(12));
        ByteBuf wrappedByteBuf = BufferUtils.toByteBuf(wrapped);
        boolean wrappedInitialHasAddress = wrappedByteBuf.hasMemoryAddress();
        if (wrappedInitialHasAddress) {
            long wrappedAddrBeforePosMutation = wrappedByteBuf.memoryAddress();
            assertThat(wrappedAddrBeforePosMutation, is(not(0L)));
            // Mutating caller's position after wrap() must not shift the wrapped ByteBuf's memoryAddress().
            raw.position(12);
            assertThat(wrappedByteBuf.memoryAddress(), is(wrappedAddrBeforePosMutation));
        }
        wrappedByteBuf.capacity(4);
        assertThat(wrapped.capacity(), is(4));
        assertThat(wrappedByteBuf.hasMemoryAddress(), is(wrappedInitialHasAddress));
        assertThat(wrapped.readIntLE(), is(0x55667788));
        // Caller's ByteBuffer must remain valid and readable after resizing the wrapper.
        assertThat(raw.getInt(0), is(0x11223344));
        assertThat(raw.getInt(4), is(0x55667788));
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        // Verify public allocator direct buffer has consistent hasMemoryAddress() across resize (Netty 4.2.11+ & JDK25)
        Buffer publicDirect = allocator.newBuffer(4096, true);
        ByteBuf publicDirectBuf = BufferUtils.toByteBuf(publicDirect);
        boolean publicInitialHasAddress = publicDirectBuf.hasMemoryAddress();
        publicDirectBuf.capacity(8192);
        assertThat(publicDirectBuf.hasMemoryAddress(), is(publicInitialHasAddress));
        if (publicInitialHasAddress) {
            assertThat(publicDirectBuf.memoryAddress(), is(not(0L)));
        }
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        // Consolidating a direct CompositeByteBuf must also not increment Netty's direct memory counter.
        CompositeByteBuf composite = ((ByteBufAllocator) allocator).compositeDirectBuffer()
                .addComponents(true,
                        BufferUtils.toByteBuf(allocator.fromAscii("hello-", true)),
                        BufferUtils.toByteBuf(allocator.fromAscii("world", true)))
                .consolidate();
        assertThat(composite.isDirect(), is(true));
        assertByteBufIsUnreleasable(composite);
        assertThat(PlatformDependent.usedDirectMemory(), is(before));
    }

    @Test
    void unreleasableDirectByteBufVariantsDoNotIncrementNettyDirectMemoryCounter() {
        ByteBufAllocator alloc = (ByteBufAllocator) PREFER_DIRECT_ALLOCATOR;
        long before = PlatformDependent.usedDirectMemory();

        assertDirectByteBufVariant(UnreleasableDirectByteBuf.newInstance(alloc, 4096, 16_384), 123, before);
        assertDirectByteBufVariant(UnreleasableDirectByteBuf.newInstance(alloc, 0, 16_384), 124, before);
        assertZeroCapacityVariant(UnreleasableDirectByteBuf.newInstance(alloc, 0, 0), before);

        // Explicitly cover UnreleasableDirectByteBuf's wrap(ByteBuffer) path even when PlatformDependent.hasUnsafe()
        // is true (where ServiceTalkBufferAllocator.wrap() routes to UnreleasableUnsafeDirectByteBuf).
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN);
        rawDirect.putInt(0x11223344);
        rawDirect.putInt(0x55667788);
        rawDirect.position(4).limit(16);
        ByteBuf wrappedDirect = UnreleasableDirectByteBuf.newInstance(alloc, rawDirect, rawDirect.remaining());
        assertByteBufIsUnreleasable(wrappedDirect);
        boolean wrappedDirectInitialHasAddress = wrappedDirect.hasMemoryAddress();
        if (wrappedDirectInitialHasAddress) {
            long addrBeforePosMutation = wrappedDirect.memoryAddress();
            assertThat(addrBeforePosMutation, is(not(0L)));
            rawDirect.position(12);
            assertThat(wrappedDirect.memoryAddress(), is(addrBeforePosMutation));
        }
        wrappedDirect.capacity(4);
        assertThat(wrappedDirect.capacity(), is(4));
        assertThat(wrappedDirect.hasMemoryAddress(), is(wrappedDirectInitialHasAddress));
        if (wrappedDirectInitialHasAddress) {
            assertThat(wrappedDirect.memoryAddress(), is(not(0L)));
        }
        assertThat(wrappedDirect.readIntLE(), is(0x55667788));
        assertThat(rawDirect.getInt(0), is(0x11223344));
        assertThat(rawDirect.getInt(4), is(0x55667788));
        assertThat(PlatformDependent.usedDirectMemory(), is(before));

        assertThrows(IllegalArgumentException.class, () -> UnreleasableDirectByteBuf.newInstance(alloc, -1, 32));
        assertThrows(IllegalArgumentException.class, () -> UnreleasableDirectByteBuf.newInstance(alloc, 16, -1));
        assertThrows(IllegalArgumentException.class, () -> UnreleasableDirectByteBuf.newInstance(alloc, 64, 32));

        if (PlatformDependent.hasUnsafe()) {
            assertDirectByteBufVariant(UnreleasableUnsafeDirectByteBuf.newInstance(alloc, 4096, 16_384), 456, before);
            assertDirectByteBufVariant(UnreleasableUnsafeDirectByteBuf.newInstance(alloc, 0, 16_384), 457, before);
            assertZeroCapacityVariant(UnreleasableUnsafeDirectByteBuf.newInstance(alloc, 0, 0), before);

            assertThrows(IllegalArgumentException.class,
                    () -> UnreleasableUnsafeDirectByteBuf.newInstance(alloc, -1, 32));
            assertThrows(IllegalArgumentException.class,
                    () -> UnreleasableUnsafeDirectByteBuf.newInstance(alloc, 64, 32));
        }

        if (io.servicetalk.utils.internal.PlatformDependent.useDirectBufferWithoutZeroing()) {
            assertDirectByteBufVariant(
                    UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, 4096, 16_384), 789, before);
            assertDirectByteBufVariant(
                    UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, 0, 16_384), 790, before);
            assertZeroCapacityVariant(
                    UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, 0, 0), before);

            assertThrows(IllegalArgumentException.class,
                    () -> UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, -1, 32));
            assertThrows(IllegalArgumentException.class,
                    () -> UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, 64, 32));
        }

        assertThat(PlatformDependent.usedDirectMemory(), is(before));
    }

    @Test
    void directBufferResizeReclaimsIntermediateBuffers() {
        // Support is detected by the first free, so trigger one before checking it.
        UnreleasableDirectByteBuf.tryFreeDirect(ByteBuffer.allocateDirect(1));
        boolean canFree = UnreleasableDirectByteBuf.canFreeDirectBuffer();
        boolean usesArena = UnreleasableDirectByteBuf.HAS_CLEANABLE_DIRECT_BUFFER
                && UnaccountedDirectBuffer.usesSharedArenaForResize();
        assumeTrue(canFree || usesArena,
                "Platform does not support eager direct ByteBuffer freeing");
        BufferPoolMXBean directPool = findDirectBufferPool();
        assumeTrue(directPool != null, "JVM does not expose direct BufferPoolMXBean");
        ByteBufAllocator alloc = (ByteBufAllocator) PREFER_DIRECT_ALLOCATOR;
        long nettyBefore = PlatformDependent.usedDirectMemory();

        assertResizeReclaimsIntermediateMemory(directPool, usesArena,
                BufferUtils.toByteBuf(DEFAULT_ALLOCATOR.newBuffer(64 * 1024, true)));
        assertResizeReclaimsIntermediateMemory(directPool, usesArena,
                UnreleasableDirectByteBuf.newInstance(alloc, 64 * 1024, Integer.MAX_VALUE));
        if (PlatformDependent.hasUnsafe()) {
            assertResizeReclaimsIntermediateMemory(directPool, usesArena,
                    UnreleasableUnsafeDirectByteBuf.newInstance(alloc, 64 * 1024, Integer.MAX_VALUE));
        }
        if (io.servicetalk.utils.internal.PlatformDependent.useDirectBufferWithoutZeroing()) {
            assertResizeReclaimsIntermediateMemory(directPool, usesArena,
                    UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, 64 * 1024,
                            Integer.MAX_VALUE));
        }

        if (canFree) {
            // Also verify the initial allocated buffer itself is freed on the first resize (4 MiB -> 8 MiB).
            assertInitialBufferReclaimedOnFirstResize(directPool,
                    UnreleasableDirectByteBuf.newInstance(alloc, 4 * 1024 * 1024, 16 * 1024 * 1024));
            if (PlatformDependent.hasUnsafe()) {
                assertInitialBufferReclaimedOnFirstResize(directPool,
                        UnreleasableUnsafeDirectByteBuf.newInstance(alloc, 4 * 1024 * 1024, 16 * 1024 * 1024));
            }
            if (io.servicetalk.utils.internal.PlatformDependent.useDirectBufferWithoutZeroing()) {
                assertInitialBufferReclaimedOnFirstResize(directPool,
                        UnreleasableUnsafeNoZeroingDirectByteBuf.newNoZeroingInstance(alloc, 4 * 1024 * 1024,
                                16 * 1024 * 1024));
            }
        }

        assertThat(PlatformDependent.usedDirectMemory(), is(nettyBefore));
    }

    @Test
    void sharedArenaResizedBufferReclaimedOnGcWhileSliceKeepsItAlive() throws Exception {
        assumeTrue(UnreleasableDirectByteBuf.HAS_CLEANABLE_DIRECT_BUFFER
                && UnaccountedDirectBuffer.usesSharedArenaForResize(),
                "Shared Arena resize reclamation not active on this platform");
        assumeFalse(ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XX:+DisableExplicitGC"),
                "Test requires explicit GC to verify Cleaner reclamation");
        long nettyBefore = PlatformDependent.usedDirectMemory();
        final int resizedBytes = 2 * 1024 * 1024;
        final int shrunkBytes = 512 * 1024;

        // First verify eager reservation reclamation on shrink and capacity(0) without GC.
        Buffer eagerBuf = DEFAULT_ALLOCATOR.newBuffer(64 * 1024, true);
        ByteBuf eagerByteBuf = BufferUtils.toByteBuf(eagerBuf);
        long beforeEager = UnaccountedDirectBuffer.reservedArenaMemory();
        eagerByteBuf.capacity(resizedBytes);
        assertThat(UnaccountedDirectBuffer.reservedArenaMemory() - beforeEager, is((long) resizedBytes));
        eagerByteBuf.capacity(shrunkBytes);
        assertThat(UnaccountedDirectBuffer.reservedArenaMemory() - beforeEager, is((long) shrunkBytes));
        eagerByteBuf.capacity(0);
        assertThat(UnaccountedDirectBuffer.reservedArenaMemory(), is(beforeEager));

        // Now verify slice(), duplicate(), and asReadOnlyBuffer() keep the Arena alive while reachable,
        // and that GC + Cleaner reclaims the Arena once all views are dropped.
        Buffer buffer = DEFAULT_ALLOCATOR.newBuffer(64 * 1024, true);
        buffer.writeInt(0xCAFEBABE);
        BufferUtils.toByteBuf(buffer).capacity(resizedBytes);
        long reservedWhileHeld = UnaccountedDirectBuffer.reservedArenaMemory();
        assertThat(reservedWhileHeld, greaterThanOrEqualTo((long) resizedBytes));
        assertThat(PlatformDependent.usedDirectMemory(), is(nettyBefore));

        ByteBuffer nio = buffer.toNioBuffer();
        ByteBuffer slice = nio.slice();
        ByteBuffer duplicate = nio.duplicate();
        ByteBuffer readOnly = nio.asReadOnlyBuffer();
        nio = null;
        buffer = null;
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertThat(slice.getInt(0), is(0xCAFEBABE));
        assertThat(duplicate.getInt(0), is(0xCAFEBABE));
        assertThat(readOnly.getInt(0), is(0xCAFEBABE));
        assertThat(UnaccountedDirectBuffer.reservedArenaMemory(), greaterThanOrEqualTo((long) resizedBytes));

        slice = null;
        duplicate = null;
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertThat(readOnly.getInt(0), is(0xCAFEBABE));
        assertThat(UnaccountedDirectBuffer.reservedArenaMemory(), greaterThanOrEqualTo((long) resizedBytes));

        readOnly = null;
        long expectedAfterDrop = reservedWhileHeld - resizedBytes;
        for (int i = 0; i < 20 && UnaccountedDirectBuffer.reservedArenaMemory() > expectedAfterDrop; i++) {
            System.gc();
            Thread.sleep(50);
        }
        assertThat(UnaccountedDirectBuffer.reservedArenaMemory(), lessThanOrEqualTo(expectedAfterDrop));
        assertThat(PlatformDependent.usedDirectMemory(), is(nettyBefore));
    }

    private static void assertResizeReclaimsIntermediateMemory(
            BufferPoolMXBean directPool, boolean usesArena, ByteBuf buf) {
        try {
            byte[] chunk = new byte[64 * 1024];
            long before = directPool.getMemoryUsed()
                    + (usesArena ? UnaccountedDirectBuffer.reservedArenaMemory() : 0L);
            // 80 * 64 KiB = 5 MiB written -> resizes 64K -> 128K -> ... -> 4M -> 8M (~8 MiB abandoned + 8 MiB live).
            for (int i = 0; i < 80; ++i) {
                buf.writeBytes(chunk);
            }
            long after = directPool.getMemoryUsed()
                    + (usesArena ? UnaccountedDirectBuffer.reservedArenaMemory() : 0L);
            long delta = after - before;
            assertThat(buf.capacity(), is(8 * 1024 * 1024));
            // If intermediate buffers were not freed eagerly, delta would be ~16 MiB (8 MiB live + ~8 MiB abandoned).
            assertThat(delta, is(lessThan(11L * 1024 * 1024)));
        } finally {
            // Free final 8 MiB buffer so subsequent variants don't accumulate test memory pressure.
            buf.capacity(0);
        }
    }

    private static void assertInitialBufferReclaimedOnFirstResize(BufferPoolMXBean directPool, ByteBuf buf) {
        try {
            long before = directPool.getMemoryUsed();
            // Initial 4 MiB is already included in `before`; resizing to 8 MiB should add net +4 MiB, not +8 MiB.
            buf.capacity(8 * 1024 * 1024);
            long delta = directPool.getMemoryUsed() - before;
            assertThat(delta, is(lessThan(6L * 1024 * 1024)));
        } finally {
            buf.capacity(0);
        }
    }

    @Nullable
    private static BufferPoolMXBean findDirectBufferPool() {
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) {
                return pool;
            }
        }
        return null;
    }

    private static void assertZeroCapacityVariant(ByteBuf buf, long expectedUsedDirectMemory) {
        assertByteBufIsUnreleasable(buf);
        assertThat(buf.isDirect(), is(true));
        assertThat(buf.capacity(), is(0));
        assertThat(buf.maxCapacity(), is(0));
        assertThat(buf.readerIndex(), is(0));
        assertThat(buf.writerIndex(), is(0));
        assertThat(PlatformDependent.usedDirectMemory(), is(expectedUsedDirectMemory));
    }

    private static void assertDirectByteBufVariant(ByteBuf buf, int marker, long expectedUsedDirectMemory) {
        int initialCapacity = buf.capacity();
        boolean initialHasMemoryAddress = buf.hasMemoryAddress();
        assertByteBufIsUnreleasable(buf);
        assertThat(buf.isDirect(), is(true));
        assertThat(buf.readerIndex(), is(0));
        assertThat(buf.writerIndex(), is(0));
        if (initialHasMemoryAddress) {
            assertThat(buf.memoryAddress(), is(not(0L)));
        }
        assertThat(PlatformDependent.usedDirectMemory(), is(expectedUsedDirectMemory));

        buf.writeInt(marker);
        // Invalid capacity requests must leave the initial buffer intact and readable.
        assertThrows(IllegalArgumentException.class, () -> buf.capacity(-1));
        assertThrows(IllegalArgumentException.class, () -> buf.capacity(buf.maxCapacity() + 1));
        assertThat(buf.getInt(0), is(marker));

        buf.capacity(Math.max(8192, initialCapacity * 2));
        assertThat(buf.readInt(), is(marker));
        assertThat(buf.hasMemoryAddress(), is(initialHasMemoryAddress));
        if (initialHasMemoryAddress) {
            assertThat(buf.memoryAddress(), is(not(0L)));
        }
        assertThat(PlatformDependent.usedDirectMemory(), is(expectedUsedDirectMemory));

        buf.capacity(1024);
        assertThat(buf.capacity(), is(1024));
        assertThat(buf.hasMemoryAddress(), is(initialHasMemoryAddress));
        if (initialHasMemoryAddress) {
            assertThat(buf.memoryAddress(), is(not(0L)));
        }
        assertThat(PlatformDependent.usedDirectMemory(), is(expectedUsedDirectMemory));

        buf.capacity(0);
        assertThat(buf.capacity(), is(0));
        assertThat(buf.hasMemoryAddress(), is(initialHasMemoryAddress));
        assertThat(PlatformDependent.usedDirectMemory(), is(expectedUsedDirectMemory));
    }

    private void assertBuffer(BufferAllocator allocator, Buffer buffer) {
        // Try allocating a ByteBuf to check if the underlying allocator uses direct or heap memory:
        assertThat(allocator, is(instanceOf(ByteBufAllocator.class)));
        assertBuffer(buffer, ((ByteBufAllocator) allocator).buffer().isDirect());
    }

    private static void assertBuffer(Buffer buffer, boolean direct) {
        if (direct || buffer.isReadOnly()) {
            assertFalse(buffer.hasArray());
            assertThat(buffer.isDirect(), is(direct));
        } else {
            assertTrue(buffer.hasArray());
            assertFalse(buffer.isDirect());
        }
        assertBufferIsUnreleasable(buffer);
    }

    @SuppressWarnings("deprecation")
    private static void assertBufferIsUnreleasable(Buffer buffer) {
        ByteBuf byteBuf = BufferUtils.toByteBuf(buffer);
        byteBuf.markReaderIndex();

        // ServiceTalk buffers are unreleasable. There are some optimizations in Netty which use `refCnt() > 1` to
        // judge if a ByteBuf maybe shared, and if not shared Netty may assume it is safe to make changes to the
        // underlying storage (e.g. write reallocation, compact data in place) of the ByteBuf which may lead to
        // visibility issues across threads and data corruption. We want to make sure `refCnt() > 1` here to imply the
        // ByteBuf maybe shared and these optimizations are not safe.
        assertThat(byteBuf.refCnt(), greaterThan(1));
        assertByteBufIsUnreleasable(byteBuf);

        assertByteBufIsUnreleasable(byteBuf.asReadOnly());
        assertByteBufIsUnreleasable(byteBuf.slice());
        assertByteBufIsUnreleasable(byteBuf.slice(0, 0));
        assertByteBufIsUnreleasable(byteBuf.retainedSlice());
        assertByteBufIsUnreleasable(byteBuf.retainedSlice(0, 0));

        assertByteBufIsUnreleasable(byteBuf.duplicate());
        assertByteBufIsUnreleasable(byteBuf.retainedDuplicate());
        assertByteBufIsUnreleasable(byteBuf.order(ByteOrder.BIG_ENDIAN));
        assertByteBufIsUnreleasable(byteBuf.order(ByteOrder.LITTLE_ENDIAN));

        assertByteBufIsUnreleasable(byteBuf.readSlice(0));
        assertByteBufIsUnreleasable(byteBuf.readSlice(byteBuf.readableBytes()));
        byteBuf.resetReaderIndex();

        assertByteBufIsUnreleasable(byteBuf.readRetainedSlice(0));
        assertByteBufIsUnreleasable(byteBuf.readRetainedSlice(byteBuf.readableBytes()));
        byteBuf.resetReaderIndex();

        assertByteBufIsUnreleasable(byteBuf.readBytes(0));
        assertByteBufIsUnreleasable(byteBuf.readBytes(byteBuf.readableBytes()));
        byteBuf.resetReaderIndex();

        assertByteBufIsUnreleasable(byteBuf.copy());
        assertByteBufIsUnreleasable(byteBuf.copy(0, 0));
    }

    private static void assertByteBufIsUnreleasable(ByteBuf byteBuf) {
        int refCnt = byteBuf.refCnt();

        // Expect greater than 0 as some operations may return Unpooled.EMPTY_BUFFER with refCnt == 1
        assertThat(refCnt, greaterThan(0));

        byteBuf.release();
        assertEquals(refCnt, byteBuf.refCnt());

        byteBuf.release(1);
        assertEquals(refCnt, byteBuf.refCnt());

        byteBuf.retain();
        assertEquals(refCnt, byteBuf.refCnt());

        byteBuf.retain(1);
        assertEquals(refCnt, byteBuf.refCnt());
    }
}
