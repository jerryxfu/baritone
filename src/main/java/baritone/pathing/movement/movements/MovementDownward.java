/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.pathing.movement.movements;

import baritone.api.IBaritone;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import com.google.common.collect.ImmutableSet;
import java.util.Set;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public class MovementDownward extends Movement {

    // how far we slide after letting go of the keys, in multiples of the current speed
    private static final double SLIDE = 1 / (1 - 0.6 * 0.91);
    private static final double MAX_OFF_CENTER = 0.2;
    private static final int MAX_TICKS_CENTERING = 40;

    private int numTicks = 0;
    private int ticksCentering;

    public MovementDownward(IBaritone baritone, BetterBlockPos start, BetterBlockPos end) {
        super(baritone, start, end, new BetterBlockPos[]{end});
    }

    @Override
    public void reset() {
        super.reset();
        numTicks = 0;
        ticksCentering = 0;
    }

    @Override
    public double calculateCost(CalculationContext context) {
        return cost(context, src.x, src.y, src.z);
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        return ImmutableSet.of(src, dest);
    }

    public static double cost(CalculationContext context, int x, int y, int z) {
        if (!context.allowDownward) {
            return COST_INF;
        }
        if (!MovementHelper.canWalkOn(context, x, y - 2, z)) {
            return COST_INF;
        }
        BlockState down = context.get(x, y - 1, z);
        Block downBlock = down.getBlock();
        if (downBlock == Blocks.LADDER || downBlock == Blocks.VINE) {
            return LADDER_DOWN_ONE_COST;
        } else {
            // we're standing on it, while it might be block falling, it'll be air by the time we get here in the movement
            return FALL_N_BLOCKS_COST[1] + MovementHelper.getMiningDurationTicks(context, x, y - 1, z, down, false);
        }
    }

    /**
     * The block we're about to break is all that's keeping us up here. If we're still sliding, or only standing on its
     * edge, then we'd fall past it instead of into the hole
     */
    @Override
    protected boolean prepared(MovementState state) {
        if (!ctx.player().onGround() || ctx.player().onClimbable() || ctx.player().isInWater()
                || !playerInValidPosition() || MovementHelper.canWalkThrough(ctx, positionsToBreak[0])) {
            return super.prepared(state);
        }
        Vec3 stop = ctx.player().position().add(ctx.player().getDeltaMovement().scale(SLIDE));
        if (ticksCentering < MAX_TICKS_CENTERING && Math.max(Math.abs(stop.x - (src.x + 0.5)), Math.abs(stop.z - (src.z + 0.5))) > MAX_OFF_CENTER) {
            ticksCentering++;
            MovementHelper.moveTowards(ctx, state, src);
            state.setInput(Input.SNEAK, true);
            return false;
        }
        return super.prepared(state);
    }

    @Override
    public MovementState updateState(MovementState state) {
        if (!playerInValidPosition()) {
            return state.setStatus(MovementStatus.UNREACHABLE); // we fell past it, there's no point in still trying to break it
        }
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }

        if (ctx.playerFeet().equals(dest)) {
            return state.setStatus(MovementStatus.SUCCESS);
        } else if (!playerInValidPosition()) {
            return state.setStatus(MovementStatus.UNREACHABLE);
        }
        double diffX = ctx.player().position().x - (dest.getX() + 0.5);
        double diffZ = ctx.player().position().z - (dest.getZ() + 0.5);
        double ab = Math.sqrt(diffX * diffX + diffZ * diffZ);

        if (numTicks++ < 10 && ab < 0.2) {
            return state;
        }
        MovementHelper.moveTowards(ctx, state, positionsToBreak[0]);
        return state;
    }
}
