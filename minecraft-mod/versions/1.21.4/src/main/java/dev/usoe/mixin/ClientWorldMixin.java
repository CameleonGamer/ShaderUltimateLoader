package dev.usoe.mixin;

import dev.usoe.client.CompositePassCache;
import dev.usoe.client.ShadowPassCache;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Real-time block-change and mining-crack invalidation hook (F-03).
 * Any block mutation immediately increments USOE's chunkEpoch so cached passes invalidate cleanly.
 */
@Mixin(ClientWorld.class)
public abstract class ClientWorldMixin {
    @Inject(method = "updateListeners", at = @At("TAIL"))
    private void usoe$onBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        if (oldState != newState) {
            CompositePassCache.onChunkMutated();
            ShadowPassCache.onChunkMutated();
        }
    }

    @Inject(method = "setBlockBreakingInfo", at = @At("TAIL"))
    private void usoe$onBlockBreakingChanged(int entityId, BlockPos pos, int progress, CallbackInfo ci) {
        CompositePassCache.onChunkMutated();
        // Avoid triggering full shadow warmup bursts on every mining-crack tick (0..8);
        // real block breaks trigger updateListeners() cleanly!
        if (progress < 0 || progress >= 9) {
            ShadowPassCache.onChunkMutated();
        }
    }
}
