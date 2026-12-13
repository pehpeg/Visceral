package com.visceral.client;

import com.visceral.VisceralConfig;
import com.visceral.client.BloodTypes.Style;
import com.visceral.client.BloodTypes.Type;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Pixel blood: blood paints the blocks' own pixels. Every block face has the same 16x16 grid its
 * texture has, and a drop that lands colours pixels on it: a splat with spines and beads thrown
 * off, a pool spreading out pixel by pixel, a trickle running down a wall one pixel at a time,
 * footprints, smears. It carries on across neighbouring blocks (a pool doesn't stop at the edge of
 * the block it started on), dries in steps (bright red, darker, then brown), and at the end the
 * pixels go one by one. No pictures: every shape is worked out pixel by pixel.
 *
 * All the painted faces live in one texture (a 16x16 corner of it per face), so it all draws in one
 * go, sharp, without smoothing, like the blocks under it.
 */
final class PixelBlood {
    private PixelBlood() {}

    private static final int TEX = 1024, SLOTS_ROW = TEX / 16, SLOTS = SLOTS_ROW * SLOTS_ROW;
    private static final float DT = 0.05f;

    /** One painted block face. */
    static final class Face {
        BlockPos host;
        EnumFacing face;
        double plane;                       // the face's plane
        double umin, umax, vmin, vmax;      // its extent (slabs and stairs are partial)
        double bu, bv;                      // the block's corner along the face's u and v: pixel 0,0
        int slot;
        final int[] rgb = new int[256];
        final Type[] type = new Type[256];
        final float[] alpha = new float[256];
        final float[] born = new float[256], dryAt = new float[256], die = new float[256];
        final byte[] flags = new byte[256]; // 1 shine, 2 slime, 4 scorch, 8 dark rim
        final byte[] step = new byte[256];  // how dry it looks now (0 fresh, 1 tacky, 2 dried)
        int count;
        BlockPos lightPos, rainPos;
        int light;
        boolean washing, dirty;
        float nextLook;
    }

    /** The blood being painted right now (kept with each pixel, for footprints). */
    private static Type painting;

    private static final byte F_SHINE = 1, F_SLIME = 2, F_SCORCH = 4, F_RIM = 8;

    private static final Map<BlockPos, Face[]> FACES = new HashMap<>();
    private static final ArrayDeque<Face> ORDER = new ArrayDeque<>();
    private static final ArrayDeque<Integer> FREE = new ArrayDeque<>();
    private static int nextSlot = 1;   // slot 0 is solid white: what the pixel drops are drawn with
    private static int tex = -1;
    private static final IntBuffer UPLOAD = BufferUtils.createIntBuffer(256);

    /** A trickle running down a wall. */
    private static final class Run {
        Type t; EnumFacing face; double plane; int gu, gv; int rgb; float left, speed, acc; float dry;
    }

    /** A pool still spreading. */
    private static final class Pool {
        Type t; double plane; double cu, cv; float r, grow, born, painted; int rgb; float p1, p2, p3;
    }

    /** A ceiling dripping. */
    private static final class Drip {
        Type t; double x, y, z; int left; float next;
    }

    private static final List<Run> RUNS = new ArrayList<>();
    private static final List<Pool> POOLS = new ArrayList<>();
    private static final List<Drip> DRIPS = new ArrayList<>();

    static boolean on() {
        return VisceralConfig.blood.pixelated;
    }

    static int faces() { return ORDER.size(); }

    static void clear() {
        for (Face f : ORDER) wipeSlot(f.slot);
        FACES.clear();
        ORDER.clear();
        RUNS.clear();
        POOLS.clear();
        DRIPS.clear();
    }

    // ------------------------------------------------------------------ the faces

    private static int axisU(EnumFacing face, BlockPos p) {
        return face.getAxis() == EnumFacing.Axis.X ? p.getZ() : p.getX();
    }

    private static int axisV(EnumFacing face, BlockPos p) {
        return face.getAxis() == EnumFacing.Axis.Y ? p.getZ() : p.getY();
    }

