# VexBot Manhunt (Fabric 1.21.11, VexBot 3.1.15)

## Build with GitHub Actions
1. Create a repository and upload everything in this folder, including `.github/` and `libs/`.
2. Open the Actions tab; the `build` workflow runs on push.
3. Download the `vex-manhunt` artifact. Use the jar without `-sources` in its name.

## Install
Put these in `mods/`: Fabric API, VexBot 3.1.15, vex-manhunt. Cheats/OP required.

## Play (you run, bot hunts)
    /manhunt runner <yourName>
    /manhunt bot hunter
    /manhunt start 30

## Other commands
    /manhunt bot runner            experimental fleeing bot
    /manhunt bot hunter hunter2    extra hunters
    /manhunt hunter <player>       human hunter, gets a tracking compass
    /manhunt status
    /manhunt stop

## How it works (v3, offline)
- After your head start the bot chases you for at least 90 seconds. After that, if you get more than 64 blocks away, it gathers; within 32 blocks it chases again. Change with `/manhunt range 32 64`.
- It chops, mines, hunts animals, places a crafting table and a furnace, and smelts in the real furnace with plank fuel.
- Crafting takes place at the table, but sticks are counted as planks and no crafting screen is used.
- It replaces broken pickaxes. It can sense ores within 16 blocks through walls.
- It cannot use portals; it teleports after you 15 s after you change dimension.
- Death drops its items and it starts over.
- `/manhunt status` shows what it is doing.
