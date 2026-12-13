package com.visceral.client;

import com.visceral.Visceral;
import com.visceral.VisceralConfig;
import com.visceral.client.BloodTypes.Type;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.IResource;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Wounds: hurt creatures get bloody. The more hurt, the more blood soaks into their skin, fur or
 * scales (four levels); creatures missing a limb and corpses are soaked worst. Their armour too.
 *
 * Works on any model, modded ones included: the blood isn't painted into the creature's texture
 * (every model lays its texture out differently) but projected onto the model as it's drawn, through
 * a spare texture slot, so each body part gets its own pattern. It darkens the creature's own
 * colours toward the blood's, so it's lit like the rest of the creature and never glows.
 */
@Mod.EventBusSubscriber(modid = Visceral.MODID, value = Side.CLIENT)
public final class Wounds {
    private Wounds() {}

    private static final ResourceLocation MASKS = new ResourceLocation(Visceral.MODID, "textures/fx/wounds.png");
    private static final int N = 128;
    private static int[][] masks;          // 4 levels of blood (alpha 0-255)
    /** Pixel blood: the same four levels as hard-edged pixel blotches, PN x PN, one texel per model pixel. */
    private static final int PN = 32;
    private static int[][] pixelMasks;
    private static boolean loadFailed;
    private static final Map<Integer, DynamicTexture> TEX = new HashMap<>();
    private static final FloatBuffer PLANE = BufferUtils.createFloatBuffer(4);
    private static int active;
    /** Forced levels: corpses and gibs (entity id -> level). */
    private static final Map<Integer, Integer> FORCED = new HashMap<>();

    static boolean on() {
        return VisceralConfig.enabled && VisceralConfig.extras.wounds && !VisceralConfig.extras.mild;
    }

    /** How bloody a creature is: 0 none, 1-4. */
    static int level(EntityLivingBase e) {
        Integer f = FORCED.get(e.getEntityId());
        if (f != null) return f;
        if (e.deathTime > 0) return 4;
        float max = Math.max(1f, e.getMaxHealth());
        float hurt = 1f - e.getHealth() / max;
        int lv = hurt < 0.12f ? 0 : hurt < 0.35f ? 1 : hurt < 0.6f ? 2 : hurt < 0.8f ? 3 : 4;
        if (Gibs.lost(e.getEntityId()) != null) lv = Math.max(lv, 3);
        return lv;
    }

    static void force(int entityId, int lv) {
        FORCED.put(entityId, lv);
    }

    static void forget(int entityId) {
        FORCED.remove(entityId);
    }

    // ------------------------------------------------------------------ while a creature is drawn

    @SubscribeEvent(priority = EventPriority.LOW)
    public static void onRenderPre(RenderLivingEvent.Pre<EntityLivingBase> event) {
        Guard.run("Wounds.onRenderPre", () -> onRenderPre0(event));
    }

    private static void onRenderPre0(RenderLivingEvent.Pre<EntityLivingBase> event) {
        if (active > 0) end();   // a creature before this one never finished (another mod skipped its Post)
        unswap();
        if (!on()) return;
        EntityLivingBase e = event.getEntity();
        if (!BloodTypes.options(e).wounds) return;
        int lv = level(e);
        if (lv <= 0) return;
        Type t = BloodTypes.of(e);
        if (t.none() || t.glows()) return;   // no blood soaking into a ghost, a golem or a blaze
        // pixel blood: painted straight into its skin, each blood pixel one of its own pixels
        if (PixelBlood.on() && swapSkin(e, t.color, lv)) return;
        if (begin(t.color, lv, e.getEntityId())) active = 1;
    }

    // ------------------------------------------------------------------ pixel wounds: in the skin itself

    private static Map<ResourceLocation, ITextureObject> texMap;
    private static boolean texMapLooked;
    private static ResourceLocation swappedRl;
    private static ITextureObject swappedOrig;
    private static final Map<String, DynamicTexture> SKINS = new HashMap<>();

    /** The game's own table of loaded textures (found by what's in it). */
    @SuppressWarnings("unchecked")
    private static Map<ResourceLocation, ITextureObject> texMap(ResourceLocation probe) {
        if (texMap != null || texMapLooked) return texMap;
        TextureManager tm = Minecraft.getMinecraft().getTextureManager();
        for (java.lang.reflect.Field f : TextureManager.class.getDeclaredFields()) {
            if (!Map.class.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Map<?, ?> m = (Map<?, ?>) f.get(tm);
                if (m != null && m.get(probe) instanceof ITextureObject) {
                    texMap = (Map<ResourceLocation, ITextureObject>) m;
                    break;
                }
            } catch (IllegalAccessException | RuntimeException ignored) {
            }
        }
        texMapLooked = texMap != null;
        return texMap;
    }