    /** The block whose `face` lies on `plane` and holds (u,v); null if there's no such face showing. */
    private static Face face(World w, EnumFacing face, double plane, double u, double v, boolean make) {
        int bu = (int) Math.floor(u), bv = (int) Math.floor(v);
        int bp;
        switch (face) {
            case UP: case EAST: case SOUTH: bp = (int) Math.floor(plane - 1e-4); break;
            default: bp = (int) Math.floor(plane + 1e-4); break;
        }
        BlockPos host;
        switch (face.getAxis()) {
            case Y: host = new BlockPos(bu, bp, bv); break;
            case Z: host = new BlockPos(bu, bv, bp); break;
            default: host = new BlockPos(bp, bv, bu); break;
        }
        Face[] arr = FACES.get(host);
        Face f = arr == null ? null : arr[face.ordinal()];
        if (f != null) {
            if (Math.abs(f.plane - plane) > 1e-3) return null;
            return u >= f.umin && u <= f.umax && v >= f.vmin && v <= f.vmax ? f : null;
        }
        if (!make || !w.isBlockLoaded(host)) return null;
        IBlockState st = w.getBlockState(host);
        if (st.getMaterial() == Material.AIR || st.getMaterial().isLiquid()) return null;
        AxisAlignedBB bb = st.getCollisionBoundingBox(w, host);
        if (bb == null || bb.maxX <= bb.minX || bb.maxY <= bb.minY || bb.maxZ <= bb.minZ) return null;
        bb = bb.offset(host);
        double p, umin, umax, vmin, vmax;
        switch (face) {
            case UP: p = bb.maxY; break;
            case DOWN: p = bb.minY; break;
            case EAST: p = bb.maxX; break;
            case WEST: p = bb.minX; break;
            case SOUTH: p = bb.maxZ; break;
            default: p = bb.minZ; break;
        }
        if (Math.abs(p - plane) > 1e-3) return null;
        switch (face.getAxis()) {
            case Y: umin = bb.minX; umax = bb.maxX; vmin = bb.minZ; vmax = bb.maxZ; break;
            case Z: umin = bb.minX; umax = bb.maxX; vmin = bb.minY; vmax = bb.maxY; break;
            default: umin = bb.minZ; umax = bb.maxZ; vmin = bb.minY; vmax = bb.maxY; break;
        }
        if (u < umin || u > umax || v < vmin || v > vmax) return null;
        // a face against a solid block isn't showing: nothing lands on it
        BlockPos front = host.offset(face);
        boolean onEdge = Math.abs(plane - Math.rint(plane)) < 1e-3;
        if (onEdge) {
            IBlockState fs = w.getBlockState(front);
            if (fs.isOpaqueCube()) return null;
        }
        if (ORDER.size() >= cap()) remove(ORDER.peekFirst());
        int slot = FREE.isEmpty() ? nextSlot < SLOTS ? nextSlot++ : -1 : FREE.poll();
        if (slot < 0) return null;
        f = new Face();
        f.host = host;
        f.face = face;
        f.plane = plane;
        f.umin = umin; f.umax = umax; f.vmin = vmin; f.vmax = vmax;
        f.bu = axisU(face, host);
        f.bv = axisV(face, host);
        f.slot = slot;
        f.lightPos = onEdge ? front : host;
        f.rainPos = onEdge ? front : host.up();
        f.light = w.getCombinedLight(f.lightPos, 0);
        if (arr == null) { arr = new Face[6]; FACES.put(host, arr); }
        arr[face.ordinal()] = f;
        ORDER.addLast(f);
        return f;
    }

    private static int cap() {
        return Math.min(SLOTS - 1, Math.max(10, VisceralConfig.blood.maxStains));
    }

    private static void remove(Face f) {
        if (f == null) return;
        ORDER.remove(f);
        Face[] arr = FACES.get(f.host);
        if (arr != null) {
            arr[f.face.ordinal()] = null;
            boolean empty = true;
            for (Face o : arr) if (o != null) { empty = false; break; }
            if (empty) FACES.remove(f.host);
        }
        wipeSlot(f.slot);
        FREE.add(f.slot);
    }

    // ------------------------------------------------------------------ painting

