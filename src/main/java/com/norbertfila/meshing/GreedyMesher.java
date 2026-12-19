package com.norbertfila.meshing;

import com.norbertfila.generation.biome.BiomeTint;
import com.norbertfila.world.BlockDefinition;
import com.norbertfila.world.BlockId;
import com.norbertfila.world.BlockRegistry;
import com.norbertfila.world.BlockShape;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkSnapshot;
import com.norbertfila.world.RenderLayer;
import java.util.Arrays;

/**
 * Merges coplanar faces of the same material into rectangles. Per-worker row masks cull hidden faces before
 * computing textures and tints. Only the finished mesh leaves the worker's scratch space.
 */
public final class GreedyMesher implements ChunkMesher {

    private static final int S = Chunk.SIZE;
    private static final int P = S + 2;
    private static final int SNOWY_SIDE = 1 << 13;
    private static final QuadMesh EMPTY = QuadMesh.empty(QuadMesh.Format.SOLID);
    private static final int[] U_AXIS = {2, 2, 2, 2, 0, 0};
    private static final int[] U_SIGN = {1, -1, -1, 1, -1, 1};
    private static final int[] V_AXIS = {1, 1, 0, 0, 1, 1};
    private static final int[] NORMAL_AXIS = {0, 0, 1, 1, 2, 2};
    private static final int[] NEIGHBOR_STEP = {1, -1, P * P, -P * P, P, -P};

    private static final int[] CUBE = new int[256];
    private static final int[] SOLID_CUBE = new int[256];
    private static final boolean[] CROSS = new boolean[256];
    private static final int[] OCCLUDES = new int[256];
    private static final boolean[] FULL_HEIGHT = new boolean[256];
    private static final int[] TOP = new int[256];
    private static final boolean[][] TINTED = new boolean[6][256];
    private static final int[] LAYER = new int[256];
    private static final int[] GEOMETRY = new int[256];
    private static final int[][] TEXTURE = new int[256][6];

