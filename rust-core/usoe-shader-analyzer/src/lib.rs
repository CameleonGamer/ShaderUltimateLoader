//! Static GLSL shaderpack analyzer and directed pass dependency graph builder (Spec §6).
//!
//! Security & conservatism invariants:
//! - `#include` resolution blocks path traversal (`..`), absolute paths, and cyclic includes.
//! - Original shaderpack files are opened read-only and never modified (F-01).
//! - Temporal feedback loops (reading a buffer from frame N-1 or reading own write target)
//!   are explicitly marked in the dependency graph.

use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::Read;
use std::path::{Component, Path, PathBuf};
use usoe_common::{blake3_bytes, UsoeError};
use usoe_sandbox_mc::{
    sanitize_zip_entry_name, snapshot_shaderpack_integrity, ShaderpackIntegrityManifest,
    MAX_GLSL_TEXT_ENTRY_BYTES, MAX_ZIP_ENTRIES, MAX_ZIP_TOTAL_BYTES,
};
use zip::ZipArchive;

/// Maximum recursion depth for `#include` resolution to defeat hostile shaderpacks.
pub const MAX_INCLUDE_DEPTH: usize = 32;

/// Uniform declaration extracted from a GLSL source file.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub struct UniformDecl {
    pub glsl_type: String,
    pub name: String,
}

/// Static cost/hotspot counters for a single shader pass (used to prioritize Sandbox B profiling).
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct PassComplexityMetrics {
    pub texture_samples: usize,
    pub expensive_math_calls: usize,
    pub loop_count: usize,
    pub preprocessor_branches: usize,
    pub image_or_atomic_ops: usize,
}

/// Static classification of a helper GLSL function defined inside a pass or its `#include`s.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SubFunctionCandidate {
    pub name: String,
    pub return_type: String,
    /// `true` when the function body references no samplers, no `gl_*` builtins,
    /// no known dynamic uniforms, and no side-effecting intrinsics.
    pub pure_candidate: bool,
    pub references_uniforms: Vec<String>,
    pub calls_expensive_math: usize,
    pub body_bytes: usize,
}

/// Static analysis summary for a single shader pass (e.g., `composite.fsh`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AnalyzedPass {
    pub pass_id: u64,
    pub pass_name: String,
    pub relative_path: String,
    pub stage_order: u32,
    pub source_hash_hex: String,
    pub uniforms: Vec<UniformDecl>,
    pub sampled_buffers: Vec<String>,
    pub write_targets: Vec<String>,
    pub has_unknown_directive: bool,
    pub includes_resolved: Vec<String>,
    /// True when the pass reads a buffer written by itself or unreadably populated from frame N-1.
    pub reads_previous_frame: bool,
    /// Buffers identified as temporal/previous-frame inputs.
    pub temporal_inputs: Vec<String>,
    /// Complexity & hotspot counters for prioritizing real GPU optimization work.
    pub complexity: PassComplexityMetrics,
    /// Pure helper functions discovered inside this pass's expanded GLSL (sub-pass optimization targets).
    pub sub_functions: Vec<SubFunctionCandidate>,
    /// Limits or ambiguities detected during static parsing.
    pub analysis_notes: Vec<String>,
}

/// Directed edge between two passes or from an external input to a pass.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub struct DependencyEdge {
    pub producer: String,
    pub consumer: String,
    pub resource: String,
    pub is_temporal: bool,
}

/// Full static analysis result for a shaderpack.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ShaderpackAnalysis {
    pub manifest: ShaderpackIntegrityManifest,
    pub buffer_formats: BTreeMap<String, String>,
    pub passes: Vec<AnalyzedPass>,
    pub edges: Vec<DependencyEdge>,
    pub warnings: Vec<String>,
}

/// Analyze a shaderpack directory OR `.zip` archive in read-only mode without modifying any file.
pub fn analyze_shaderpack(root: &Path) -> Result<ShaderpackAnalysis, UsoeError> {
    let manifest = snapshot_shaderpack_integrity(root)?;
    let is_zip = root.is_file()
        && root
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case("zip"))
            .unwrap_or(false);

    if is_zip {
        analyze_shaderpack_zip(root, manifest)
    } else {
        analyze_shaderpack_dir(root, manifest)
    }
}

