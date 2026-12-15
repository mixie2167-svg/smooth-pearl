package dev.smoothpearl;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Makes a pearl teleport glide instead of snap.
 *
 * On teleport the real player moves instantly. We keep the camera at the old
 * spot and fly it to the new one along an arc that lifts over the terrain.
 * Farther pearls glide faster. CameraMixin adds the result on top of the
 * camera position every frame.
 */
public final class PearlGlide {
    // ---- Tweak these ----
    /** How long after throwing a pearl a teleport still counts as "the pearl". */
    private static final long PEARL_WINDOW_NANOS = 20_000_000_000L;
    /** Ignore tiny server corrections. */
    private static final double MIN_DISTANCE = 1.5;
    private static final double MAX_DISTANCE = 512.0;

    /**
     * Glide time in milliseconds = NEAR_MS - distance * SPEEDUP_MS_PER_BLOCK,
     * kept between MIN_MS and NEAR_MS. Farther pearl = shorter time = faster pull.
     */
    private static final double NEAR_MS = 550.0;
    private static final double SPEEDUP_MS_PER_BLOCK = 4.0;
    private static final double MIN_MS = 140.0;

    /** Small always-on arc: lift = min(distance * BASE_ARC_PER_BLOCK, BASE_ARC_MAX). */
    private static final double BASE_ARC_PER_BLOCK = 0.06;
    private static final double BASE_ARC_MAX = 4.0;
    /** The camera stays at least this far above the tallest ground/tree on the way. */
    private static final double CLEARANCE = 2.5;
    /** Highest the arc is allowed to go. */
    private static final double MAX_LIFT = 48.0;
    // ---------------------

    private static boolean pearlThrown;
    private static long thrownAtNanos;

    private static Vec3 pendingBefore;

    private static Vec3 startOffset = Vec3.ZERO;
    private static double liftHeight;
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
        liftHeight = 0;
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
        pendingBefore = player.getEyePosition().add(glideOffset());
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

        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null) return;

        Vec3 after = player.getEyePosition();
        Vec3 offset = before.subtract(after);
        double dist = offset.length();
        if (dist < MIN_DISTANCE || dist > MAX_DISTANCE) return;

        // Farther = faster.
        double ms = Math.max(MIN_MS, Math.min(NEAR_MS, NEAR_MS - dist * SPEEDUP_MS_PER_BLOCK));

        liftHeight = computeLift(mc.level, before, after, dist);
        startOffset = offset;
        startNanos = System.nanoTime();
        durationNanos = (long) (ms * 1_000_000.0);
        pearlThrown = false;
    }

    /**
     * How high the middle of the arc must be so the camera flies over the
     * terrain between the two points.
     */
    private static double computeLift(Level level, Vec3 from, Vec3 to, double dist) {
        double lift = Math.min(dist * BASE_ARC_PER_BLOCK, BASE_ARC_MAX);
        if (level == null) return lift;

        int samples = (int) Math.max(8, Math.min(64, dist / 2.0));
        for (int i = 1; i < samples; i++) {
            double u = (double) i / samples;
            double x = from.x + (to.x - from.x) * u;
            double y = from.y + (to.y - from.y) * u;
            double z = from.z + (to.z - from.z) * u;

            int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING, Mth.floor(x), Mth.floor(z));
            double needed = ground + CLEARANCE - y;
            if (needed <= 0) continue;

            double shape = Math.max(4.0 * u * (1.0 - u), 0.3);
            lift = Math.max(lift, needed / shape);
        }
        return Math.min(lift, MAX_LIFT);
    }

    /** Offset to add to the camera position this frame. */
    public static Vec3 glideOffset() {
        if (startOffset == Vec3.ZERO) return Vec3.ZERO;
        long elapsed = System.nanoTime() - startNanos;
        if (elapsed >= durationNanos) {
            startOffset = Vec3.ZERO;
            liftHeight = 0;
            return Vec3.ZERO;
        }
        double t = (double) elapsed / (double) durationNanos;
        double p = t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2; // easeInOutCubic, 0 -> 1
        double lift = liftHeight * 4.0 * p * (1.0 - p);                       // arc: 0 at both ends
        return startOffset.scale(1.0 - p).add(0.0, lift, 0.0);
    }
}
