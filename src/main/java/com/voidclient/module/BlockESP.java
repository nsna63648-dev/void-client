package com.voidclient.module;


import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.RenderSetup;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;

/**
 * BlockESP — กรอบ 3D โปร่งแสง + เส้นขอบ + Tracer รอบบล็อกที่เลือก (มองทะลุกำแพง)
 *
 * Performance:
 *  - สแกนแบบแบ่งเวลา (time-sliced) ไม่เกิน ~1.2ms ต่อ tick, เรียงจาก chunk ใกล้ไปไกล
 *  - ใช้ ChunkSection.hasAny (palette check) ข้าม section ที่ไม่มีบล็อกเป้าหมายแบบแทบไม่เสียเวลา
 *  - สแกนลง buffer ใหม่ แล้วค่อยสลับ (ไม่กระพริบ), รีสแกนทุก ~2 วินาที
 *  - จำกัดจำนวนที่เก็บ/วาด (MAX_STORE / MAX_DRAW) เลือกอันที่ใกล้ที่สุดก่อน
 *
 * Rendering:
 *  - ใช้ RenderPipeline ของตัวเองแบบ NO_DEPTH_TEST => ทะลุกำแพง/พื้นดิน
 *    (RenderLayer.of เป็น package-private จึงเรียกผ่าน Reflection โดยค้นหาจากชนิดพารามิเตอร์ ไม่ผูกกับชื่อเมธอด)
 *  - เส้นทุกเส้นเป็นริบบอนหันเข้าหากล้อง ความกว้างคิดเป็น "พิกเซลหน้าจอ" แยกที่ปลายแต่ละด้าน
 *    (เส้น Tracer ยาวจึงไม่หนาตอนใกล้ตัว)
 *
 * Config: บล็อกที่เลือกเก็บใน config/voidclient_blockesp.txt (บรรทัดละ 1 id)
 *         ส่วนสี/ระยะ/ความหนาเส้น/Tracer/Auto Color เก็บใน state ของโมดูลตามปกติ
 */
public final class BlockESP extends Module {

    /**
     * @param id    เช่น minecraft:oak_log
     * @param name  ชื่อแสดงผล เช่น Oak Log
     * @param key   ข้อความสำหรับค้นหา: " id name " (lowercase, ':' และ '_' เป็นช่องว่าง, มีช่องว่างหัวท้าย)
     * @param stack ไอเทมของบล็อก (null ถ้าบล็อกไม่มีไอเทม)
     */
    public record BlockInfo(String id, String name, String key, ItemStack stack) {}

    private static final int MAX_STORE = 6000;
    private static final int MAX_DRAW = 800;
    private static final int MAX_TRACERS = 128;
    private static final long BUDGET_NS = 1_200_000L;
    private static final int RESCAN_TICKS = 40;
    private static final int REBUILD_TICKS = 5;
    private static final int FALLBACK_RGB = 0xB34DFF;
    private static final float TRACER_START = 0.6f;

    private static BlockESP INSTANCE;
    private static boolean hooked;
    private static List<BlockInfo> CATALOG;
    private static RenderLayer LAYER;

    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("voidclient_blockesp.txt");
    private final LinkedHashSet<String> ids = new LinkedHashSet<>();
    private Set<Block> blocks = Set.of();
    private Map<Block, Integer> colors = Map.of();

    // scan state
    private Long2ObjectOpenHashMap<long[]> results = new Long2ObjectOpenHashMap<>();
    private Long2ObjectOpenHashMap<long[]> pending;
    private int[] qx = new int[0], qz = new int[0];
    private int qi, stored, scanPy, scanRange;
    private boolean scanning, dirty = true;
    private int tickCount, lastScanEnd, lastRebuild;
    private Object lastWorld;
    private final long[] scratch = new long[4096];

    // draw list (rebuilt every few ticks)
    private final long[] candBuf = new long[MAX_STORE + 16];
    private final int[] d2Buf = new int[MAX_STORE + 16];
    private final int[] candCol = new int[MAX_STORE + 16];
    private final long[] draw = new long[MAX_DRAW];
    private final int[] drawCol = new int[MAX_DRAW];
    private int drawN;

