package com.norbertfila.world;

import java.util.Arrays;
import java.util.Objects;

public sealed interface ChunkData permits ChunkData.Empty, ChunkData.Uniform, ChunkData.Dense {
    enum Kind {
        EMPTY,
        UNIFORM,
        DENSE
    }

    byte get(int index);

    ChunkData set(int index, byte value);

    byte[] toBlocks();

    /** Writes all values to {@code target} starting at {@code offset}. */
    void copyInto(byte[] target, int offset);

    Kind kind();

    long estimatedBytes();

    int length();

    static ChunkData empty() {
        return empty(Chunk.BLOCK_BYTES);
    }

    static ChunkData empty(int length) {
        checkLength(length);
        return new Empty(length);
    }

    static ChunkData fromBlocks(byte[] source) {
        return fromBlocks(source, 0, source.length);
    }

    static ChunkData fromBlocks(byte[] source, int offset, int length) {
        checkLength(length);
        Objects.checkFromIndexSize(offset, length, source.length);
        int end = offset + length;
        // Adjacent ranges match exactly when the whole layer has one value.
        if (Arrays.mismatch(source, offset, end - 1, source, offset + 1, end) < 0) {
            byte first = source[offset];
            return first == BlockId.AIR ? new Empty(length) : new Uniform(first, length);
        }
        for (int i = offset; i < end; i++) checkValue(source[i]);
        return new Dense(Arrays.copyOfRange(source, offset, end));
    }

    final class Empty implements ChunkData {
        private final int length;

        Empty(int length) {
            this.length = length;
        }

        @Override
        public byte get(int index) {
            checkIndex(index, length);
            return BlockId.AIR;
        }

        @Override
        public ChunkData set(int index, byte value) {
            checkIndex(index, length);
            checkValue(value);
            return value == BlockId.AIR ? this : Dense.withValue(index, value, BlockId.AIR, length);
        }

        @Override
        public byte[] toBlocks() {
            return new byte[length];
        }

        @Override
        public void copyInto(byte[] target, int offset) {
            Arrays.fill(target, offset, offset + length, BlockId.AIR);
        }

        @Override
        public Kind kind() {
            return Kind.EMPTY;
        }

        @Override
        public long estimatedBytes() {
            return 0;
        }

        @Override
        public int length() {
            return length;
        }
    }

    record Uniform(byte value, int length) implements ChunkData {
        public Uniform(byte value) {
            this(value, Chunk.BLOCK_BYTES);
        }

        public Uniform {
            if (!BlockId.isValid(value) || value == BlockId.AIR)
                throw new IllegalArgumentException("Invalid uniform block id");
            checkLength(length);
        }

        @Override
        public byte get(int index) {
            checkIndex(index, length);
            return value;
        }

        @Override
        public ChunkData set(int index, byte next) {
            checkIndex(index, length);
            checkValue(next);
            return value == next ? this : Dense.withValue(index, next, value, length);
        }

        @Override
        public byte[] toBlocks() {
            byte[] blocks = new byte[length];
            Arrays.fill(blocks, value);
            return blocks;
        }

        @Override
        public void copyInto(byte[] target, int offset) {
            Arrays.fill(target, offset, offset + length, value);
        }

        @Override
        public Kind kind() {
            return Kind.UNIFORM;
        }

        @Override
        public long estimatedBytes() {
            return 1;
        }
    }

    final class Dense implements ChunkData {
        private final byte[] blocks;

        private Dense(byte[] blocks) {
            this.blocks = blocks;
        }

        static Dense withValue(int index, byte value, byte fill, int length) {
            byte[] blocks = new byte[length];
            Arrays.fill(blocks, fill);
            blocks[index] = value;
            return new Dense(blocks);
        }

        @Override
        public byte get(int index) {
            checkIndex(index, blocks.length);
            return blocks[index];
        }

        @Override
        public ChunkData set(int index, byte value) {
            checkIndex(index, blocks.length);
            checkValue(value);
            blocks[index] = value;
            return this;
        }

        @Override
        public byte[] toBlocks() {
            return blocks.clone();
        }

        @Override
        public void copyInto(byte[] target, int offset) {
            System.arraycopy(blocks, 0, target, offset, blocks.length);
        }

        @Override
        public Kind kind() {
            return Kind.DENSE;
        }

        @Override
        public long estimatedBytes() {
            return blocks.length;
        }

        @Override
        public int length() {
            return blocks.length;
        }
    }

    private static void checkIndex(int index, int length) {
        if (index < 0 || index >= length) throw new IndexOutOfBoundsException("Chunk index: " + index);
    }

    private static void checkLength(int length) {
        if (length <= 0) throw new IllegalArgumentException("Invalid storage length: " + length);
    }

    private static void checkValue(byte value) {
        if (!BlockId.isValid(value))
            throw new IllegalArgumentException("Unknown block id: " + BlockId.toUnsignedInt(value));
    }
}
