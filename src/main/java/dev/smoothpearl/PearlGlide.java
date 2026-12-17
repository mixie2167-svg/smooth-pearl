package dev.smoothpearl;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Makes a pearl teleport glide instead of snap.
 *
 * The real player moves instantly. We keep the camera at the old spot and fly
 * it to the new one along an arc. Before starting, the whole flight path is
 * tested against real blocks and the arc is raised until it is clear, so the
 * camera never goes through terrain. If no clear path exists, the teleport is
 * left as a normal vanilla snap.
 *
 * While the glide runs, chunk load/unload messages from the server are held
 * back. Otherwise the game drops the terrain around the camera's starting spot
 * (new chunks overwrite old ones in its chunk storage) and it vanishes.
 */
public final class PearlGlide {
    // ---- Tweak these ----
    /** How long after throwing a pearl a teleport still counts as "the pearl". */
    private static final long PEARL_WINDOW_NANOS = 20_000_000_000L;
    private static final double MIN_DISTANCE = 1.5;
    private static final double MAX_DISTANCE = 512.0;

    /** Glide ms = NEAR_MS - distance * SPEEDUP_MS_PER_BLOCK, kept between MIN_MS and NEAR_MS. */
    private static final double NEAR_MS = 550.0;
    private static final double SPEEDUP_MS_PER_BLOCK = 4.0;
    private static final double MIN_MS = 140.0;

    /** Small always-on arc: min(distance * BASE_ARC_PER_BLOCK, BASE_ARC_MAX). */
    private static final double BASE_ARC_PER_BLOCK = 0.06;
    private static final double BASE_ARC_MAX = 4.0;
    /** Highest the arc may go while searching for a clear path. */
    private static final double MAX_LIFT = 64.0;
    /** Below this distance the path is not tested (short hops). */
    private static final double MIN_CHECKED_DISTANCE = 8.0;
    // ---------------------

    /** Camera-sized probes: center, below, and 0.4 to each side. */
    private static final double[][] PROBES = {
            {0, 0, 0}, {0, -0.6, 0}, {0.4, 0, 0}, {-0.4, 0, 0}, {0, 0, 0.4}, {0, 0, -0.4}
    };

    private static boolean pearlThrown;
    private static long thrownAtNanos;

    private static Vec3 pendingBefore;

    private static Vec3 startOffset = Vec3.ZERO;
    private static double liftHeight;
    private static long startNanos;
    private static long durationNanos;

    // Chunk messages held back during the glide, replayed in order afterwards.
    private static final List<Runnable> deferred = new ArrayList<>();
    private static boolean replaying;
    private static long holdUntilNanos;

    private PearlGlide() {}

    // ---------------------------------------------------------------- state

    public static boolean isGliding() {
        if (startOffset == Vec3.ZERO) return false;
        return System.nanoTime() - startNanos < durationNanos;
    }

    private static boolean holdActive() {
        return isGliding() || System.nanoTime() < holdUntilNanos;
    }

    private static boolean pearlWindowActive() {
        return pearlThrown && System.nanoTime() - thrownAtNanos <= PEARL_WINDOW_NANOS;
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
        holdUntilNanos = 0;
    }

    // ------------------------------------------------- held-back chunk packets

    /** Returns true if the message was held back (caller must cancel it). */
    public static boolean deferForget(ClientPacketListener listener, ClientboundForgetLevelChunkPacket packet) {
        return tryDefer(() -> listener.handleForgetLevelChunk(packet));
    }

    /** Returns true if the message was held back (caller must cancel it). */
    public static boolean deferChunkLoad(ClientPacketListener listener, ClientboundLevelChunkWithLightPacket packet) {
        return tryDefer(() -> listener.handleLevelChunkWithLight(packet));
    }