    private int renderErrors;

    public BlockESP() {
        super("blockesp", "Block ESP", "กรอบ 3D + Tracer รอบบล็อกที่เลือก (กด Opt > เพื่อเลือกบล็อก)",
                Category.VISUAL, false, 0, 0);
        with(new Setting("range", "Range", 8f, 128f, 64f),
             new Setting("r", "Red", 0f, 1f, 0.70f),
             new Setting("g", "Green", 0f, 1f, 0.30f),
             new Setting("b", "Blue", 0f, 1f, 1.00f),
             new Setting("a", "Alpha", 0f, 1f, 0.25f),
             new Setting("lw", "Line Width", 0.5f, 5f, 1.5f));
        INSTANCE = this;
        loadBlocks();
        if (!hooked) {
            hooked = true;
            WorldRenderEvents.END_MAIN.register(ctx -> {
                BlockESP e = INSTANCE;
                if (e != null) e.renderWorld(ctx);
            });
        }
    }

    // =====================================================================
    //  catalog + selection (used by VoidScreen)
    // =====================================================================

    public static synchronized List<BlockInfo> catalog() {
        if (CATALOG == null) {
            List<BlockInfo> l = new ArrayList<>();
            for (Block b : Registries.BLOCK) {
                Identifier id = Registries.BLOCK.getId(b);
                String path = id.getPath();
                if (path.equals("air") || path.equals("cave_air") || path.equals("void_air")) continue;
                String name = b.getName().getString();
                String idStr = id.toString();
                String norm = (idStr + " " + name).toLowerCase(Locale.ROOT).replace(':', ' ').replace('_', ' ');
                String key = " " + norm + " ";

                // ไอเทมของบล็อก (บางบล็อก เช่น น้ำ/ลาวา/พอร์ทัล ไม่มีไอเทม -> null)
                ItemStack stack = null;
                try {
                    Item item = b.asItem();
                    if (item != null && item != Items.AIR) {
                        ItemStack st = new ItemStack(item);
                        if (!st.isEmpty()) stack = st;
                    }
                } catch (Throwable ignored) {
                    stack = null;
                }

                l.add(new BlockInfo(idStr, name, key, stack));
            }
            l.sort(Comparator.comparing(BlockInfo::id));
            CATALOG = l;
        }
        return CATALOG;
    }

    public boolean has(String id) { return ids.contains(id); }
    public int selectedCount() { return ids.size(); }

    public void toggleBlock(String id) {
        if (!ids.remove(id)) ids.add(id);
        applySelection();
    }

    public void clearBlocks() {
        ids.clear();
        applySelection();
    }

    public boolean tracerOn() { return val("tracer", 1f) >= 0.5f; }

    /** Auto Color: ค่าเริ่มต้น ON */
    public boolean autoColorOn() { return val("auto", 1f) >= 0.5f; }

    private int range() { return Math.max(8, Math.min(128, Math.round(val("range", 64f)))); }

    /** ความหนาเส้นเป็นพิกเซล 0.5 - 5.0 */
    private float lineWidth() {
        float v = val("lw", 1.5f);
        return v < 0.5f ? 0.5f : Math.min(v, 5f);
    }

    private void applySelection() {
        resolve();
        saveBlocks();
        dirty = true;
    }

    private void resolve() {
        Set<Block> s = new HashSet<>();
        Map<Block, Integer> cm = new HashMap<>();
        for (String id : ids) {
            Identifier i = Identifier.tryParse(id);
            if (i != null && Registries.BLOCK.containsId(i)) {
                Block b = Registries.BLOCK.get(i);
                s.add(b);
                cm.put(b, autoColor(b));
            }
        }
        blocks = s;
        colors = cm;
    }

