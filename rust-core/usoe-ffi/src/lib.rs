//! JNI boundary for USOE (Java 17 -> 25+ compatible, MC 1.20 -> 26.2).
//!
//! Safety guarantees:
//! - Explicit ABI version negotiation (`USOE_ABI_VERSION`).
//! - Every exported JNI function wraps execution in `std::panic::catch_unwind`.
//! - No panics are ever allowed to unwind across the FFI boundary.
//! - On any mismatch or error, Java cleanly falls back to the original shader pipeline (F-04).

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jdouble, jint, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::Mutex;
use usoe_auto_learning::{PerformanceEvidence, MIN_REQUIRED_SPEEDUP};
use usoe_cache_engine::CacheEngine;
use usoe_common::{blake3_bytes, CacheKey, UsoeEnvironment, UsoeInitResult, UsoeStatus, USOE_ABI_VERSION};
use usoe_comparator::{compare_buffer, BufferFormat, CapturedBuffer, ComparisonPolicy, FirstMismatch};
use usoe_compression::Codec;
use usoe_dependency_tracker::{classify_analysis, ClassificationReport};
use usoe_memory_manager::MemoryBudgetTracker;
use usoe_sandbox_synthetic::{generate_hypotheses, SyntheticHypothesis};
use usoe_shader_analyzer::{analyze_shaderpack, ShaderpackAnalysis};

/// Combined read-only analysis + conservative classification + Sandbox A hypothesis bundle.
#[derive(Debug, Serialize)]
pub struct AnalysisBundle {
    pub status: UsoeStatus,
    pub message: String,
    pub analysis: Option<ShaderpackAnalysis>,
    pub classification: Option<ClassificationReport>,
    pub synthetic_hypotheses: Vec<SyntheticHypothesis>,
}

/// Pure-Rust analysis pipeline (read-only on shaderpack files, safe to run automatically).
pub fn analyze_shaderpack_json(shaderpack_path: &str) -> AnalysisBundle {
    let path = Path::new(shaderpack_path);
    let analysis = match analyze_shaderpack(path) {
        Ok(a) => a,
        Err(e) => {
            return AnalysisBundle {
                status: e.status(),
                message: e.to_string(),
                analysis: None,
                classification: None,
                synthetic_hypotheses: Vec::new(),
            };
        }
    };
    let classification = classify_analysis(&analysis);
    let synthetic_hypotheses = generate_hypotheses(&classification);
    AnalysisBundle {
        status: UsoeStatus::Ok,
        message: format!("analyzed {} passes (read-only)", analysis.passes.len()),
        analysis: Some(analysis),
        classification: Some(classification),
        synthetic_hypotheses,
    }
}

pub struct RuntimeState {
    pub env: UsoeEnvironment,
    pub env_fingerprint_hex: String,
    pub budget: MemoryBudgetTracker,
}

static STATE: Mutex<Option<RuntimeState>> = Mutex::new(None);

/// Pure-Rust initialization logic (unit-testable without a live JVM).
pub fn initialize_json(env_json: &str) -> UsoeInitResult {
    let parsed: UsoeEnvironment = match serde_json::from_str(env_json) {
        Ok(v) => v,
        Err(e) => {
            return UsoeInitResult {
                status: UsoeStatus::InvalidArgument,
                abi_version: USOE_ABI_VERSION,
                core_version: env!("CARGO_PKG_VERSION").to_string(),
                env_fingerprint_hex: String::new(),
                message: format!("invalid environment JSON: {e}"),
            };
        }
    };

    if parsed.abi_version != USOE_ABI_VERSION {
        return UsoeInitResult {
            status: UsoeStatus::AbiMismatch,
            abi_version: USOE_ABI_VERSION,
            core_version: env!("CARGO_PKG_VERSION").to_string(),
            env_fingerprint_hex: String::new(),
            message: format!(
                "ABI mismatch: host={}, core={USOE_ABI_VERSION}",
                parsed.abi_version
            ),
        };
    }

    let fp = parsed.fingerprint();
    let mut hex = String::with_capacity(64);
    for byte in fp {
        hex.push_str(&format!("{byte:02x}"));
    }

    let mut guard = match STATE.lock() {
        Ok(g) => g,
        Err(_) => {
            return UsoeInitResult {
                status: UsoeStatus::InternalPanic,
                abi_version: USOE_ABI_VERSION,
                core_version: env!("CARGO_PKG_VERSION").to_string(),
                env_fingerprint_hex: String::new(),
                message: "state mutex poisoned".into(),
            };
        }
    };

    *guard = Some(RuntimeState {
        env: parsed,
        env_fingerprint_hex: hex.clone(),
        // Default conservative budgets (256 MiB CPU, 512 MiB GPU); adjusted dynamically in P7.
        budget: MemoryBudgetTracker::new(256 * 1024 * 1024, 512 * 1024 * 1024),
    });

    UsoeInitResult {
        status: UsoeStatus::Ok,
        abi_version: USOE_ABI_VERSION,
        core_version: env!("CARGO_PKG_VERSION").to_string(),
        env_fingerprint_hex: hex,
        message: format!(
            "USOE core initialized (allocator={})",
            usoe_memory_manager::active_allocator_name()
        ),
    }
}

