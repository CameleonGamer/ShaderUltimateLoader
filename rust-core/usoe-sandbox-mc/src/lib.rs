//! Sandbox B orchestrator: isolated Minecraft + Fabric + Iris capture specification.
//!
//! Security and strict-mode invariants (Spec §4.2, §4.3, F-01):
//! - Explicit user consent is mandatory before any isolated instance may launch.
//! - Original shaderpack files are hashed before and after execution and MUST never be modified.
//! - Resource quotas (RAM, CPU wall-clock timeout, GPU frame budget, disk capture quota) are mandatory.
//! - Process isolation is explicitly documented as NOT neutralizing all GPU driver crash risks.

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::Read;
use std::path::{Component, Path, PathBuf};
use usoe_common::{blake3_bytes, UsoeError, UsoeStatus};
use zip::ZipArchive;

/// Zip-bomb protection limits for untrusted shaderpack archives (Spec §4.3).
/// Binary 3D LUT assets (e.g. `iterationT`'s 34.7 MB `AtmoData_*.bin`) are hashed via streaming
/// so RAM stays O(1), while GLSL source files keep a tighter 16 MiB cap in `usoe-shader-analyzer`.
pub const MAX_ZIP_ENTRIES: usize = 10_000;
pub const MAX_ZIP_ENTRY_BYTES: u64 = 128 * 1024 * 1024;
pub const MAX_ZIP_TOTAL_BYTES: u64 = 512 * 1024 * 1024;
pub const MAX_GLSL_TEXT_ENTRY_BYTES: u64 = 16 * 1024 * 1024;

/// Explicit note required by Spec §4.3 documenting the limit of process isolation.
pub const DRIVER_ISOLATION_LIMIT_NOTE: &str =
    "Process isolation protects the host game state and filesystem, but does not neutralize all GPU driver faults or TDR resets.";

/// Mandatory resource quotas for Sandbox B execution.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SandboxQuotas {
    pub max_ram_mb: u64,
    pub max_wall_time_secs: u64,
    pub max_gpu_frame_ms: u64,
    pub max_capture_disk_bytes: u64,
}

impl Default for SandboxQuotas {
    fn default() -> Self {
        Self {
            max_ram_mb: 2048,
            max_wall_time_secs: 180,
            max_gpu_frame_ms: 5000,
            max_capture_disk_bytes: 256 * 1024 * 1024,
        }
    }
}

/// Deterministic test scenarios defined in Spec §4.4.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SandboxScenario {
    SunAndTimeSweep,
    IndoorClosedAndOutdoor,
    MovingLightSources,
    RainFogAndWeather,
    StaticAndMovingCamera,
    BlockAddRemoveModify,
    GeometryMaterialTextureChange,
    DynamicEntitiesParticlesTemporal,
}

impl SandboxScenario {
    pub fn initial_suite() -> Vec<Self> {
        vec![
            Self::SunAndTimeSweep,
            Self::IndoorClosedAndOutdoor,
            Self::MovingLightSources,
            Self::RainFogAndWeather,
            Self::StaticAndMovingCamera,
            Self::BlockAddRemoveModify,
            Self::GeometryMaterialTextureChange,
            Self::DynamicEntitiesParticlesTemporal,
        ]
    }
}

/// Validated launch plan for an isolated Sandbox B Minecraft/Iris instance.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SandboxBLaunchSpec {
    pub shaderpack_path: PathBuf,
    pub isolated_workdir: PathBuf,
    pub minecraft_version: String,
    pub iris_version: String,
    pub java_executable: PathBuf,
    pub quotas: SandboxQuotas,
    pub scenarios: Vec<SandboxScenario>,
    pub user_consent_granted: bool,
    pub allow_network: bool,
}

/// Pre/post integrity manifest proving a shaderpack was never altered on disk (F-01).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ShaderpackIntegrityManifest {
    pub root_hash_hex: String,
    pub file_hashes: BTreeMap<String, String>,
}