    private void loadBlocks() {
        try {
            if (Files.exists(file)) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String t = line.trim();
                    if (!t.isEmpty()) ids.add(t);
                }
            }
        } catch (IOException e) {
            System.err.println("[VOID] BlockESP load failed: " + e);
        }
        resolve();
    }

    private void saveBlocks() {
        try {
            Files.write(file, ids, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[VOID] BlockESP save failed: " + e);
        }
    }

    // =====================================================================
    //  auto color
    // =====================================================================

    /** คีย์เวิร์ดแร่/วัสดุพิเศษ -> สี (แร่ส่วนใหญ่มี MapColor เป็นสีหินเทาเหมือนกัน จึงแยกด้วยชื่อก่อน) */
    private static final String[] KW = {
            "diamond", "emerald", "gold", "iron", "coal", "lapis", "redstone", "copper",
            "quartz", "debris", "netherite", "amethyst", "glowstone", "obsidian", "spawner"
    };
    private static final int[] KW_RGB = {
            0x33F0E0, 0x17DD62, 0xFFD633, 0xFFB890, 0xA8A8A8, 0x2D5BFF, 0xFF2A2A, 0xFF7F3F,
            0xF2EBDD, 0xC86432, 0x8A6E6E, 0xB36BFF, 0xFFE08A, 0x7A3CE0, 0x3399FF
    };

    /** สีย้อม (เตียง, shulker box, wool, concrete ฯลฯ) — light_* ต้องมาก่อน blue/gray */
    private static final String[] DYE = {
            "light_blue", "light_gray", "white", "orange", "magenta", "yellow", "lime", "pink",
            "gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
    };
    private static final int[] DYE_RGB = {
            0x5AB4FF, 0xC8C8D0, 0xFFFFFF, 0xFF8A1F, 0xE04CE0, 0xFFE81F, 0x7CFF2A, 0xFF8FC0,
            0x8C9098, 0x1FD0D0, 0xA040FF, 0x2D4BFF, 0xA0642D, 0x2ADC3C, 0xFF2D2D, 0x585868
    };

    /** สีอัตโนมัติของบล็อก (RGB 24 บิต ไม่เป็นสีดำ) */
    private static int autoColor(Block b) {
        String p = Registries.BLOCK.getId(b).getPath();
        for (int i = 0; i < KW.length; i++) {
            if (p.contains(KW[i])) return KW_RGB[i];
        }
        for (int i = 0; i < DYE.length; i++) {
            if (p.contains(DYE[i])) return DYE_RGB[i];
        }
        int rgb = 0;
        try {
            rgb = b.getDefaultMapColor().color & 0xFFFFFF;
        } catch (Throwable ignored) {
            rgb = 0;
        }
        if (rgb != 0) {
            float[] hsv = toHsv(rgb);
            if (hsv[1] >= 0.25f) return hsv(hsv[0], hsv[1], Math.max(hsv[2], 0.70f));
        }
        // ไม่มีสีแผนที่ / ดำ / เทา -> สร้างสีจากชื่อ
        int h = p.hashCode();
        h ^= (h >>> 16);
        h *= 0x45d9f3b;
        h ^= (h >>> 16);
        float hue = ((h & 0x7FFFFFFF) % 360) / 360f;
        return hsv(hue, 0.75f, 1.0f);
    }

    private static float[] toHsv(int rgb) {
        float r = ((rgb >> 16) & 0xFF) / 255f, g = ((rgb >> 8) & 0xFF) / 255f, b = (rgb & 0xFF) / 255f;
        float max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        float d = max - min;
        float h;
        if (d < 1e-6f) h = 0f;
        else if (max == r) h = ((g - b) / d) % 6f;
        else if (max == g) h = (b - r) / d + 2f;
        else h = (r - g) / d + 4f;
        h /= 6f;
        if (h < 0f) h += 1f;
        float s = max < 1e-6f ? 0f : d / max;
        return new float[]{h, s, max};
    }

    private static int hsv(float h, float s, float v) {
        h = h - (float) Math.floor(h);
        float c = v * s;
        float hh = h * 6f;
        float x = c * (1f - Math.abs(hh % 2f - 1f));
        float m = v - c;
        float r, g, b;
        switch ((int) hh % 6) {
            case 0 -> { r = c; g = x; b = 0; }
            case 1 -> { r = x; g = c; b = 0; }
            case 2 -> { r = 0; g = c; b = x; }
            case 3 -> { r = 0; g = x; b = c; }
            case 4 -> { r = x; g = 0; b = c; }
            default -> { r = c; g = 0; b = x; }
        }
        return (Math.round((r + m) * 255f) << 16) | (Math.round((g + m) * 255f) << 8) | Math.round((b + m) * 255f);
    }

    // =====================================================================
    //  Module hooks
    // =====================================================================

    @Override public void onToggle(boolean on) {
        dirty = true;
        if (!on) clearAll();
    }

    @Override public void onSetting(String k, float v) {
        if (k.equals("range")) dirty = true;
    }

    private void clearAll() {
        results = new Long2ObjectOpenHashMap<>();
        pending = null;
        scanning = false;
        drawN = 0;
    }

    @Override public void tick(MinecraftClient mc) {
        if (mc.world == null || mc.player == null) { clearAll(); lastWorld = null; return; }
        if (mc.world != lastWorld) { lastWorld = mc.world; clearAll(); dirty = true; }

        Set<Block> set = blocks;
        if (set.isEmpty()) { if (drawN != 0 || !results.isEmpty()) clearAll(); return; }

        tickCount++;
        boolean finished = false;

        if (!scanning && (dirty || tickCount - lastScanEnd >= RESCAN_TICKS)) startScan(mc);
        if (scanning) finished = continueScan(mc, set);

        if (finished || tickCount - lastRebuild >= REBUILD_TICKS) {
            lastRebuild = tickCount;
            rebuildDrawList(mc, set);
        }
    }

    // =====================================================================
    //  scanning (time-sliced)
    // =====================================================================

    private void startScan(MinecraftClient mc) {
        int range = range();
        int pcx = mc.player.getBlockX() >> 4, pcz = mc.player.getBlockZ() >> 4;
        int n = (range >> 4) + 1;
        List<int[]> cs = new ArrayList<>();
        for (int dx = -n; dx <= n; dx++)
            for (int dz = -n; dz <= n; dz++) {
                int d = dx * dx + dz * dz;
                if (d <= (n + 1) * (n + 1)) cs.add(new int[]{pcx + dx, pcz + dz, d});
            }
        cs.sort(Comparator.comparingInt(a -> a[2]));
        qx = new int[cs.size()];
        qz = new int[cs.size()];
        for (int i = 0; i < qx.length; i++) { qx[i] = cs.get(i)[0]; qz[i] = cs.get(i)[1]; }
        qi = 0;
        stored = 0;
        pending = new Long2ObjectOpenHashMap<>();
        scanPy = mc.player.getBlockY();
        scanRange = range;
        scanning = true;
        dirty = false;
    }

    /** @return true when the scan finished during this call */
    private boolean continueScan(MinecraftClient mc, Set<Block> set) {
        ClientWorld w = mc.world;
        Predicate<BlockState> pred = st -> set.contains(st.getBlock());
        long deadline = System.nanoTime() + BUDGET_NS;

        while (qi < qx.length) {
            if (System.nanoTime() > deadline) return false;
            int cx = qx[qi], cz = qz[qi];
            qi++;
            if (stored >= MAX_STORE) { qi = qx.length; break; }
            WorldChunk ch = w.getChunkManager().getWorldChunk(cx, cz);
            if (ch != null) scanChunk(ch, cx, cz, pred);
        }

        results = pending;
        pending = null;
        scanning = false;
        lastScanEnd = tickCount;
        return true;
    }

    private void scanChunk(WorldChunk ch, int cx, int cz, Predicate<BlockState> pred) {
        ChunkSection[] secs = ch.getSectionArray();
        int bottom = ch.getBottomSectionCoord();
        for (int i = 0; i < secs.length; i++) {
            if (stored >= MAX_STORE) return;
            ChunkSection s = secs[i];
            if (s == null || s.isEmpty()) continue;
            int sy = bottom + i;
            int minY = sy << 4;
            if (minY + 16 < scanPy - scanRange || minY > scanPy + scanRange) continue;
            if (!s.hasAny(pred)) continue;

            int n = 0;
            for (int y = 0; y < 16; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        if (pred.test(s.getBlockState(x, y, z))) {
                            scratch[n++] = BlockPos.asLong((cx << 4) + x, minY + y, (cz << 4) + z);
                        }
                    }
            if (n == 0) continue;
            n = Math.min(n, MAX_STORE - stored);
            pending.put(ChunkSectionPos.asLong(cx, sy, cz), Arrays.copyOf(scratch, n));
            stored += n;
        }
    }

    // =====================================================================
    //  draw list: range filter + validate block still there + nearest N (+ color per block)
    // =====================================================================

    private void rebuildDrawList(MinecraftClient mc, Set<Block> set) {
        ClientWorld w = mc.world;
        Map<Block, Integer> cmap = colors;
        double px = mc.player.getX(), py = mc.player.getY(), pz = mc.player.getZ();
        int range = range();
        double r2 = (double) range * range;
        BlockPos.Mutable mp = new BlockPos.Mutable();
        int n = 0;

        for (long[] arr : results.values()) {
            for (long packed : arr) {
                if (n >= candBuf.length) break;
                int x = BlockPos.unpackLongX(packed), y = BlockPos.unpackLongY(packed), z = BlockPos.unpackLongZ(packed);
                double dx = x + 0.5 - px, dy = y + 0.5 - py, dz = z + 0.5 - pz;
                double d2 = dx * dx + dy * dy + dz * dz;
                if (d2 > r2) continue;
                mp.set(x, y, z);
                Block bl = w.getBlockState(mp).getBlock();
                if (!set.contains(bl)) continue;
                Integer c = cmap.get(bl);
                candBuf[n] = packed;
                candCol[n] = c == null ? FALLBACK_RGB : c;
                d2Buf[n] = (int) d2;
                n++;
            }
        }

        if (n <= MAX_DRAW) {
            System.arraycopy(candBuf, 0, draw, 0, n);
            System.arraycopy(candCol, 0, drawCol, 0, n);
            drawN = n;
            return;
        }
        int[] tmp = Arrays.copyOf(d2Buf, n);
        Arrays.sort(tmp);
        int th = tmp[MAX_DRAW - 1];
        int out = 0;
        for (int i = 0; i < n && out < MAX_DRAW; i++) {
            if (d2Buf[i] <= th) {
                draw[out] = candBuf[i];
                drawCol[out] = candCol[i];
                out++;
            }
        }
        drawN = out;
    }

    // =====================================================================
    //  rendering (Fabric WorldRenderEvents)
    // =====================================================================

    private void renderWorld(WorldRenderContext ctx) {
        if (!enabled() || drawN == 0) return;
        try {
            doRender(ctx);
        } catch (Throwable t) {
            if (++renderErrors == 1) System.err.println("[VOID] BlockESP render error: " + t);
            if (renderErrors >= 5) {
                System.err.println("[VOID] BlockESP auto-disabled after repeated render errors");
                setEnabled(false);
            }
        }
    }

    private void doRender(WorldRenderContext ctx) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.world == null) return;
        MatrixStack ms = ctx.matrices();
        VertexConsumerProvider vcp = ctx.consumers();
        if (ms == null || vcp == null) return;

        Vec3d cam = mc.gameRenderer.getCamera().getCameraPos();
        Matrix4f m = ms.peek().getPositionMatrix();

        float r = val("r", 0.70f), g = val("g", 0.30f), b = val("b", 1.00f), a = val("a", 0.25f);
        float lw = lineWidth();
        boolean tracer = tracerOn();
        boolean auto = autoColorOn();
        int manualRgb = (Math.round(clamp(r) * 255) << 16) | (Math.round(clamp(g) * 255) << 8) | Math.round(clamp(b) * 255);

        // ความหนาเส้นเป็นพิกเซลหน้าจอ: ขนาดโลกต่อ 1 พิกเซล ที่ระยะ d = d * 2*tan(fov/2) / ความสูงหน้าจอ
        float fov = 70f;
        try { fov = mc.options.getFov().getValue(); } catch (Throwable ignored) { }
        float fbH = 1080f;
        try { fbH = Math.max(1, mc.getWindow().getFramebufferHeight()); } catch (Throwable ignored) { }
        float pxWorld = (float) (2.0 * Math.tan(Math.toRadians(fov) * 0.5) / fbH);
        float kLine = lw * 0.5f * pxWorld; // half-width (หน่วยโลก) ต่อระยะ 1 บล็อกจากกล้อง

        VertexConsumer vc = vcp.getBuffer(quadLayer());

        // จุดเริ่ม Tracer: กึ่งกลางหน้าจอ ข้างหน้ากล้องเล็กน้อย (พิกัดสัมพัทธ์กล้อง)
        Vec3d look = mc.player.getRotationVec(1f);
        float ox = (float) look.x * TRACER_START, oy = (float) look.y * TRACER_START, oz = (float) look.z * TRACER_START;

        final float e = 0.002f;
        int tracers = 0;
        for (int i = 0; i < drawN; i++) {
            long p = draw[i];
            int rgb = auto ? drawCol[i] : manualRgb;
            int fillCol = argb(rgb, a);
            int lineCol = argb(rgb, 0.95f);

            float x0 = (float) (BlockPos.unpackLongX(p) - cam.x) - e;
            float y0 = (float) (BlockPos.unpackLongY(p) - cam.y) - e;
            float z0 = (float) (BlockPos.unpackLongZ(p) - cam.z) - e;
            float x1 = x0 + 1 + 2 * e, y1 = y0 + 1 + 2 * e, z1 = z0 + 1 + 2 * e;

            float cx = (x0 + x1) * 0.5f, cy = (y0 + y1) * 0.5f, cz = (z0 + z1) * 0.5f;

            if (a > 0.005f) {
                // down, up, north, south, west, east
                quad(vc, m, fillCol, x0, y0, z1, x0, y0, z0, x1, y0, z0, x1, y0, z1);
                quad(vc, m, fillCol, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0);
                quad(vc, m, fillCol, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0);
                quad(vc, m, fillCol, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1);
                quad(vc, m, fillCol, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0);
                quad(vc, m, fillCol, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1);
            }

            // outline: 12 edges (ริบบอนบางหันเข้าหากล้อง)
            for (int yi = 0; yi < 2; yi++) {
                float yy = yi == 0 ? y0 : y1;
                for (int zi = 0; zi < 2; zi++) {
                    float zz = zi == 0 ? z0 : z1;
                    ribbon(vc, m, lineCol, x0, yy, zz, x1, yy, zz, kLine);
                }
            }
            for (int xi = 0; xi < 2; xi++) {
                float xx = xi == 0 ? x0 : x1;
                for (int zi = 0; zi < 2; zi++) {
                    float zz = zi == 0 ? z0 : z1;
                    ribbon(vc, m, lineCol, xx, y0, zz, xx, y1, zz, kLine);
                }
                for (int yi = 0; yi < 2; yi++) {
                    float yy = yi == 0 ? y0 : y1;
                    ribbon(vc, m, lineCol, xx, yy, z0, xx, yy, z1, kLine);
                }
            }

            if (tracer && tracers < MAX_TRACERS) {
                tracers++;
                ribbon(vc, m, lineCol, ox, oy, oz, cx, cy, cz, kLine);
            }
        }
    }

    /**
     * layer แบบ QUADS + POSITION_COLOR + โปร่งแสง + ปิด Depth Test (ทะลุกำแพง)
     * RenderLayer.of(String, RenderSetup) เป็น package-private จึงเรียกผ่าน Reflection
     * ถ้าล้มเหลวจะถอยไปใช้ RenderLayers.debugQuads() (มองทะลุกำแพงไม่ได้) และพิมพ์ error ลง log
     */
    private static RenderLayer quadLayer() {
        if (LAYER == null) {
            try {
                RenderPipeline pipe = RenderPipeline.builder(RenderPipelines.POSITION_COLOR_SNIPPET)
                        .withLocation(Identifier.of("voidclient", "pipeline/block_esp"))
                        .withVertexFormat(VertexFormats.POSITION_COLOR, VertexFormat.DrawMode.QUADS)
                        .withCull(false)
                        .withBlend(BlendFunction.TRANSLUCENT)
                        .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
                        .withDepthWrite(false)
                        .build();
                LAYER = makeLayer("voidclient_block_esp", RenderSetup.builder(pipe).build());
            } catch (Throwable t) {
                System.err.println("[VOID] BlockESP custom layer failed, falling back to debugQuads: " + t);
                LAYER = RenderLayers.debugQuads();
            }
        }
        return LAYER;
    }

    /** หาเมธอด static (String, RenderSetup) -> RenderLayer ใน RenderLayer จากชนิดพารามิเตอร์ (ไม่พึ่งชื่อ จึงใช้ได้หลัง remap) */
    private static RenderLayer makeLayer(String name, RenderSetup setup) throws Exception {
        for (Method mt : RenderLayer.class.getDeclaredMethods()) {
            Class<?>[] pt = mt.getParameterTypes();
            if (Modifier.isStatic(mt.getModifiers())
                    && pt.length == 2
                    && pt[0] == String.class
                    && pt[1] == RenderSetup.class
                    && RenderLayer.class.isAssignableFrom(mt.getReturnType())) {
                mt.setAccessible(true);
                return (RenderLayer) mt.invoke(null, name, setup);
            }
        }
        throw new NoSuchMethodException("RenderLayer.of(String, RenderSetup) not found");
    }

    private static int argb(int rgb, float a) {
        return (Math.round(clamp(a) * 255) << 24) | (rgb & 0xFFFFFF);
    }

    private static float clamp(float v) { return v < 0f ? 0f : Math.min(v, 1f); }

    private static void vert(VertexConsumer vc, Matrix4f m, int col, float x, float y, float z) {
        vc.vertex(m, x, y, z).color(col);
    }

    private static void quad(VertexConsumer vc, Matrix4f m, int col,
                             float ax, float ay, float az, float bx, float by, float bz,
                             float cx, float cy, float cz, float dx, float dy, float dz) {
        vert(vc, m, col, ax, ay, az);
        vert(vc, m, col, bx, by, bz);
        vert(vc, m, col, cx, cy, cz);
        vert(vc, m, col, dx, dy, dz);
    }

    /**
     * เส้นหันเข้าหากล้อง (กล้องอยู่ที่ origin ในพิกัดนี้)
     * ความกว้างครึ่งเส้น = k * ระยะจากกล้องถึงปลายนั้นๆ => หนาเท่ากันกี่พิกเซลตลอดเส้น
     * (เส้นยาวอย่าง Tracer จึงไม่หนาตอนใกล้ตัว)
     */
    private static void ribbon(VertexConsumer vc, Matrix4f m, int col,
                               float ax, float ay, float az, float bx, float by, float bz, float k) {
        float dx = bx - ax, dy = by - ay, dz = bz - az;
        float mx = (ax + bx) * 0.5f, my = (ay + by) * 0.5f, mz = (az + bz) * 0.5f;
        float sx = dy * mz - dz * my, sy = dz * mx - dx * mz, sz = dx * my - dy * mx; // d x mid
        float len = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (len < 1e-6f) return;
        float inv = 1f / len;
        sx *= inv; sy *= inv; sz *= inv;

        float wa = k * Math.max(0.3f, (float) Math.sqrt(ax * ax + ay * ay + az * az));
        float wb = k * Math.max(0.3f, (float) Math.sqrt(bx * bx + by * by + bz * bz));

        vert(vc, m, col, ax + sx * wa, ay + sy * wa, az + sz * wa);
        vert(vc, m, col, ax - sx * wa, ay - sy * wa, az - sz * wa);
        vert(vc, m, col, bx - sx * wb, by - sy * wb, bz - sz * wb);
        vert(vc, m, col, bx + sx * wb, by + sy * wb, bz + sz * wb);
    }
}
