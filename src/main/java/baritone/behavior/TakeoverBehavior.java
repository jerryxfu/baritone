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

package baritone.behavior;

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.Settings;
import baritone.api.event.events.TickEvent;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Helper;
import baritone.api.utils.Rotation;
import baritone.utils.accessor.IKeyMapping;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

/**
 * Pauses whatever we're doing, either because of the pause command or because the player wants the controls. Until we
 * actually let go, the player's own clicks are ignored: the server still thinks we're looking somewhere else.
 *
 * @see Settings#pauseOnInput
 */
public final class TakeoverBehavior extends Behavior implements IBaritoneProcess, Helper {

    /**
     * How many ticks apart sneak and jump can be pressed to still count as pressing them together
     */
    private static final int TOGETHER_TICKS = 5;

    /**
     * How far we slide after letting go of the keys, in multiples of the current speed
     */
    private static final double SLIDE = 1.3;

    /**
     * How many ticks to wait before showing the countdown, so that it doesn't show up between two clicks
     */
    private static final int TICKS_BEFORE_COUNTDOWN = 5;

    /**
     * How often to show the same message again, before the game starts fading it out
     */
    private static final int MESSAGE_TICKS = 20;

    private final Key forward, back, left, right, jump, sneak, attack, use, inventory;
    private final Key[] keys;

    /**
     * Whether we should be paused
     */
    private boolean paused;

    /**
     * Whether only the resume command gets us going again
     */
    private boolean untilResumed;

    /**
     * Whether we let go of everything since {@link #paused}, which has to wait until it's safe
     */
    private boolean letGo;

    /**
     * Whether we also came to a stop since {@link #letGo}. From then on the player moves, not us
     */
    private boolean stopped;

    /**
     * Where we were when we let go
     */
    private BetterBlockPos pausedAt;

    private int ticksIdle;
    private int ticksSinceJump = TOGETHER_TICKS + 1;
    private boolean screenWasOpen;
    private Rotation lastCamera;
    private int lastSlot;

    private String lastMessage;
    private int ticksSinceMessage;

    /**
     * Whether to open the inventory as soon as the player has the controls
     */
    private boolean openInventory;

    public TakeoverBehavior(Baritone baritone) {
        super(baritone);
        final Options options = ctx.minecraft().options;
        this.keys = new Key[]{
                this.forward = new Key(options.keyUp),
                this.back = new Key(options.keyDown),
                this.left = new Key(options.keyLeft),
                this.right = new Key(options.keyRight),
                this.jump = new Key(options.keyJump),
                this.sneak = new Key(options.keyShift),
                this.attack = new Key(options.keyAttack),
                this.use = new Key(options.keyUse),
                this.inventory = new Key(options.keyInventory)
        };
    }

    /**
     * Pauses until {@link #resume()}, no matter what the player does
     */
    public void pause() {
        this.paused = true;
        this.untilResumed = true;
    }

    public void resume() {
        // we could be anywhere by now, so don't walk back to the old path
        if (this.letGo && ctx.player() != null && !ctx.playerFeet().equals(this.pausedAt)) {
            baritone.getPathingBehavior().cancelSegmentIfSafe();
        }
        this.onLostControl();
    }

    public boolean isPaused() {
        return this.paused;
    }

    public boolean isPausedUntilResumed() {
        return this.untilResumed;
    }

    /**
     * There's no point in waiting for the player to let go if they just told us to do something
     */
    public void onTaskStarted() {
        if (this.paused && !this.untilResumed) {
            this.onLostControl();
        }
    }

    /**
     * @return Whether the player's clicks have to be ignored, because we're still busy or still turning to their camera
     */
    public boolean isHoldingControls() {
        return isEnabled() && (isWorking() || baritone.getPathingBehavior().isPathing() || isHandingOver());
    }

    /**
     * @return Whether we stopped, but the player's movement keys would still take them somewhere unexpected
     */
    public boolean isHandingOver() {
        return isEnabled() && !isWorking() && (baritone.getLookBehavior().isSilent() || isSlidingOffEdge());
    }