/// Compute a deterministic integrity manifest for all files inside a shaderpack directory.
/// Rejects symlinks or escaping paths as untrusted input.
pub fn snapshot_shaderpack_integrity(root: &Path) -> Result<ShaderpackIntegrityManifest, UsoeError> {
    if !root.exists() {
        return Err(UsoeError::InvalidArgument(format!(
            "shaderpack path does not exist: {}",
            root.display()
        )));
    }

    let mut file_hashes = BTreeMap::new();
    if root.is_file() {
        let meta = fs::symlink_metadata(root)?;
        if meta.file_type().is_symlink() {
            return Err(UsoeError::InvalidArgument(
                "symlink shaderpack files are rejected as untrusted input".into(),
            ));
        }
        let is_zip = root
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case("zip"))
            .unwrap_or(false);
        if is_zip {
            collect_zip_hashes(root, &mut file_hashes)?;
        } else {
            let bytes = fs::read(root)?;
            let hash = blake3::Hash::from(blake3_bytes(&bytes)).to_hex().to_string();
            let name = root
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| "shaderpack".into());
            file_hashes.insert(name, hash);
        }
    } else {
        collect_dir_hashes(root, root, &mut file_hashes)?;
    }

    let mut root_hasher = blake3::Hasher::new();
    for (rel, hash) in &file_hashes {
        root_hasher.update(&(rel.len() as u64).to_le_bytes());
        root_hasher.update(rel.as_bytes());
        root_hasher.update(hash.as_bytes());
    }

    Ok(ShaderpackIntegrityManifest {
        root_hash_hex: root_hasher.finalize().to_hex().to_string(),
        file_hashes,
    })
}

fn collect_zip_hashes(zip_path: &Path, out: &mut BTreeMap<String, String>) -> Result<(), UsoeError> {
    let file = File::open(zip_path)?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| UsoeError::InvalidArgument(format!("invalid shaderpack zip archive: {e}")))?;
    if archive.len() > MAX_ZIP_ENTRIES {
        return Err(UsoeError::InvalidArgument(format!(
            "shaderpack zip exceeds max entry count ({MAX_ZIP_ENTRIES})"
        )));
    }

    let mut total_bytes = 0u64;
    for i in 0..archive.len() {
        let entry = archive
            .by_index(i)
            .map_err(|e| UsoeError::InvalidArgument(format!("corrupted zip entry {i}: {e}")))?;
        if entry.is_dir() {
            continue;
        }
        if entry.is_symlink() {
            return Err(UsoeError::InvalidArgument(format!(
                "symlink inside shaderpack zip rejected: {}",
                entry.name()
            )));
        }
        let normalized = sanitize_zip_entry_name(entry.name())?;
        if entry.size() > MAX_ZIP_ENTRY_BYTES {
            return Err(UsoeError::InvalidArgument(format!(
                "zip entry '{normalized}' exceeds size limit ({MAX_ZIP_ENTRY_BYTES} bytes)"
            )));
        }
        // Stream directly into BLAKE3 using a fixed 64 KiB buffer (constant memory even for 3D LUTs).
        let mut reader = entry.take(MAX_ZIP_ENTRY_BYTES + 1);
        let mut hasher = blake3::Hasher::new();
        let mut chunk = [0u8; 64 * 1024];
        let mut entry_bytes = 0u64;
        loop {
            let n = reader.read(&mut chunk)?;
            if n == 0 {
                break;
            }
            entry_bytes = entry_bytes.saturating_add(n as u64);
            if entry_bytes > MAX_ZIP_ENTRY_BYTES {
                return Err(UsoeError::InvalidArgument(format!(
                    "zip entry '{normalized}' inflated beyond size limit ({MAX_ZIP_ENTRY_BYTES} bytes)"
                )));
            }
            total_bytes = total_bytes.saturating_add(n as u64);
            if total_bytes > MAX_ZIP_TOTAL_BYTES {
                return Err(UsoeError::InvalidArgument(format!(
                    "shaderpack zip inflated beyond total quota ({MAX_ZIP_TOTAL_BYTES} bytes)"
                )));
            }
            hasher.update(&chunk[..n]);
        }
        out.insert(normalized, hasher.finalize().to_hex().to_string());
    }
    Ok(())
}

