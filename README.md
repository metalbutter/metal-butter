<p align="center"><img src="images/logo.png" width="200" alt="Metal Butter logo"></p>

<h1 align="center">Metal Butter</h1>

Makes Minecraft on Mac feel like butter. Way less delay, way more FPS, and the game still looks the same.

## How fast is it?

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="images/results-dark.svg">
  <img src="images/results-light.svg" alt="Metal Butter: 901 FPS, 1% low 555, 1.14 ms GPU time. Vulkan: 303 FPS, 1% low 194, 2.43 ms GPU time.">
</picture>

That's on my M5 Max in 4K with 32 chunks and VSync off, tested with version 1.0. Vulkan is just normal Minecraft. I counted what the display really showed, not the number in F3.

Mouse delay in PvP: **about 1 ms, normal Minecraft has about 10**. Your mouse and monitor add a bit on top of both.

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
