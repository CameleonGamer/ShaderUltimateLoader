//! Shared domain types, ABI versioning, deterministic hashing, and strict-mode invariants
//! for USOE (Universal Shader Optimization Engine).

use serde::{Deserialize, Serialize};
use thiserror::Error;

/// Explicit ABI version checked across the Java <-> Rust boundary.
/// Any mismatch MUST cleanly disable USOE and fall back to the original shader pipeline (F-04).
pub const USOE_ABI_VERSION: u32 = 1;

/// Magic header for versioned binary cache files (`.usoec`).
pub const USOEC_MAGIC: [u8; 4] = *b"USOE";

/// Current binary cache container format version.
pub const USOEC_FORMAT_VERSION: u16 = 1;

/// Stable status codes returned across the FFI boundary.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum UsoeStatus {
    Ok = 0,
    Disabled = 1,
    AbiMismatch = 2,
    InvalidArgument = 3,
    CorruptedCache = 4,
    UnsupportedEnvironment = 5,
    ConsentRequired = 6,
    IoError = 7,
    InternalPanic = 255,
}

/// Errors produced by core USOE operations.
#[derive(Debug, Error)]
pub enum UsoeError {
    #[error("ABI mismatch: host expected {expected}, native library is {actual}")]
    AbiMismatch { expected: u32, actual: u32 },

    #[error("Invalid argument: {0}")]
    InvalidArgument(String),

    #[error("Corrupted or invalid cache artifact: {0}")]
    CorruptedCache(String),

    #[error("Compression error: {0}")]
    Compression(String),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("Serialization error: {0}")]
    Serialization(#[from] serde_json::Error),
}

impl UsoeError {
    pub fn status(&self) -> UsoeStatus {
        match self {
            UsoeError::AbiMismatch { .. } => UsoeStatus::AbiMismatch,
            UsoeError::InvalidArgument(_) => UsoeStatus::InvalidArgument,
            UsoeError::CorruptedCache(_) => UsoeStatus::CorruptedCache,
            UsoeError::Compression(_) => UsoeStatus::CorruptedCache,
            UsoeError::Io(_) => UsoeStatus::IoError,
            UsoeError::Serialization(_) => UsoeStatus::InvalidArgument,
        }
    }
}

/// Conservative three-class classification of shader passes/computations (Spec §2.3).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PassClass {
    /// Proven invariant inputs and bit-exact equivalence in the declared environment.
    ExactStatic,
    /// Reusable only when every tracked dependency matches its validated key.
    Conditional,
    /// Default fallback: unknown, ambiguous, temporal, or unsafe to cache.
    DynamicUnsafe,
}

impl Default for PassClass {
    fn default() -> Self {
        Self::DynamicUnsafe
    }
}

/// Independent visibility/contribution/residency state per resource or chunk (Spec §8.1, F-06, F-07).
/// Camera culling MUST NEVER suppress lighting contributions (shadows, GI, reflections).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct VisibilityMasks {
    /// Whether the element participates in the camera's visible render pass.
    pub render_visible: bool,
    /// Whether the element can contribute to shadows, GI, reflections, or off-screen passes.
    pub lighting_contribution: bool,
    /// Whether the backing resource is currently resident in memory/VRAM.
    pub memory_resident: bool,
}

impl VisibilityMasks {
    /// Returns true if the element must NOT be culled from lighting/shadow passes.
    pub fn must_keep_for_lighting(&self) -> bool {
        self.lighting_contribution
    }

    /// Returns true if the element may be evicted from GPU residency without changing logical output
    /// (provided it can be reloaded identically on demand).
    pub fn can_evict_residency(&self) -> bool {
        !self.render_visible && !self.lighting_contribution && self.memory_resident
    }
}

/// Execution environment fingerprint used to scope strict profiles and caches (Spec §5.3, §5.4).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UsoeEnvironment {
    pub abi_version: u32,
    pub minecraft_version: String,
    pub fabric_loader_version: String,
    pub iris_version: String,
    pub usoe_version: String,
    pub java_version: String,
    pub gpu_vendor: String,
    pub gpu_renderer: String,
    pub gl_version: String,
    pub gl_driver: String,
}

impl UsoeEnvironment {
    /// Computes a deterministic BLAKE3 fingerprint for this hardware/software environment.
    pub fn fingerprint(&self) -> [u8; 32] {
        let mut hasher = blake3::Hasher::new();
        for field in [
            self.abi_version.to_string(),
            self.minecraft_version.clone(),
            self.fabric_loader_version.clone(),
            self.iris_version.clone(),
            self.usoe_version.clone(),
            self.java_version.clone(),
            self.gpu_vendor.clone(),
            self.gpu_renderer.clone(),
            self.gl_version.clone(),
            self.gl_driver.clone(),
        ] {
            let bytes = field.as_bytes();
            hasher.update(&(bytes.len() as u64).to_le_bytes());
            hasher.update(bytes);
        }
        *hasher.finalize().as_bytes()
    }
}