fn analyze_shaderpack_zip(
    zip_path: &Path,
    manifest: ShaderpackIntegrityManifest,
) -> Result<ShaderpackAnalysis, UsoeError> {
    let file = File::open(zip_path)?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| UsoeError::InvalidArgument(format!("invalid shaderpack zip: {e}")))?;
    if archive.len() > MAX_ZIP_ENTRIES {
        return Err(UsoeError::InvalidArgument(format!(
            "shaderpack zip exceeds max entry count ({MAX_ZIP_ENTRIES})"
        )));
    }

    // Load only text files under `shaders/` (supporting both root `shaders/` and `<wrapper>/shaders/`).
    let mut raw_files: BTreeMap<String, String> = BTreeMap::new();
    let mut total_bytes = 0u64;
    for i in 0..archive.len() {
        let entry = archive
            .by_index(i)
            .map_err(|e| UsoeError::InvalidArgument(format!("corrupted zip entry {i}: {e}")))?;
        if entry.is_dir() || entry.is_symlink() {
            continue;
        }
        let normalized = sanitize_zip_entry_name(entry.name())?;
        let lower = normalized.to_ascii_lowercase();
        let relevant = lower.ends_with(".fsh")
            || lower.ends_with(".vsh")
            || lower.ends_with(".gsh")
            || lower.ends_with(".csh")
            || lower.ends_with(".glsl")
            || lower.ends_with(".inc")
            || lower.ends_with("shaders.properties");
        if !relevant {
            continue;
        }
        let mut reader = entry.take(MAX_GLSL_TEXT_ENTRY_BYTES + 1);
        let mut buf = Vec::new();
        reader.read_to_end(&mut buf)?;
        if (buf.len() as u64) > MAX_GLSL_TEXT_ENTRY_BYTES {
            return Err(UsoeError::InvalidArgument(format!(
                "GLSL text entry '{normalized}' exceeded size limit ({MAX_GLSL_TEXT_ENTRY_BYTES} bytes)"
            )));
        }
        total_bytes = total_bytes.saturating_add(buf.len() as u64);
        if total_bytes > MAX_ZIP_TOTAL_BYTES {
            return Err(UsoeError::InvalidArgument(format!(
                "zip text entries exceeded total quota ({MAX_ZIP_TOTAL_BYTES} bytes)"
            )));
        }
        raw_files.insert(normalized, String::from_utf8_lossy(&buf).into_owned());
    }

    // Locate `shaders/` prefix (either "" when at zip root, or "<wrapper>/").
    let shaders_prefix = raw_files
        .keys()
        .find_map(|k| {
            if k.starts_with("shaders/") {
                Some("shaders/".to_string())
            } else {
                k.find("/shaders/").map(|pos| k[..pos + "/shaders/".len()].to_string())
            }
        })
        .ok_or_else(|| {
            UsoeError::InvalidArgument(format!(
                "missing shaders/ directory inside zip {}",
                zip_path.display()
            ))
        })?;

    // Build normalized map keyed relative to `shaders/`.
    let mut shaders_map: BTreeMap<String, String> = BTreeMap::new();
    for (full_path, content) in raw_files {
        if let Some(rel) = full_path.strip_prefix(&shaders_prefix) {
            shaders_map.insert(rel.to_string(), content);
        }
    }

    let buffer_formats = shaders_map
        .get("shaders.properties")
        .map(|s| parse_shaders_properties_str(s))
        .unwrap_or_default();

    // Discover top-level `shaders/*.fsh` AND dimension subdirectories (`world0/`, `world-1/`, `world1/`).
    // Helper directories like `lib/` and `program/` are `#include`d, not standalone root passes.
    let mut pass_keys: Vec<String> = shaders_map
        .keys()
        .filter(|rel| rel.ends_with(".fsh") && is_iris_pass_path(rel))
        .cloned()
        .collect();
    pass_keys.sort_by_key(|rel| {
        let (dim_order, pass_name) = split_dimension_and_pass(rel);
        (dim_order, iris_stage_order(&pass_name), pass_name)
    });

    let mut passes = Vec::new();
    let mut edges = Vec::new();
    // Track written targets separately per dimension so `world0` and `world-1` never collide.
    let mut written_by_dim: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();

    for rel in pass_keys {
        let dim = rel
            .split_once('/')
            .map(|(d, _)| d.to_string())
            .unwrap_or_else(|| "default".to_string());
        let stem = rel.strip_suffix(".fsh").unwrap_or(&rel).to_string();
        let mut include_stack = BTreeSet::new();
        let mut includes_resolved = Vec::new();
        let mut notes = Vec::new();
        let expanded = expand_includes_vfs(
            &shaders_map,
            &rel,
            0,
            &mut include_stack,
            &mut includes_resolved,
            &mut notes,
        )?;
        let written_this_frame = written_by_dim.entry(dim).or_default();
        let pass = build_analyzed_pass(
            &stem,
            format!("shaders/{rel}"),
            &expanded,
            includes_resolved,
            notes,
            &mut edges,
            written_this_frame,
        );
        passes.push(pass);
    }

    Ok(ShaderpackAnalysis {
        manifest,
        buffer_formats,
        passes,
        edges,
        warnings: Vec::new(),
    })
}