/// Pure-Rust shutdown logic.
pub fn shutdown_core() -> UsoeStatus {
    match STATE.lock() {
        Ok(mut guard) => {
            *guard = None;
            UsoeStatus::Ok
        }
        Err(_) => UsoeStatus::InternalPanic,
    }
}

fn to_jstring(env: &mut JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_dev_usoe_bridge_JniNativeBridge_nativeGetAbiVersion(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    USOE_ABI_VERSION as jint
}

#[no_mangle]
pub extern "system" fn Java_dev_usoe_bridge_JniNativeBridge_nativeInitialize(
    mut env: JNIEnv,
    _class: JClass,
    env_json: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let input: String = match env.get_string(&env_json) {
            Ok(s) => s.into(),
            Err(e) => {
                return UsoeInitResult {
                    status: UsoeStatus::InvalidArgument,
                    abi_version: USOE_ABI_VERSION,
                    core_version: env!("CARGO_PKG_VERSION").to_string(),
                    env_fingerprint_hex: String::new(),
                    message: format!("failed to read JNI string: {e}"),
                };
            }
        };
        initialize_json(&input)
    }));

    let payload = match result {
        Ok(init) => init,
        Err(_) => UsoeInitResult {
            status: UsoeStatus::InternalPanic,
            abi_version: USOE_ABI_VERSION,
            core_version: env!("CARGO_PKG_VERSION").to_string(),
            env_fingerprint_hex: String::new(),
            message: "internal panic captured at JNI boundary".into(),
        },
    };

    let json = serde_json::to_string(&payload).unwrap_or_else(|_| {
        "{\"status\":\"InternalPanic\",\"abi_version\":1,\"core_version\":\"0.1.0\",\"env_fingerprint_hex\":\"\",\"message\":\"serialization error\"}".into()
    });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_dev_usoe_bridge_JniNativeBridge_nativeAnalyzeShaderpack(
    mut env: JNIEnv,
    _class: JClass,
    shaderpack_path: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let path: String = match env.get_string(&shaderpack_path) {
            Ok(s) => s.into(),
            Err(e) => {
                return AnalysisBundle {
                    status: UsoeStatus::InvalidArgument,
                    message: format!("failed to read JNI shaderpack path: {e}"),
                    analysis: None,
                    classification: None,
                    synthetic_hypotheses: Vec::new(),
                };
            }
        };
        analyze_shaderpack_json(&path)
    }));

    let payload = match result {
        Ok(bundle) => bundle,
        Err(_) => AnalysisBundle {
            status: UsoeStatus::InternalPanic,
            message: "internal panic captured during shaderpack analysis".into(),
            analysis: None,
            classification: None,
            synthetic_hypotheses: Vec::new(),
        },
    };

    let json = serde_json::to_string(&payload).unwrap_or_else(|_| {
        "{\"status\":\"InternalPanic\",\"message\":\"serialization error\",\"analysis\":null,\"classification\":null,\"synthetic_hypotheses\":[]}".into()
    });
    to_jstring(&mut env, &json)
}

/// Result of strict `0 ULP` verification and conditional `.usoec` LZ4 cache storage.
#[derive(Debug, Serialize)]
pub struct VerifyCacheResult {
    pub status: UsoeStatus,
    pub matched: bool,
    pub cached: bool,
    pub diverging_bytes: usize,
    pub first_mismatch: Option<FirstMismatch>,
    pub expected_hash_hex: String,
    pub actual_hash_hex: String,
    pub raw_bytes: usize,
    pub compressed_bytes: usize,
    pub cache_key_hex: String,
    pub message: String,
}

