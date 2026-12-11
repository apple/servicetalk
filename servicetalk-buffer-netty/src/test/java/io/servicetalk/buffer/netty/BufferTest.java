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

import io.servicetalk.buffer.api.Buffer;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static io.servicetalk.buffer.api.ReadOnlyBufferAllocators.DEFAULT_RO_ALLOCATOR;
import static io.servicetalk.buffer.netty.BufferAllocators.PREFER_DIRECT_ALLOCATOR;
import static io.servicetalk.buffer.netty.BufferAllocators.PREFER_HEAP_ALLOCATOR;
import static io.servicetalk.buffer.netty.BufferUtils.newBufferFrom;
import static io.servicetalk.buffer.netty.BufferUtils.toByteBuf;
import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BufferTest {
    private static final byte[] BYTES = {1, 2, 3};

    @Test
    void equalBuffersFromDifferentAllocatorsCanBeUsedAsMapKeys() {
        Buffer readOnly = DEFAULT_RO_ALLOCATOR.fromAscii("data");
        Buffer netty = PREFER_HEAP_ALLOCATOR.fromAscii("data");
        assertThat(readOnly, equalTo(netty));
        assertThat(netty, equalTo(readOnly));

        Map<Buffer, String> values = new HashMap<>();
        values.put(readOnly, "cached");
        assertThat(values.get(netty), is("cached"));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: length={0}")
    @ValueSource(ints = {0, 3, 4, 7, 8, 9, 16})
    void equalsAndHashCodeMatchNettyForReadableBytes(int length) {
        byte[] bytes = {1, -2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, -17, 18};
        Buffer netty = PREFER_DIRECT_ALLOCATOR.newBuffer().writeBytes(bytes, 1, length);
        Buffer readOnly = DEFAULT_RO_ALLOCATOR.wrap(bytes.clone()).readerIndex(1).writerIndex(1 + length);
        Buffer littleEndian = DEFAULT_RO_ALLOCATOR.wrap(ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN))
                .readerIndex(1).writerIndex(1 + length);

        assertThat(readOnly.hashCode(), is(netty.hashCode()));
        assertThat(littleEndian.hashCode(), is(netty.hashCode()));
        assertThat(readOnly, equalTo(netty));
        assertThat(netty, equalTo(readOnly));
        assertThat(readOnly, equalTo(littleEndian));
        assertThat(littleEndian, equalTo(readOnly));
        assertThat(littleEndian, equalTo(netty));
        assertThat(netty, equalTo(littleEndian));
    }

    @Test
    void equalsDistinguishesReversedBytesAcrossByteOrders() {
        Buffer littleEndian = DEFAULT_RO_ALLOCATOR.wrap(ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8})
                .order(LITTLE_ENDIAN));
        Buffer reversed = DEFAULT_RO_ALLOCATOR.wrap(new byte[] {8, 7, 6, 5, 4, 3, 2, 1});

        assertThat(littleEndian, not(equalTo(reversed)));
        assertThat(reversed, not(equalTo(littleEndian)));
    }

    @Test
    @SuppressWarnings("deprecation") // ByteBuf.order(ByteOrder) constructs a swapped buffer.
    void equalsAndHashCodeMatchSwappedNettyBuffer() {
        byte[] bytes = {1, 2, 3, 4, 5, 6, 7, 8};
        Buffer readOnly = DEFAULT_RO_ALLOCATOR.wrap(bytes);
        Buffer netty = newBufferFrom(toByteBuf(PREFER_HEAP_ALLOCATOR.wrap(bytes.clone())).order(LITTLE_ENDIAN));

        assertThat(readOnly, equalTo(netty));
        assertThat(netty, equalTo(readOnly));
        assertThat(readOnly.hashCode(), is(netty.hashCode()));
    }

    private static Stream<Named<Buffer>> buffers() {
        return Stream.of(
                Named.of("empty heap", PREFER_HEAP_ALLOCATOR.newBuffer(8)),
                Named.of("empty direct", PREFER_DIRECT_ALLOCATOR.newBuffer(8)),
                Named.of("consumed heap", PREFER_HEAP_ALLOCATOR.wrap(BYTES.clone()).skipBytes(BYTES.length)),
                Named.of("heap", PREFER_HEAP_ALLOCATOR.wrap(BYTES.clone())),
                Named.of("heap with spare capacity", PREFER_HEAP_ALLOCATOR.newBuffer(8).writeBytes(BYTES)),
                Named.of("heap with reader index", PREFER_HEAP_ALLOCATOR.wrap(new byte[] {9, 1, 2, 3}).skipBytes(1)),
                Named.of("heap slice", PREFER_HEAP_ALLOCATOR.wrap(new byte[] {9, 1, 2, 3, 8}).slice(1, 3)),
                Named.of("heap slice with reader index",
                        PREFER_HEAP_ALLOCATOR.wrap(new byte[] {9, 8, 1, 2, 3, 7}).slice(1, 4).skipBytes(1)),
                Named.of("direct", PREFER_DIRECT_ALLOCATOR.newBuffer(8).writeBytes(BYTES)),
                Named.of("direct slice with reader index", PREFER_DIRECT_ALLOCATOR.newBuffer(8)
                        .writeBytes(new byte[] {9, 8, 1, 2, 3, 7}).slice(1, 4).skipBytes(1)),
                Named.of("read-only heap", PREFER_HEAP_ALLOCATOR.wrap(BYTES.clone()).asReadOnly()),
                Named.of("read-only direct", PREFER_DIRECT_ALLOCATOR.newBuffer(3).writeBytes(BYTES).asReadOnly()),
                Named.of("composite", PREFER_HEAP_ALLOCATOR.newCompositeBuffer()
                        .addBuffer(PREFER_HEAP_ALLOCATOR.wrap(new byte[] {9, 1}))
                        .addBuffer(PREFER_DIRECT_ALLOCATOR.newBuffer(2).writeBytes(new byte[] {2, 3})).skipBytes(1)));
    }

    private static Stream<Arguments> copyParams() {
        return buffers().flatMap(buffer -> Stream.of(Arguments.of(buffer, false), Arguments.of(buffer, true)));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: {0}")
    @MethodSource("buffers")
    void toByteArrayCopiesReadableBytesWithoutMovingIndices(Buffer buffer) {
        int readerIndex = buffer.readerIndex();
        int writerIndex = buffer.writerIndex();
        byte[] result = buffer.toByteArray();
        assertReadableBytesAndIndices(buffer, result, readerIndex, writerIndex);
        if (result.length != 0 && buffer.hasArray()) {
            assertThat(result, not(sameInstance(buffer.array())));
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]: {0}, forceCopy={1}")
    @MethodSource("copyParams")
    void toByteArrayHonorsCopyPreferenceWithoutMovingIndices(Buffer buffer, boolean forceCopy) {
        int readerIndex = buffer.readerIndex();
        int writerIndex = buffer.writerIndex();
        byte[] result = buffer.toByteArray(forceCopy);
        assertReadableBytesAndIndices(buffer, result, readerIndex, writerIndex);
        assertArraySharing(buffer, result, forceCopy);
    }

    @ParameterizedTest(name = "{displayName} [{index}]: {0}")
    @MethodSource("buffers")
    void toByteArrayIndexedCopiesReadableRegionWithoutMovingIndices(Buffer buffer) {
        int readerIndex = buffer.readerIndex();
        int writerIndex = buffer.writerIndex();
        byte[] result = buffer.toByteArray(readerIndex, buffer.readableBytes());
        assertReadableBytesAndIndices(buffer, result, readerIndex, writerIndex);
        assertArraySharing(buffer, result, true);
    }

    @ParameterizedTest(name = "{displayName} [{index}]: {0}")
    @MethodSource("buffers")
    void toByteArrayIndexedCopiesSelectedRegionWithoutMovingIndices(Buffer buffer) {
        int readerIndex = buffer.readerIndex();
        int writerIndex = buffer.writerIndex();
        boolean empty = buffer.readableBytes() == 0;
        byte[] result = buffer.toByteArray(empty ? buffer.capacity() : readerIndex + 1, empty ? 0 : 1);
        assertThat(result, equalTo(empty ? new byte[0] : new byte[] {2}));
        assertThat(buffer.readerIndex(), is(readerIndex));
        assertThat(buffer.writerIndex(), is(writerIndex));
        if (!empty && buffer.hasArray()) {
            assertThat(result, not(sameInstance(buffer.array())));
        }
    }

    @Test
    void toByteArrayCopyIsIndependentOfBufferModifications() {
        Buffer buffer = PREFER_HEAP_ALLOCATOR.wrap(BYTES.clone());
        byte[] result = buffer.toByteArray();
        result[0] = 9;
        assertThat(buffer.getByte(0), is(BYTES[0]));
        buffer.setByte(1, 9);
        assertThat(result[1], is(BYTES[1]));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: index={0}, length={1}")
    @CsvSource({"0,3", "1,2"})
    void toByteArrayIndexedCopyIsIndependentOfBufferModifications(int index, int length) {
        Buffer buffer = PREFER_HEAP_ALLOCATOR.wrap(BYTES.clone());
        byte[] result = buffer.toByteArray(index, length);
        assertThat(result[0], is(BYTES[index]));
        result[0] = 9;
        assertThat(buffer.getByte(index), is(BYTES[index]));
        buffer.setByte(index + 1, 9);
        assertThat(result[1], is(BYTES[index + 1]));
        assertThat(buffer.readerIndex(), is(0));
        assertThat(buffer.writerIndex(), is(BYTES.length));
    }

    @Test
    void toByteArrayWithoutForceCopySharesBufferModifications() {
        byte[] bytes = BYTES.clone();
        Buffer buffer = PREFER_HEAP_ALLOCATOR.wrap(bytes);
        byte[] result = buffer.toByteArray(false);
        assertThat(result, sameInstance(bytes));
        result[0] = 9;
        assertThat(buffer.getByte(0), is((byte) 9));
        buffer.setByte(1, 8);
        assertThat(result[1], is((byte) 8));
        assertThat(buffer.readerIndex(), is(0));
        assertThat(buffer.writerIndex(), is(BYTES.length));
    }

    @Test
    void toByteArrayIndexedUsesCapacityBoundsAndPreservesIndices() {
        byte[] bytes = BYTES.clone();
        Buffer buffer = PREFER_HEAP_ALLOCATOR.wrap(bytes).readerIndex(1).writerIndex(2);
        byte[] result = buffer.toByteArray(0, bytes.length);
        assertThat(result, equalTo(BYTES));
        assertThat(result, not(sameInstance(bytes)));
        assertThat(buffer.toByteArray(1, 2), equalTo(new byte[] {2, 3}));
        assertThat(buffer.readerIndex(), is(1));
        assertThat(buffer.writerIndex(), is(2));
    }

    @Test
    void toByteArrayEmptyRegionsReturnSharedEmptyArray() {
        byte[] empty = PREFER_HEAP_ALLOCATOR.newBuffer(8).toByteArray();
        assertThat(empty.length, is(0));
        buffers().forEach(named -> {
            Buffer buffer = named.getPayload();
            int readerIndex = buffer.readerIndex();
            int writerIndex = buffer.writerIndex();
            assertThat(buffer.toByteArray(buffer.capacity(), 0), sameInstance(empty));
            if (buffer.readableBytes() == 0) {
                assertThat(buffer.toByteArray(), sameInstance(empty));
                assertThat(buffer.toByteArray(false), sameInstance(empty));
                assertThat(buffer.toByteArray(true), sameInstance(empty));
            }
            assertThat(buffer.readerIndex(), is(readerIndex));
            assertThat(buffer.writerIndex(), is(writerIndex));
        });
    }

    @ParameterizedTest(name = "{displayName} [{index}]: index={0}, length={1}")
    @CsvSource({"-1,0", "0,-1", "-1,-1", "4,0", "3,1", "1,3", "2,2147483647",
            "2147483647,0", "2147483647,1", "2147483647,2147483647"})
    void toByteArrayInvalidRegionThrowsWithoutMovingIndices(int index, int length) {
        Buffer buffer = PREFER_HEAP_ALLOCATOR.wrap(BYTES.clone());
        assertThrows(IndexOutOfBoundsException.class, () -> buffer.toByteArray(index, length));
        assertThat(buffer.readerIndex(), is(0));
        assertThat(buffer.writerIndex(), is(BYTES.length));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: index={0}, length={1}")
    @CsvSource({"-1,1", "0,2", "1,1", "2,0"})
    void toByteArrayInvalidSliceRegionThrowsWithoutMovingIndices(int index, int length) {
        Buffer buffer = PREFER_HEAP_ALLOCATOR.wrap(new byte[] {9, 1, 8}).slice(1, 1);
        assertThrows(IndexOutOfBoundsException.class, () -> buffer.toByteArray(index, length));
        assertThat(buffer.readerIndex(), is(0));
        assertThat(buffer.writerIndex(), is(1));
    }

    private static void assertReadableBytesAndIndices(Buffer buffer, byte[] result, int readerIndex, int writerIndex) {
        assertThat(result, equalTo(writerIndex == readerIndex ? new byte[0] : BYTES));
        assertThat(buffer.readerIndex(), is(readerIndex));
        assertThat(buffer.writerIndex(), is(writerIndex));
    }

    private static void assertArraySharing(Buffer buffer, byte[] result, boolean forceCopy) {
        if (result.length != 0 && buffer.hasArray()) {
            boolean shared = !forceCopy && buffer.arrayOffset() == 0 && buffer.readerIndex() == 0 &&
                    buffer.array().length == result.length;
            assertThat(result, shared ? sameInstance(buffer.array()) : not(sameInstance(buffer.array())));
        }
    }
}
