package advanced_teleport.runtime;

import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.Point;
import advanced_teleport.graph.GraphEngine;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityPose;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;

import java.util.Comparator;
import java.util.TreeSet;

/** Vertical search above real collision surfaces at an already authorized route destination. */
final class LandingSearch {
    private static final double EPSILON = 1e-7;

    static Point find(ServerPlayerEntity player, ServerWorld world, Point target, Point source,
                      boolean strict, int range, GraphEngine engine) {
        // Sleeping, swimming and gliding players must have room to stand after teleportation.
        var size = player.getDimensions(EntityPose.STANDING);
        Box footprint = size.getBoxAt(target.x(), target.y(), target.z());
        var border = world.getWorldBorder();
        if (footprint.minX < border.getBoundWest() || footprint.maxX > border.getBoundEast()
                || footprint.minZ < border.getBoundNorth() || footprint.maxZ > border.getBoundSouth()) return null;
        int bottom = world.getBottomY();
        int top = world.getTopY();
        if (world.getDimension().hasCeiling()) top = Math.min(top, bottom + world.getDimension().logicalHeight());
        if (target.y() < bottom || target.y() >= top) return null;

        // Strict mode authorized this station independently of the default road access radius.
        double limit = strict ? Math.min(1.5, range) : range;
        int first = Math.max(bottom, MathHelper.floor(target.y() - limit) - 2);
        int last = Math.min(top - 1, MathHelper.floor(target.y() + limit));
        var levels = new TreeSet<>(Comparator.comparingDouble((Double y) -> Math.abs(y - target.y()))
                .thenComparing(Comparator.reverseOrder()));
        int x = MathHelper.floor(target.x()), z = MathHelper.floor(target.z());
        world.getChunk(x >> 4, z >> 4);
        for (int y = first; y <= last; y++) {
            BlockPos floor = new BlockPos(x, y, z);
            BlockState state = world.getBlockState(floor);
            if (state.isAir() || dangerous(state)) continue;
            for (Box part : state.getCollisionShape(world, floor).getBoundingBoxes()) {
                if (x + part.maxX <= footprint.minX || x + part.minX >= footprint.maxX
                        || z + part.maxZ <= footprint.minZ || z + part.minZ >= footprint.maxZ) continue;
                double surface = y + part.maxY;
                if (Math.abs(surface - target.y()) <= limit) levels.add(surface);
            }
        }
        for (double y : levels) {
            Box body = size.getBoxAt(target.x(), y, target.z());
            if (body.maxY > top || !clear(world, body) || !world.isSpaceEmpty(player, body)) continue;
            Point candidate = new Point(target.dimension(), target.x(), y, target.z());
            if (!strict && Math.abs(y - target.y()) > 1) {
                // The original target is itself reachable and covers all adjustments up to one block.
                Point closest = engine.resolve(source, candidate, false).orElse(null);
                if (closest == null || Geometry.distanceSquared(candidate, closest) > 1.01) continue;
            }
            return candidate;
        }
        return null;
    }

    private static boolean clear(ServerWorld world, Box body) {
        // Include everything touched by either foot, even across a block or chunk boundary.
        BlockPos low = BlockPos.ofFloored(body.minX + EPSILON, body.minY - EPSILON, body.minZ + EPSILON);
        BlockPos high = BlockPos.ofFloored(body.maxX - EPSILON, body.maxY - EPSILON, body.maxZ - EPSILON);
        for (BlockPos pos : BlockPos.iterate(low, high)) {
            BlockState state = world.getBlockState(pos);
            if (dangerous(state)) return false;
            if (pos.getY() + 1 > body.minY && !state.getFluidState().isEmpty()) return false;
        }
        return true;
    }

    private static boolean dangerous(BlockState state) {
        return state.isIn(BlockTags.FIRE) || state.isIn(BlockTags.CAMPFIRES)
                || state.isOf(Blocks.MAGMA_BLOCK) || state.isOf(Blocks.CACTUS)
                || state.isOf(Blocks.POWDER_SNOW) || state.isOf(Blocks.SWEET_BERRY_BUSH)
                || state.isOf(Blocks.WITHER_ROSE) || state.isOf(Blocks.POINTED_DRIPSTONE)
                || state.isOf(Blocks.NETHER_PORTAL) || state.isOf(Blocks.END_PORTAL)
                || state.isOf(Blocks.END_GATEWAY);
    }

    private LandingSearch() {}
}
