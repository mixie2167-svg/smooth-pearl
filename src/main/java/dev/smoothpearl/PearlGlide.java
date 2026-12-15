package dev.smoothpearl;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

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
    // ---------------------

    private static boolean pearlThrown;
    private static long thrownAtNanos;

    private static Vec3 pendingBefore;

    private static Vec3 startOffset = Vec3.ZERO;
    private static long startNanos;
    private static long durationNanos;

    private PearlGlide() {}

    public static void onPearlThrown() {
        pearlThrown = true;
        thrownAtNanos = System.nanoTime();
    }

    public static void reset() {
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
}
