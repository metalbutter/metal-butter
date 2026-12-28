<p align="center"><img src="images/logo.png" width="200" alt="Metal Butter logo"></p>

<h1 align="center">Metal Butter</h1>

A Metal 4 renderer for Minecraft on Mac.

## How fast is it?

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="images/results-dark.svg">
  <img src="images/results-light.svg" alt="Average FPS: Metal Butter 937, Vulkan 292, MetalRender 276, Ciderlight 212, Pure Metal 156. 1% low: Metal Butter 536, MetalRender 194, Vulkan 190, Pure Metal 119, Ciderlight 112. Max FPS: Pure Metal 4,771, Ciderlight 2,786, Metal Butter 2,692, Vulkan 309, MetalRender 253. Mouse delay: Metal Butter 1.1 ms, Ciderlight 9.3, Vulkan 11.8, MetalRender 13.1, Pure Metal 16.3.">
</picture>

Tested on an M5 Max in 4K, VSync off, Minecraft 26.4.1. Vulkan is normal Minecraft.

| | World | Chunks |
|---|---|---|
| Average FPS and 1% low | normal world, standing, looking around and flying | 32 |
| Max FPS | empty world, looking at the sky | 8 |
| Mouse delay | small PvP arena | 8 |

Average FPS and 1% low only count what really gets to the screen. F3 can show more: Pure Metal says 468 in the normal world, but only 156 get to the screen. The max FPS is the number from F3.

Your mouse and monitor add a bit of delay on top, for every mod.

<details>
<summary>How I tested</summary>

All on the same day, in the same worlds, with a bot that does the same thing every time. 20 to 30 seconds per test. Metal Butter and Vulkan are the average of two runs (max FPS and the 1% low of Metal Butter: one run), the others one run each.

Versions: Pure Metal 1.4.1, MetalRender 2.1.2 and Ciderlight 0.1.21, with their normal settings. Only Ciderlight's shaders were off, because the others don't use any by default. With Vulkan and MetalRender, only about half of the delay measurements could be read.

</details>

And the mouse delay is so good. Going from Vulkan to this while PvPing was insane. When I knock someone back, it's so smooth that it almost feels like slow motion, I can see every single detail. It literally feels like I'm playing on butter, that's why it's called that.

## What's new in 2.0

- even less delay
- the cursor doesn't skip in recordings anymore when your inventory is open
- resource packs with their own block shaders work
- no more short freeze when an FPS limit ends
- if the game runs out of memory, it saves your world first
- a bunch of small fixes

## Install

You need Minecraft 26.4.1 with Fabric, and a Mac with Apple Silicon on macOS 26 or newer.

1. If you still have Metal Four, delete `metalfour-1.0.jar`. They don't work together.
2. Download the jar from the releases page.
3. Put it in your `mods` folder and start the game.

## Good to know

- Doesn't work with Sodium.
- No shaders. It's supposed to look like normal Minecraft.
- I only tested it on my own Mac. Yours should work too, but your numbers will be different.
- It's best in full screen on an external monitor. On the MacBook's own screen you get less FPS.
- Apple's Metal HUD shows the wrong FPS with this mod.

## Build it yourself

You need Xcode and JDK 25.

```
./build.sh MINECRAFT_JAR LIBRARIES_FOLDER
```

## License

[GPL v3](LICENSE)