fn expand_includes_vfs(
    files: &BTreeMap<String, String>,
    current_rel: &str,
    depth: usize,
    stack: &mut BTreeSet<String>,
    resolved: &mut Vec<String>,
    notes: &mut Vec<String>,
) -> Result<String, UsoeError> {
    if depth > MAX_INCLUDE_DEPTH {
        return Err(UsoeError::InvalidArgument(format!(
            "GLSL #include depth exceeded limit ({MAX_INCLUDE_DEPTH})"
        )));
    }
    let raw = files
        .get(current_rel)
        .ok_or_else(|| UsoeError::InvalidArgument(format!("missing shader entry: {current_rel}")))?;
    if !stack.insert(current_rel.to_string()) {
        return Err(UsoeError::InvalidArgument(format!(
            "cyclic GLSL #include detected: {current_rel}"
        )));
    }

    let parent = current_rel
        .rsplit_once('/')
        .map(|(dir, _)| dir)
        .unwrap_or("");
    let mut output = String::with_capacity(raw.len());
    for line in raw.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("#include") {
            let quoted = rest.trim().trim_matches('"');
            if quoted.is_empty() || quoted.starts_with('<') {
                notes.push(format!("unresolvable include directive: {trimmed}"));
                continue;
            }
            let joined = if let Some(abs_rel) = quoted.strip_prefix('/') {
                abs_rel.to_string()
            } else if parent.is_empty() {
                quoted.to_string()
            } else {
                format!("{parent}/{quoted}")
            };
            let target_rel = match normalize_vfs_path(&joined) {
                Ok(p) => p,
                Err(_) => {
                    notes.push(format!("unsafe #include skipped: {quoted}"));
                    continue;
                }
            };
            if files.contains_key(&target_rel) {
                resolved.push(quoted.to_string());
                let nested = expand_includes_vfs(
                    files,
                    &target_rel,
                    depth + 1,
                    stack,
                    resolved,
                    notes,
                )?;
                output.push_str(&nested);
                output.push('\n');
            } else {
                notes.push(format!("missing included file: {quoted}"));
            }
        } else {
            output.push_str(line);
            output.push('\n');
        }
    }

    stack.remove(current_rel);
    Ok(output)
}

fn normalize_vfs_path(raw: &str) -> Result<String, UsoeError> {
    let mut parts = Vec::new();
    for seg in raw.split(['/', '\\']) {
        if seg.is_empty() || seg == "." {
            continue;
        }
        if seg == ".." {
            if parts.pop().is_none() {
                return Err(UsoeError::InvalidArgument(format!(
                    "#include escapes shaders root: {raw}"
                )));
            }
        } else {
            parts.push(seg);
        }
    }
    Ok(parts.join("/"))
}

fn analyze_shaderpack_dir(
    root: &Path,
    manifest: ShaderpackIntegrityManifest,
) -> Result<ShaderpackAnalysis, UsoeError> {
    let shaders_dir = root.join("shaders");
    if !shaders_dir.is_dir() {
        return Err(UsoeError::InvalidArgument(format!(
            "missing shaders/ directory in {}",
            root.display()
        )));
    }

    let mut warnings = Vec::new();
    let buffer_formats = parse_shaders_properties(&shaders_dir.join("shaders.properties"));

    // Collect fragment passes (.fsh) inside shaders/
    let mut pass_files = Vec::new();
    for entry in fs::read_dir(&shaders_dir)? {
        let entry = entry?;
        let path = entry.path();
        let meta = fs::symlink_metadata(&path)?;
        if meta.file_type().is_symlink() {
            warnings.push(format!("skipped symlink: {}", path.display()));
            continue;
        }
        if meta.is_file() && path.extension().and_then(|e| e.to_str()) == Some("fsh") {
            pass_files.push(path);
        }
    }

    // Sort by Iris execution order so temporal detection tracks intra-frame producers accurately.
    pass_files.sort_by_key(|p| {
        let name = p
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or_default()
            .to_string();
        (iris_stage_order(&name), name)
    });

    let mut passes = Vec::new();
    let mut edges = Vec::new();
    let mut written_this_frame: BTreeMap<String, String> = BTreeMap::new();

    for path in pass_files {
        let stem = path
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("unknown")
            .to_string();
        let rel = format!(
            "shaders/{}",
            path.file_name().and_then(|s| s.to_str()).unwrap_or("unknown")
        );

        let mut include_stack = BTreeSet::new();
        let mut includes_resolved = Vec::new();
        let mut notes = Vec::new();

        let expanded = expand_includes(
            &shaders_dir,
            &path,
            0,
            &mut include_stack,
            &mut includes_resolved,
            &mut notes,
        )?;

        let pass = build_analyzed_pass(
            &stem,
            rel,
            &expanded,
            includes_resolved,
            notes,
            &mut edges,
            &mut written_this_frame,
        );
        passes.push(pass);
    }

    Ok(ShaderpackAnalysis {
        manifest,
        buffer_formats,
        passes,
        edges,
        warnings,
    })
}

