package dev.smoothpearl.mixin;

import dev.smoothpearl.PearlGlide;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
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

    // Hold back chunk unloads and loads while the camera glides, so the terrain
    // around the camera's starting spot is not dropped mid-glide.
    @Inject(method = "handleForgetLevelChunk", at = @At("HEAD"), cancellable = true)
    private void smoothpearl$holdForget(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci) {
        if (PearlGlide.deferForget((ClientPacketListener) (Object) this, packet)) {
            ci.cancel();
        }
    }

    @Inject(method = "handleLevelChunkWithLight", at = @At("HEAD"), cancellable = true)
    private void smoothpearl$holdChunkLoad(ClientboundLevelChunkWithLightPacket packet, CallbackInfo ci) {
        if (PearlGlide.deferChunkLoad((ClientPacketListener) (Object) this, packet)) {
            ci.cancel();
        }
    }
}
