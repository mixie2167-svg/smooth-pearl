package dev.smoothpearl.mixin;

import dev.smoothpearl.PearlGlide;
import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    // Server -> client "you were moved" packet (this is what a pearl landing sends).
    @Inject(method = "handleMovePlayer", at = @At("HEAD"))
    private void smoothpearl$before(CallbackInfo ci) {
        PearlGlide.beforeTeleport();
    }

    @Inject(method = "handleMovePlayer", at = @At("TAIL"))
    private void smoothpearl$after(CallbackInfo ci) {
        PearlGlide.afterTeleport();
    }
}