/// Normalizes and validates a zip entry path to defeat zip-slip attacks.
pub fn sanitize_zip_entry_name(raw: &str) -> Result<String, UsoeError> {
    if raw.starts_with('/') || raw.starts_with('\\') || raw.contains(':') {
        return Err(UsoeError::InvalidArgument(format!(
            "absolute/drive zip entry rejected: {raw}"
        )));
    }
    let mut parts = Vec::new();
    for segment in raw.split(['/', '\\']) {
        if segment.is_empty() || segment == "." {
            continue;
        }
        if segment == ".." {
            return Err(UsoeError::InvalidArgument(format!(
                "zip-slip entry rejected: {raw}"
            )));
        }
        parts.push(segment);
    }
    if parts.is_empty() {
        return Err(UsoeError::InvalidArgument(format!(
            "empty zip entry name rejected: {raw}"
        )));
    }
    Ok(parts.join("/"))
}

fn collect_dir_hashes(
    base: &Path,
    current: &Path,
    out: &mut BTreeMap<String, String>,
) -> Result<(), UsoeError> {
    let mut entries: Vec<_> = fs::read_dir(current)?.collect::<Result<Vec<_>, _>>()?;
    entries.sort_by_key(|e| e.file_name());

    for entry in entries {
        let path = entry.path();
        let meta = fs::symlink_metadata(&path)?;
        if meta.file_type().is_symlink() {
            return Err(UsoeError::InvalidArgument(format!(
                "symlink inside shaderpack rejected: {}",
                path.display()
            )));
        }
        if meta.is_dir() {
            collect_dir_hashes(base, &path, out)?;
        } else if meta.is_file() {
            let rel = path
                .strip_prefix(base)
                .map_err(|_| UsoeError::InvalidArgument("path escaped shaderpack root".into()))?;
            let normalized = normalize_relative_path(rel)?;
            let bytes = fs::read(&path)?;
            let hash = blake3::Hash::from(blake3_bytes(&bytes)).to_hex().to_string();
            out.insert(normalized, hash);
        }
    }
    Ok(())
}

fn normalize_relative_path(rel: &Path) -> Result<String, UsoeError> {
    let mut parts = Vec::new();
    for comp in rel.components() {
        match comp {
            Component::Normal(s) => parts.push(s.to_string_lossy().into_owned()),
            _ => {
                return Err(UsoeError::InvalidArgument(format!(
                    "non-normal path component rejected: {}",
                    rel.display()
                )));
            }
        }
    }
    Ok(parts.join("/"))
}

/// Validates that a Sandbox B launch plan satisfies consent, isolation, and quota invariants.
pub fn validate_launch_spec(spec: &SandboxBLaunchSpec) -> Result<UsoeStatus, UsoeError> {
    if !spec.user_consent_granted {
        return Ok(UsoeStatus::ConsentRequired);
    }
    if spec.allow_network {
        return Err(UsoeError::InvalidArgument(
            "Sandbox B must run offline with allow_network = false".into(),
        ));
    }
    if spec.quotas.max_ram_mb == 0
        || spec.quotas.max_wall_time_secs == 0
        || spec.quotas.max_gpu_frame_ms == 0
    {
        return Err(UsoeError::InvalidArgument(
            "Sandbox B quotas must all be strictly positive".into(),
        ));
    }
    if spec.isolated_workdir == spec.shaderpack_path {
        return Err(UsoeError::InvalidArgument(
            "Sandbox B isolated workdir must not point directly at the shaderpack".into(),
        ));
    }
    if spec.isolated_workdir.starts_with(&spec.shaderpack_path) {
        return Err(UsoeError::InvalidArgument(
            "Sandbox B isolated workdir must not be inside the shaderpack directory".into(),
        ));
    }
    if spec.scenarios.is_empty() {
        return Err(UsoeError::InvalidArgument(
            "Sandbox B launch requires at least one scenario".into(),
        ));
    }
    Ok(UsoeStatus::Ok)
}

/// Verifies F-01: original shaderpack integrity manifest is strictly identical before and after capture.
pub fn verify_shaderpack_unchanged(
    before: &ShaderpackIntegrityManifest,
    after: &ShaderpackIntegrityManifest,
) -> Result<(), UsoeError> {
    if before.root_hash_hex != after.root_hash_hex || before.file_hashes != after.file_hashes {
        return Err(UsoeError::CorruptedCache(
            "F-01 violation: shaderpack files changed during execution".into(),
        ));
    }
    Ok(())
}

