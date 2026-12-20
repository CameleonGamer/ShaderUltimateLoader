# USOE — Universal Shader Optimization Engine

Moteur d'optimisation hybride **Rust + Fabric/Iris (Java)** conçu pour accélérer les shaderpacks Minecraft **sans jamais modifier les fichiers d'origine sur disque (F-01)** et en privilégiant la fidélité **bit-à-bit (`0 ULP`)** avec double porte de validation (`0 ULP` **et** gain mesuré `>= 1,05x`, §14.3).

> **État actuel** : alpha fonctionnelle jouable sur **Minecraft `1.21.4`** (Iris `1.8.8` + Sodium `0.6.13`, testée sur `NVIDIA GeForce RTX 4070`). Les adaptateurs `1.20.4` et `26.2` (repli Vulkan → désactivé) sont prêts sous forme de squelettes multi-versions.

## Architecture
- **`rust-core/`** (13 crates, `cargo test --workspace`) :
  - `usoe-common`, `usoe-compression` (`.usoec` LZ4 / BLAKE3), `usoe-memory-manager`
  - `usoe-sandbox-mc` (intégrité pré/post dir & `.zip` en streaming 64 KiB, consentement Sandbox B)
  - `usoe-shader-analyzer` (analyse GLSL lecture seule, `#include`, `world0`/`world-1`/`world1`, fonctions pures candidates)
  - `usoe-dependency-tracker`, `usoe-sandbox-synthetic` (Sandbox A)
  - `usoe-comparator` (`StrictBitExact` `0 ULP` + `DiagnosticEpsilon`)
  - `usoe-cache-engine`, `usoe-auto-learning`, `usoe-precomputation`, `usoe-runtime`, `usoe-ffi` (JNI `cdylib`)
- **`minecraft-mod/`** :
  - `common/` : bridge JNI (`NativeLibraryLoader` avec vérification SHA-256), config, consentement
  - `versions/1.21.4/` : mod Fabric complet (`CompositePassCache`, `ShadowPassCache` + `IrisPipelineShadowCacheMixin`, `IrisPassProfiler`, `GlTimerProbe` en `GL_TIMESTAMP`, `GpuLutVerifier`)
  - `versions/1.20.4/` et `versions/26.2/` : adaptateurs multi-versions
- **`test-assets/micro-shaderpack/`** : fixture CI interne minimale (lecture seule).

## Prérequis
- **JDK 21** (`Eclipse Adoptium jdk-21.0.11.10-hotspot`)
- **Rust** (`stable`, toolchain GNU/MSVC) pour compiler `usoe_ffi.dll`

## Lancement rapide (Windows)
Double-cliquez sur **`launch-client.bat`** (ou lancez-le depuis un terminal) :
```bat
launch-client.bat
```
Le script configure `JAVA_HOME` sur JDK 21 et exécute `gradlew.bat :minecraft-mod:versions:1.21.4:runClient --no-daemon`.

### Build & tests manuels
```powershell
cargo test --workspace
cargo build --release -p usoe-ffi
.\gradlew.bat :minecraft-mod:versions:1.21.4:build --no-daemon
```

## Commandes en jeu (`/usoe`)
| Commande | Effet |
| :--- | :--- |
| `/usoe status` | État natif, GPU, `frameGpu` (`GL_TIMESTAMP`), caches actifs |
| `/usoe passes` / `/usoe hotspots` / `/usoe report` | Résultat d'analyse statique lecture seule du shaderpack actif |
| `/usoe profile` | Capture GPU `GL_TIMESTAMP` par passe sur 60 frames |
| `/usoe verify` | Preuve GPU double porte (`blackbody` LUT + cache inter-frames `RGBA32F`) |
| `/usoe cache on\|off\|stats\|reset` | Cache inter-frames `CompositeRenderer` (`0 ULP` + `>= 1,05x` + auto-blacklist) |
| `/usoe shadow on\|off\|stats\|reset` | Cache ombres + `shadowcomp` (volumes voxel / lightmaps) |
| `/usoe shadow mode strict\|perf` | `strict` (`0 ULP` défaut) ou `perf` (**opt-in**, non `0 ULP`) |
| `/usoe shadow cell <1-16> \| sunstep <1-200> \| warmup <1-16> \| maxage <0-600>` | Réglages fins du mode `perf` |
| `/usoe consent grant\|revoke` | Consentement explicite Sandbox B |

## Licence & contenu tiers
Aucun shaderpack tiers (`.zip`), sauvegarde Minecraft, log ou binaire natif compilé n'est versionné dans ce dépôt.
