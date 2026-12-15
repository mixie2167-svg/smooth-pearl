package dev.smoothpearl;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Holds the camera offset that makes a pearl teleport glide instead of snap.
 *
 * On teleport the real player moves instantly. We keep the camera at the old
 * spot by storing offset = (old camera pos - new camera pos), then shrink that
 * offset to zero over a short, eased duration. CameraMixin adds the offset on
 * top of the camera position every frame.
 */
public final class PearlGlide {
    // ---- Tweak these ----
    /** How long after throwing a pearl a teleport still counts as "the pearl". */
    private static final long PEARL_WINDOW_NANOS = 20_000_000_000L;
    /** Ignore tiny server corrections. */
    private static final double MIN_DISTANCE = 1.5;
    private static final double MAX_DISTANCE = 512.0;
    /** Glide time = clamp(BASE + distance * PER_BLOCK, MIN, MAX) in milliseconds. */
    private static final double BASE_MS = 200.0;
    private static final double PER_BLOCK_MS = 10.0;
    private static final double MIN_MS = 250.0;
    private static final double MAX_MS = 700.0;
    /** How far the camera stays away from a block it would otherwise pass through. */
    private static final double WALL_MARGIN = 0.35;
    // ---------------------

    private static boolean pearlThrown;
    private static long thrownAtNanos;

    private static Vec3 pendingBefore;

    private static Vec3 startOffset = Vec3.ZERO;
    private static long startNanos;
    private static long durationNanos;

    // "Forget this chunk" messages that arrived during a glide. The server sends
    // them the moment you teleport, which would make the terrain around your
    // starting spot vanish while the camera is still there. We hold them back
    // until the glide is over, then apply them.
    private record DeferredForget(ClientPacketListener listener, ClientboundForgetLevelChunkPacket packet) {}
    private static final List<DeferredForget> deferred = new ArrayList<>();
    private static boolean replaying;

    private PearlGlide() {}

    public static boolean isGliding() {
        if (startOffset == Vec3.ZERO) return false;
        return System.nanoTime() - startNanos < durationNanos;
    }

    /** True if this chunk-forget message should be held back (main thread only). */
    public static boolean shouldDeferForget() {
        return !replaying && isGliding() && Minecraft.getInstance().isSameThread();
    }

    public static void deferForget(ClientPacketListener listener, ClientboundForgetLevelChunkPacket packet) {
        deferred.add(new DeferredForget(listener, packet));
    }

    /** Applies held-back chunk-forget messages once the glide has finished. */
    public static void flushDeferred() {
        if (deferred.isEmpty() || isGliding()) return;
        List<DeferredForget> copy = new ArrayList<>(deferred);
        deferred.clear();
        replaying = true;
        try {
            for (DeferredForget d : copy) {
                try {
                    d.listener().handleForgetLevelChunk(d.packet());
                } catch (Exception ignored) {
                    // connection may have closed; nothing to do
                }
            }
        } finally {
            replaying = false;
        }
    }

    public static void onPearlThrown() {
        pearlThrown = true;
        thrownAtNanos = System.nanoTime();
    }

    public static void reset() {
        deferred.clear();
        pearlThrown = false;
        pendingBefore = null;
        startOffset = Vec3.ZERO;
    }

    /** Called at the start of the position packet handler (main thread only). */
    public static void beforeTeleport() {
        Minecraft mc = Minecraft.getInstance();
        // The packet handler runs once on the network thread before being
        // re-queued onto the main thread; only the main-thread pass counts.
        if (!mc.isSameThread()) return;
        LocalPlayer player = mc.player;
        if (player == null) {
            pendingBefore = null;
            return;
        }
        // Include any glide still in progress so back-to-back pearls chain smoothly.
        pendingBefore = player.getEyePosition().add(currentOffset());
    }

    /** Called at the end of the position packet handler. */
    public static void afterTeleport() {
        Vec3 before = pendingBefore;
        pendingBefore = null;
        if (before == null || !pearlThrown) return;

        if (System.nanoTime() - thrownAtNanos > PEARL_WINDOW_NANOS) {
            pearlThrown = false;
            return;
        }

        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return;

        Vec3 offset = before.subtract(player.getEyePosition());
        double dist = offset.length();
        if (dist < MIN_DISTANCE || dist > MAX_DISTANCE) return;

        double ms = Math.max(MIN_MS, Math.min(MAX_MS, BASE_MS + dist * PER_BLOCK_MS));
        startOffset = offset;
        startNanos = System.nanoTime();
        durationNanos = (long) (ms * 1_000_000.0);
        pearlThrown = false;
    }

    /** Offset to add to the camera position this frame. */
    public static Vec3 currentOffset() {
        if (startOffset == Vec3.ZERO) return Vec3.ZERO;
        long elapsed = System.nanoTime() - startNanos;
        if (elapsed >= durationNanos) {
            startOffset = Vec3.ZERO;
            return Vec3.ZERO;
        }
        double t = (double) elapsed / (double) durationNanos;
        double eased = t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2; // easeInOutCubic
        return startOffset.scale(1.0 - eased);
    }

    /**
     * Same as currentOffset(), but shortened so the camera never goes through
     * blocks (it stops just in front of them, like the third-person camera).
     * camPos is where the camera would be without any glide (the new eye position).
     */
    public static Vec3 clippedOffset(Vec3 camPos) {
        Vec3 offset = currentOffset();
        if (offset == Vec3.ZERO) return Vec3.ZERO;

        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        LocalPlayer player = mc.player;
        if (level == null || player == null) return offset;

        double len = offset.length();
        if (len < 1.0E-4) return offset;

        Vec3 target = camPos.add(offset);
        BlockHitResult hit = level.clip(new ClipContext(
                camPos, target, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player));
        if (hit.getType() == HitResult.Type.MISS) return offset;

        double allowed = hit.getLocation().distanceTo(camPos) - WALL_MARGIN;
        if (allowed <= 0) return Vec3.ZERO;
        return offset.scale(Math.min(1.0, allowed / len));
    }
}