#[allow(clippy::too_many_arguments)]
fn build_analyzed_pass(
    stem: &str,
    rel: String,
    expanded: &str,
    includes_resolved: Vec<String>,
    mut notes: Vec<String>,
    edges: &mut Vec<DependencyEdge>,
    written_this_frame: &mut BTreeMap<String, String>,
) -> AnalyzedPass {
    let source_hash_hex = blake3::Hash::from(blake3_bytes(expanded.as_bytes()))
        .to_hex()
        .to_string();
    let pass_id = stable_pass_id(stem, &source_hash_hex);

    let write_targets = parse_write_targets(expanded);
    let stripped = strip_comments(expanded);
    let uniforms = parse_uniforms(&stripped);
    let has_unknown_directive = detect_ambiguous_constructs(&stripped, &mut notes);
    let complexity = compute_complexity_metrics(expanded, &stripped);
    let sub_functions = extract_sub_functions(&stripped, &uniforms);

    let mut sampled_buffers = Vec::new();
    let mut temporal_inputs = Vec::new();
    let mut reads_previous_frame = false;

    for u in &uniforms {
        if u.glsl_type.starts_with("sampler")
            || u.glsl_type.starts_with("isampler")
            || u.glsl_type.starts_with("usampler")
            || u.glsl_type.starts_with("image")
        {
            if is_framebuffer_target(&u.name) {
                sampled_buffers.push(u.name.clone());
                let self_write = write_targets.contains(&u.name);
                if let Some(producer) = written_this_frame.get(&u.name) {
                    if self_write {
                        reads_previous_frame = true;
                        temporal_inputs.push(u.name.clone());
                        edges.push(DependencyEdge {
                            producer: format!("{producer}@prev_frame"),
                            consumer: stem.to_string(),
                            resource: u.name.clone(),
                            is_temporal: true,
                        });
                        notes.push(format!(
                            "pass reads target '{}' while also writing it (ping-pong/temporal)",
                            u.name
                        ));
                    } else {
                        edges.push(DependencyEdge {
                            producer: producer.clone(),
                            consumer: stem.to_string(),
                            resource: u.name.clone(),
                            is_temporal: false,
                        });
                    }
                } else if u.name.starts_with("colortex") {
                    reads_previous_frame = true;
                    temporal_inputs.push(u.name.clone());
                    edges.push(DependencyEdge {
                        producer: "prev_frame".into(),
                        consumer: stem.to_string(),
                        resource: u.name.clone(),
                        is_temporal: true,
                    });
                    notes.push(format!(
                        "buffer '{}' read before any known writer in current frame (assumed temporal/previous-frame)",
                        u.name
                    ));
                } else {
                    edges.push(DependencyEdge {
                        producer: "external_pipeline".into(),
                        consumer: stem.to_string(),
                        resource: u.name.clone(),
                        is_temporal: false,
                    });
                }
            } else {
                edges.push(DependencyEdge {
                    producer: "texture_asset".into(),
                    consumer: stem.to_string(),
                    resource: u.name.clone(),
                    is_temporal: false,
                });
            }
        } else {
            edges.push(DependencyEdge {
                producer: format!("uniform:{}", u.name),
                consumer: stem.to_string(),
                resource: u.name.clone(),
                is_temporal: false,
            });
        }
    }

    for tgt in &write_targets {
        written_this_frame.insert(tgt.clone(), stem.to_string());
    }

    sampled_buffers.sort();
    sampled_buffers.dedup();
    temporal_inputs.sort();
    temporal_inputs.dedup();

    AnalyzedPass {
        pass_id,
        pass_name: stem.to_string(),
        relative_path: rel,
        stage_order: iris_stage_order(stem),
        source_hash_hex,
        uniforms,
        sampled_buffers,
        write_targets,
        has_unknown_directive,
        includes_resolved,
        reads_previous_frame,
        temporal_inputs,
        complexity,
        sub_functions,
        analysis_notes: notes,
    }
}

fn stable_pass_id(name: &str, source_hash_hex: &str) -> u64 {
    let mut h = blake3::Hasher::new();
    h.update(name.as_bytes());
    h.update(b":");
    h.update(source_hash_hex.as_bytes());
    let digest = h.finalize();
    u64::from_le_bytes(digest.as_bytes()[0..8].try_into().unwrap())
}

fn parse_shaders_properties(path: &Path) -> BTreeMap<String, String> {
    let Ok(content) = fs::read_to_string(path) else {
        return BTreeMap::new();
    };
    parse_shaders_properties_str(&content)
}

fn parse_shaders_properties_str(content: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if let Some((k, v)) = trimmed.split_once('=') {
            let key = k.trim();
            if let Some(target_name) = key.strip_suffix("Format") {
                out.insert(target_name.to_string(), v.trim().to_string());
            }
        }
    }
    out
}

