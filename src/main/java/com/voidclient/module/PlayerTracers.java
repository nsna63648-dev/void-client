package com.voidclient.module;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderSetup;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** เส้นสีขาวจากกลางจอไปกลางลำตัวผู้เล่นอื่น มองทะลุกำแพง */
public final class PlayerTracers extends Module {
    private static final float START_DIST = 0.6f;
    private static PlayerTracers instance;

    private RenderLayer layer;
    private int errors;

    public PlayerTracers() {
        super("tracers", "Player Tracers", "เส้นโยงจากเป้าไปยังผู้เล่นอื่น", Category.VISUAL, false, 0, 0);
        with(new Setting("lw", "Line Width", 1.0f, 1.5f, 1.25f),
             new Setting("tab", "Tab List Only", 0f, 1f, 1f));
        instance = this;
        WorldRenderEvents.END_MAIN.register(this::renderWorld);
    }

    static boolean tabOnly() {
        return instance == null || instance.val("tab", 1f) >= 0.5f;
    }

    private void renderWorld(WorldRenderContext ctx) {
        if (!enabled()) return;
        try {
            draw(ctx);
        } catch (Throwable t) {
            if (++errors == 1) t.printStackTrace();
            if (errors >= 5) { errors = 0; setEnabled(false); }
        }
    }

    private void draw(WorldRenderContext ctx) throws Exception {
        MinecraftClient mc = MinecraftClient.getInstance();
        MatrixStack ms = ctx.matrices();
        VertexConsumerProvider consumers = ctx.consumers();
        if (mc.world == null || mc.player == null || ms == null || consumers == null) return;

        Camera camera = mc.gameRenderer.getCamera();
        Vec3d cam = camera.getCameraPos();
        float delta = mc.getRenderTickCounter().getTickProgress(false);
        Matrix4f matrix = ms.peek().getPositionMatrix();

        // ชดเชย View Bobbing: จอใช้ Bob * R * p  จึงหา p = R^-1 * Bob^-1 * (จุดกลางจอ)
        Vector3f start = new Matrix4f(ViewBob.MATRIX).invert()
                .transformPosition(new Vector3f(0f, 0f, -START_DIST));
        camera.getRotation().transform(start); // view space -> world (สัมพัทธ์กล้อง)

        // ขนาดโลกของ 1 พิกเซล ที่ระยะ 1 บล็อก
        double fov = mc.options.getFov().getValue();
        float px = (float) (2.0 * Math.tan(Math.toRadians(fov) * 0.5)
                / Math.max(1, mc.getWindow().getFramebufferHeight()));
        float width = Math.max(1.0f, Math.min(1.5f, val("lw", 1.25f)));

        if (layer == null) layer = createLayer();
        VertexConsumer vc = null;

        for (AbstractClientPlayerEntity p : mc.world.getPlayers()) {
            if (!PlayerFilter.isRealPlayer(p)) continue;
            Vec3d c = p.getLerpedPos(delta).add(0, p.getHeight() * 0.5, 0).subtract(cam);
            if (vc == null) vc = consumers.getBuffer(layer);
            line(vc, matrix, start, new Vector3f((float) c.x, (float) c.y, (float) c.z), px, width);
        }

        if (vc != null && consumers instanceof VertexConsumerProvider.Immediate immediate) immediate.draw(layer);
    }

    /** ริบบอนหันเข้ากล้อง: แกนกลางทึบ + ขอบจาง 1px สองข้าง (anti-alias แทน GL_LINE_SMOOTH) */
    private static void line(VertexConsumer vc, Matrix4f m, Vector3f a, Vector3f b, float px, float width) {
        Vector3f side = new Vector3f(b).sub(a).cross(new Vector3f(a).add(b));
        if (side.lengthSquared() < 1e-10f) return;
        side.normalize();

        float wa = px * Math.max(0.05f, a.length()), wb = px * Math.max(0.05f, b.length());
        float core = (width - 1f) * 0.5f, edge = (width + 1f) * 0.5f;
        int solid = 0xFFFFFFFF, clear = 0x00FFFFFF;

        strip(vc, m, a, b, side, wa, wb, -edge, -core, clear, solid);
        strip(vc, m, a, b, side, wa, wb, -core, core, solid, solid);
        strip(vc, m, a, b, side, wa, wb, core, edge, solid, clear);
    }

    private static void strip(VertexConsumer vc, Matrix4f m, Vector3f a, Vector3f b, Vector3f s,
                              float wa, float wb, float from, float to, int colFrom, int colTo) {
        vertex(vc, m, a, s, wa * from, colFrom);
        vertex(vc, m, a, s, wa * to, colTo);
        vertex(vc, m, b, s, wb * to, colTo);
        vertex(vc, m, b, s, wb * from, colFrom);
    }

    private static void vertex(VertexConsumer vc, Matrix4f m, Vector3f p, Vector3f s, float off, int color) {
        vc.vertex(m, p.x + s.x * off, p.y + s.y * off, p.z + s.z * off).color(color);
    }

    /** layer แบบโปร่งแสง + ปิด Depth Test (วิธีเดียวกับ BlockESP) */
    private static RenderLayer createLayer() throws Exception {
        RenderPipeline pipeline = RenderPipeline.builder(RenderPipelines.POSITION_COLOR_SNIPPET)
                .withLocation(Identifier.of("voidclient", "pipeline/player_tracers"))
                .withVertexFormat(VertexFormats.POSITION_COLOR, VertexFormat.DrawMode.QUADS)
                .withCull(false)
                .withBlend(BlendFunction.TRANSLUCENT)
                .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
                .withDepthWrite(false)
                .build();
        RenderSetup setup = RenderSetup.builder(pipeline).build();
        for (Method mt : RenderLayer.class.getDeclaredMethods()) {
            Class<?>[] pt = mt.getParameterTypes();
            if (Modifier.isStatic(mt.getModifiers()) && pt.length == 2 && pt[0] == String.class
                    && pt[1] == RenderSetup.class && RenderLayer.class.isAssignableFrom(mt.getReturnType())) {
                mt.setAccessible(true);
                return (RenderLayer) mt.invoke(null, "voidclient_player_tracers", setup);
            }
        }
        throw new NoSuchMethodException("RenderLayer.of(String, RenderSetup) not found");
    }
}