    /**
     * Colours one pixel: global pixel (gu, gv) on the plane (the world's pixel grid: pixel n covers
     * n/16 to (n+1)/16). False if there's no face showing there.
     */
    private static boolean px(World w, EnumFacing face, double plane, int gu, int gv, int rgb, float a, float dryScale, int flags) {
        double u = (gu + 0.5) / 16.0, v = (gv + 0.5) / 16.0;
        Face f = face(w, face, plane, u, v, true);
        if (f == null) return false;
        int i = gu - (int) f.bu * 16, j = gv - (int) f.bv * 16;
        if (i < 0 || i > 15 || j < 0 || j > 15) return false;
        int k = j * 16 + i;
        float now = Blood.clock;
        if (f.alpha[k] <= 0f) f.count++;
        else if ((f.flags[k] & F_SCORCH) == 0 && (flags & F_SCORCH) != 0 && f.alpha[k] > 0.5f) return true;   // blood isn't scorched over
        f.rgb[k] = rgb;
        f.type[k] = painting;
        f.alpha[k] = Math.max(a, f.alpha[k] * 0.5f + a * 0.5f);
        f.flags[k] = (byte) flags;
        f.born[k] = now;
        float life = VisceralConfig.blood.stainSeconds * (0.8f + Blood.RAND.nextFloat() * 0.4f);
        f.die[k] = f.washing ? Math.min(now + life, now + 6f + Blood.RAND.nextFloat() * 8f) : now + life;
        f.dryAt[k] = Math.min(life * 0.45f, (40f + Blood.RAND.nextFloat() * 20f) * dryScale);
        f.step[k] = -1;
        f.dirty = true;
        return true;
    }

    /** The colour a stain of this blood gets, and its pixel flags. */
    private static int colorOf(Type t) {
        return t.style == Style.EMBERS ? 0x1C1612 : Blood.vary(t.color, 0.06f);
    }

    private static float alphaOf(Type t) {
        return t.style == Style.SLIME ? 0.82f : t.style == Style.EMBERS ? 0.8f : 0.96f;
    }

    private static int flagsOf(Type t) {
        return t.style == Style.SLIME ? F_SLIME : t.style == Style.EMBERS ? F_SCORCH : 0;
    }

    private static int shade(int c, float f) {
        int r = Math.min(255, (int) (((c >> 16) & 255) * f)), g = Math.min(255, (int) (((c >> 8) & 255) * f)), b = Math.min(255, (int) ((c & 255) * f));
        return (r << 16) | (g << 8) | b;
    }

    /**
     * A splat: a blob `r` pixels across (radius), stretched `elong` along (du,dv) (the way the drop
     * was going) and pushed ahead, with spines and beads thrown off around it, more of them ahead.
     */
    private static void splat(World w, Type t, EnumFacing face, double plane, double cu, double cv, float r,
                              double du, double dv, float elong, float dryScale) {
        painting = t;
        int c0 = colorOf(t), fl = flagsOf(t);
        float a = alphaOf(t);
        int gu0 = (int) Math.floor(cu * 16), gv0 = (int) Math.floor(cv * 16);
        double dl = Math.sqrt(du * du + dv * dv);
        if (dl < 1e-6) { du = 1; dv = 0; } else { du /= dl; dv /= dl; }
        if (r < 0.9f) {
            // a fine drop: a pixel, now and then two
            px(w, face, plane, gu0, gv0, c0, a, dryScale, fl);
            if (Blood.RAND.nextInt(3) == 0) px(w, face, plane, gu0 + (int) Math.round(du), gv0 + (int) Math.round(dv), shade(c0, 0.9f), a, dryScale, fl);
            return;
        }
        float p1 = Blood.RAND.nextFloat() * 6.28f, p2 = Blood.RAND.nextFloat() * 6.28f, p3 = Blood.RAND.nextFloat() * 6.28f;
        float shift = r * elong * 0.6f;
        int R = (int) Math.ceil(r * (1 + elong) + shift + 1);
        for (int y = -R; y <= R; y++) {
            for (int x = -R; x <= R; x++) {
                double al = x * du + y * dv - shift, ac = -x * dv + y * du;
                al /= (1 + elong);
                double d = Math.sqrt(al * al + ac * ac);
                double th = Math.atan2(ac, al);
                double rad = r * (1 + 0.16 * Math.sin(2 * th + p1) + 0.11 * Math.sin(3 * th + p2) + 0.07 * Math.sin(5 * th + p3));
                if (d > rad) continue;
                boolean rim = d > rad - 1.0 && r >= 2f;
                int c = rim ? shade(c0, 0.82f) : ((x * 7 + y * 13 + gu0) & 7) == 0 ? shade(c0, 0.92f) : c0;
                px(w, face, plane, gu0 + x, gv0 + y, c, a, dryScale, fl | (rim ? F_RIM : 0));
            }
        }
        // a wet glint, up and to one side
        if (r >= 2.5f && (fl & F_SCORCH) == 0) {
            int sx = (int) Math.round(-r * 0.35), sy = (int) Math.round(r * 0.3);
            px(w, face, plane, gu0 + sx, gv0 + sy, c0, a, dryScale, fl | F_SHINE);
            if (r >= 4f) px(w, face, plane, gu0 + sx + 1, gv0 + sy, c0, a, dryScale, fl | F_SHINE);
        }
        if ((fl & F_SCORCH) != 0) return;
        // spines with a bead at the end, mostly ahead
        int spines = r >= 1.8f ? 2 + Blood.RAND.nextInt(Math.max(1, (int) (r * 1.3f))) : 0;
        double base = Math.atan2(dv, du);
        for (int s = 0; s < spines; s++) {
            double ang = elong > 0.15f && Blood.RAND.nextInt(3) != 0 ? base + (Blood.RAND.nextDouble() - 0.5) * 1.6 : Blood.RAND.nextDouble() * Math.PI * 2;
            double len = r * (0.5 + Blood.RAND.nextDouble() * 0.9) + 1;
            double ca = Math.cos(ang), sa = Math.sin(ang);
            double start = r * (1 + elong * Math.max(0, ca * du + sa * dv)) * 0.85;
            for (double k = start; k <= start + len; k += 0.7) {
                px(w, face, plane, gu0 + (int) Math.round(ca * k), gv0 + (int) Math.round(sa * k), shade(c0, 0.9f), a, dryScale, fl);
            }
            if (Blood.RAND.nextInt(3) != 0) {
                int bx = gu0 + (int) Math.round(ca * (start + len + 1)), by = gv0 + (int) Math.round(sa * (start + len + 1));
                px(w, face, plane, bx, by, c0, a, dryScale, fl);
                if (r >= 4f && Blood.RAND.nextBoolean()) px(w, face, plane, bx + 1, by, c0, a, dryScale, fl);
            }
        }
        // loose beads further out
        int beads = (int) (r * 1.2f);
        for (int s = 0; s < beads; s++) {
            double ang = elong > 0.15f && Blood.RAND.nextBoolean() ? base + (Blood.RAND.nextDouble() - 0.5) * 1.2 : Blood.RAND.nextDouble() * Math.PI * 2;
            double k = r * (1.4 + Blood.RAND.nextDouble() * 1.4) * (1 + elong * 0.5);
            px(w, face, plane, gu0 + (int) Math.round(Math.cos(ang) * k), gv0 + (int) Math.round(Math.sin(ang) * k), c0, a, dryScale, fl);
        }
    }