fn is_iris_pass_path(rel: &str) -> bool {
    if !rel.contains('/') {
        return true;
    }
    let Some((dir, rest)) = rel.split_once('/') else {
        return false;
    };
    !rest.contains('/') && (dir == "world0" || dir == "world-1" || dir == "world1")
}

fn split_dimension_and_pass(rel: &str) -> (u32, String) {
    let trimmed = rel.strip_suffix(".fsh").unwrap_or(rel);
    if let Some((dir, name)) = trimmed.split_once('/') {
        let dim_order = match dir {
            "world0" => 0,
            "world-1" => 1,
            "world1" => 2,
            _ => 3,
        };
        (dim_order, name.to_string())
    } else {
        (0, trimmed.to_string())
    }
}

fn iris_stage_order(name: &str) -> u32 {
    let bare = name.rsplit_once('/').map(|(_, n)| n).unwrap_or(name);
    if bare.starts_with("shadow") || bare.starts_with("clrwl_shadow") {
        100 + extract_trailing_index(bare).unwrap_or(0)
    } else if bare.starts_with("gbuffers_") || bare.starts_with("clrwl_gbuffers") || bare.starts_with("dh_") {
        200
    } else if bare.starts_with("deferred") {
        300 + extract_trailing_index(bare).unwrap_or(0)
    } else if bare.starts_with("composite") {
        400 + extract_trailing_index(bare).unwrap_or(0)
    } else if bare == "final" {
        900
    } else {
        500
    }
}

fn extract_trailing_index(name: &str) -> Option<u32> {
    let digits: String = name
        .chars()
        .rev()
        .take_while(|c| c.is_ascii_digit())
        .collect::<String>()
        .chars()
        .rev()
        .collect();
    if digits.is_empty() {
        None
    } else {
        digits.parse::<u32>().ok()
    }
}

fn is_framebuffer_target(name: &str) -> bool {
    name.starts_with("colortex")
        || name.starts_with("depthtex")
        || name.starts_with("shadowtex")
        || name.starts_with("shadowcolor")
        || name.starts_with("gcolor")
        || name.starts_with("gdepth")
        || name.starts_with("gnormal")
        || name.starts_with("gaux")
}

fn expand_includes(
    shaders_root: &Path,
    current_file: &Path,
    depth: usize,
    stack: &mut BTreeSet<PathBuf>,
    resolved: &mut Vec<String>,
    notes: &mut Vec<String>,
) -> Result<String, UsoeError> {
    if depth > MAX_INCLUDE_DEPTH {
        return Err(UsoeError::InvalidArgument(format!(
            "GLSL #include depth exceeded limit ({MAX_INCLUDE_DEPTH})"
        )));
    }
    let canonical = fs::canonicalize(current_file)?;
    let root_canonical = fs::canonicalize(shaders_root)?;
    if !canonical.starts_with(&root_canonical) {
        return Err(UsoeError::InvalidArgument(format!(
            "GLSL file escapes shaderpack root: {}",
            current_file.display()
        )));
    }
    if !stack.insert(canonical.clone()) {
        return Err(UsoeError::InvalidArgument(format!(
            "cyclic GLSL #include detected: {}",
            current_file.display()
        )));
    }

    let raw = fs::read_to_string(&canonical)?;
    let mut output = String::with_capacity(raw.len());
    let parent_dir = canonical.parent().unwrap_or(shaders_root);

    for line in raw.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("#include") {
            let quoted = rest.trim().trim_matches('"');
            if quoted.is_empty() || quoted.starts_with('<') {
                notes.push(format!("unresolvable include directive: {trimmed}"));
                continue;
            }
            if quoted.contains("..") {
                return Err(UsoeError::InvalidArgument(format!(
                    "path traversal in #include rejected: {quoted}"
                )));
            }
            let target = if let Some(abs_rel) = quoted.strip_prefix('/') {
                let candidate = root_canonical.join(validate_rel_include(abs_rel)?);
                candidate
            } else {
                parent_dir.join(validate_rel_include(quoted)?)
            };
            if target.is_file() {
                resolved.push(quoted.to_string());
                let nested = expand_includes(
                    &root_canonical,
                    &target,
                    depth + 1,
                    stack,
                    resolved,
                    notes,
                )?;
                output.push_str(&nested);
                output.push('\n');
            } else {
                notes.push(format!("missing included file: {quoted}"));
            }
        } else {
            output.push_str(line);
            output.push('\n');
        }
    }

    stack.remove(&canonical);
    Ok(output)
}

fn validate_rel_include(raw: &str) -> Result<PathBuf, UsoeError> {
    let p = Path::new(raw);
    for comp in p.components() {
        if !matches!(comp, Component::Normal(_)) {
            return Err(UsoeError::InvalidArgument(format!(
                "unsafe #include path rejected: {raw}"
            )));
        }
    }
    Ok(p.to_path_buf())
}

