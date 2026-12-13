package com.visceral.client;

import com.visceral.Visceral;
import com.visceral.VisceralConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleExplosion;
import net.minecraft.client.particle.ParticleManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Queue;

/**
 * No death puff, ever: the little cloud of white smoke the game makes when a creature's body goes
 * (players included, and creatures with their own death animation). Around anything dying, the
 * smoke puffs are taken out again right after they're made, before they're ever drawn.
 */
@Mod.EventBusSubscriber(modid = Visceral.MODID, value = Side.CLIENT)
public final class NoPuff {
    private NoPuff() {}

    /** Where each dying creature is (grown to cover where its puff goes), and the last tick it was seen. */
    private static final Map<Integer, Object[]> DYING = new HashMap<>();
    private static Field layersField, queueField;
    private static boolean looked;
    private static int tick;

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Guard.run("NoPuff", NoPuff::onTick0);
    }

    private static void onTick0() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null) { DYING.clear(); return; }
        tick++;
        if (VisceralConfig.enabled) {
            for (Entity e : mc.world.loadedEntityList) {
                if (!(e instanceof EntityLivingBase)) continue;
                EntityLivingBase l = (EntityLivingBase) e;
                if (l.deathTime <= 0 && l.getHealth() > 0f) continue;
                // the game scatters the puff up to a body's width around it
                AxisAlignedBB bb = l.getEntityBoundingBox().grow(l.width + 0.5, 0.5, l.width + 0.5);
                DYING.put(l.getEntityId(), new Object[]{bb, tick});
            }
        }
        if (DYING.isEmpty()) return;
        // the body goes (and puffs) on the tick it's removed, so keep watching a couple of ticks after
        DYING.values().removeIf(o -> tick - (Integer) o[1] > 3);
        if (DYING.isEmpty() || !VisceralConfig.enabled) return;
        strip(mc.effectRenderer);
    }

    @SuppressWarnings("unchecked")
    private static void strip(ParticleManager pm) {
        if (!looked) {
            looked = true;
            for (Field f : ParticleManager.class.getDeclaredFields()) {
                if (f.getType() == ArrayDeque[][].class) { f.setAccessible(true); layersField = f; }
                else if (Queue.class.isAssignableFrom(f.getType()) && queueField == null) { f.setAccessible(true); queueField = f; }
            }
        }
        try {
            if (layersField != null) {
                ArrayDeque<Particle>[][] layers = (ArrayDeque<Particle>[][]) layersField.get(pm);
                for (ArrayDeque<Particle>[] layer : layers) for (ArrayDeque<Particle> q : layer) strip(q);
            }
            if (queueField != null) {
                Object q = queueField.get(pm);
                if (q instanceof Queue) strip((Queue<Particle>) q);
            }
        } catch (IllegalAccessException | RuntimeException ex) {
            layersField = null;
            queueField = null;
        }
    }

    /** For the in-game test: how many smoke-puff particles there are right now. */
    @SuppressWarnings("unchecked")
    static int puffs() {
        Minecraft mc = Minecraft.getMinecraft();
        if (!looked) { DYING.clear(); strip(mc.effectRenderer); }
        int n = 0;
        if (layersField == null) return -2;
        try {
            {
                for (ArrayDeque<Particle>[] layer : (ArrayDeque<Particle>[][]) layersField.get(mc.effectRenderer))
                    for (ArrayDeque<Particle> q : layer) for (Particle p : q) if (p instanceof ParticleExplosion) n++;
            }
        } catch (IllegalAccessException ex) {
            return -1;
        }
        return n;
    }

    private static void strip(Queue<Particle> q) {
        if (q == null || q.isEmpty()) return;
        for (Iterator<Particle> it = q.iterator(); it.hasNext(); ) {
            Particle p = it.next();
            if (!(p instanceof ParticleExplosion)) continue;
            AxisAlignedBB pb = p.getBoundingBox();
            double x = (pb.minX + pb.maxX) * 0.5, y = (pb.minY + pb.maxY) * 0.5, z = (pb.minZ + pb.maxZ) * 0.5;
            for (Object[] o : DYING.values()) {
                if (((AxisAlignedBB) o[0]).contains(new net.minecraft.util.math.Vec3d(x, y, z))) {
                    p.setExpired();
                    it.remove();
                    break;
                }
            }
        }
    }
}