/// Pure-Rust strict `0 ULP` comparator + verified `.usoec` LZ4 persistence.
/// Caches the buffer ONLY when `matched == true` (0 diverging bits — F-04 / F-05).
pub fn verify_and_cache_rgba32f(
    pass_name: &str,
    width: u32,
    height: u32,
    expected: Vec<u8>,
    candidate: Vec<u8>,
    cache_dir: &str,
) -> VerifyCacheResult {
    let raw_bytes = expected.len();
    let exp_buf = CapturedBuffer {
        name: pass_name.to_string(),
        width,
        height,
        format: BufferFormat::Rgba32F,
        is_intermediate: true,
        bytes: expected,
    };
    let act_buf = CapturedBuffer {
        name: pass_name.to_string(),
        width,
        height,
        format: BufferFormat::Rgba32F,
        is_intermediate: true,
        bytes: candidate,
    };

    let rep = match compare_buffer(&exp_buf, &act_buf, ComparisonPolicy::StrictBitExact) {
        Ok(r) => r,
        Err(e) => {
            return VerifyCacheResult {
                status: e.status(),
                matched: false,
                cached: false,
                diverging_bytes: 0,
                first_mismatch: None,
                expected_hash_hex: String::new(),
                actual_hash_hex: String::new(),
                raw_bytes,
                compressed_bytes: 0,
                cache_key_hex: String::new(),
                message: e.to_string(),
            };
        }
    };

    if !rep.matched {
        return VerifyCacheResult {
            status: UsoeStatus::Ok,
            matched: false,
            cached: false,
            diverging_bytes: rep.diverging_bytes,
            first_mismatch: rep.first_mismatch,
            expected_hash_hex: rep.expected_hash_hex,
            actual_hash_hex: rep.actual_hash_hex,
            raw_bytes,
            compressed_bytes: 0,
            cache_key_hex: String::new(),
            message: format!(
                "REJECTED (strict 0 ULP): {} diverging bytes — NOT cached (F-04/F-05)",
                rep.diverging_bytes
            ),
        };
    }

    let env_fp = STATE
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|s| s.env.fingerprint()))
        .unwrap_or([0u8; 32]);

    let pass_id = u64::from_le_bytes(blake3_bytes(pass_name.as_bytes())[0..8].try_into().unwrap());
    let key = CacheKey {
        schema_version: 1,
        shaderpack_hash: blake3_bytes(b"photon_v1.4.zip:blackbody"),
        options_hash: blake3_bytes(b"default"),
        env_fingerprint: env_fp,
        pass_id,
        chunk_id: None,
        geometry_hash: ((width as u64) << 32) | (height as u64),
        material_hash: 0,
        light_state_hash: 0,
        temporal_epoch: 0,
    };

    let mut engine = match CacheEngine::open_json(Path::new(cache_dir)) {
        Ok(e) => e,
        Err(e) => {
            return VerifyCacheResult {
                status: e.status(),
                matched: true,
                cached: false,
                diverging_bytes: 0,
                first_mismatch: None,
                expected_hash_hex: rep.expected_hash_hex,
                actual_hash_hex: rep.actual_hash_hex,
                raw_bytes,
                compressed_bytes: 0,
                cache_key_hex: key.digest_hex(),
                message: format!("matched 0 ULP, but cache open failed: {e}"),
            };
        }
    };

    let meta = match engine.put(&key, &act_buf.bytes, Codec::Lz4) {
        Ok(m) => m,
        Err(e) => {
            return VerifyCacheResult {
                status: e.status(),
                matched: true,
                cached: false,
                diverging_bytes: 0,
                first_mismatch: None,
                expected_hash_hex: rep.expected_hash_hex,
                actual_hash_hex: rep.actual_hash_hex,
                raw_bytes,
                compressed_bytes: 0,
                cache_key_hex: key.digest_hex(),
                message: format!("matched 0 ULP, but cache write failed: {e}"),
            };
        }
    };

    // Zero implicit trust roundtrip check immediately after write (§13.3).
    let roundtrip_ok = matches!(engine.get_verified(&key), Ok(Some(bytes)) if bytes == act_buf.bytes);
    if !roundtrip_ok {
        return VerifyCacheResult {
            status: UsoeStatus::CorruptedCache,
            matched: true,
            cached: false,
            diverging_bytes: 0,
            first_mismatch: None,
            expected_hash_hex: rep.expected_hash_hex,
            actual_hash_hex: rep.actual_hash_hex,
            raw_bytes,
            compressed_bytes: meta.stored_len as usize,
            cache_key_hex: meta.key_digest_hex,
            message: "cache roundtrip verification failed".into(),
        };
    }

    VerifyCacheResult {
        status: UsoeStatus::Ok,
        matched: true,
        cached: true,
        diverging_bytes: 0,
        first_mismatch: None,
        expected_hash_hex: rep.expected_hash_hex,
        actual_hash_hex: rep.actual_hash_hex,
        raw_bytes,
        compressed_bytes: meta.stored_len as usize,
        cache_key_hex: meta.key_digest_hex,
        message: format!(
            "VERIFIED 0 ULP & CACHED (.usoec LZ4: {} -> {} bytes)",
            raw_bytes, meta.stored_len
        ),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_usoe_bridge_JniNativeBridge_nativeVerifyAndCacheBuffer(
    mut env: JNIEnv,
    _class: JClass,
    pass_name: JString,
    width: jint,
    height: jint,
    expected: JByteArray,
    candidate: JByteArray,
    cache_dir: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name: String = match env.get_string(&pass_name) {
            Ok(s) => s.into(),
            Err(e) => {
                return VerifyCacheResult {
                    status: UsoeStatus::InvalidArgument,
                    matched: false,
                    cached: false,
                    diverging_bytes: 0,
                    first_mismatch: None,
                    expected_hash_hex: String::new(),
                    actual_hash_hex: String::new(),
                    raw_bytes: 0,
                    compressed_bytes: 0,
                    cache_key_hex: String::new(),
                    message: format!("invalid pass_name: {e}"),
                };
            }
        };
        let dir: String = match env.get_string(&cache_dir) {
            Ok(s) => s.into(),
            Err(e) => {
                return VerifyCacheResult {
                    status: UsoeStatus::InvalidArgument,
                    matched: false,
                    cached: false,
                    diverging_bytes: 0,
                    first_mismatch: None,
                    expected_hash_hex: String::new(),
                    actual_hash_hex: String::new(),
                    raw_bytes: 0,
                    compressed_bytes: 0,
                    cache_key_hex: String::new(),
                    message: format!("invalid cache_dir: {e}"),
                };
            }
        };
        let exp_bytes = match env.convert_byte_array(&expected) {
            Ok(b) => b,
            Err(e) => {
                return VerifyCacheResult {
                    status: UsoeStatus::InvalidArgument,
                    matched: false,
                    cached: false,
                    diverging_bytes: 0,
                    first_mismatch: None,
                    expected_hash_hex: String::new(),
                    actual_hash_hex: String::new(),
                    raw_bytes: 0,
                    compressed_bytes: 0,
                    cache_key_hex: String::new(),
                    message: format!("invalid expected array: {e}"),
                };
            }
        };
        let cand_bytes = match env.convert_byte_array(&candidate) {
            Ok(b) => b,
            Err(e) => {
                return VerifyCacheResult {
                    status: UsoeStatus::InvalidArgument,
                    matched: false,
                    cached: false,
                    diverging_bytes: 0,
                    first_mismatch: None,
                    expected_hash_hex: String::new(),
                    actual_hash_hex: String::new(),
                    raw_bytes: 0,
                    compressed_bytes: 0,
                    cache_key_hex: String::new(),
                    message: format!("invalid candidate array: {e}"),
                };
            }
        };
        if width <= 0 || height <= 0 {
            return VerifyCacheResult {
                status: UsoeStatus::InvalidArgument,
                matched: false,
                cached: false,
                diverging_bytes: 0,
                first_mismatch: None,
                expected_hash_hex: String::new(),
                actual_hash_hex: String::new(),
                raw_bytes: 0,
                compressed_bytes: 0,
                cache_key_hex: String::new(),
                message: "width and height must be positive".into(),
            };
        }
        verify_and_cache_rgba32f(&name, width as u32, height as u32, exp_bytes, cand_bytes, &dir)
    }));

    let payload = match result {
        Ok(r) => r,
        Err(_) => VerifyCacheResult {
            status: UsoeStatus::InternalPanic,
            matched: false,
            cached: false,
            diverging_bytes: 0,
            first_mismatch: None,
            expected_hash_hex: String::new(),
            actual_hash_hex: String::new(),
            raw_bytes: 0,
            compressed_bytes: 0,
            cache_key_hex: String::new(),
            message: "internal panic captured during 0 ULP verify+cache".into(),
        },
    };

    let json = serde_json::to_string(&payload).unwrap_or_else(|_| {
        "{\"status\":\"InternalPanic\",\"matched\":false,\"cached\":false,\"message\":\"serialization error\"}".into()
    });
    to_jstring(&mut env, &json)
}