    // ------------------------------------------------------------------ what Blood asks for

    /** A drop landed on `face` at (x,y,z): size is the splat's width in blocks, (du,dv) how it skidded. */
    static void land(World w, Type t, EnumFacing face, double x, double y, double z, float size, double du, double dv, double ratio, boolean quiet) {
        double plane, cu, cv;
        switch (face.getAxis()) {
            case Y: plane = y; cu = x; cv = z; break;
            case Z: plane = z; cu = x; cv = y; break;
            default: plane = x; cu = z; cv = y; break;
        }
        float r = size * 16f * 0.5f;
        float elong = ratio > 0.65 ? (float) Math.min(1.1, 0.35 * ratio) : 0f;
        splat(w, t, face, plane, cu, cv, r, du, dv, elong, 1f);
        boolean wet = t.style == Style.LIQUID || t.style == Style.SLIME;
        if (wet && face.getAxis() != EnumFacing.Axis.Y && r >= 2.2f && Blood.RAND.nextInt(100) < 55) {
            // a trickle runs down the wall from it
            Run run = new Run();
            run.t = t; run.face = face; run.plane = plane;
            run.gu = (int) Math.floor(cu * 16) + Blood.RAND.nextInt(3) - 1;
            run.gv = (int) Math.floor(cv * 16) - (int) (r * 0.6f);
            run.rgb = colorOf(t);
            run.left = Math.min(20f, r * (1.4f + Blood.RAND.nextFloat() * 1.6f)) * 1.6f;
            run.speed = 2.5f + Blood.RAND.nextFloat() * 4f;
            RUNS.add(run);
        }
        if (wet && face == EnumFacing.DOWN && r >= 1.6f) {
            Drip d = new Drip();
            d.t = t; d.x = x; d.y = plane; d.z = z;
            d.left = 1 + Blood.RAND.nextInt(Math.max(1, (int) (size * 12)));
            d.next = Blood.clock + 0.8f + Blood.RAND.nextFloat() * 2f;
            DRIPS.add(d);
        }
        if (!quiet && size > 0.35f && Blood.RAND.nextInt(3) == 0) Sfx.splat(t, x, y, z, Math.min(1f, size));
    }

