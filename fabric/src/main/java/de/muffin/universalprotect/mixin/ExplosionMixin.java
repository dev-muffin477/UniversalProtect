package de.muffin.universalprotect.mixin;

import de.muffin.universalprotect.Hooks;
import de.muffin.universalprotect.Mc;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ServerExplosion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerExplosion.class)
public abstract class ExplosionMixin {
    @Inject(method = "explode", at = @At("HEAD"), require = 0)
    private void up$start(CallbackInfoReturnable<?> cir) {
        Explosion self = (Explosion) (Object) this;
        Entity src = self.getDirectSourceEntity();
        Hooks.push(null, Hooks.Actor.of(src == null ? "#explosion" : "#" + Mc.entityPath(src)), Hooks.Kind.BREAK, up$cause(self, src));
    }

    @Inject(method = "explode", at = @At("RETURN"), require = 0)
    private void up$end(CallbackInfoReturnable<?> cir) {
        Hooks.pop();
    }

    /** "by:Name" if a player is certainly behind it (lit TNT, own projectile), "likely:Name" for a creeper that was chasing a player. */
    private static String up$cause(Explosion ex, Entity src) {
        try {
            Object ind = Explosion.class.getMethod("getIndirectSourceEntity").invoke(ex);
            if (ind instanceof ServerPlayer p) return "by:" + Hooks.Actor.of(p).name();
            if (src != null && "creeper".equals(Mc.entityPath(src))) {
                Object target = src.getClass().getMethod("getTarget").invoke(src);
                if (target instanceof ServerPlayer p) return "likely:" + Hooks.Actor.of(p).name();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
