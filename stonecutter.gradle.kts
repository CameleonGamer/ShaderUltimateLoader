plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "1.21.4" /* [SC] DO NOT EDIT */

// Shared Stonecutter configuration for USOE multi-version adapters.
// Each version subproject provides only thin Minecraft/Iris/OpenGL hooks;
// all core logic lives in `minecraft-mod/common` and the Rust workspace.