    /** Blood on the floor at height `top`: a pool spreading over `grow` seconds, or a splat. */
    static void ground(World w, Type t, double x, double top, double z, float size, float grow, boolean pool) {
        if (pool || grow >= 1f) {
            Pool p = new Pool();
            p.t = t; p.plane = top; p.cu = x; p.cv = z;
            p.r = size * 16f * 0.5f;
            p.grow = Math.max(0.3f, grow);
            p.born = Blood.clock;
            p.rgb = shade(colorOf(t), 0.86f);
            p.p1 = Blood.RAND.nextFloat() * 6.28f; p.p2 = Blood.RAND.nextFloat() * 6.28f; p.p3 = Blood.RAND.nextFloat() * 6.28f;
            POOLS.add(p);
            pool(w, p, 0.3f);
        } else {
            double a = Blood.RAND.nextDouble() * Math.PI * 2;
            splat(w, t, EnumFacing.UP, top, x, z, size * 16f * 0.42f, Math.cos(a), Math.sin(a), 0f, 1f);
        }
    }

    private static void pool(World w, Pool p, float g) {
        painting = p.t;
        float r = p.r * g;
        int R = (int) Math.ceil(r + 1);
        int gu0 = (int) Math.floor(p.cu * 16), gv0 = (int) Math.floor(p.cv * 16);
        float a = alphaOf(p.t);
        int fl = flagsOf(p.t);
        for (int y = -R; y <= R; y++) {
            for (int x = -R; x <= R; x++) {
                double d = Math.sqrt(x * x + y * y);
                if (d < p.painted - 1.5) continue;   // already painted inside
                double th = Math.atan2(y, x);
                double rad = r * (1 + 0.14 * Math.sin(2 * th + p.p1) + 0.1 * Math.sin(3 * th + p.p2) + 0.06 * Math.sin(7 * th + p.p3));
                if (d > rad) continue;
                boolean rim = d > rad - 1.0;
                px(w, EnumFacing.UP, p.plane, gu0 + x, gv0 + y, rim ? shade(p.rgb, 0.85f) : p.rgb, a, 2.5f, fl | (rim ? F_RIM : 0));
            }
        }
        if (g >= 0.6f && p.r >= 3f && (fl & F_SCORCH) == 0) {
            px(w, EnumFacing.UP, p.plane, gu0 - 1, gv0 + 1, p.rgb, a, 2.5f, fl | F_SHINE);
            px(w, EnumFacing.UP, p.plane, gu0, gv0 + 1, p.rgb, a, 2.5f, fl | F_SHINE);
        }
        p.painted = Math.max(0f, r - 1f);
    }

    /** A smear along the ground, `len` long the way it was dragged (dx,dz), `wid` wide. */
    static void smear(World w, Type t, double x, double top, double z, double dx, double dz, float len, float wid) {
        double l = Math.sqrt(dx * dx + dz * dz);
        if (l < 1e-6) return;
        dx /= l; dz /= l;
        painting = t;
        int c0 = colorOf(t), fl = flagsOf(t);
        float a = alphaOf(t) * 0.9f;
        double L = len * 16, W = wid * 16;
        for (double s = -L * 0.5; s <= L * 0.5; s += 0.7) {
            for (double c = -W * 0.5; c <= W * 0.5; c += 0.7) {
                // streaky: lines along the drag, broken here and there
                if (Blood.RAND.nextInt(10) < 3) continue;
                double px = x * 16 + dx * s - dz * c, pz = z * 16 + dz * s + dx * c;
                int col = ((int) Math.floor(c) & 1) == 0 ? c0 : shade(c0, 0.85f);
                px(w, EnumFacing.UP, top, (int) Math.floor(px), (int) Math.floor(pz), col, a, 0.8f, fl);
            }
        }
    }

    // footprints: rows from the toe ('#' a pixel)
    private static final String[] BOOT = {".##.", "####", "####", "####", ".##.", "....", ".##.", ".##."};
    private static final String[] PAW = {"#.#.#", ".....", ".###.", ".###.", "..#.."};
    private static final String[] SMALL_PAW = {"#.#", "...", ".#."};

