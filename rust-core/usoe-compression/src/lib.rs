//! Lossless compression codecs (LZ4 for hot cache, Zstandard for persistent storage)
//! and versioned `.usoec` binary envelope with mandatory BLAKE3 integrity verification.

use usoe_common::{blake3_bytes, UsoeError, USOEC_FORMAT_VERSION, USOEC_MAGIC};

/// Fixed binary envelope header length:
/// magic (4) + format_version (2) + codec (1) + flags (1) + uncompressed_len (8) + blake3 (32) = 48 bytes.
pub const USOEC_HEADER_LEN: usize = 48;

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Codec {
    Raw = 0,
    Lz4 = 1,
    Zstd = 2,
}

impl Codec {
    pub fn from_byte(b: u8) -> Result<Self, UsoeError> {
        match b {
            0 => Ok(Codec::Raw),
            1 => Ok(Codec::Lz4),
            2 => Ok(Codec::Zstd),
            other => Err(UsoeError::CorruptedCache(format!(
                "unknown codec identifier: {other}"
            ))),
        }
    }
}

/// Encodes raw bytes into a versioned `.usoec` container with BLAKE3 checksum of the uncompressed payload.
pub fn encode_container(raw: &[u8], codec: Codec, zstd_level: i32) -> Result<Vec<u8>, UsoeError> {
    let checksum = blake3_bytes(raw);
    let payload = match codec {
        Codec::Raw => raw.to_vec(),
        Codec::Lz4 => lz4_flex::compress_prepend_size(raw),
        #[cfg(feature = "zstd-c")]
        Codec::Zstd => zstd::stream::encode_all(raw, zstd_level)
            .map_err(|e| UsoeError::Compression(format!("zstd encode failed: {e}")))?,
        #[cfg(not(feature = "zstd-c"))]
        Codec::Zstd => {
            let _ = zstd_level;
            return Err(UsoeError::Compression(
                "zstd-c feature not enabled in this build (use MSVC or non-MSYS2 MinGW to enable)"
                    .into(),
            ));
        }
    };

    let mut out = Vec::with_capacity(USOEC_HEADER_LEN + payload.len());
    out.extend_from_slice(&USOEC_MAGIC);
    out.extend_from_slice(&USOEC_FORMAT_VERSION.to_le_bytes());
    out.push(codec as u8);
    out.push(0u8); // reserved flags
    out.extend_from_slice(&(raw.len() as u64).to_le_bytes());
    out.extend_from_slice(&checksum);
    out.extend_from_slice(&payload);
    Ok(out)
}

/// Decodes and strictly verifies a `.usoec` container.
/// Rejects wrong magic, unsupported format version, length mismatch, or BLAKE3 mismatch.
pub fn decode_container(data: &[u8]) -> Result<(Codec, Vec<u8>), UsoeError> {
    if data.len() < USOEC_HEADER_LEN {
        return Err(UsoeError::CorruptedCache(format!(
            "container too short: {} bytes (expected at least {USOEC_HEADER_LEN})",
            data.len()
        )));
    }
    if data[0..4] != USOEC_MAGIC {
        return Err(UsoeError::CorruptedCache("invalid USOEC magic header".into()));
    }
    let version = u16::from_le_bytes([data[4], data[5]]);
    if version != USOEC_FORMAT_VERSION {
        return Err(UsoeError::CorruptedCache(format!(
            "unsupported USOEC format version: {version} (expected {USOEC_FORMAT_VERSION})"
        )));
    }
    let codec = Codec::from_byte(data[6])?;
    let expected_len = u64::from_le_bytes(data[8..16].try_into().unwrap()) as usize;
    let expected_hash: [u8; 32] = data[16..48].try_into().unwrap();
    let payload = &data[USOEC_HEADER_LEN..];

    let raw = match codec {
        Codec::Raw => payload.to_vec(),
        Codec::Lz4 => lz4_flex::decompress_size_prepended(payload)
            .map_err(|e| UsoeError::Compression(format!("lz4 decode failed: {e}")))?,
        #[cfg(feature = "zstd-c")]
        Codec::Zstd => zstd::stream::decode_all(payload)
            .map_err(|e| UsoeError::Compression(format!("zstd decode failed: {e}")))?,
        #[cfg(not(feature = "zstd-c"))]
        Codec::Zstd => {
            return Err(UsoeError::Compression(
                "zstd-c feature not enabled in this build".into(),
            ));
        }
    };

    if raw.len() != expected_len {
        return Err(UsoeError::CorruptedCache(format!(
            "uncompressed length mismatch: got {}, expected {expected_len}",
            raw.len()
        )));
    }
    let actual_hash = blake3_bytes(&raw);
    if actual_hash != expected_hash {
        return Err(UsoeError::CorruptedCache(
            "BLAKE3 payload checksum mismatch".into(),
        ));
    }

    Ok((codec, raw))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_all_codecs_lossless() {
        let input = b"USOE deterministic shader cache payload ".repeat(128);
        let codecs: &[Codec] = if cfg!(feature = "zstd-c") {
            &[Codec::Raw, Codec::Lz4, Codec::Zstd]
        } else {
            &[Codec::Raw, Codec::Lz4]
        };
        for &codec in codecs {
            let encoded = encode_container(&input, codec, 3).expect("encode should succeed");
            let (decoded_codec, decoded) = decode_container(&encoded).expect("decode should succeed");
            assert_eq!(decoded_codec, codec);
            assert_eq!(decoded, input);
        }
    }

    #[test]
    fn rejects_corrupted_payload() {
        let input = b"strict integrity verification test data".repeat(16);
        let mut encoded = encode_container(&input, Codec::Raw, 0).unwrap();
        let last = encoded.len() - 1;
        encoded[last] ^= 0x01; // flip a single bit
        let err = decode_container(&encoded).unwrap_err();
        assert!(matches!(err, UsoeError::CorruptedCache(_)));
    }

    #[test]
    fn rejects_wrong_format_version() {
        let mut encoded = encode_container(b"hello", Codec::Lz4, 0).unwrap();
        encoded[4] = 99;
        encoded[5] = 0;
        let err = decode_container(&encoded).unwrap_err();
        assert!(matches!(err, UsoeError::CorruptedCache(_)));
    }
}