    private static boolean tryDefer(Runnable replay) {
        if (replaying) return false;
        if (!Minecraft.getInstance().isSameThread()) return false;
        // While anything is still queued, keep queueing so messages stay in order.
        if (deferred.isEmpty() && !holdActive()) return false;
        deferred.add(replay);
        return true;
    }

    /** Applies held-back chunk messages, in order, once the glide is over. */
    public static void flushDeferred() {
        if (deferred.isEmpty() || holdActive()) return;
        List<Runnable> copy = new ArrayList<>(deferred);
        deferred.clear();
        replaying = true;
        try {
            for (Runnable r : copy) {
                try {
                    r.run();
                } catch (Exception ignored) {
                    // connection may have closed; nothing to do
                }
            }
        } finally {
            replaying = false;
        }
    }

    // ------------------------------------------------------------- teleports

    /** Called at the start of the position packet handler (main thread only). */
    public static void beforeTeleport() {
        Minecraft mc = Minecraft.getInstance();
        // The handler runs once on the network thread before being re-queued
        // onto the main thread; only the main-thread pass counts.
        if (!mc.isSameThread()) return;
        LocalPlayer player = mc.player;
        if (player == null) {
            pendingBefore = null;
            return;
        }
        // Chunk messages sent right after this teleport must be held too.
        if (pearlWindowActive()) {
            holdUntilNanos = System.nanoTime() + 150_000_000L;
        }
        // Include any glide still in progress so back-to-back pearls chain smoothly.
        pendingBefore = player.getEyePosition().add(glideOffset());
    }

    /** Called at the end of the position packet handler. */
    public static void afterTeleport() {
        Vec3 before = pendingBefore;
        pendingBefore = null;
        if (before == null || !pearlWindowActive()) return;

        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null) return;

        Vec3 after = player.getEyePosition();
        Vec3 offset = before.subtract(after);
        double dist = offset.length();
        if (dist < MIN_DISTANCE || dist > MAX_DISTANCE) return;

        double lift = findLift(mc.level, player, before, after, dist);
        pearlThrown = false;
        if (lift < 0) return; // no clear path: leave it as a normal teleport

        double ms = Math.max(MIN_MS, Math.min(NEAR_MS, NEAR_MS - dist * SPEEDUP_MS_PER_BLOCK));
        liftHeight = lift;
        startOffset = offset;
        startNanos = System.nanoTime();
        durationNanos = (long) (ms * 1_000_000.0);
    }

    // ------------------------------------------------------------- path check

    /** Raises the arc until the whole flight path is clear of blocks. -1 if impossible. */
    private static double findLift(Level level, LocalPlayer player, Vec3 from, Vec3 to, double dist) {
        double lift = Math.min(dist * BASE_ARC_PER_BLOCK, BASE_ARC_MAX);
        if (level == null || dist < MIN_CHECKED_DISTANCE) return lift;
        while (lift <= MAX_LIFT) {
            if (pathClear(level, player, from, to, lift, dist)) return lift;
            lift += Math.max(2.0, lift * 0.25);
        }
        return -1;
    }

    private static boolean pathClear(Level level, LocalPlayer player, Vec3 from, Vec3 to, double lift, double dist) {
        int steps = (int) Math.max(16, Math.min(64, dist / 1.5));
        int first = Math.max(2, steps / 8);   // skip the very start and end,
        int last = steps - first;             // which are next to the player
        for (double[] probe : PROBES) {
            Vec3 shift = new Vec3(probe[0], probe[1], probe[2]);
            Vec3 prev = null;
            for (int i = first; i <= last; i++) {
                double u = (double) i / steps;
                Vec3 cur = from.lerp(to, u).add(0.0, lift * 4.0 * u * (1.0 - u), 0.0).add(shift);
                if (prev != null) {
                    HitResult hit = level.clip(new ClipContext(
                            prev, cur, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player));
                    if (hit.getType() != HitResult.Type.MISS) return false;
                }
                prev = cur;
            }
        }
        return true;
    }

    // ----------------------------------------------------------- per frame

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