    /** A footprint at (x, top, z), walking toward (fx,fz), left or right foot. */
    static void print(World w, Type t, int color, double x, double top, double z, double fx, double fz, boolean left, boolean paw,
                      float size, float strength) {
        painting = t;
        String[] pat = paw ? (size < 0.3f ? SMALL_PAW : PAW) : BOOT;
        int rows = pat.length, cols = pat[0].length();
        // turned to the nearest of the four ways it's walking
        boolean alongX = Math.abs(fx) > Math.abs(fz);
        int sgn = alongX ? (fx > 0 ? 1 : -1) : (fz > 0 ? 1 : -1);
        int gu0 = (int) Math.floor(x * 16), gv0 = (int) Math.floor(z * 16);
        float a = (0.35f + 0.6f * strength) * alphaOf(t);
        int fl = flagsOf(t);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                if (pat[r].charAt(left ? c : cols - 1 - c) != '#') continue;
                if (Blood.RAND.nextFloat() < (1f - strength) * 0.5f) continue;   // the blood running out
                int along = (rows / 2 - r) * sgn, across = (c - cols / 2) * sgn;
                int gu = alongX ? gu0 + along : gu0 - across, gv = alongX ? gv0 + across : gv0 + along;
                px(w, EnumFacing.UP, top, gu, gv, color, a, 0.5f, fl);
            }
        }
    }

    /** Fresh blood under (x,y,z) to step in: its colour (and the blood's type, in `into`), or false. */
    static boolean wet(World w, double x, double y, double z, Blood.Stain into) {
        BlockPos host = new BlockPos(Math.floor(x), Math.floor(y - 0.05), Math.floor(z));
        Face[] arr = FACES.get(host);
        Face f = arr == null ? null : arr[EnumFacing.UP.ordinal()];
        if (f == null || Math.abs(f.plane - y) > 0.3) return false;
        int ci = (int) Math.floor((x - f.bu) * 16), cj = (int) Math.floor((z - f.bv) * 16);
        int n = 0, col = 0;
        float now = Blood.clock;
        for (int j = cj - 3; j <= cj + 3; j++) {
            for (int i = ci - 3; i <= ci + 3; i++) {
                if (i < 0 || i > 15 || j < 0 || j > 15) continue;
                int k = j * 16 + i;
                if (f.alpha[k] <= 0f || (f.flags[k] & F_SCORCH) != 0) continue;
                if (now - f.born[k] > f.dryAt[k] * 0.8f) continue;
                n++;
                col = f.rgb[k];
                into.type = f.type[k];
            }
        }
        if (n < 4 || into.type == null) return false;
        into.color = col;
        return true;
    }

    // ------------------------------------------------------------------ over time

    static void tick(World w, double px, double pz, double range) {
        float now = Blood.clock;
        int tick = (int) (now / DT);
        boolean relight = tick % 10 == 0, recheck = tick % 3 == 0;
        // pools spreading
        for (Iterator<Pool> it = POOLS.iterator(); it.hasNext(); ) {
            Pool p = it.next();
            float g = Math.min(1f, (now - p.born) / p.grow);
            g = 1f - (1f - g) * (1f - g);
            pool(w, p, 0.3f + 0.7f * g);
            if (g >= 1f) it.remove();
        }
        // trickles creeping down, a pixel at a time
        for (Iterator<Run> it = RUNS.iterator(); it.hasNext(); ) {
            Run r = it.next();
            painting = r.t;
            r.acc += r.speed * DT;
            boolean alive = true;
            while (r.acc >= 1f && alive) {
                r.acc -= 1f;
                r.gv--;
                r.left--;
                if (Blood.RAND.nextInt(14) == 0) r.gu += Blood.RAND.nextBoolean() ? 1 : -1;
                float a = alphaOf(r.t);
                alive = px(w, r.face, r.plane, r.gu, r.gv, r.left < 2 ? r.rgb : shade(r.rgb, 0.92f), a, 1f, flagsOf(r.t));
                if (alive && Blood.RAND.nextInt(5) == 0) px(w, r.face, r.plane, r.gu + 1, r.gv, shade(r.rgb, 0.85f), a, 1f, flagsOf(r.t));
                if (r.left <= 0) {
                    // a bead where it stops
                    px(w, r.face, r.plane, r.gu, r.gv - 1, r.rgb, a, 1f, flagsOf(r.t));
                    px(w, r.face, r.plane, r.gu + 1, r.gv - 1, r.rgb, a, 1f, flagsOf(r.t));
                    alive = false;
                }
            }
            if (!alive) it.remove();
        }
        // ceilings dripping
        List<Drip> due = null;
        for (Iterator<Drip> it = DRIPS.iterator(); it.hasNext(); ) {
            Drip d = it.next();
            if (now < d.next) continue;
            d.left--;
            d.next = now + 0.6f + Blood.RAND.nextFloat() * 1.6f;
            if ((d.x - px) * (d.x - px) + (d.z - pz) * (d.z - pz) < range * range) {
                if (due == null) due = new ArrayList<>();
                due.add(d);
            }
            if (d.left <= 0) it.remove();
        }
        if (due != null) {
            for (Drip d : due) {
                double x = d.x + (Blood.RAND.nextDouble() - 0.5) * 0.04, z = d.z + (Blood.RAND.nextDouble() - 0.5) * 0.04;
                Blood.drip(d.t, x, d.y - 0.03, z);
                if (Blood.RAND.nextInt(3) == 0) Sfx.drip(x, d.y, z);
            }
        }
        // the faces: still there? drying, going pixel by pixel, washing in the rain
        List<Face> gone = null;
        for (Face f : ORDER) {
            if (recheck && !onBlock(w, f)) { if (gone == null) gone = new ArrayList<>(); gone.add(f); continue; }
            if (relight) {
                f.light = w.getCombinedLight(f.lightPos, 0);
                // out in the rain (not snow, not under a roof): washed away within a few seconds
                if (!f.washing && f.face != EnumFacing.DOWN && w.isRaining() && w.isRainingAt(f.rainPos)) {
                    f.washing = true;
                    for (int k = 0; k < 256; k++) if (f.alpha[k] > 0f) f.die[k] = Math.min(f.die[k], now + 6f + Blood.RAND.nextFloat() * 10f);
                }
            }
            if (now >= f.nextLook) {
                f.nextLook = now + 0.5f + Blood.RAND.nextFloat() * 0.3f;
                look(f, now);
                if (f.count <= 0) { if (gone == null) gone = new ArrayList<>(); gone.add(f); }
            }
        }
        if (gone != null) for (Face f : gone) remove(f);
    }

    /** Pixels that have had their time go; the others take the look of how dry they are now. */
    private static void look(Face f, float now) {
        for (int k = 0; k < 256; k++) {
            if (f.alpha[k] <= 0f) continue;
            if (now >= f.die[k]) { f.alpha[k] = 0f; f.count--; f.dirty = true; continue; }
            float age = now - f.born[k];
            byte st = (byte) (age < f.dryAt[k] * 0.35f ? 0 : age < f.dryAt[k] ? 1 : 2);
            if (st != f.step[k]) { f.step[k] = st; f.dirty = true; }
        }
    }

    private static boolean onBlock(World w, Face f) {
        if (!w.isBlockLoaded(f.host)) return true;
        IBlockState st = w.getBlockState(f.host);
        if (st.getMaterial() == Material.AIR) return false;
        AxisAlignedBB bb = st.getCollisionBoundingBox(w, f.host);
        if (bb == null || bb.maxX <= bb.minX) return false;
        bb = bb.offset(f.host);
        double plane;
        switch (f.face) {
            case UP: plane = bb.maxY; break;
            case DOWN: plane = bb.minY; break;
            case EAST: plane = bb.maxX; break;
            case WEST: plane = bb.minX; break;
            case SOUTH: plane = bb.maxZ; break;
            default: plane = bb.minZ; break;
        }
        return Math.abs(plane - f.plane) < 1e-3;
    }

    // ------------------------------------------------------------------ drawing

    private static void ensureTexture() {
        if (tex >= 0) return;
        tex = GL11.glGenTextures();
        GlStateManager.bindTexture(tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        IntBuffer zero = BufferUtils.createIntBuffer(TEX * TEX);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, TEX, TEX, 0, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, zero);
        // slot 0: solid white, for the drops
        UPLOAD.clear();
        for (int i = 0; i < 256; i++) UPLOAD.put(0xFFFFFFFF);
        UPLOAD.flip();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, 16, 16, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, UPLOAD);
        for (Face f : ORDER) f.dirty = true;
    }

    private static void wipeSlot(int slot) {
        if (tex < 0 || slot <= 0) return;
        GlStateManager.bindTexture(tex);
        UPLOAD.clear();
        for (int i = 0; i < 256; i++) UPLOAD.put(0);
        UPLOAD.flip();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, (slot % SLOTS_ROW) * 16, (slot / SLOTS_ROW) * 16, 16, 16,
                GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, UPLOAD);
    }

    /** A pixel's colour as it looks now: fresh and bright, tacky and darker, or dried brown. */
    private static int texel(Face f, int k) {
        float a = f.alpha[k];
        if (a <= 0f) return 0;
        int c = f.rgb[k];
        int fl = f.flags[k];
        int st = f.step[k] < 0 ? 0 : f.step[k];
        float r = ((c >> 16) & 255), g = ((c >> 8) & 255), b = (c & 255);
        if ((fl & F_SCORCH) == 0) {
            boolean slime = (fl & F_SLIME) != 0;
            if (st == 1) { r *= slime ? 0.9f : 0.8f; g *= slime ? 0.88f : 0.7f; b *= slime ? 0.88f : 0.68f; }
            else if (st == 2) { r *= slime ? 0.78f : 0.55f; g *= slime ? 0.74f : 0.42f; b *= slime ? 0.74f : 0.38f; a = Math.min(1f, a * 1.03f); }
            if ((fl & F_SHINE) != 0 && st == 0) { r = r + (255 - r) * 0.45f; g = g + (255 - g) * 0.3f; b = b + (255 - b) * 0.3f; }
        }
        int ai = Math.min(255, (int) (a * 255));
        return (ai << 24) | (Math.min(255, (int) r) << 16) | (Math.min(255, (int) g) << 8) | Math.min(255, (int) b);
    }

    private static void upload(Face f) {
        UPLOAD.clear();
        for (int k = 0; k < 256; k++) UPLOAD.put(texel(f, k));
        UPLOAD.flip();
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, (f.slot % SLOTS_ROW) * 16, (f.slot / SLOTS_ROW) * 16, 16, 16,
                GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, UPLOAD);
        f.dirty = false;
    }

    /** Binds the pixel texture (making it if needed); for the drops, its solid white corner. */
    static void bind() {
        ensureTexture();
        GlStateManager.bindTexture(tex);
    }

    /** Texture coordinates of the solid white corner. */
    static final float WHITE_U = 8f / TEX, WHITE_V = 8f / TEX;

    /** Draws every painted face (state set by Blood: blending, polygon offset, no depth writes). */
    static void draw(double cx, double cy, double cz, Blood.Visible vis) {
        if (ORDER.isEmpty()) return;
        bind();
        for (Face f : ORDER) if (f.dirty) upload(f);
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.PARTICLE_POSITION_TEX_COLOR_LMAP);
        for (Face f : ORDER) {
            double p = f.plane + (f.face.getAxisDirection() == EnumFacing.AxisDirection.POSITIVE ? 0.0015 : -0.0015);
            double x0, y0, z0, x1, y1, z1;
            switch (f.face.getAxis()) {
                case Y: x0 = f.umin; x1 = f.umax; y0 = y1 = p; z0 = f.vmin; z1 = f.vmax; break;
                case Z: x0 = f.umin; x1 = f.umax; y0 = f.vmin; y1 = f.vmax; z0 = z1 = p; break;
                default: x0 = x1 = p; y0 = f.vmin; y1 = f.vmax; z0 = f.umin; z1 = f.umax; break;
            }
            if (!vis.test(x0, y0, z0, x1, y1, z1)) continue;
            float shade;
            switch (f.face) {
                case UP: shade = 1f; break;
                case DOWN: shade = 0.5f; break;
                case NORTH: case SOUTH: shade = 0.8f; break;
                default: shade = 0.6f; break;
            }
            int lj = f.light >> 16 & 65535, lk = f.light & 65535;
            float su = (f.slot % SLOTS_ROW) * 16f, sv = (f.slot / SLOTS_ROW) * 16f;
            double[][] q = {{f.umin, f.vmin}, {f.umax, f.vmin}, {f.umax, f.vmax}, {f.umin, f.vmax}};
            for (double[] c : q) {
                float tu = (float) ((su + (c[0] - f.bu) * 16) / TEX), tv = (float) ((sv + (c[1] - f.bv) * 16) / TEX);
                double x, y, z;
                switch (f.face.getAxis()) {
                    case Y: x = c[0]; y = p; z = c[1]; break;
                    case Z: x = c[0]; y = c[1]; z = p; break;
                    default: x = p; y = c[1]; z = c[0]; break;
                }
                buf.pos(x - cx, y - cy, z - cz).tex(tu, tv).color(shade, shade, shade, 1f).lightmap(lj, lk).endVertex();
            }
        }
        tess.draw();
    }
}
