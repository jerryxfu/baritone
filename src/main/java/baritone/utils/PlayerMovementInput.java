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

package baritone.utils;

import baritone.api.utils.input.Input;
import baritone.behavior.LookBehavior;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec2;

public class PlayerMovementInput extends ClientInput {

    private final InputOverrideHandler handler;

    PlayerMovementInput(InputOverrideHandler handler) {
        this.handler = handler;
    }

    @Override
    public void tick() {
        int forward = 0;
        int right = 0;
        if (handler.isInputForcedDown(Input.MOVE_FORWARD)) {
            forward++;
        }
        if (handler.isInputForcedDown(Input.MOVE_BACK)) {
            forward--;
        }
        if (handler.isInputForcedDown(Input.MOVE_RIGHT)) {
            right++;
        }
        if (handler.isInputForcedDown(Input.MOVE_LEFT)) {
            right--;
        }

        LookBehavior look = handler.getLookBehavior();
        if (!look.canMove()) {
            forward = right = 0;
        } else if (forward != 0 || right != 0) {
            // the keys are chosen for where we're turning to. until we're facing that way, press the ones that take us
            // there from where we're facing now, like anyone would
            double direction = Math.round((Math.toDegrees(Math.atan2(right, forward)) + look.getMoveOffset()) / 45) * (Math.PI / 4);
            forward = (int) Math.round(Math.cos(direction));
            right = (int) Math.round(Math.sin(direction));
        }

        // sprinting gives a jump a boost in the direction we're facing, so that has to be the right one.
        // off the ground it isn't a jump, it's swimming or climbing or gliding
        LocalPlayer player = handler.ctx.player();
        boolean jumping = handler.isInputForcedDown(Input.JUMP)
                && (look.isFacing() || !player.isSprinting() && look.canMove() || !player.onGround()); // oppa gangnam style

        boolean sneaking = handler.isInputForcedDown(Input.SNEAK);
        boolean sprinting = handler.isInputForcedDown(Input.SPRINT);

        // normalized like KeyboardInput, otherwise sneaking diagonally is sqrt(2) times too fast
        this.moveVector = new Vec2(-right, forward).normalized();

        this.keyPresses = new net.minecraft.world.entity.player.Input(forward > 0, forward < 0, right < 0, right > 0, jumping, sneaking, sprinting);
    }
}