fn parse_write_targets(source: &str) -> Vec<String> {
    let mut targets = Vec::new();
    for segment in source.split("/*") {
        let Some((comment, _rest)) = segment.split_once("*/") else {
            continue;
        };
        let upper = comment.to_ascii_uppercase();
        if let Some(pos) = upper.find("RENDERTARGETS:") {
            let tail = &comment[pos + "RENDERTARGETS:".len()..];
            for token in tail.split(|c: char| c == ',' || c.is_whitespace()) {
                let tok = token.trim();
                if tok.is_empty() {
                    continue;
                }
                if tok.chars().all(|c| c.is_ascii_digit()) {
                    targets.push(format!("colortex{tok}"));
                }
            }
        } else if let Some(pos) = upper.find("DRAWBUFFERS:") {
            let tail = comment[pos + "DRAWBUFFERS:".len()..].trim();
            for ch in tail.chars() {
                if ch.is_ascii_digit() {
                    targets.push(format!("colortex{ch}"));
                } else {
                    break;
                }
            }
        }
    }
    targets.sort();
    targets.dedup();
    targets
}

fn strip_comments(source: &str) -> String {
    let mut out = String::with_capacity(source.len());
    let bytes = source.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if i + 1 < bytes.len() && bytes[i] == b'/' && bytes[i + 1] == b'/' {
            i += 2;
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
        } else if i + 1 < bytes.len() && bytes[i] == b'/' && bytes[i + 1] == b'*' {
            i += 2;
            while i + 1 < bytes.len() && !(bytes[i] == b'*' && bytes[i + 1] == b'/') {
                if bytes[i] == b'\n' {
                    out.push('\n');
                }
                i += 1;
            }
            i = (i + 2).min(bytes.len());
        } else {
            out.push(bytes[i] as char);
            i += 1;
        }
    }
    out
}

fn parse_uniforms(stripped: &str) -> Vec<UniformDecl> {
    let mut out = Vec::new();
    for stmt in stripped.split(';') {
        let normalized = stmt.split_whitespace().collect::<Vec<_>>().join(" ");
        let Some(pos) = normalized.find("uniform ") else {
            continue;
        };
        // Ensure `uniform` is a standalone keyword (not part of an identifier like `my_uniform`).
        if pos > 0 && normalized.as_bytes()[pos - 1].is_ascii_alphanumeric() {
            continue;
        }
        let rest = normalized[pos + "uniform ".len()..].trim();
        let tokens: Vec<&str> = rest.split_whitespace().collect();
        if tokens.len() >= 2 {
            let glsl_type = tokens[0].to_string();
            let raw_name = tokens[1]
                .split('[')
                .next()
                .unwrap_or(tokens[1])
                .trim_end_matches(',');
            if !raw_name.is_empty() {
                out.push(UniformDecl {
                    glsl_type,
                    name: raw_name.to_string(),
                });
            }
        }
    }
    out.sort();
    out.dedup();
    out
}

fn detect_ambiguous_constructs(stripped: &str, notes: &mut Vec<String>) -> bool {
    let mut ambiguous = false;
    for marker in ["imageStore", "atomicAdd", "atomicExchange", "gl_FragCoord"] {
        if stripped.contains(marker) && marker != "gl_FragCoord" {
            ambiguous = true;
            notes.push(format!("side-effecting GLSL intrinsic detected: {marker}"));
        }
    }
    ambiguous
}

fn count_call_occurrences(text: &str, names: &[&str]) -> usize {
    let bytes = text.as_bytes();
    let mut total = 0usize;
    for name in names {
        let nb = name.as_bytes();
        let mut start = 0usize;
        while let Some(rel) = text[start..].find(name) {
            let idx = start + rel;
            let end = idx + nb.len();
            let before_ok = idx == 0 || !(bytes[idx - 1].is_ascii_alphanumeric() || bytes[idx - 1] == b'_');
            let after_ok = end < bytes.len() && bytes[end] == b'(';
            if before_ok && after_ok {
                total += 1;
            }
            start = end;
        }
    }
    total
}

fn compute_complexity_metrics(expanded: &str, stripped: &str) -> PassComplexityMetrics {
    let texture_samples = count_call_occurrences(
        stripped,
        &[
            "texture",
            "texture2D",
            "texture3D",
            "textureLod",
            "textureGrad",
            "texelFetch",
        ],
    );
    let expensive_math_calls = count_call_occurrences(
        stripped,
        &[
            "pow", "exp", "exp2", "log", "log2", "sqrt", "inversesqrt", "sin", "cos", "tan",
            "asin", "acos", "atan",
        ],
    );
    let loop_count = count_call_occurrences(stripped, &["for", "while"])
        + stripped.matches("for ").count()
        + stripped.matches("while ").count();
    let preprocessor_branches = expanded
        .lines()
        .filter(|l| {
            let t = l.trim_start();
            t.starts_with("#if") || t.starts_with("#ifdef") || t.starts_with("#ifndef") || t.starts_with("#elif")
        })
        .count();
    let image_or_atomic_ops = count_call_occurrences(
        stripped,
        &["imageStore", "imageLoad", "atomicAdd", "atomicExchange", "atomicMax", "atomicMin"],
    );

    PassComplexityMetrics {
        texture_samples,
        expensive_math_calls,
        loop_count,
        preprocessor_branches,
        image_or_atomic_ops,
    }
}

