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
import baritone.api.Settings;
import baritone.api.behavior.ILookBehavior;
import baritone.api.behavior.look.IAimProcessor;
import baritone.api.behavior.look.ITickableAimProcessor;
import baritone.api.event.events.*;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.RayTraceUtils;
import baritone.api.utils.Rotation;
import baritone.api.utils.input.Input;
import baritone.behavior.look.ForkableRandom;
import baritone.behavior.look.HandMovement;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.function.Supplier;

public final class LookBehavior extends Behavior implements ILookBehavior {

    /**
     * How long we walk backwards before turning around. Most of the time it's only to slow down or to go back a little
     */
    private static final int TICKS_BEFORE_TURNING_AROUND = 6;

    /**
     * How long we keep looking up or down after breaking or placing something, because the next block is often right there
     */
    private static final int TICKS_BEFORE_LEVELING = 10;

    /**
     * The current look target, may be {@code null}.
     */
    private Target target;

    /**
     * What we're turning to for {@link #target}. {@code null} if we didn't turn this tick.
     */
    private Rotation aim;

    /**
     * How far towards {@link #aim} we got this tick, see {@link Settings#maxTurnPerTick}. Just like with a real mouse the
     * turn comes first, so everything after it in the same tick (clicks, movement and the packet) uses this.
     */
    private Rotation turned;

    /**
     * The yaw that the movement keys are meant for. We might not be facing that way yet, see {@link #getMoveOffset}
     */
    private float moveYaw;

    /**
     * @see #canMove
     */
    private boolean faceFirst;

    /**
     * Whether that's behind us, and for how many ticks it was
     */
    private boolean behind;
    private int ticksBehind;

    private boolean interacting;
    private int ticksSinceInteract;

    /**
     * How many degrees we turned last tick, and so far this tick
     */
    private double lastTurn, thisTurn;

    /**
     * Whether we're just walking, so not breaking or placing something and not in the air
     */
    private boolean walking;

    private final HandMovement hand = new HandMovement();

    /**
     * Whether the server thinks we're looking somewhere other than where the camera is
     */
    private boolean silent;

    /**
     * The rotation known to the server. Returned by {@link #getEffectiveRotation()} for use in {@link IPlayerContext}.
     */
    private Rotation serverRotation;

    /**
     * The last player rotation. Used to restore the player's angle when using free look.
     *
     * @see Settings#freeLook
     */
    private Rotation prevRotation;

    private final AimProcessor processor;

    private final Deque<Float> smoothYawBuffer;
    private final Deque<Float> smoothPitchBuffer;

    public LookBehavior(Baritone baritone) {
        super(baritone);
        this.processor = new AimProcessor(baritone.getPlayerContext());
        this.smoothYawBuffer = new ArrayDeque<>();
        this.smoothPitchBuffer = new ArrayDeque<>();
    }

    @Override
    public void updateTarget(Rotation rotation, boolean blockInteract) {
        this.updateTarget(rotation, blockInteract, false);
    }

    /**
     * @param faceFirst Whether the movement keys have to wait until we're facing the right way
     */
    public void updateTarget(Rotation rotation, boolean blockInteract, boolean faceFirst) {
        this.faceFirst = faceFirst;
        this.target = new Target(rotation, Target.Mode.resolve(ctx, blockInteract));
        this.moveYaw = rotation.getYaw();
        this.interacting = blockInteract;
        this.behind = false;
        if (!blockInteract && !ctx.player().isFallFlying()) {
            final Rotation facing = this.getLastFacing();
            if (rotation.getPitch() == facing.getPitch()) {
                rotation = rotation.withPitch(this.level(facing.getPitch()));
            }
            this.behind = !ctx.player().isInWater() && Math.abs(Rotation.normalizeYaw(this.moveYaw - facing.getYaw())) > 90;
            if (this.behind && !faceFirst && this.ticksBehind < TICKS_BEFORE_TURNING_AROUND) {
                rotation = new Rotation(facing.getYaw(), rotation.getPitch());
            }
        }
        this.walking = !blockInteract && ctx.player().onGround() && !baritone.getInputOverrideHandler().isInputForcedDown(Input.JUMP);
        if (this.walking) {
            rotation = this.hand.apply(rotation);
        }
        this.turnTo(this.target.mode == Target.Mode.NONE ? null : this.processor.peekRotation(rotation));
    }

