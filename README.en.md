# COBBLEVERSE Boot Optimizer

[한국어](README.md) | **English**

A Java Agent (`boot.jar`) + auto-installing Fabric mod that optimizes **client startup time** and **existing singleplayer world join time** for Minecraft 1.21.1 (Fabric) / COBBLEVERSE 1.8.1.

---

## Before & After Benchmark (E2E Measured)

> **v35 Test Environment**: Windows 11, Ryzen 7 7800X3D, RTX 3080, GraalVM JDK 21, Fabric Loader 0.20.1, COBBLEVERSE 1.8.1 (139+ mods, Iris shaders enabled)

| Phase | Before | After (Warm Cache) | Reduction |
| :--- | ---: | ---: | ---: |
| **Client Startup (ModernFix timer)** | `64.67s` | **`~20.1s`** | **-68.9%** |
| **Existing Singleplayer World Join (`Open → Joined`)** | `13.43s` | **`~8.5s`** | **-36.7%** |
| **Time to Playable (incl. Iris Overworld shaders)** | `16.90s` | **`~10.0s`** | **-40.8%** |

- The first launch creates persistent caches (`config/boot_mixin_cache.bin`, `config/boot_iris_glsl_cache.bin`, `config/boot_iris_jcpp_cache.bin`) for reuse on subsequent launches.
- The Mixin cache rebuilds when its format, mod set, or relevant configuration changes.

---

## Installation & Usage

1. Download `cobbleverse-boot-optimizer-1.0.0.jar` from [Releases](../../releases) and place it in your instance's `minecraft/mods/` folder, replacing the previous version.
2. Launch the game **once** — the mod will automatically extract `minecraft/config/boot.jar` during `preLaunch`.
3. Add the following to your launcher's (e.g., PrismLauncher) **JVM Arguments** and relaunch:
   ```text
   -Xverify:none -javaagent:config/boot.jar
   ```

To update an existing agent, close the game and replace `config/boot.jar` with `META-INF/boot.jar` from the mod JAR. Servers can use the same agent and JVM arguments.

---

## Key Optimizations (Expand by Category)

<details>
<summary><strong>1. Class Loading &amp; Mixin Bytecode Caching</strong></summary>

- **Mixin Transformation Cache (`BMX5`, `config/boot_mixin_cache.bin`)**:
  - Caches Fabric/Sponge Mixin runtime bytecode transformations to disk and reuses them when Fabric requests classes on subsequent launches.
  - Automatically excludes patterns with per-run randomized hash suffixes (`@ModifyArgs`, `LocalRefImpl`, `$md$`, `mixinextras$bridge$`) to prevent runtime `NoSuchMethodError` crashes.
  - Incrementally saves additional classes loaded during world join.

</details>

<details>
<summary><strong>2. Cobblemon Resource &amp; Showdown Engine Optimization</strong></summary>

- **Background GraalJS Showdown Pre-warming**:
  - Pre-initializes the GraalJS Showdown runtime on a background thread during startup, eliminating the Showdown wait when joining a world.
  - Reduces initialization overhead via in-memory `checkAccess` indexing and skipping unnecessary dummy battles.
- **Parallel Animation &amp; Model Loading**:
  - Reads and parses `BedrockAnimationRepository` (13,500+ animations) and `VaryingModelRepository` in parallel across 12 threads.
  - Overlaps `reloadCodedAssets` in the background alongside resource reloading.
- **Parallel Cobblemon Server Datapack Reloading**:
  - Moves `ServerResourceReloader` forward into the prepare phase and parses `JsonDataRegistry` (1,025 Pokémon species, moves, abilities, etc.) across 12 threads.
  - Parallelizes `SpawnPool.onServerLoad`.

</details>

<details>
<summary><strong>3. World Join &amp; Datapack Loading Acceleration</strong></summary>

- **12-Thread Vanilla `JsonDataLoader`**:
  - Multi-threads JSON reading and parsing for recipes (9,800+), advancements (7,900+), and loot tables (8,400+).
- **RCTmod Trainer Prefetch &amp; Parallel Loading**:
  - Accelerates loading of 1,700+ trainer JSONs and NPC conversions via background prefetching and 12-thread parallelization (`~2.9s → ~0.3s`).
- **Parallel Cobblemon Raid Dens Loading**:
  - Loads 19,000+ raid boss entries concurrently (`~35ms`).
- **Async RSA KeyPair Pre-generation**:
  - Generates the integrated server's RSA key pair asynchronously in the background so server startup does not block on it.

</details>

<details>
<summary><strong>4. Graphics, Shaders &amp; Deferred UI Initialization</strong></summary>

- **Persistent Iris Shader GLSL / JCPP Disk Cache**:
  - Persists shader preprocessing and transformation outputs to `config/boot_iris_glsl_cache.bin` and `config/boot_iris_jcpp_cache.bin`, significantly reducing Overworld pipeline creation time (`~3.35s → ~1.25s`).
  - Defers unnecessary `Iris.loadShaderpack()` calls during boot until world join or opening the shaderpack settings screen.
- **Lazy MoreCulling Shape Cache**:
  - Defers upfront block shape cache generation at startup to lazy on-demand creation.
- **Fast SplashOverlay Fade-out &amp; Offloading**:
  - Removes post-load splash fade-out delay and offloads selected heavy initializers such as EMF animations and Jankson serialization to worker threads.

</details>

---

## Building from Source (Windows PowerShell)

Install JDK 21 or newer and set `JAVA_HOME` or `PATH`. The script downloads the pinned build dependencies from Maven Central and Fabric Maven and checks their SHA-256 hashes.

```powershell
.\build.ps1
```

Use `-JdkBin` to select a specific JDK's `bin` directory. For an offline build, use `-PrismLibs` with a PrismLauncher `libraries` directory containing the required files.

Build outputs are generated in `dist/cobbleverse-boot-optimizer-1.0.0.jar` and `dist/boot.jar`.
