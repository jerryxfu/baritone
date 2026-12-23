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

package baritone.behavior.look;

import baritone.Baritone;
import baritone.api.Settings;
import baritone.api.utils.Rotation;

import java.util.Random;

/**
 * The small mouse movements a hand makes while walking around, see {@link Settings#randomLooking}
 */
public final class HandMovement {

    // measured from someone playing: a small movement every 1.2 seconds of walking, that takes 2 to 5 ticks
    private static final int TICKS_BETWEEN = 24, MIN_TICKS = 2, MAX_TICKS = 5;

    private final Random rand = new Random();
    private int ticksLeft;
    private double yaw, yawStep, pitchStep;

    /**
     * @param walking Whether we're just walking. Otherwise the hand holds still
     */
    public void tick(boolean walking) {
        if (this.ticksLeft > 0) {
            this.ticksLeft--;
        }
        if (!walking) {
            this.ticksLeft = 0;
        } else if (this.ticksLeft == 0 && this.rand.nextInt(TICKS_BETWEEN) == 0) {
            final double max = Baritone.settings().randomLooking.value;
            this.ticksLeft = MIN_TICKS + this.rand.nextInt(MAX_TICKS - MIN_TICKS + 1);
            // somewhere else around where we're going, so it never adds up to going the wrong way
            this.yawStep = ((this.rand.nextDouble() * 2 - 1) * max - this.yaw) / this.ticksLeft;
            this.pitchStep = (this.rand.nextDouble() * 2 - 1) * max / this.ticksLeft;
        }
        if (this.ticksLeft > 0) {
            this.yaw += this.yawStep;
        }
    }

    /**
     * @param rotation Where to look to walk somewhere. The yaw is always the exact direction, but the pitch is wherever we
     *                 were already looking, so that only gets what moved this tick
     * @return Where the hand puts it
     */
    public Rotation apply(Rotation rotation) {
        return rotation.add(new Rotation((float) this.yaw, this.ticksLeft > 0 ? (float) this.pitchStep : 0));
    }
}