    private void turnTo(Rotation aim) {
        this.aim = aim;
        this.turned = aim == null ? null : this.processor.limitTurn(aim, this.lastTurn);
        this.thisTurn = aim == null ? 0 : this.processor.angleTo(this.turned);
    }

    /**
     * Once nothing wants us to look anywhere anymore, the server still has to see us turn back to the camera
     */
    public void returnToCamera() {
        if (this.target == null && this.silent) {
            final Rotation camera = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
            this.target = new Target(camera, Target.Mode.SERVER);
            this.turnTo(camera);
        }
    }

    /**
     * @return Whether the server thinks we're looking somewhere other than where the camera is
     */
    public boolean isSilent() {
        return this.silent;
    }

    /**
     * The target usually doesn't care about the pitch, so once we're done looking at something we can look ahead again
     */
    private float level(float pitch) {
        final float excess = pitch > 10 ? pitch - 10 : Math.min(pitch + 20, 0);
        if (excess == 0 || this.ticksSinceInteract < TICKS_BEFORE_LEVELING) {
            return pitch;
        }
        return pitch - Math.copySign(Math.min(Math.abs(excess), Math.max(1, Math.abs(excess) * 0.2F)), excess);
    }

    /**
     * @return Whether we can already move, even if that means walking sideways or backwards at first
     */
    public boolean canMove() {
        return this.turned == null || !this.faceFirst || this.isFacing();
    }

    /**
     * @return Whether we're facing the way that the movement keys are meant for, give or take a small hand movement
     */
    public boolean isFacing() {
        return Math.abs(this.getMoveOffset()) < 2;
    }

    /**
     * @return How far to the right of where we're facing the movement keys are supposed to take us, in degrees
     */
    public float getMoveOffset() {
        return this.turned == null ? 0 : Rotation.normalizeYaw(this.moveYaw - this.turned.getYaw());
    }

    /**
     * @return Whether a click right now hits what we're turning to, and not something that we're only turning past
     */
    public boolean isClickOnTarget() {
        if (this.turned == null || (this.turned.getYaw() == this.aim.getYaw() && this.turned.getPitch() == this.aim.getPitch())) {
            return true;
        }
        final double reach = ctx.playerController().getBlockReachDistance();
        return RayTraceUtils.rayTraceTowards(ctx.player(), this.turned, reach) instanceof BlockHitResult now
                && RayTraceUtils.rayTraceTowards(ctx.player(), this.aim, reach) instanceof BlockHitResult then
                && now.getType() == HitResult.Type.BLOCK && then.getType() == HitResult.Type.BLOCK
                && now.getBlockPos().equals(then.getBlockPos()) && now.getDirection() == then.getDirection();
    }

    /**
     * Every click has to go through here, so that the player is facing where we turned to during the click, and so that
     * it's also what gets sent this tick. The server gets to see both, and in vanilla they're always the same.
     *
     * @param click The click
     * @return The result of the click
     */
    public <T> T click(Supplier<T> click) {
        final Rotation facing = ctx.playerRotations();
        if (this.target == null) {
            // nothing wants us to turn, so stay where we are
            this.target = new Target(facing, Target.Mode.resolve(ctx, true));
            this.moveYaw = facing.getYaw();
            this.faceFirst = false;
            this.aim = facing;
            this.turned = facing;
        }
        final Rotation original = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
        ctx.player().setYRot(facing.getYaw());
        ctx.player().setXRot(facing.getPitch());
        try {
            return click.get();
        } finally {
            ctx.player().setYRot(original.getYaw());
            ctx.player().setXRot(original.getPitch());
        }
    }

