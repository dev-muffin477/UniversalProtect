package de.muffin.universalprotect.mixin;

import de.muffin.universalprotect.Hooks;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.FilteredText;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.List;

@Mixin(SignBlockEntity.class)
public abstract class SignMixin {
    @Inject(method = "updateSignText", at = @At("RETURN"), require = 0)
    private void up$sign(Player player, SignTextSlot slot, List<FilteredText> text, CallbackInfo ci) {
        if (!(player instanceof ServerPlayer sp) || Hooks.instance() == null) return;
        SignBlockEntity self = (SignBlockEntity) (Object) this;
        String[] lines = readLines(self, slot);
        if (lines != null) Hooks.instance().sign(sp, self.getLevel(), self.getBlockPos(), lines);
    }

    private static String[] readLines(SignBlockEntity be, SignTextSlot slot) {
        try {
            Object st = be.getText(slot);
            for (Method m : st.getClass().getMethods()) {
                if (m.getName().equals("getMessages") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class) {
                    Object r = m.invoke(st, false);
                    Component[] comps;
                    if (r instanceof List<?> l) comps = l.toArray(new Component[0]);
                    else comps = (Component[]) r;
                    String[] out = new String[comps.length];
                    for (int i = 0; i < comps.length; i++) out[i] = comps[i] == null ? "" : comps[i].getString();
                    return out;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