    /**
     * @return Whether we stopped, but would slide off an edge without sneaking
     */
    public boolean isSlidingOffEdge() {
        final LocalPlayer player = ctx.player();
        if (!this.letGo || this.stopped || !player.onGround() || player.getAbilities().flying) {
            return false;
        }
        final Vec3 motion = player.getDeltaMovement();
        return motion.horizontalDistance() > 0.01
                && ctx.world().noCollision(player, player.getBoundingBox().move(motion.x * SLIDE, -0.6, motion.z * SLIDE));
    }

    /**
     * Elytra flight can't be let go of halfway, and only the primary baritone has a player at the keyboard
     */
    private boolean isEnabled() {
        return Baritone.settings().pauseOnInput.value
                && baritone == BaritoneAPI.getProvider().getPrimaryBaritone()
                && !baritone.getElytraProcess().isActive();
    }

    private boolean isWorking() {
        return !this.letGo && baritone.getPathingControlManager().isWorking();
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() == TickEvent.Type.OUT) {
            return;
        }
        boolean moving = this.forward.poll() | this.back.poll() | this.left.poll() | this.right.poll();
        boolean clicking = this.attack.poll() | this.use.poll();
        boolean jumping = this.jump.poll();
        boolean sneaking = this.sneak.poll();
        boolean opening = this.inventory.poll();

        final Screen screen = ctx.minecraft().gui.screen();
        // the server can tell when we walk around with one of these open. not right away, a chest that we just opened
        // ourselves is the end of what we were doing
        final boolean container = screen instanceof AbstractContainerScreen && this.screenWasOpen;
        if (screen != null || this.screenWasOpen) {
            // keys that were already held get pressed again when the screen closes
            moving = clicking = jumping = sneaking = opening = false;
        }
        this.screenWasOpen = screen != null;
        final boolean active = this.updateActivity() || screen != null || moving || clicking || jumping || sneaking || opening;
        this.ticksSinceJump = jumping ? 0 : this.ticksSinceJump + 1;

        if (this.letGo && !baritone.getLookBehavior().isSilent() && !isSlidingOffEdge()) {
            this.stopped = true;
        }

        if (!isEnabled()) {
            this.openInventory = false;
            return;
        }

        final boolean together = jumping && this.sneak.isDown() || sneaking && (this.jump.isDown() || this.ticksSinceJump <= TOGETHER_TICKS);
        if (together && (this.paused || isWorking())) {
            baritone.getCommandManager().execute("stop");
            this.show("Stopped", ChatFormatting.RED);
        } else if (!this.paused && isWorking() && (moving || clicking || jumping || opening || container)) {
            this.paused = true;
        }

        if (isHoldingControls()) {
            // this press only got us to stop. it has to be let go of before it does what it normally does
            this.attack.release();
            this.use.release();
            this.jump.release();
            if (this.inventory.release()) {
                this.openInventory = true;
            }
        } else if (this.openInventory) {
            this.openInventory = false;
            this.inventory.click();
        }