fn extract_sub_functions(stripped: &str, uniforms: &[UniformDecl]) -> Vec<SubFunctionCandidate> {
    const ALLOWED_RETURN_TYPES: &[&str] = &[
        "float", "vec2", "vec3", "vec4", "int", "ivec2", "ivec3", "ivec4", "uint", "uvec2",
        "uvec3", "uvec4", "bool", "mat2", "mat3", "mat4",
    ];
    let uniform_names: BTreeSet<&str> = uniforms.iter().map(|u| u.name.as_str()).collect();
    let bytes = stripped.as_bytes();
    let mut out = Vec::new();
    let mut seen = BTreeSet::new();
    // Save bodies temporarily so we can propagate impurity transitively across helper call edges.
    let mut bodies: Vec<String> = Vec::new();
    let mut i = 0usize;
    let mut line_start = true;
    let mut brace_depth = 0usize;

    while i < bytes.len() {
        let ch = bytes[i];
        if ch == b'{' {
            brace_depth += 1;
            line_start = false;
            i += 1;
            continue;
        }
        if ch == b'}' {
            brace_depth = brace_depth.saturating_sub(1);
            line_start = false;
            i += 1;
            continue;
        }
        if brace_depth == 0 && line_start && ch.is_ascii_alphabetic() {
            // Inspect potential top-level function signature ending at `{` before `;`
            let mut end = i;
            while end < bytes.len() && bytes[end] != b'\n' && bytes[end] != b';' && bytes[end] != b'{' {
                end += 1;
            }
            if end < bytes.len() && bytes[end] == b'{' {
                let header = stripped[i..end].trim();
                if let Some(paren_idx) = header.find('(') {
                    if header.ends_with(')') && !header.starts_with('#') {
                        let before = header[..paren_idx].trim();
                        let mut parts = before.split_whitespace();
                        if let (Some(ret_ty), Some(fn_name), None) = (parts.next(), parts.next(), parts.next()) {
                            if ALLOWED_RETURN_TYPES.contains(&ret_ty)
                                && fn_name != "main"
                                && fn_name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
                                && seen.insert(fn_name.to_string())
                            {
                                // Extract matching braced body
                                let body_start = end + 1;
                                let mut depth = 1usize;
                                let mut j = body_start;
                                while j < bytes.len() && depth > 0 {
                                    if bytes[j] == b'{' {
                                        depth += 1;
                                    } else if bytes[j] == b'}' {
                                        depth -= 1;
                                    }
                                    j += 1;
                                }
                                let body = &stripped[body_start..j.saturating_sub(1)];
                                let mut refs = Vec::new();
                                for uname in &uniform_names {
                                    if contains_ident(body, uname) {
                                        refs.push((*uname).to_string());
                                    }
                                }
                                let has_side_effect = body.contains("texture")
                                    || body.contains("texelFetch")
                                    || body.contains("imageStore")
                                    || body.contains("imageLoad")
                                    || body.contains("atomic")
                                    || body.contains("gl_")
                                    || body.contains("dFdx")
                                    || body.contains("dFdy")
                                    || body.contains("discard");
                                let pure_candidate = !has_side_effect && refs.is_empty();
                                let calls_expensive_math = count_call_occurrences(
                                    body,
                                    &[
                                        "pow", "exp", "exp2", "log", "log2", "sqrt",
                                        "inversesqrt", "sin", "cos", "tan", "asin", "acos", "atan",
                                    ],
                                );
                                bodies.push(body.to_string());
                                out.push(SubFunctionCandidate {
                                    name: fn_name.to_string(),
                                    return_type: ret_ty.to_string(),
                                    pure_candidate,
                                    references_uniforms: refs,
                                    calls_expensive_math,
                                    body_bytes: body.len(),
                                });
                                i = j;
                                line_start = true;
                                continue;
                            }
                        }
                    }
                }
            }
        }
        line_start = ch == b'\n';
        i += 1;
    }

    // Fixed-point transitive impurity propagation: if function A calls impure function B,
    // mark A impure as well (conservative rule: when in doubt, do not cache).
    let mut changed = true;
    while changed {
        changed = false;
        let impure_names: Vec<String> = out
            .iter()
            .filter(|f| !f.pure_candidate)
            .map(|f| f.name.clone())
            .collect();
        for (idx, func) in out.iter_mut().enumerate() {
            if !func.pure_candidate {
                continue;
            }
            for imp in &impure_names {
                if count_call_occurrences(&bodies[idx], &[imp.as_str()]) > 0 {
                    func.pure_candidate = false;
                    changed = true;
                    break;
                }
            }
        }
    }

    out
}