    /**
     * While this creature is drawn, its texture is swapped for a copy with blood painted into it
     * (pixel by pixel, more for each level); put back when it's done. Works for any creature whose
     * texture can be read, modded ones included; false if not (then the projected wounds are used).
     */
    private static boolean swapSkin(EntityLivingBase e, int color, int lv) {
        ResourceLocation rl = ModelParts.texture(e);
        if (rl == null) return false;
        int[] px = ModelParts.texturePixels(rl);
        if (px.length <= 2) return false;
        Map<ResourceLocation, ITextureObject> m = texMap(rl);
        if (m == null) return false;
        ITextureObject orig = m.get(rl);
        if (orig == null || orig instanceof DynamicTexture) return false;
        DynamicTexture skin = skin(rl, px, color, lv, Math.abs(e.getEntityId() % 3));
        m.put(rl, skin);
        swappedRl = rl;
        swappedOrig = orig;
        return true;
    }

    private static DynamicTexture skin(ResourceLocation rl, int[] px, int color, int lv, int variant) {
        String key = rl + "|" + color + "|" + lv + "|" + variant;
        DynamicTexture skin = SKINS.get(key);
        if (skin == null) {
            if (SKINS.size() > 256) { for (DynamicTexture t : SKINS.values()) t.deleteGlTexture(); SKINS.clear(); }
            skin = bloodied(px, color, lv, rl.hashCode() * 31 + variant);
            SKINS.put(key, skin);
        }
        return skin;
    }

    /** Pixel blood: binds a bloodied copy of `tex` (for a gib); false if that texture can't be read. */
    static boolean bindBloodySkin(ResourceLocation tex, int color, int lv, int variant) {
        int[] px = ModelParts.texturePixels(tex);
        if (px.length <= 2) return false;
        GlStateManager.bindTexture(skin(tex, px, color, lv, Math.abs(variant % 3)).getGlTextureId());
        return true;
    }

    private static void unswap() {
        if (swappedRl == null) return;
        if (texMap != null) texMap.put(swappedRl, swappedOrig);
        swappedRl = null;
        swappedOrig = null;
    }

