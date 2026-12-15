package dev.smoothpearl.mixin;

import dev.smoothpearl.PearlGlide;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
public abstract class CameraMixin {
    @Shadow
    private Vec3 position;

    // The camera's own "move to here" method. Using it (instead of writing the
    // position field directly) also updates the camera's block position, so
    // chunk rendering/culling stays in sync and the terrain doesn't glitch.
    @Shadow
    protected abstract void setPosition(double x, double y, double z);

    // The per-frame camera setup method was called "setup" in older versions and
    // "update" in newer ones; listing both lets whichever exists match.
    @Inject(method = {"setup", "update"}, at = @At("TAIL"))
    private void smoothpearl$applyGlide(CallbackInfo ci) {
        Vec3 offset = PearlGlide.clippedOffset(this.position);
        if (offset != Vec3.ZERO) {
            Vec3 p = this.position.add(offset);
            this.setPosition(p.x, p.y, p.z);
        }
    }
}