fn contains_ident(haystack: &str, ident: &str) -> bool {
    let hb = haystack.as_bytes();
    let ib = ident.as_bytes();
    let mut start = 0usize;
    while let Some(rel) = haystack[start..].find(ident) {
        let idx = start + rel;
        let end = idx + ib.len();
        let before_ok = idx == 0 || !(hb[idx - 1].is_ascii_alphanumeric() || hb[idx - 1] == b'_');
        let after_ok = end == hb.len() || !(hb[end].is_ascii_alphanumeric() || hb[end] == b'_');
        if before_ok && after_ok {
            return true;
        }
        start = end;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn analyzes_micro_shaderpack_and_detects_temporal_feedback() {
        let pack = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let analysis = analyze_shaderpack(&pack).unwrap();

        assert_eq!(analysis.buffer_formats.get("colortex0").map(String::as_str), Some("RGBA16F"));
        assert_eq!(analysis.passes.len(), 3);

        let composite = analysis.passes.iter().find(|p| p.pass_name == "composite").unwrap();
        assert_eq!(composite.write_targets, vec!["colortex1"]);
        assert!(composite.uniforms.is_empty());
        assert!(!composite.reads_previous_frame);

        let composite1 = analysis.passes.iter().find(|p| p.pass_name == "composite1").unwrap();
        assert_eq!(composite1.write_targets, vec!["colortex2"]);
        assert!(!composite1.reads_previous_frame);
        assert!(composite1.sampled_buffers.contains(&"colortex1".to_string()));
        assert!(composite1.uniforms.iter().any(|u| u.name == "worldTime"));
        assert!(composite1.uniforms.iter().any(|u| u.name == "sunAngle"));

        let final_pass = analysis.passes.iter().find(|p| p.pass_name == "final").unwrap();
        assert_eq!(final_pass.write_targets, vec!["colortex0"]);
        assert!(final_pass.reads_previous_frame);
        assert!(final_pass.temporal_inputs.contains(&"colortex0".to_string()));
    }

    #[test]
    fn analyzes_zip_shaderpack_identically_to_directory_including_wrapper_folder() {
        use std::io::Write;
        use zip::write::SimpleFileOptions;
        use zip::ZipWriter;

        let pack_dir = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../test-assets/micro-shaderpack");
        let dir_analysis = analyze_shaderpack(&pack_dir).unwrap();

        for prefix in ["", "MyWrappedPack/"] {
            let zip_path = std::env::temp_dir().join(format!(
                "usoe_zip_test_{}_{}.zip",
                std::process::id(),
                prefix.len()
            ));
            let file = File::create(&zip_path).unwrap();
            let mut writer = ZipWriter::new(file);
            let opts = SimpleFileOptions::default();

            for rel in [
                "shaders/shaders.properties",
                "shaders/composite.fsh",
                "shaders/composite1.fsh",
                "shaders/final.fsh",
            ] {
                let content = fs::read(pack_dir.join(rel)).unwrap();
                writer.start_file(format!("{prefix}{rel}"), opts).unwrap();
                writer.write_all(&content).unwrap();
            }
            writer.finish().unwrap();

            let zip_analysis = analyze_shaderpack(&zip_path).unwrap();
            assert_eq!(zip_analysis.buffer_formats, dir_analysis.buffer_formats);
            assert_eq!(zip_analysis.passes, dir_analysis.passes);
            assert_eq!(zip_analysis.edges, dir_analysis.edges);
            let _ = fs::remove_file(&zip_path);
        }
    }

    #[test]
    fn transitive_impurity_blocks_pure_caller_of_impure_helper() {
        let src = r#"
uniform vec3 cameraPosition;
float impureLeaf(float x) {
    return x + cameraPosition.x;
}
float caller(float y) {
    return impureLeaf(y) * 2.0;
}
float trulyPure(float z) {
    return pow(z, 2.2);
}
"#;
        let uniforms = parse_uniforms(src);
        let funcs = extract_sub_functions(src, &uniforms);
        let leaf = funcs.iter().find(|f| f.name == "impureLeaf").unwrap();
        let caller = funcs.iter().find(|f| f.name == "caller").unwrap();
        let pure = funcs.iter().find(|f| f.name == "trulyPure").unwrap();

        assert!(!leaf.pure_candidate);
        assert!(!caller.pure_candidate);
        assert!(pure.pure_candidate);
        assert_eq!(pure.calls_expensive_math, 1);
    }
}
