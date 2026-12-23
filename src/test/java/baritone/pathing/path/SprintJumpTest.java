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

package baritone.pathing.path;

import org.junit.Test;

import static org.junit.Assert.*;

public class SprintJumpTest {

    // steady state ground sprint: v = (v + 0.13 * 0.98) * 0.546
    private static final double ACCEL = 0.13 * 0.98, SPRINT = ACCEL * SprintJump.GROUND_FRICTION / (1 - SprintJump.GROUND_FRICTION);

    private static boolean shouldJump(double... floors) {
        return new SprintJump(floors, 1, ACCEL).shouldJump(0, SPRINT);
    }

    @Test
    public void flatGround() {
        assertTrue(shouldJump(0, 0, 0, 0, 0, 0));
        assertFalse(shouldJump(0, 0, 0)); // lands past the runway
        assertTrue(new SprintJump(new double[]{0, 0, 0, 0, 0}, Math.sqrt(2), ACCEL).shouldJump(0, SPRINT));
    }

    @Test
    public void stepsAndHills() {
        assertTrue(shouldJump(0, 0, 1, 1, 1, 1));
        assertFalse(shouldJump(0, 0, 1, 2, 2, 2)); // two steps in a row is a wall
        assertFalse(shouldJump(0, -2, -2, -2, -2, -2, -2)); // 1.25 up then 2 down is past the 3 block safe fall
    }

    @Test
    public void sprintsWhenAFullJumpDoesNotFit() {
        assertFalse(shouldJump(0, 0, 0, 0, 1, 1, 1, 1, 1, 1)); // clips the face of the step
        assertFalse(shouldJump(0, 0, -1, -1, -2, -2, -2, -2)); // flies over the first step of the hill and down the second
    }
}
