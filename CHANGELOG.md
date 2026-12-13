# Changelog

## 0.4.0
- Pixel blood (default): drops are square pixels; blood paints the blocks' own 16x16 pixels
  (splats, pools, wall trickles, ceiling drips, footprints, smears, scorch), spreads across
  blocks, dries in steps and fades pixel by pixel. The realistic stains are still in the settings.
- The death puff is gone for everything, players and creatures with their own death animation too.
- Pixel wounds (and blood on your weapon): pixel blotches, one per model pixel, in four levels.
- Pixel screen blood: chunky pixel splats, spatter and trickles running down a pixel at a time.

## 0.3.1
- Ice and Fire's dragons keep their bodies when they die (for harvesting): they bleed, but never
  burst, lose parts, or vanish. Any other creature can be given `"keepBody": true` in
  `visceral-blood.json`.
- LAN: the host's game sends the exact causes to friends who have Visceral.

## 0.3.0
- Single player: the exact cause, killer (you or your pet), weapon, crit, sweep and arrow hit
  point come from the game's own server.
- Weapon-aware gore: axes take heads and limbs, blunt weapons crush and cave heads in, spears run
  through. Modded weapons are recognised from what they are and their names.
- Crits spray harder and can cut creatures in half; sweep kills cut them in half; arrow headshots
  pop heads.
- Rain washes stains away outdoors; bleeding bodies knocked along the ground smear.
- Fire: your Fire Aspect or flame kill counts as yours; burnt corpses crumble to ash.
- No vanilla death puff (except for creatures with their own death animation).
- Removed the stump caps.

## 0.2.0
- **Wounds:** hurt creatures get bloody in four levels as they lose health, on any model. Corpses
  and creatures missing a limb are soaked worst.
- Gibs are bloody.
- **Death styles by cause:** explosions blow creatures apart and fling the parts high, fire chars
  them, long falls splatter them, projectiles spray out the far side, and some melee kills take the
  head or a limb off instead of a burst.
- **Footprints**, **flies** over old gore, **blood on your weapon and hand**, and a **body-fall**
  thud.
- Gibs can be kicked, float in water (with a red slick on the surface) and char in lava.
- Long parts (spider legs, tails) fall flat instead of landing upright.
- Pools and big splats spread across neighbouring blocks.
- **Settings screen** with presets (Low/Medium/High/Insane), a switch for every feature, sliders,
  a blood colour button, reload and clear buttons. Also in the pause menu.
- **Mild mode:** dust and bits, no red.
- **Per-creature options** in `visceral-blood.json`.
- F3 line with counts, frame cost and the last death.
- Blood textures rebuilt (thickness, gloss, dried edges); new sounds (organic, meaty).
- Blood on a block goes when the block is broken.
- Stains, droplets and gibs out of view aren't drawn.
- Every part guards itself: a failure is logged and that part switches off, the game keeps running.
- Fixed: a crash when droplets fell into water, gravity too strong, the vanilla death puff after a
  burst.

## 0.1.0
- First version: blood sprays and stains, body-part gibs from any model, limb loss, bleeding,
  blood pools, screen blood, sounds, `visceral-blood.json`.