    static {
        for (int id = 0; id < 256; id++) {
            byte block = (byte) id;
            if (!BlockId.isValid(block)) continue;
            BlockDefinition definition = BlockRegistry.DEFAULT.definition(block);
            CROSS[id] = definition.model().shape() == BlockShape.CROSS;
            if (block != BlockId.AIR && !CROSS[id] && definition.shape().geometryIndex() == 0) {
                CUBE[id] = 1;
                if (!BlockId.isFluid(block)) SOLID_CUBE[id] = 1;
            }
            OCCLUDES[id] = definition.occludesFullFace() ? 1 : 0;
            FULL_HEIGHT[id] = definition.model().maxY() == 1;
            TOP[id] = Math.round(definition.model().maxY() * 8) % 8;
            LAYER[id] = definition.renderLayer().ordinal();
            GEOMETRY[id] = definition.shape().geometryIndex();
            for (int face = 0; face < 6; face++) {
                TEXTURE[id][face] = definition.textureLayer(face);
                TINTED[face][id] = BiomeTint.tintedTexture(TEXTURE[id][face]);
            }
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Single-buffer colored mesh in emission order, kept for tools and tests that work with explicit vertices. */
    @Override
    public MeshData mesh(ChunkSnapshot snapshot, BlockNeighborhood neighborhood, int cx, int cy, int cz) {
        Scratch scratch = build(snapshot, neighborhood, false, true);
        return new MeshData(QuadCodec.decodeColored(scratch.quads(), cx, cy, cz));
    }

    /** Textured mesh including water cubes, expanded to explicit vertices for tools and tests. */
    public MeshData meshTextured(ChunkSnapshot snapshot, BlockNeighborhood neighborhood, int cx, int cy, int cz) {
        QuadMesh quads = build(snapshot, neighborhood, false, false).quads();
        QuadRanges ranges = quads.ranges();
        int perQuad = QuadMesh.VERTICES_PER_QUAD;
        return MeshData.textured(
                QuadCodec.decodeTextured(quads, cx, cy, cz),
                new MeshRanges(ranges.opaque() * perQuad, ranges.cutout() * perQuad, ranges.translucent() * perQuad));
    }

    /** Opaque and cutout quads without water faces, which {@link WaterMesher} builds separately. */
    static QuadMesh meshSolids(ChunkSnapshot snapshot, BlockNeighborhood neighborhood) {
        return build(snapshot, neighborhood, true, false).quads();
    }

    private static Scratch build(
            ChunkSnapshot snapshot, BlockNeighborhood neighborhood, boolean excludeFluids, boolean singleLayer) {
        Scratch scratch = SCRATCH.get();
        scratch.reset(singleLayer);
        scratch.load(snapshot, neighborhood, excludeFluids ? SOLID_CUBE : CUBE);
        scratch.findFaces();
        for (int face = 0; face < 6; face++) meshFace(scratch, face, snapshot);
        appendDecorations(scratch);
        appendCrossPlants(scratch, snapshot);
        return scratch;
    }

    private static void meshFace(Scratch scratch, int face, ChunkSnapshot snapshot) {
        int[] rows = scratch.visible[face];
        int[] mask = scratch.mask;
        int[] cell = scratch.cell;
        byte[] grid = scratch.grid;
        boolean cap = face == 2 || face == 3;
        for (int depth = 0; depth < S; depth++) {
            int start = depth * S;
            int active = 0;
            for (int v = 0; v < S; v++) {
                int bits = rows[start + v];
                for (int pending = bits; pending != 0; pending &= pending - 1) {
                    int u = Integer.numberOfTrailingZeros(pending);
                    cell(face, depth, u, v, cell);
                    int index = padded(cell[0], cell[1], cell[2]);
                    byte block = grid[index];
                    if ((block == BlockId.ICE || BlockId.isFluid(block) || cap && block == BlockId.CACTUS)
                            && grid[index + NEIGHBOR_STEP[face]] == block) {
                        bits &= ~(1 << u);
                        continue;
                    }
                    int id = Byte.toUnsignedInt(block);
                    int tint = TINTED[face][id] ? snapshot.tintIndex(cell[0], cell[2]) : 0;
                    boolean snowySide = block == BlockId.GRASS && !cap && grid[index + P * P] == BlockId.SNOW_LAYER;
                    mask[v * S + u] = id | tint << 8 | (snowySide ? SNOWY_SIDE : 0);
                }
                rows[start + v] = bits;
                active |= bits;
            }
            if (active != 0) mergeSlice(scratch, face, depth, cap);
        }
    }

    private static void mergeSlice(Scratch scratch, int face, int depth, boolean cap) {
        int[] rows = scratch.visible[face];
        int[] mask = scratch.mask;
        int start = depth * S;
        for (int v = 0; v < S; v++) {
            while (rows[start + v] != 0) {
                int u = Integer.numberOfTrailingZeros(rows[start + v]);
                int material = mask[v * S + u];
                int id = material & 255;
                int width = 1;
                while ((rows[start + v] & (1 << (u + width))) != 0 && mask[v * S + u + width] == material) width++;
                // Only set bits have a material in this slice. Consume the rectangle as it grows.
                int span = ((1 << width) - 1) << u;
                rows[start + v] &= ~span;
                int height = 1;
                if (cap || FULL_HEIGHT[id]) {
                    while (v + height < S
                            && (rows[start + v + height] & span) == span
                            && rowMatches(mask, material, u, v + height, width)) {
                        rows[start + v + height] &= ~span;
                        height++;
                    }
                }
                cell(face, depth, u, v, scratch.cell);
                emitQuad(scratch, face, material, width, height);
            }
        }
    }

    private static void cell(int face, int depth, int u, int v, int[] cell) {
        cell[NORMAL_AXIS[face]] = depth;
        cell[U_AXIS[face]] = U_SIGN[face] > 0 ? u : S - 1 - u;
        cell[V_AXIS[face]] = v;
    }

    private static int padded(int x, int y, int z) {
        return ((y + 1) * P + z + 1) * P + x + 1;
    }

    private static boolean rowMatches(int[] mask, int material, int start, int row, int width) {
        for (int u = start; u < start + width; u++) if (mask[row * S + u] != material) return false;
        return true;
    }

    private static void emitQuad(Scratch scratch, int face, int material, int width, int height) {
        int id = material & 255;
        IntList out = scratch.layer(LAYER[id]);
        int[] cell = scratch.cell;
        int[] corner = VisibleFaceMesher.FACES[face][0];
        out.add(QuadCodec.solidPosition(
                cell[0] + corner[0], cell[1] + corner[1], cell[2] + corner[2], face, width, height, false));
        int texture = (material & SNOWY_SIDE) != 0
                ? BlockRegistry.SNOWY_GRASS_SIDE_TEXTURE
                : TEXTURE[id][face] | (material & (31 << 8));
        out.add(QuadCodec.solidMaterial(texture, id) | TOP[id] << 24);
    }

    private static void appendCrossPlants(Scratch scratch, ChunkSnapshot snapshot) {
        IntList out = scratch.layer(RenderLayer.CUTOUT.ordinal());
        for (int row = 0; row < S * S; row++) {
            int y = row / S, z = row % S;
            for (int bits = scratch.plants[row]; bits != 0; bits &= bits - 1) {
                int x = Integer.numberOfTrailingZeros(bits);
                int id = Byte.toUnsignedInt(scratch.grid[padded(x, y, z)]);
                int material = QuadCodec.solidMaterial(TEXTURE[id][0] | snapshot.tintIndex(x, z) << 8, id);
                for (int plane = QuadCodec.CROSS_PLANE_A; plane <= QuadCodec.CROSS_PLANE_B; plane++) {
                    out.add(QuadCodec.solidPosition(x, y, z, plane, 1, 1, false));
                    out.add(material);
                    out.add(QuadCodec.solidPosition(x, y, z, plane, 1, 1, true));
                    out.add(material);
                }
            }
        }
    }

    private static void appendDecorations(Scratch scratch) {
        IntList out = scratch.layer(RenderLayer.CUTOUT.ordinal());
        for (int row = 0; row < S * S; row++) {
            int y = row / S, z = row % S;
            for (int bits = scratch.decorations[row]; bits != 0; bits &= bits - 1) {
                int x = Integer.numberOfTrailingZeros(bits);
                int id = Byte.toUnsignedInt(scratch.grid[padded(x, y, z)]);
                int geometry = GEOMETRY[id];
                for (int face = 0; face < 6; face++) {
                    if (geometry <= 4 && (geometry <= 2 ? face >= 2 : face < 4)) continue;
                    int[] corner = VisibleFaceMesher.FACES[face][0];
                    out.add(QuadCodec.solidPosition(x + corner[0], y + corner[1], z + corner[2], face, 1, 1, false));
                    out.add(QuadCodec.solidMaterial(TEXTURE[id][face], id) | geometry << 27);
                }
            }
        }
    }

    /** Per-thread working memory. Nothing in it escapes a meshing call except the arrays built from it. */
    private static final class Scratch {
        private final byte[] grid = new byte[P * P * P];
        private final int[] mask = new int[S * S];
        // A row holds the x bits for one (y,z). Blockers also include one bit on each side.
        private final int[] blockers = new int[P * P];
        private final int[] cubes = new int[P * P];
        private final int[] cactus = new int[P * P];
        private final int[][] visible = new int[6][S * S];
        private final int[] decorations = new int[S * S];
        private final int[] plants = new int[S * S];
        private final int[] cell = new int[3];
        private final IntList[] layers = {new IntList(), new IntList(), new IntList()};
        private boolean singleLayer;

        private void reset(boolean singleLayer) {
            this.singleLayer = singleLayer;
            for (IntList layer : layers) layer.clear();
        }

        private void load(ChunkSnapshot center, BlockNeighborhood neighborhood, int[] drawable) {
            for (int a = 0; a < S; a++) {
                loadBorder(neighborhood, -1, a);
                loadBorder(neighborhood, S, a);
                loadBorder(neighborhood, a, -1);
                loadBorder(neighborhood, a, S);
            }
            for (int y = 0; y < S; y++) {
                for (int z = 0; z < S; z++) {
                    int i = (y + 1) * P + z + 1;
                    int occupied = 0, render = 0, stems = 0, crosses = 0, models = 0;
                    for (int x = 0; x < S; x++) {
                        byte block = center.get(x, y, z);
                        grid[i * P + x + 1] = block;
                        if (block == BlockId.AIR) continue;
                        int id = Byte.toUnsignedInt(block);
                        occupied |= OCCLUDES[id] << (x + 1);
                        render |= drawable[id] << x;
                        if (block == BlockId.CACTUS) stems |= 1 << x;
                        if (GEOMETRY[id] != 0) models |= 1 << x;
                        if (CROSS[id]) crosses |= 1 << x;
                    }
                    byte left = neighborhood.block(-1, y, z), right = neighborhood.block(S, y, z);
                    grid[i * P] = left;
                    grid[i * P + S + 1] = right;
                    blockers[i] = occupied
                            | OCCLUDES[Byte.toUnsignedInt(left)]
                            | OCCLUDES[Byte.toUnsignedInt(right)] << (S + 1);
                    cubes[i] = render;
                    cactus[i] = stems;
                    plants[y * S + z] = crosses;
                    decorations[y * S + z] = models;
                }
            }
        }

        private void loadBorder(BlockNeighborhood neighborhood, int y, int z) {
            ChunkSnapshot neighbor = neighborhood.chunkAt(0, y, z);
            int i = (y + 1) * P + z + 1;
            int ly = Math.floorMod(y, S), lz = Math.floorMod(z, S);
            int occupied = 0;
            for (int x = 0; x < S; x++) {
                byte block = neighbor == null ? BlockId.AIR : neighbor.get(x, ly, lz);
                grid[i * P + x + 1] = block;
                occupied |= OCCLUDES[Byte.toUnsignedInt(block)] << (x + 1);
            }
            blockers[i] = occupied;
        }

        // Project six visibility tests per x row into the mesher's (depth,v) rows of u bits.
        // Cactus sides are inset and remain visible next to opaque cubes.
        private void findFaces() {
            for (int face = 0; face < 4; face++) Arrays.fill(visible[face], 0);
            for (int y = 0; y < S; y++) {
                for (int z = 0; z < S; z++) {
                    int i = (y + 1) * P + z + 1;
                    int row = cubes[i];
                    int sides = cactus[i];
                    int forward = 1 << z, backward = 1 << (S - 1 - z);
                    int right = (row & ~(blockers[i] >>> 2)) | sides;
                    int left = (row & ~blockers[i]) | sides;
                    for (; right != 0; right &= right - 1)
                        visible[0][Integer.numberOfTrailingZeros(right) * S + y] |= forward;
                    for (; left != 0; left &= left - 1)
                        visible[1][Integer.numberOfTrailingZeros(left) * S + y] |= backward;
                    int top = row & ~(blockers[i + P] >>> 1);
                    int bottom = row & ~(blockers[i - P] >>> 1);
                    for (; top != 0; top &= top - 1) visible[2][y * S + Integer.numberOfTrailingZeros(top)] |= backward;
                    for (; bottom != 0; bottom &= bottom - 1)
                        visible[3][y * S + Integer.numberOfTrailingZeros(bottom)] |= forward;
                    int front = (row & ~(blockers[i + 1] >>> 1)) | sides;
                    visible[4][z * S + y] = Integer.reverse(front) >>> (Integer.SIZE - S);
                    visible[5][z * S + y] = (row & ~(blockers[i - 1] >>> 1)) | sides;
                }
            }
        }

        /** Single-layer meshes keep every quad in emission order, as the legacy colored format expects. */
        private IntList layer(int layer) {
            return layers[singleLayer ? 0 : layer];
        }

        private QuadMesh quads() {
            int size = layers[0].size() + layers[1].size() + layers[2].size();
            if (size == 0) return EMPTY;
            int[] records = new int[size];
            int offset = 0;
            for (IntList layer : layers) {
                layer.copyTo(records, offset);
                offset += layer.size();
            }
            int ints = QuadMesh.Format.SOLID.ints();
            return new QuadMesh(
                    QuadMesh.Format.SOLID,
                    records,
                    new QuadRanges(layers[0].size() / ints, layers[1].size() / ints, layers[2].size() / ints));
        }
    }
}