        if (this.letGo && !this.untilResumed) {
            this.ticksIdle = active || isHandingOver() ? 0 : this.ticksIdle + 1;
            final double delay = Baritone.settings().resumeAfterSeconds.value;
            if (delay >= 0 && this.ticksIdle >= delay * 20) {
                this.resume();
                this.show("Resumed", ChatFormatting.GREEN);
                logDirect("Resumed", ChatFormatting.GREEN);
            }
        }
        this.ticksSinceMessage++;
        if (this.paused && !this.untilResumed) {
            this.showStatus();
        }
    }

    @Override
    public void onPostTick(TickEvent event) {
        for (Key key : this.keys) {
            key.onPostTick();
        }
    }

    /**
     * @return Whether the player is doing something that isn't a key press
     */
    private boolean updateActivity() {
        final LocalPlayer player = ctx.player();
        final Rotation camera = new Rotation(player.getYRot(), player.getXRot());
        final int slot = player.getInventory().getSelectedSlot();
        boolean active = player.isUsingItem() || slot != this.lastSlot || this.lastCamera == null
                || camera.getYaw() != this.lastCamera.getYaw() || camera.getPitch() != this.lastCamera.getPitch();
        this.lastCamera = camera;
        this.lastSlot = slot;
        for (Key key : this.keys) {
            active |= key.isDown();
        }
        return active;
    }

    private void showStatus() {
        final double delay = Baritone.settings().resumeAfterSeconds.value;
        if (!this.letGo) {
            this.show("Pausing...", ChatFormatting.GRAY);
        } else if (delay < 0) {
            this.show("Paused, say " + Baritone.settings().prefix.value + "resume to continue", ChatFormatting.YELLOW);
        } else if (this.ticksIdle < TICKS_BEFORE_COUNTDOWN) {
            this.show("Paused, you have control", ChatFormatting.YELLOW);
        } else {
            this.show("Resuming in " + (int) Math.ceil(delay - this.ticksIdle / 20D) + "...", ChatFormatting.AQUA);
        }
    }

    private void show(String message, ChatFormatting color) {
        if (!message.equals(this.lastMessage) || this.ticksSinceMessage >= MESSAGE_TICKS) {
            this.lastMessage = message;
            this.ticksSinceMessage = 0;
            ctx.minecraft().gui.hud.setOverlayMessage(Component.literal(message).withStyle(color), false);
        }
    }

    @Override
    public boolean isActive() {
        return this.paused;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (!this.letGo && !this.untilResumed && !isStanding()) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        baritone.getInputOverrideHandler().clearAllKeys();
        if (!this.letGo && isSafeToCancel) {
            this.letGo = true;
            this.pausedAt = ctx.playerFeet();
            this.ticksIdle = 0;
            if (!this.untilResumed) {
                logDirect("Paused, you have control", ChatFormatting.YELLOW);
            }
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private boolean isStanding() {
        final LocalPlayer player = ctx.player();
        return player.onGround() || player.isInWater() || player.isInLava() || player.onClimbable()
                || player.isPassenger() || player.getAbilities().flying;
    }

    @Override
    public boolean isTemporary() {
        return true;
    }

    @Override
    public void onLostControl() {
        if (this.paused && !this.untilResumed) {
            this.show("", ChatFormatting.RESET); // don't keep saying that we're paused
        }
        this.paused = false;
        this.untilResumed = false;
        this.letGo = false;
        this.stopped = false;
    }

    @Override
    public double priority() {
        return 10; // nothing gets to keep going while we're paused
    }

    @Override
    public String displayName0() {
        return this.untilResumed ? "Paused" : "Paused, player has control";
    }

    private static final class Key {

        private final KeyMapping mapping;
        private boolean wasDown;
        private int clicks;

        private Key(KeyMapping mapping) {
            this.mapping = mapping;
        }

        /**
         * @return Whether the key was pressed since the last tick, even if it's already up again
         */
        private boolean poll() {
            final boolean pressed = !this.wasDown && (this.isDown() || this.accessor().getClickCount() > this.clicks);
            this.wasDown = this.isDown();
            return pressed;
        }

        private void onPostTick() {
            this.clicks = this.accessor().getClickCount();
        }

        private boolean isDown() {
            return this.mapping.isDown();
        }

        /**
         * Makes the game forget about the key until it's pressed again
         *
         * @return Whether it was pressed
         */
        private boolean release() {
            final boolean clicked = this.accessor().getClickCount() > 0;
            this.accessor().setClickCount(0);
            this.mapping.setDown(false);
            return clicked;
        }

        private void click() {
            this.accessor().setClickCount(1);
        }

        private IKeyMapping accessor() {
            return (IKeyMapping) (Object) this.mapping;
        }
    }
}