/// Authoritative dual-gate verdict (0 ULP strict equality AND measured GPU speedup >= 1.05x).
#[derive(Debug, Serialize)]
pub struct DualGateVerdict {
    pub approved: bool,
    pub strict_bit_exact_passed: bool,
    pub performance_passed: bool,
    pub speedup_factor: f64,
    pub min_required_speedup: f64,
    pub reason: String,
}

pub fn evaluate_dual_gate(
    strict_bit_exact_passed: bool,
    baseline_gpu_ms: f64,
    candidate_gpu_ms: f64,
) -> DualGateVerdict {
    let perf = PerformanceEvidence::from_timings(baseline_gpu_ms, candidate_gpu_ms);
    let perf_ok = perf.meets_threshold();
    let approved = strict_bit_exact_passed && perf_ok;
    let reason = if approved {
        format!(
            "APPROVED: 0 ULP passed AND measured speedup {:.2}x >= {:.2}x",
            perf.speedup_factor, MIN_REQUIRED_SPEEDUP
        )
    } else if !strict_bit_exact_passed {
        "REJECTED: failed strict 0 ULP equivalence (F-04/F-05)".into()
    } else {
        format!(
            "REJECTED: 0 ULP passed, but speedup {:.2}x < {:.2}x threshold (§14.3)",
            perf.speedup_factor, MIN_REQUIRED_SPEEDUP
        )
    };
    DualGateVerdict {
        approved,
        strict_bit_exact_passed,
        performance_passed: perf_ok,
        speedup_factor: perf.speedup_factor,
        min_required_speedup: MIN_REQUIRED_SPEEDUP,
        reason,
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_usoe_bridge_JniNativeBridge_nativeEvaluateDualGate(
    mut env: JNIEnv,
    _class: JClass,
    strict_passed: jboolean,
    baseline_gpu_ms: jdouble,
    candidate_gpu_ms: jdouble,
) -> jstring {
    let verdict = catch_unwind(|| {
        evaluate_dual_gate(strict_passed == JNI_TRUE, baseline_gpu_ms, candidate_gpu_ms)
    })
    .unwrap_or(DualGateVerdict {
        approved: false,
        strict_bit_exact_passed: false,
        performance_passed: false,
        speedup_factor: 0.0,
        min_required_speedup: MIN_REQUIRED_SPEEDUP,
        reason: "internal panic captured during dual-gate evaluation".into(),
    });
    let json = serde_json::to_string(&verdict).unwrap_or_else(|_| {
        "{\"approved\":false,\"reason\":\"serialization error\"}".into()
    });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_dev_usoe_bridge_JniNativeBridge_nativeShutdown(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    let status = catch_unwind(shutdown_core).unwrap_or(UsoeStatus::InternalPanic);
    status as jint
}

#[cfg(test)]
mod tests {
    use super::*;

    fn valid_env_json(abi: u32) -> String {
        serde_json::to_string(&UsoeEnvironment {
            abi_version: abi,
            minecraft_version: "1.21.4".into(),
            fabric_loader_version: "0.16.10".into(),
            iris_version: "1.8.8".into(),
            usoe_version: "0.1.0".into(),
            java_version: "21".into(),
            gpu_vendor: "TestVendor".into(),
            gpu_renderer: "TestGPU".into(),
            gl_version: "4.6".into(),
            gl_driver: "555.0".into(),
        })
        .unwrap()
    }

    #[test]
    fn init_and_shutdown_succeed_with_matching_abi() {
        let res = initialize_json(&valid_env_json(USOE_ABI_VERSION));
        assert_eq!(res.status, UsoeStatus::Ok);
        assert_eq!(res.env_fingerprint_hex.len(), 64);
        assert_eq!(shutdown_core(), UsoeStatus::Ok);
    }

    #[test]
    fn init_rejects_abi_mismatch() {
        let res = initialize_json(&valid_env_json(USOE_ABI_VERSION + 1));
        assert_eq!(res.status, UsoeStatus::AbiMismatch);
    }

    #[test]
    fn init_rejects_malformed_json() {
        let res = initialize_json("{not valid json");
        assert_eq!(res.status, UsoeStatus::InvalidArgument);
    }
}