/// Deterministic, versioned cache key covering all relevant dependencies (Spec §7.4).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CacheKey {
    pub schema_version: u32,
    pub shaderpack_hash: [u8; 32],
    pub options_hash: [u8; 32],
    pub env_fingerprint: [u8; 32],
    pub pass_id: u64,
    pub chunk_id: Option<u64>,
    pub geometry_hash: u64,
    pub material_hash: u64,
    pub light_state_hash: u64,
    pub temporal_epoch: u64,
}

impl CacheKey {
    /// Computes a canonical 32-byte BLAKE3 digest for indexing and integrity verification.
    pub fn digest(&self) -> [u8; 32] {
        let mut hasher = blake3::Hasher::new();
        hasher.update(&self.schema_version.to_le_bytes());
        hasher.update(&self.shaderpack_hash);
        hasher.update(&self.options_hash);
        hasher.update(&self.env_fingerprint);
        hasher.update(&self.pass_id.to_le_bytes());
        match self.chunk_id {
            Some(id) => {
                hasher.update(&[1u8]);
                hasher.update(&id.to_le_bytes());
            }
            None => {
                hasher.update(&[0u8]);
            }
        }
        hasher.update(&self.geometry_hash.to_le_bytes());
        hasher.update(&self.material_hash.to_le_bytes());
        hasher.update(&self.light_state_hash.to_le_bytes());
        hasher.update(&self.temporal_epoch.to_le_bytes());
        *hasher.finalize().as_bytes()
    }

    pub fn digest_hex(&self) -> String {
        blake3::Hash::from(self.digest()).to_hex().to_string()
    }
}

/// Utility helper to hash arbitrary byte slices using BLAKE3.
pub fn blake3_bytes(data: &[u8]) -> [u8; 32] {
    *blake3::hash(data).as_bytes()
}

/// Initialization result returned from Rust to Java.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UsoeInitResult {
    pub status: UsoeStatus,
    pub abi_version: u32,
    pub core_version: String,
    pub env_fingerprint_hex: String,
    pub message: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_env() -> UsoeEnvironment {
        UsoeEnvironment {
            abi_version: USOE_ABI_VERSION,
            minecraft_version: "1.21.4".into(),
            fabric_loader_version: "0.16.10".into(),
            iris_version: "1.8.8".into(),
            usoe_version: "0.1.0".into(),
            java_version: "21".into(),
            gpu_vendor: "TestVendor".into(),
            gpu_renderer: "TestRenderer".into(),
            gl_version: "4.6".into(),
            gl_driver: "1.0.0".into(),
        }
    }

    #[test]
    fn default_pass_class_is_dynamic_unsafe() {
        assert_eq!(PassClass::default(), PassClass::DynamicUnsafe);
    }

    #[test]
    fn visibility_masks_separate_camera_and_lighting() {
        let offscreen_caster = VisibilityMasks {
            render_visible: false,
            lighting_contribution: true,
            memory_resident: true,
        };
        assert!(offscreen_caster.must_keep_for_lighting());
        assert!(!offscreen_caster.can_evict_residency());

        let unused = VisibilityMasks {
            render_visible: false,
            lighting_contribution: false,
            memory_resident: true,
        };
        assert!(unused.can_evict_residency());
    }

    #[test]
    fn env_fingerprint_changes_on_driver_change() {
        let env1 = sample_env();
        let mut env2 = env1.clone();
        env2.gl_driver = "1.0.1".into();
        assert_ne!(env1.fingerprint(), env2.fingerprint());
    }

    #[test]
    fn cache_key_digest_is_deterministic_and_sensitive() {
        let env_fp = sample_env().fingerprint();
        let key1 = CacheKey {
            schema_version: 1,
            shaderpack_hash: blake3_bytes(b"pack-v1"),
            options_hash: blake3_bytes(b"opts-default"),
            env_fingerprint: env_fp,
            pass_id: 42,
            chunk_id: Some(7),
            geometry_hash: 100,
            material_hash: 200,
            light_state_hash: 300,
            temporal_epoch: 0,
        };
        let key1_clone = key1.clone();
        assert_eq!(key1.digest(), key1_clone.digest());

        let mut key2 = key1.clone();
        key2.light_state_hash = 301;
        assert_ne!(key1.digest(), key2.digest());

        let mut key3 = key1.clone();
        key3.chunk_id = None;
        assert_ne!(key1.digest(), key3.digest());
    }
}