    /**
     * A copy of a skin with blood in it: blotches dropped on its pixel grid (the same ones each time
     * for this skin, more of them for each level, some running down a pixel or two), soaked darker
     * where they overlap. The skin's own shading shows through, so it still looks like that skin.
     */
    private static DynamicTexture bloodied(int[] px, int color, int lv, int seed) {
        int w = px[0], h = px[1];
        java.util.Random r = new java.util.Random(seed);
        int[] cover = new int[w * h];
        float scale = Math.max(1f, w / 64f);
        int[] per = {4, 9, 16, 26};
        int blobs = Math.round(per[lv - 1] * (w * h) / 2048f);
        for (int b = 0; b < blobs; b++) {
            int cx = r.nextInt(w), cy = r.nextInt(h);
            float rad = (0.7f + r.nextFloat() * (0.9f + 0.5f * lv)) * scale;
            int R = (int) Math.ceil(rad + 1);
            float p1 = r.nextFloat() * 6.28f;
            for (int y = -R; y <= R; y++) {
                for (int x = -R; x <= R; x++) {
                    double th = Math.atan2(y, x);
                    if (Math.sqrt(x * x + y * y) > rad * (1 + 0.25 * Math.sin(2 * th + p1))) continue;
                    int xx = cx + x, yy = cy + y;
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                    cover[yy * w + xx]++;
                }
            }
            if (r.nextInt(3) == 0) {
                int len = 1 + r.nextInt(Math.max(1, (int) (2 * scale) + 1));
                for (int y = 1; y <= len && cy + R + y < h; y++) cover[(cy + (int) rad + y) * w + cx]++;
            }
        }
        DynamicTexture t = new DynamicTexture(w, h);
        int[] out = t.getTextureData();
        float br = ((color >> 16) & 255), bg = ((color >> 8) & 255), bb = (color & 255);
        for (int i = 0; i < w * h; i++) {
            int o = px[2 + i];
            int a = o >>> 24;
            if (cover[i] == 0 || a == 0) { out[i] = o; continue; }
            float lum = (((o >> 16) & 255) + ((o >> 8) & 255) + (o & 255)) / 765f;
            float f = (0.72f + 0.5f * lum) * (cover[i] >= 2 ? 0.78f : 1f);
            out[i] = (a << 24) | (Math.min(255, (int) (br * f)) << 16) | (Math.min(255, (int) (bg * f)) << 8) | Math.min(255, (int) (bb * f));
        }
        t.updateDynamicTexture();
        return t;
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderPost(RenderLivingEvent.Post<EntityLivingBase> event) {
        Guard.run("Wounds.onRenderPost", () -> onRenderPost0(event));
    }

    private static void onRenderPost0(RenderLivingEvent.Post<EntityLivingBase> event) {
        if (active > 0) end();
        unswap();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderWorld(RenderWorldLastEvent event) {
        Guard.run("Wounds.onRenderWorld", () -> onRenderWorld0(event));
    }

    private static void onRenderWorld0(RenderWorldLastEvent event) {
        if (active > 0) end();
        unswap();
    }

    /**
     * Turns the blood on for what's drawn next: texture slot 2 holds the blood pattern for this
     * colour and level, its coordinates made from each part's own position (so it needs no UVs),
     * multiplied over the colours below it.
     */
    static boolean begin(int color, int lv, int seed) {
        return begin(color, lv, seed, false);
    }

    /**
     * As begin(); `flat` lays the pattern straight along x and y (for a held item, which is flat: its
     * blood pixels then line up with its own pixels).
     */
    static boolean begin(int color, int lv, int seed, boolean flat) {
        DynamicTexture tex = texture(color, lv);
        if (tex == null) return false;
        try {
            GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit + 1);
            GlStateManager.enableTexture2D();
            GlStateManager.bindTexture(tex.getGlTextureId());
            GL11.glTexEnvi(GL11.GL_TEXTURE_ENV, GL11.GL_TEXTURE_ENV_MODE, GL11.GL_MODULATE);
            float k = PixelBlood.on() ? 16f / PN : 1.7f, o1 = (seed * 0.6180339f) % 1f, o2 = (seed * 0.4142135f) % 1f;
            GL11.glTexGeni(GL11.GL_S, GL11.GL_TEXTURE_GEN_MODE, GL11.GL_OBJECT_LINEAR);
            boolean axis = flat && PixelBlood.on();
            PLANE.clear(); PLANE.put(k).put(axis ? 0f : 0.31f * k).put(axis ? 0f : 0.77f * k).put(axis ? 0f : o1).flip();
            GL11.glTexGen(GL11.GL_S, GL11.GL_OBJECT_PLANE, PLANE);
            GL11.glTexGeni(GL11.GL_T, GL11.GL_TEXTURE_GEN_MODE, GL11.GL_OBJECT_LINEAR);
            PLANE.clear(); PLANE.put(axis ? 0f : 0.23f * k).put(k).put(axis ? 0f : 0.53f * k).put(axis ? 0f : o2).flip();
            GL11.glTexGen(GL11.GL_T, GL11.GL_OBJECT_PLANE, PLANE);
            // (straight to GL, not GlStateManager: its texgen switches aren't kept per slot, and the
            // End portal relies on them for slot 0)
            GL11.glEnable(GL11.GL_TEXTURE_GEN_S);
            GL11.glEnable(GL11.GL_TEXTURE_GEN_T);
            return true;
        } finally {
            GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        }
    }

    static void end() {
        active = 0;
        GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit + 1);
        GL11.glDisable(GL11.GL_TEXTURE_GEN_S);
        GL11.glDisable(GL11.GL_TEXTURE_GEN_T);
        GlStateManager.disableTexture2D();
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
    }

    // ------------------------------------------------------------------ the textures

