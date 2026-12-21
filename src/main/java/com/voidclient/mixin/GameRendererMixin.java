package com.voidclient.mixin;

import com.voidclient.module.ViewBob;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.util.math.MatrixStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** จับ matrix การโยกจอ เพื่อให้จุดเริ่ม Tracer อยู่ที่เป้าเสมอ (อ่านค่าอย่างเดียว) */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {

    @Inject(method = "renderWorld", at = @At("HEAD"))
    private void voidclient$resetBob(RenderTickCounter counter, CallbackInfo ci) {
        ViewBob.MATRIX.identity();
    }

    @Inject(method = "tiltViewWhenHurt", at = @At("RETURN"))
    private void voidclient$tilt(MatrixStack matrices, float tickProgress, CallbackInfo ci) {
        ViewBob.MATRIX.set(matrices.peek().getPositionMatrix());
    }

    @Inject(method = "bobView", at = @At("RETURN"))
    private void voidclient$bob(MatrixStack matrices, float tickProgress, CallbackInfo ci) {
        ViewBob.MATRIX.set(matrices.peek().getPositionMatrix());
    }
}