/// Metadata describing an observed OpenGL pass captured during Sandbox B execution.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CapturedPassTrace {
    pub pass_name: String,
    pub frame_index: u64,
    pub scenario: SandboxScenario,
    pub gpu_elapsed_ns: u64,
    pub read_targets: Vec<String>,
    pub write_targets: Vec<String>,
    pub uniforms_changed: Vec<String>,
    pub raw_capture_path: Option<PathBuf>,
}

/// Structured trace bundle exported by Sandbox B into Auto-Learning.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SandboxBCaptureBundle {
    pub shaderpack_manifest: ShaderpackIntegrityManifest,
    pub minecraft_version: String,
    pub iris_version: String,
    pub gpu_vendor: String,
    pub gpu_renderer: String,
    pub gl_driver: String,
    pub driver_limit_note: String,
    pub scenarios_executed: Vec<SandboxScenario>,
    pub scenarios_not_tested: Vec<SandboxScenario>,
    pub passes: Vec<CapturedPassTrace>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn launch_requires_explicit_consent() {
        let spec = SandboxBLaunchSpec {
            shaderpack_path: PathBuf::from("test-assets/micro-shaderpack"),
            isolated_workdir: PathBuf::from("target/sandbox-b-work"),
            minecraft_version: "1.21.4".into(),
            iris_version: "1.8.8".into(),
            java_executable: PathBuf::from("java"),
            quotas: SandboxQuotas::default(),
            scenarios: SandboxScenario::initial_suite(),
            user_consent_granted: false,
            allow_network: false,
        };
        assert_eq!(validate_launch_spec(&spec).unwrap(), UsoeStatus::ConsentRequired);

        let mut consented = spec.clone();
        consented.user_consent_granted = true;
        assert_eq!(validate_launch_spec(&consented).unwrap(), UsoeStatus::Ok);
    }

    #[test]
    fn rejects_workdir_inside_shaderpack_or_network_enabled() {
        let base = SandboxBLaunchSpec {
            shaderpack_path: PathBuf::from("pack"),
            isolated_workdir: PathBuf::from("pack/sub"),
            minecraft_version: "1.21.4".into(),
            iris_version: "1.8.8".into(),
            java_executable: PathBuf::from("java"),
            quotas: SandboxQuotas::default(),
            scenarios: vec![SandboxScenario::SunAndTimeSweep],
            user_consent_granted: true,
            allow_network: false,
        };
        assert!(validate_launch_spec(&base).is_err());

        let mut net = base.clone();
        net.isolated_workdir = PathBuf::from("sandbox_work");
        net.allow_network = true;
        assert!(validate_launch_spec(&net).is_err());
    }

    #[test]
    fn integrity_manifest_is_deterministic_on_micro_shaderpack() {
        let pack = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let m1 = snapshot_shaderpack_integrity(&pack).unwrap();
        let m2 = snapshot_shaderpack_integrity(&pack).unwrap();
        verify_shaderpack_unchanged(&m1, &m2).unwrap();
        assert_eq!(m1.file_hashes.len(), 4);
        assert!(m1.file_hashes.contains_key("shaders/composite.fsh"));
        assert!(m1.file_hashes.contains_key("shaders/composite1.fsh"));
        assert!(m1.file_hashes.contains_key("shaders/final.fsh"));
        assert!(m1.file_hashes.contains_key("shaders/shaders.properties"));

        let mut tampered = m2.clone();
        tampered.root_hash_hex = "00".repeat(32);
        assert!(verify_shaderpack_unchanged(&m1, &tampered).is_err());
    }

    #[test]
    fn rejects_zip_slip_and_absolute_paths() {
        assert!(sanitize_zip_entry_name("../evil.fsh").is_err());
        assert!(sanitize_zip_entry_name("shaders/../../evil.fsh").is_err());
        assert!(sanitize_zip_entry_name("/etc/passwd").is_err());
        assert!(sanitize_zip_entry_name("C:/Windows/System32/a.dll").is_err());
        assert_eq!(
            sanitize_zip_entry_name("Pack\\shaders\\composite.fsh").unwrap(),
            "Pack/shaders/composite.fsh"
        );
    }
}