    /** The pattern for one blood colour and level: white (no change) where clean, the blood's colour where soaked. */
    private static DynamicTexture texture(int color, int lv) {
        boolean pixel = PixelBlood.on();
        int key = (color << 4) | (lv << 1) | (pixel ? 1 : 0);
        DynamicTexture t = TEX.get(key);
        if (t != null) return t;
        int n;
        int[] m;
        if (pixel) {
            if (pixelMasks == null) pixelMasks = pixelMasks();
            n = PN;
            m = pixelMasks[lv - 1];
        } else {
            if (!loadMasks()) return null;
            n = N;
            m = masks[lv - 1];
        }
        t = new DynamicTexture(n, n);
        int[] px = t.getTextureData();
        // soaked blood is darker than splashed blood; and it never goes fully black on the creature
        float br = ((color >> 16) & 255) / 255f, bg = ((color >> 8) & 255) / 255f, bb = (color & 255) / 255f;
        float lift = 1.25f;
        br = Math.min(1f, br * lift); bg = Math.min(1f, bg * lift); bb = Math.min(1f, bb * lift);
        for (int i = 0; i < n * n; i++) {
            float a = m[i] / 255f * 0.92f;
            int r = (int) (255 * (1f - a + a * br)), g = (int) (255 * (1f - a + a * bg)), b = (int) (255 * (1f - a + a * bb));
            px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        t.updateDynamicTexture();
        TEX.put(key, t);
        return t;
    }

    /**
     * The four levels as pixel blotches, worked out here (no picture): blobs of blood dropped one
     * after another onto a grid that wraps round (the pattern repeats seamlessly over the body), each
     * level keeping the ones before it and adding more, from a few spots to a soaking. Two strengths
     * of pixel: soaked, and darker still where blobs overlap.
     */
    private static int[][] pixelMasks() {
        java.util.Random r = new java.util.Random(0x5EED);
        int[] cover = new int[PN * PN];
        int[][] out = new int[4][];
        int[] blobs = {5, 11, 19, 30};
        int done = 0;
        for (int lv = 0; lv < 4; lv++) {
            for (; done < blobs[lv]; done++) {
                int cx = r.nextInt(PN), cy = r.nextInt(PN);
                float rad = 1.2f + r.nextFloat() * (1.5f + lv * 0.9f);
                float p1 = r.nextFloat() * 6.28f, p2 = r.nextFloat() * 6.28f;
                int R = (int) Math.ceil(rad * 1.3f);
                for (int y = -R; y <= R; y++) {
                    for (int x = -R; x <= R; x++) {
                        double th = Math.atan2(y, x);
                        double rr = rad * (1 + 0.22 * Math.sin(2 * th + p1) + 0.15 * Math.sin(3 * th + p2));
                        if (Math.sqrt(x * x + y * y) > rr) continue;
                        int k = ((cy + y + PN) % PN) * PN + (cx + x + PN) % PN;
                        cover[k]++;
                    }
                }
                // a drip or two below it
                int drips = r.nextInt(3);
                for (int d = 0; d < drips; d++) {
                    int dx = cx + r.nextInt(3) - 1, len = 2 + r.nextInt(4);
                    for (int y = 0; y < len; y++) cover[((cy + R + y) % PN) * PN + (dx + PN) % PN]++;
                }
            }
            int[] m = new int[PN * PN];
            for (int i = 0; i < m.length; i++) m[i] = cover[i] == 0 ? 0 : cover[i] == 1 ? 190 : 255;
            out[lv] = m;
        }
        return out;
    }

    private static boolean loadMasks() {
        if (masks != null) return true;
        if (loadFailed) return false;
        try {
            IResource res = Minecraft.getMinecraft().getResourceManager().getResource(MASKS);
            BufferedImage img;
            try (InputStream in = res.getInputStream()) {
                img = ImageIO.read(in);
            }
            masks = new int[4][N * N];
            for (int lv = 0; lv < 4; lv++) {
                for (int y = 0; y < N; y++) {
                    for (int x = 0; x < N; x++) masks[lv][y * N + x] = (img.getRGB(lv * N + x, y) >>> 24) & 255;
                }
            }
            return true;
        } catch (Exception ex) {
            loadFailed = true;
            Visceral.LOG.warn("Visceral: couldn't load the wound textures: {}", ex.toString());
            return false;
        }
    }

    /** After a resource reload the textures are made again (and a resource pack's wounds.png is used). */
    public static void reload() {
        for (DynamicTexture t : TEX.values()) t.deleteGlTexture();
        TEX.clear();
        unswap();
        for (DynamicTexture t : SKINS.values()) t.deleteGlTexture();
        SKINS.clear();
        texMap = null;
        texMapLooked = false;
        masks = null;
        pixelMasks = null;
        loadFailed = false;
    }
}
