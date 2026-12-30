# Olicraft Dungeons 3.1.0

Plugin for Paper 1.21.11 / Java 21.

## Build the JAR with GitHub Actions
1. Create a GitHub repository.
2. Upload the contents of this ZIP to the repository root (the `pom.xml` must be at the root).
3. Push to the `main` branch.
4. Open the **Actions** tab and wait for **Build Olicraft Dungeons** to finish.
5. Download the `OlicraftDungeons-3.1.0` artifact. The plugin JAR is inside `target/`.

You can also build locally with `mvn clean package`.

## Main features in this source
- Six dungeon tiers: A, B, E, F, S and S+.
- Separate dungeon instances, waves and tier bosses.
- Compact arena layout with an entrance room, connecting passage, combat chambers and boss chamber.
- Adventure mode inside a dungeon; Survival after leaving.
- `/dungeon leave` and `/dungeon end` return players to the actual surface spawn of the configured exit world.
- Wave-clear chests unlock after a room/wave; the final two chests are copper chests and unlock after the boss.
- Tier reward tables include materials and enchantment-ready weapons/armor.
- Random surface portal markers inside the configured world's WorldBorder; portals are removed on the 60-minute cycle and new ones spawn only if at least one player is online.
- `/dungeon coordinats` opens a GUI. Hovering a tier icon shows the coordinates of an active portal of that tier.
- Scroll chests spawn near spawn every 30 minutes when players are online. Each successful scroll chest contains exactly one tiered scroll.
- Right-click a scroll to open a tier GUI. If a dungeon of that tier is already occupied, a confirmation GUI appears before joining it.
- Admin command `/dungeon givescroll <player> <tier>`.

## Commands
- `/dungeon coordinats`
- `/dungeon enter <A|B|E|F|S|S+>`
- `/dungeon invite <player>`
- `/dungeon join <owner>`
- `/dungeon invade <owner>`
- `/dungeon accept`
- `/dungeon leave`
- `/dungeon end` (admin)
- `/dungeon givescroll <player> <tier>` (admin)
- `/dungeon reload` (admin)

## Configuration
Edit `plugins/OlicraftDungeons/config.yml` after the first server start.
Set `settings.instance-world`, `settings.spawn-world`, and `settings.exit-world` to the correct world names. By default the 24 instances are built in a reserved sky area at Y=200, starting at X/Z=-600 with 80-block spacing (fits a 2000-block border centered at 0). If your border center or world differs, adjust `instance-origin-x`, `instance-origin-z`, `instance-origin-y` and `instance-world`. Random portals are placed within that world's WorldBorder.