    @Override
    public IAimProcessor getAimProcessor() {
        return this.processor;
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() == TickEvent.Type.IN) {
            this.processor.tick();
            this.lastTurn = this.thisTurn;
            this.thisTurn = 0;
            this.hand.tick(this.walking);
            this.walking = false;
            this.ticksBehind = this.behind ? this.ticksBehind + 1 : 0;
            this.behind = false;
            this.ticksSinceInteract = this.interacting ? 0 : this.ticksSinceInteract + 1;
            this.interacting = false;
        }
    }

    @Override
    public void onPlayerUpdate(PlayerUpdateEvent event) {

        if (this.target == null) {
            return;
        }

        switch (event.getState()) {
            case PRE: {
                if (this.target.mode == Target.Mode.NONE) {
                    // Just return for PRE, we still want to set target to null on POST
                    return;
                }

                this.prevRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                ctx.player().setYRot(this.turned.getYaw());
                ctx.player().setXRot(this.turned.getPitch());
                break;
            }
            case POST: {
                // Reset the player's rotations back to their original values
                if (this.prevRotation != null) {
                    this.smoothYawBuffer.addLast(this.target.rotation.getYaw());
                    while (this.smoothYawBuffer.size() > Baritone.settings().smoothLookTicks.value) {
                        this.smoothYawBuffer.removeFirst();
                    }
                    this.smoothPitchBuffer.addLast(this.target.rotation.getPitch());
                    while (this.smoothPitchBuffer.size() > Baritone.settings().smoothLookTicks.value) {
                        this.smoothPitchBuffer.removeFirst();
                    }
                    this.silent = false;
                    if (this.target.mode == Target.Mode.SERVER) {
                        this.restoreCamera();
                        this.silent = this.turned.getYaw() != ctx.player().getYRot() || this.turned.getPitch() != ctx.player().getXRot();
                    } else if (ctx.player().isFallFlying() ? Baritone.settings().elytraSmoothLook.value : Baritone.settings().smoothLook.value) {
                        ctx.player().setYRot((float) this.smoothYawBuffer.stream().mapToDouble(d -> d).average().orElse(this.prevRotation.getYaw()));
                        if (ctx.player().isFallFlying()) {
                            ctx.player().setXRot((float) this.smoothPitchBuffer.stream().mapToDouble(d -> d).average().orElse(this.prevRotation.getPitch()));
                        }
                    }
                    //ctx.player().xRotO = prevRotation.getPitch();
                    //ctx.player().yRotO = prevRotation.getYaw();
                    this.prevRotation = null;
                }
                // The target is done being used for this game tick, so it can be invalidated
                this.target = null;
                this.aim = null;
                this.turned = null;
                break;
            }
            default:
                break;
        }
    }

    /**
     * Puts the camera back after we silently turned. Once we stop turning the server sees us go back to the camera, and
     * by then we could have gone around in circles any number of times. So if it's more than half a turn away, count the
     * camera's yaw from the closest full turn instead. That looks the same, and going back is never the long way around.
     */
    private void restoreCamera() {
        float yaw = this.prevRotation.getYaw();
        if (Math.abs(this.turned.getYaw() - yaw) > 180) {
            yaw = this.processor.turnYaw(this.turned.getYaw(), yaw);
            // these trail behind the camera, and would go through all of those turns to catch up
            final float moved = yaw - this.prevRotation.getYaw();
            ctx.player().yRotO += moved;
            ctx.player().yBob += moved;
            ctx.player().yBobO += moved;
        }
        ctx.player().setYRot(yaw);
        ctx.player().setXRot(this.prevRotation.getPitch());
    }

    @Override
    public void onSendPacket(PacketEvent event) {
        if (!(event.getPacket() instanceof ServerboundMovePlayerPacket)) {
            return;
        }

        final ServerboundMovePlayerPacket packet = (ServerboundMovePlayerPacket) event.getPacket();
        if (packet instanceof ServerboundMovePlayerPacket.Rot || packet instanceof ServerboundMovePlayerPacket.PosRot) {
            this.serverRotation = new Rotation(packet.getYRot(0.0f), packet.getXRot(0.0f));
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        this.serverRotation = null;
        this.silent = false;
        this.target = null;
        this.turnTo(null);
    }

    public void pig() {
        if (this.target != null) {
            ctx.player().setYRot(this.getMoveRotation().getYaw());
        }
    }

    private Rotation getMoveRotation() {
        // without antiCheatCompatibility we can move in a direction without turning to it
        return this.turned != null ? this.turned : this.processor.peekRotation(this.target.rotation);
    }

    public Optional<Rotation> getEffectiveRotation() {
        if (this.turned != null) {
            return Optional.of(this.turned);
        }
        return this.getLastRotation();
    }

    /**
     * @return Where we were facing before we turned this tick, even if we already did
     */
    public Rotation getLastFacing() {
        return this.getLastRotation().orElseGet(() -> new Rotation(ctx.player().getYRot(), ctx.player().getXRot()));
    }

    /**
     * The rotation from before we turned this tick
     */
    private Optional<Rotation> getLastRotation() {
        if (Baritone.settings().freeLook.value) {
            return Optional.ofNullable(this.serverRotation);
        }
        // If freeLook isn't on, just defer to the player's actual rotations
        return Optional.empty();
    }

    @Override
    public void onPlayerRotationMove(RotationMoveEvent event) {
        if (this.target != null) {
            final Rotation actual = this.getMoveRotation();
            event.setYaw(actual.getYaw());
            event.setPitch(actual.getPitch());
        }
    }

    private final class AimProcessor extends AbstractAimProcessor {

        public AimProcessor(final IPlayerContext ctx) {
            super(ctx);
        }

        @Override
        protected Rotation getPrevRotation() {
            // Not ctx.playerRotations(), because if we already turned this tick then a new target replaces that turn
            return getLastFacing();
        }

        @Override
        protected float nudgeToLevel(float pitch) {
            return pitch; // see updateTarget
        }
    }

    private static abstract class AbstractAimProcessor implements ITickableAimProcessor {

        protected final IPlayerContext ctx;
        private final ForkableRandom rand;
        private double randomYawOffset;

        public AbstractAimProcessor(IPlayerContext ctx) {
            this.ctx = ctx;
            this.rand = new ForkableRandom();
        }

        private AbstractAimProcessor(final AbstractAimProcessor source) {
            this.ctx = source.ctx;
            this.rand = source.rand.fork();
            this.randomYawOffset = source.randomYawOffset;
        }

        @Override
        public final Rotation peekRotation(final Rotation rotation) {
            final Rotation prev = this.getPrevRotation();

            float desiredYaw = rotation.getYaw();
            float desiredPitch = rotation.getPitch();

            // In other words, the target doesn't care about the pitch, so it used playerRotations().getPitch()
            // and it's safe to adjust it to a normal level
            if (desiredPitch == prev.getPitch()) {
                desiredPitch = nudgeToLevel(desiredPitch);
            }

            desiredYaw += this.randomYawOffset;

            return new Rotation(
                    this.turnYaw(prev.getYaw(), desiredYaw),
                    this.calculateMouseMove(prev.getPitch(), desiredPitch)
            ).clamp();
        }

        @Override
        public final void tick() {
            // randomLooking113
            double random = this.rand.nextDouble() - 0.5;
            if (Math.abs(random) < 0.1) {
                random *= 4;
            }
            this.randomYawOffset = random * Baritone.settings().randomLooking113.value;
        }

        @Override
        public final void advance(int ticks) {
            for (int i = 0; i < ticks; i++) {
                this.tick();
            }
        }

        @Override
        public Rotation nextRotation(final Rotation rotation) {
            final Rotation actual = this.peekRotation(rotation);
            this.tick();
            return actual;
        }

        @Override
        public final ITickableAimProcessor fork() {
            return new AbstractAimProcessor(this) {

                private Rotation prev = AbstractAimProcessor.this.getPrevRotation();

                @Override
                public Rotation nextRotation(final Rotation rotation) {
                    return (this.prev = super.nextRotation(rotation));
                }

                @Override
                protected Rotation getPrevRotation() {
                    return this.prev;
                }
            };
        }

        protected abstract Rotation getPrevRotation();

        /**
         * Nudges the player's pitch to a regular level. (Between {@code -20} and {@code 10}, increments are by {@code 1})
         */
        protected float nudgeToLevel(float pitch) {
            if (pitch < -20) {
                return pitch + 1;
            } else if (pitch > 10) {
                return pitch - 1;
            }
            return pitch;
        }

        protected final double angleTo(Rotation rotation) {
            final Rotation prev = this.getPrevRotation();
            return Math.hypot(rotation.getYaw() - prev.getYaw(), rotation.getPitch() - prev.getPitch());
        }

        /**
         * @return How far we get this tick when turning to the given rotation, after turning that much last tick
         */
        protected final Rotation limitTurn(Rotation aim, double lastTurn) {
            final Rotation prev = this.getPrevRotation();
            double max = Baritone.settings().maxTurnPerTick.value;
            final double acceleration = Baritone.settings().turnAcceleration.value;
            if (acceleration > 0) {
                max = max > 0 ? Math.min(max, lastTurn + acceleration) : lastTurn + acceleration;
            }
            final float yaw = aim.getYaw() - prev.getYaw();
            final float pitch = aim.getPitch() - prev.getPitch();
            final double angle = this.angleTo(aim);
            if (max <= 0 || angle <= max || ctx.player().isFallFlying()) {
                return aim;
            }
            final float part = (float) (max / angle);
            return new Rotation(
                    this.calculateMouseMove(prev.getYaw(), prev.getYaw() + yaw * part),
                    this.calculateMouseMove(prev.getPitch(), prev.getPitch() + pitch * part)
            ).clamp();
        }

        /**
         * Turns the short way around, in whole mouse movements
         */
        protected final float turnYaw(float current, float target) {
            return this.calculateMouseMove(current, current + Rotation.normalizeYaw(target - current));
        }

        private float calculateMouseMove(float current, float target) {
            final float delta = target - current;
            final double deltaPx = angleToMouse(delta); // yes, even the mouse movements use double
            return current + mouseToAngle(deltaPx);
        }

        private double angleToMouse(float angleDelta) {
            final float minAngleChange = mouseToAngle(1);
            return Math.round(angleDelta / minAngleChange);
        }

        private float mouseToAngle(double mouseDelta) {
            // casting float literals to double gets us the precise values used by mc
            final double f = ctx.minecraft().options.sensitivity().get() * (double) 0.6f + (double) 0.2f;
            return (float) (mouseDelta * f * f * f * 8.0d) * 0.15f; // yes, one double and one float scaling factor
        }
    }

    private static class Target {

        public final Rotation rotation;
        public final Mode mode;

        public Target(Rotation rotation, Mode mode) {
            this.rotation = rotation;
            this.mode = mode;
        }

        enum Mode {
            /**
             * Rotation will be set client-side and is visual to the player
             */
            CLIENT,

            /**
             * Rotation will be set server-side and is silent to the player
             */
            SERVER,

            /**
             * Rotation will remain unaffected on both the client and server
             */
            NONE;

            static Mode resolve(IPlayerContext ctx, boolean blockInteract) {
                final Settings settings = Baritone.settings();
                final boolean antiCheat = settings.antiCheatCompatibility.value;
                final boolean blockFreeLook = settings.blockFreeLook.value;

                if (ctx.player().isFallFlying()) {
                    // always need to set angles while flying
                    return settings.elytraFreeLook.value ? SERVER : CLIENT;
                } else if (settings.allowSwimming.value && ctx.player().isSwimming()) {
                    // same idea as fall flying: pitch is what actually steers you up and down while
                    // swimming, so the angles always need to be set. SERVER restores the free look camera
                    // afterwards, so the user's view stays put either way.
                    // unless we're mining: the crosshair has to actually be on the block or objectMouseOver
                    // never sees it and we swim in place clicking at the user's view forever. same rule as
                    // the freeLook branch below
                    if (blockInteract && !blockFreeLook) {
                        return CLIENT;
                    }
                    return settings.freeLook.value ? SERVER : CLIENT;
                } else if (settings.freeLook.value) {
                    // Regardless of if antiCheatCompatibility is enabled, if a blockInteract is requested then the player
                    // rotation needs to be set somehow, otherwise Baritone will halt since objectMouseOver() will just be
                    // whatever the player is mousing over visually. Let's just settle for setting it silently.
                    if (blockInteract) {
                        return blockFreeLook ? SERVER : CLIENT;
                    }
                    return antiCheat ? SERVER : NONE;
                }

                // all freeLook settings are disabled so set the angles
                return CLIENT;
            }
        }
    }
}
