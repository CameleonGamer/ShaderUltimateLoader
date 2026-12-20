# USOE — Matrice de compatibilité (Phase P8)

## 1. Branches Minecraft / Fabric / Iris ciblées (Stonecutter `0.10.1`)

| Branche | Java min. | Mappings | Backend graphique | Iris | Statut local |
| :--- | :---: | :--- | :--- | :--- | :--- |
| **1.20.4** | Java 17 | Yarn | OpenGL uniquement | `1.7.2+1.20.4` (`maven.modrinth:YL57xq9U:hq98tuSS`) | Adaptateur compilé `--release 17` & testé via JNI |
| **1.21.4** | Java 21 | Yarn `1.21.4+build.8` | OpenGL uniquement | `1.8.8+1.21.4-fabric` (`maven.modrinth:YL57xq9U:Ca054sTe`) + Sodium `mc1.21.4-0.6.13-fabric` | **JAR Fabric réel compilé & remappé** (`usoe-fabric-0.1.0+mc1.21.4.jar`, 746 Ko) |
| **26.2** | Java 25+ | Mojang un-obfuscated | OpenGL ou Vulkan (expérimental) | `1.11.4+26.2-fabric` (`maven.modrinth:YL57xq9U:gxZWWnKH`) | Adaptateur compilé `--release 25` & repli propre **Vulkan → désactivé (F-04)** vérifié |

> **Remarque 26.2** : Minecraft 26.2 introduit un backend Vulkan expérimental aux côtés d'OpenGL (Fabric Loom `1.17`, Gradle `9.5.1`, Fabric Loader `0.19.3+`). Le backend initial d'USOE étant strictement **OpenGL** (§10.1), `Mc262IrisAdapter.isCompatibleRuntime()` retourne `false` lorsque Vulkan ou un backend inconnu est actif.

## 2. Features Rust natives et contrainte toolchain locale

| Feature Cargo | Rôle | État sur la machine locale (`devkitPro/msys2` gcc) | État MSVC / Linux / MinGW standard |
| :--- | :--- | :--- | :--- |
| *(default)* | Cœur complet, BLAKE3, `.usoec` + LZ4, index atomique JSON, JNI | **Compilé & 28/28 tests OK** | Compilé & OK |
| `usoe-cache-engine/sqlite` | Index hybride **SQLite WAL** (`rusqlite`) | Non compilable avec `devkitPro/msys2` (chemins `\` dans `cc-rs`) | Prêt via `buildRustCoreFull` |
| `usoe-compression/zstd-c` | Compression persistante **Zstandard** | Non compilable avec `devkitPro/msys2` | Prêt via `buildRustCoreFull` |
| `mimalloc` | Allocateur mémoire optionnel à benchmarker | Optionnel (à benchmarker hors `devkitPro`) | Prêt via `buildRustCoreFull` |

## 3. Matrice shaderpacks & GPU / pilotes (à compléter en Sandbox B réelle)

| Shaderpack | GPU / Pilote | Version MC / Iris | Scénarios exécutés | Intégrité F-01 | Équivalence `0 ULP` F-05 |
| :--- | :--- | :--- | :--- | :---: | :---: |
| `micro-shaderpack` (CI) | CPU / headless | `1.20.4` / `1.21.4` / `26.2` | Analyse statique + Sandbox A + P4/P6 ref | OK | OK |
| **Complementary Reimagined** | *(à tester en Sandbox B après consentement)* | `1.21.4` / `26.2` | Soleil, intérieur/extérieur, lumières mobiles, pluie/brouillard, caméra, blocs | *(à vérifier)* | *(à vérifier)* |

## 4. Limites connues et garanties de repli
- Une identité **bit-à-bit (`0 ULP`)** n'est garantie que dans **le même environnement matériel/logiciel** (même empreinte BLAKE3).
- L'isolation de processus de la Sandbox B **ne neutralise pas** tous les crashs/TDR du pilote graphique (§4.3).
- Tout échec d'ABI, de SHA-256 du binaire natif, de corruption `.usoec`, d'absence d'Iris, ou de backend non-OpenGL désactive proprement USOE (**F-04**) sans altérer le shader original.
