//! Hybrid persistent cache engine (Spec §13):
//! - Metadata index (`MetadataStore` trait): SQLite (WAL, feature `sqlite`) or crash-safe atomic JSON index.
//! - Bulk payload store: versioned `.usoec` binary files compressed losslessly (LZ4 / optional Zstd).
//! - ZERO implicit trust (§13.3): every read re-verifies schema version, metadata checksum, and BLAKE3 payload hash.
//!   Corrupted or incompatible entries are immediately rejected and evicted so execution falls back cleanly.

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use usoe_common::{blake3_bytes, CacheKey, UsoeError};
use usoe_compression::{decode_container, encode_container, Codec};

pub const CACHE_INDEX_SCHEMA_VERSION: u32 = 1;

/// Metadata record stored per cached artifact.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CacheEntryMeta {
    pub schema_version: u32,
    pub key_digest_hex: String,
    pub env_fingerprint_hex: String,
    pub shaderpack_hash_hex: String,
    pub options_hash_hex: String,
    pub pass_id: u64,
    pub chunk_id: Option<u64>,
    pub blob_rel_path: String,
    pub codec: u8,
    pub raw_len: u64,
    pub stored_len: u64,
    pub payload_blake3_hex: String,
}

/// Abstract index backend so SQLite (`sqlite` feature) and atomic JSON share identical invariants.
pub trait MetadataStore {
    fn put(&mut self, entry: CacheEntryMeta) -> Result<(), UsoeError>;
    fn get(&self, key_digest_hex: &str) -> Result<Option<CacheEntryMeta>, UsoeError>;
    fn remove(&mut self, key_digest_hex: &str) -> Result<Option<CacheEntryMeta>, UsoeError>;
    fn remove_by_shaderpack(&mut self, shaderpack_hash_hex: &str) -> Result<Vec<CacheEntryMeta>, UsoeError>;
    fn remove_by_chunk(&mut self, chunk_id: u64) -> Result<Vec<CacheEntryMeta>, UsoeError>;
    fn remove_by_env(&mut self, env_fingerprint_hex: &str) -> Result<Vec<CacheEntryMeta>, UsoeError>;
    fn len(&self) -> Result<usize, UsoeError>;
    fn is_empty(&self) -> Result<bool, UsoeError> {
        Ok(self.len()? == 0)
    }
}

/// Pure-Rust atomic JSON metadata index (crash-safe write via temp file + rename).
#[derive(Debug, Clone, Serialize, Deserialize)]
struct JsonIndexFile {
    schema_version: u32,
    entries: BTreeMap<String, CacheEntryMeta>,
}

pub struct JsonMetadataStore {
    path: PathBuf,
    data: JsonIndexFile,
}

impl JsonMetadataStore {
    pub fn open(path: PathBuf) -> Result<Self, UsoeError> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let data = if path.is_file() {
            match fs::read_to_string(&path).ok().and_then(|s| serde_json::from_str::<JsonIndexFile>(&s).ok()) {
                Some(idx) if idx.schema_version == CACHE_INDEX_SCHEMA_VERSION => idx,
                // Incompatible or corrupted index: discard safely and rebuild (Spec §13.2).
                _ => JsonIndexFile {
                    schema_version: CACHE_INDEX_SCHEMA_VERSION,
                    entries: BTreeMap::new(),
                },
            }
        } else {
            JsonIndexFile {
                schema_version: CACHE_INDEX_SCHEMA_VERSION,
                entries: BTreeMap::new(),
            }
        };
        Ok(Self { path, data })
    }

    fn flush(&self) -> Result<(), UsoeError> {
        let tmp = self.path.with_extension("json.tmp");
        let serialized = serde_json::to_vec_pretty(&self.data)?;
        fs::write(&tmp, serialized)?;
        fs::rename(&tmp, &self.path)?;
        Ok(())
    }
}

impl MetadataStore for JsonMetadataStore {
    fn put(&mut self, entry: CacheEntryMeta) -> Result<(), UsoeError> {
        self.data.entries.insert(entry.key_digest_hex.clone(), entry);
        self.flush()
    }

    fn get(&self, key_digest_hex: &str) -> Result<Option<CacheEntryMeta>, UsoeError> {
        Ok(self.data.entries.get(key_digest_hex).cloned())
    }

    fn remove(&mut self, key_digest_hex: &str) -> Result<Option<CacheEntryMeta>, UsoeError> {
        let removed = self.data.entries.remove(key_digest_hex);
        if removed.is_some() {
            self.flush()?;
        }
        Ok(removed)
    }

    fn remove_by_shaderpack(&mut self, shaderpack_hash_hex: &str) -> Result<Vec<CacheEntryMeta>, UsoeError> {
        let keys: Vec<String> = self
            .data
            .entries
            .iter()
            .filter(|(_, v)| v.shaderpack_hash_hex == shaderpack_hash_hex)
            .map(|(k, _)| k.clone())
            .collect();
        let mut removed = Vec::with_capacity(keys.len());
        for k in keys {
            if let Some(v) = self.data.entries.remove(&k) {
                removed.push(v);
            }
        }
        if !removed.is_empty() {
            self.flush()?;
        }
        Ok(removed)
    }

    fn remove_by_chunk(&mut self, chunk_id: u64) -> Result<Vec<CacheEntryMeta>, UsoeError> {
        let keys: Vec<String> = self
            .data
            .entries
            .iter()
            .filter(|(_, v)| v.chunk_id == Some(chunk_id))
            .map(|(k, _)| k.clone())
            .collect();
        let mut removed = Vec::with_capacity(keys.len());
        for k in keys {
            if let Some(v) = self.data.entries.remove(&k) {
                removed.push(v);
            }
        }
        if !removed.is_empty() {
            self.flush()?;
        }
        Ok(removed)
    }

    fn remove_by_env(&mut self, env_fingerprint_hex: &str) -> Result<Vec<CacheEntryMeta>, UsoeError> {
        let keys: Vec<String> = self
            .data
            .entries
            .iter()
            .filter(|(_, v)| v.env_fingerprint_hex == env_fingerprint_hex)
            .map(|(k, _)| k.clone())
            .collect();
        let mut removed = Vec::with_capacity(keys.len());
        for k in keys {
            if let Some(v) = self.data.entries.remove(&k) {
                removed.push(v);
            }
        }
        if !removed.is_empty() {
            self.flush()?;
        }
        Ok(removed)
    }

    fn len(&self) -> Result<usize, UsoeError> {
        Ok(self.data.entries.len())
    }
}

/// Optional SQLite WAL metadata backend (`--features sqlite`, approved hybrid persistence architecture).
#[cfg(feature = "sqlite")]
pub mod sqlite_store {
    use super::*;
    use rusqlite::{params, Connection, OptionalExtension};

    pub struct SqliteMetadataStore {
        conn: Connection,
    }

    impl SqliteMetadataStore {
        pub fn open(path: &Path) -> Result<Self, UsoeError> {
            if let Some(parent) = path.parent() {
                fs::create_dir_all(parent)?;
            }
            let conn = Connection::open(path)
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            conn.pragma_update(None, "journal_mode", "WAL")
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            conn.execute_batch(
                "CREATE TABLE IF NOT EXISTS cache_entries (
                    key_digest_hex TEXT PRIMARY KEY,
                    schema_version INTEGER NOT NULL,
                    env_fingerprint_hex TEXT NOT NULL,
                    shaderpack_hash_hex TEXT NOT NULL,
                    options_hash_hex TEXT NOT NULL,
                    pass_id INTEGER NOT NULL,
                    chunk_id INTEGER,
                    blob_rel_path TEXT NOT NULL,
                    codec INTEGER NOT NULL,
                    raw_len INTEGER NOT NULL,
                    stored_len INTEGER NOT NULL,
                    payload_blake3_hex TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_cache_shaderpack ON cache_entries(shaderpack_hash_hex);
                CREATE INDEX IF NOT EXISTS idx_cache_chunk ON cache_entries(chunk_id);
                CREATE INDEX IF NOT EXISTS idx_cache_env ON cache_entries(env_fingerprint_hex);",
            )
            .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            Ok(Self { conn })
        }
    }

    fn row_to_meta(row: &rusqlite::Row<'_>) -> rusqlite::Result<CacheEntryMeta> {
        Ok(CacheEntryMeta {
            key_digest_hex: row.get(0)?,
            schema_version: row.get(1)?,
            env_fingerprint_hex: row.get(2)?,
            shaderpack_hash_hex: row.get(3)?,
            options_hash_hex: row.get(4)?,
            pass_id: row.get::<_, i64>(5)? as u64,
            chunk_id: row.get::<_, Option<i64>>(6)?.map(|v| v as u64),
            blob_rel_path: row.get(7)?,
            codec: row.get::<_, i64>(8)? as u8,
            raw_len: row.get::<_, i64>(9)? as u64,
            stored_len: row.get::<_, i64>(10)? as u64,
            payload_blake3_hex: row.get(11)?,
        })
    }

    impl MetadataStore for SqliteMetadataStore {
        fn put(&mut self, entry: CacheEntryMeta) -> Result<(), UsoeError> {
            self.conn
                .execute(
                    "INSERT OR REPLACE INTO cache_entries (
                        key_digest_hex, schema_version, env_fingerprint_hex,
                        shaderpack_hash_hex, options_hash_hex, pass_id, chunk_id,
                        blob_rel_path, codec, raw_len, stored_len, payload_blake3_hex
                    ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
                    params![
                        entry.key_digest_hex,
                        entry.schema_version,
                        entry.env_fingerprint_hex,
                        entry.shaderpack_hash_hex,
                        entry.options_hash_hex,
                        entry.pass_id as i64,
                        entry.chunk_id.map(|v| v as i64),
                        entry.blob_rel_path,
                        entry.codec as i64,
                        entry.raw_len as i64,
                        entry.stored_len as i64,
                        entry.payload_blake3_hex,
                    ],
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            Ok(())
        }

        fn get(&self, key_digest_hex: &str) -> Result<Option<CacheEntryMeta>, UsoeError> {
            self.conn
                .query_row(
                    "SELECT key_digest_hex, schema_version, env_fingerprint_hex,
                            shaderpack_hash_hex, options_hash_hex, pass_id, chunk_id,
                            blob_rel_path, codec, raw_len, stored_len, payload_blake3_hex
                     FROM cache_entries WHERE key_digest_hex = ?1",
                    params![key_digest_hex],
                    row_to_meta,
                )
                .optional()
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))
        }

        fn remove(&mut self, key_digest_hex: &str) -> Result<Option<CacheEntryMeta>, UsoeError> {
            let existing = self.get(key_digest_hex)?;
            if existing.is_some() {
                self.conn
                    .execute(
                        "DELETE FROM cache_entries WHERE key_digest_hex = ?1",
                        params![key_digest_hex],
                    )
                    .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            }
            Ok(existing)
        }

        fn remove_by_shaderpack(&mut self, shaderpack_hash_hex: &str) -> Result<Vec<CacheEntryMeta>, UsoeError> {
            let mut stmt = self
                .conn
                .prepare(
                    "SELECT key_digest_hex, schema_version, env_fingerprint_hex,
                            shaderpack_hash_hex, options_hash_hex, pass_id, chunk_id,
                            blob_rel_path, codec, raw_len, stored_len, payload_blake3_hex
                     FROM cache_entries WHERE shaderpack_hash_hex = ?1",
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            let rows: Vec<_> = stmt
                .query_map(params![shaderpack_hash_hex], row_to_meta)
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?
                .collect::<Result<Vec<_>, _>>()
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            self.conn
                .execute(
                    "DELETE FROM cache_entries WHERE shaderpack_hash_hex = ?1",
                    params![shaderpack_hash_hex],
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            Ok(rows)
        }

        fn remove_by_chunk(&mut self, chunk_id: u64) -> Result<Vec<CacheEntryMeta>, UsoeError> {
            let mut stmt = self
                .conn
                .prepare(
                    "SELECT key_digest_hex, schema_version, env_fingerprint_hex,
                            shaderpack_hash_hex, options_hash_hex, pass_id, chunk_id,
                            blob_rel_path, codec, raw_len, stored_len, payload_blake3_hex
                     FROM cache_entries WHERE chunk_id = ?1",
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            let rows: Vec<_> = stmt
                .query_map(params![chunk_id as i64], row_to_meta)
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?
                .collect::<Result<Vec<_>, _>>()
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            self.conn
                .execute(
                    "DELETE FROM cache_entries WHERE chunk_id = ?1",
                    params![chunk_id as i64],
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            Ok(rows)
        }

        fn remove_by_env(&mut self, env_fingerprint_hex: &str) -> Result<Vec<CacheEntryMeta>, UsoeError> {
            let mut stmt = self
                .conn
                .prepare(
                    "SELECT key_digest_hex, schema_version, env_fingerprint_hex,
                            shaderpack_hash_hex, options_hash_hex, pass_id, chunk_id,
                            blob_rel_path, codec, raw_len, stored_len, payload_blake3_hex
                     FROM cache_entries WHERE env_fingerprint_hex = ?1",
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            let rows: Vec<_> = stmt
                .query_map(params![env_fingerprint_hex], row_to_meta)
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?
                .collect::<Result<Vec<_>, _>>()
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            self.conn
                .execute(
                    "DELETE FROM cache_entries WHERE env_fingerprint_hex = ?1",
                    params![env_fingerprint_hex],
                )
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            Ok(rows)
        }

        fn len(&self) -> Result<usize, UsoeError> {
            let count: i64 = self
                .conn
                .query_row("SELECT COUNT(*) FROM cache_entries", [], |r| r.get(0))
                .map_err(|e| UsoeError::Io(std::io::Error::other(e.to_string())))?;
            Ok(count as usize)
        }
    }
}

/// High-level cache engine combining metadata index + verified `.usoec` blob files.
pub struct CacheEngine<S: MetadataStore> {
    root_dir: PathBuf,
    blobs_dir: PathBuf,
    store: S,
}

impl CacheEngine<JsonMetadataStore> {
    pub fn open_json(root_dir: &Path) -> Result<Self, UsoeError> {
        let blobs_dir = root_dir.join("blobs");
        fs::create_dir_all(&blobs_dir)?;
        let store = JsonMetadataStore::open(root_dir.join("cache_index.json"))?;
        Ok(Self {
            root_dir: root_dir.to_path_buf(),
            blobs_dir,
            store,
        })
    }
}

impl<S: MetadataStore> CacheEngine<S> {
    pub fn new(root_dir: &Path, store: S) -> Result<Self, UsoeError> {
        let blobs_dir = root_dir.join("blobs");
        fs::create_dir_all(&blobs_dir)?;
        Ok(Self {
            root_dir: root_dir.to_path_buf(),
            blobs_dir,
            store,
        })
    }

    pub fn root_dir(&self) -> &Path {
        &self.root_dir
    }

    pub fn blob_path(&self, key_digest_hex: &str) -> PathBuf {
        self.blobs_dir.join(format!("{key_digest_hex}.usoec"))
    }

    pub fn put(&mut self, key: &CacheKey, raw: &[u8], codec: Codec) -> Result<CacheEntryMeta, UsoeError> {
        let key_hex = key.digest_hex();
        let payload_hash = blake3::Hash::from(blake3_bytes(raw)).to_hex().to_string();
        let encoded = encode_container(raw, codec, 3)?;
        let rel = format!("blobs/{key_hex}.usoec");
        let target = self.root_dir.join(&rel);
        let tmp = target.with_extension("usoec.tmp");
        fs::write(&tmp, &encoded)?;
        fs::rename(&tmp, &target)?;

        let meta = CacheEntryMeta {
            schema_version: CACHE_INDEX_SCHEMA_VERSION,
            key_digest_hex: key_hex,
            env_fingerprint_hex: blake3::Hash::from(key.env_fingerprint).to_hex().to_string(),
            shaderpack_hash_hex: blake3::Hash::from(key.shaderpack_hash).to_hex().to_string(),
            options_hash_hex: blake3::Hash::from(key.options_hash).to_hex().to_string(),
            pass_id: key.pass_id,
            chunk_id: key.chunk_id,
            blob_rel_path: rel,
            codec: codec as u8,
            raw_len: raw.len() as u64,
            stored_len: encoded.len() as u64,
            payload_blake3_hex: payload_hash,
        };
        self.store.put(meta.clone())?;
        Ok(meta)
    }

    /// Reads and strictly validates an entry.
    /// Zero implicit trust (§13.3): if metadata, schema, file presence, container format,
    /// or BLAKE3 payload checksum fails, the entry and blob are purged and `Ok(None)` is returned
    /// so the caller safely falls back to the original shader computation.
    pub fn get_verified(&mut self, key: &CacheKey) -> Result<Option<Vec<u8>>, UsoeError> {
        let key_hex = key.digest_hex();
        let Some(meta) = self.store.get(&key_hex)? else {
            return Ok(None);
        };

        let expected_env = blake3::Hash::from(key.env_fingerprint).to_hex().to_string();
        let expected_pack = blake3::Hash::from(key.shaderpack_hash).to_hex().to_string();
        let expected_opts = blake3::Hash::from(key.options_hash).to_hex().to_string();

        if meta.schema_version != CACHE_INDEX_SCHEMA_VERSION
            || meta.env_fingerprint_hex != expected_env
            || meta.shaderpack_hash_hex != expected_pack
            || meta.options_hash_hex != expected_opts
            || meta.pass_id != key.pass_id
            || meta.chunk_id != key.chunk_id
        {
            self.purge_entry(&key_hex)?;
            return Ok(None);
        }

        let blob_path = self.root_dir.join(&meta.blob_rel_path);
        let bytes = match fs::read(&blob_path) {
            Ok(b) => b,
            Err(_) => {
                self.purge_entry(&key_hex)?;
                return Ok(None);
            }
        };

        let decoded = match decode_container(&bytes) {
            Ok((codec, raw)) if codec as u8 == meta.codec => raw,
            _ => {
                self.purge_entry(&key_hex)?;
                return Ok(None);
            }
        };

        if decoded.len() as u64 != meta.raw_len {
            self.purge_entry(&key_hex)?;
            return Ok(None);
        }
        let actual_hash = blake3::Hash::from(blake3_bytes(&decoded)).to_hex().to_string();
        if actual_hash != meta.payload_blake3_hex {
            self.purge_entry(&key_hex)?;
            return Ok(None);
        }

        Ok(Some(decoded))
    }

    pub fn invalidate_shaderpack(&mut self, shaderpack_hash: [u8; 32]) -> Result<usize, UsoeError> {
        let hex = blake3::Hash::from(shaderpack_hash).to_hex().to_string();
        let removed = self.store.remove_by_shaderpack(&hex)?;
        for meta in &removed {
            let _ = fs::remove_file(self.root_dir.join(&meta.blob_rel_path));
        }
        Ok(removed.len())
    }

    pub fn invalidate_chunk(&mut self, chunk_id: u64) -> Result<usize, UsoeError> {
        let removed = self.store.remove_by_chunk(chunk_id)?;
        for meta in &removed {
            let _ = fs::remove_file(self.root_dir.join(&meta.blob_rel_path));
        }
        Ok(removed.len())
    }

    pub fn invalidate_env(&mut self, env_fingerprint: [u8; 32]) -> Result<usize, UsoeError> {
        let hex = blake3::Hash::from(env_fingerprint).to_hex().to_string();
        let removed = self.store.remove_by_env(&hex)?;
        for meta in &removed {
            let _ = fs::remove_file(self.root_dir.join(&meta.blob_rel_path));
        }
        Ok(removed.len())
    }

    pub fn entry_count(&self) -> Result<usize, UsoeError> {
        self.store.len()
    }

    fn purge_entry(&mut self, key_hex: &str) -> Result<(), UsoeError> {
        if let Some(meta) = self.store.remove(key_hex)? {
            let _ = fs::remove_file(self.root_dir.join(&meta.blob_rel_path));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_cache_dir(label: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!(
            "usoe_cache_test_{}_{}_{}",
            label,
            std::process::id(),
            blake3::Hash::from(blake3_bytes(label.as_bytes())).to_hex()
        ));
        let _ = fs::remove_dir_all(&p);
        p
    }

    fn sample_key(pack_tag: &[u8], chunk_id: Option<u64>) -> CacheKey {
        CacheKey {
            schema_version: 1,
            shaderpack_hash: blake3_bytes(pack_tag),
            options_hash: blake3_bytes(b"default"),
            env_fingerprint: blake3_bytes(b"env-test"),
            pass_id: 7,
            chunk_id,
            geometry_hash: 1,
            material_hash: 2,
            light_state_hash: 3,
            temporal_epoch: 0,
        }
    }

    #[test]
    fn put_get_and_zero_trust_corruption_eviction() {
        let dir = temp_cache_dir("corruption");
        let mut engine = CacheEngine::open_json(&dir).unwrap();
        let key = sample_key(b"micro-v1", Some(11));
        let payload = b"bit-exact-cached-lighting-buffer".repeat(32);

        engine.put(&key, &payload, Codec::Lz4).unwrap();
        assert_eq!(engine.entry_count().unwrap(), 1);
        assert_eq!(engine.get_verified(&key).unwrap().unwrap(), payload);

        // Corrupt a single bit on disk -> zero implicit trust MUST reject & evict it.
        let blob = engine.blob_path(&key.digest_hex());
        let mut disk = fs::read(&blob).unwrap();
        let last = disk.len() - 1;
        disk[last] ^= 0x01;
        fs::write(&blob, disk).unwrap();

        assert!(engine.get_verified(&key).unwrap().is_none());
        assert_eq!(engine.entry_count().unwrap(), 0);
        assert!(!blob.exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn invalidation_by_chunk_and_shaderpack() {
        let dir = temp_cache_dir("invalidation");
        let mut engine = CacheEngine::open_json(&dir).unwrap();
        let k1 = sample_key(b"pack-a", Some(10));
        let k2 = sample_key(b"pack-a", Some(20));
        let k3 = sample_key(b"pack-b", Some(10));

        engine.put(&k1, b"chunk10-a", Codec::Lz4).unwrap();
        engine.put(&k2, b"chunk20-a", Codec::Lz4).unwrap();
        engine.put(&k3, b"chunk10-b", Codec::Raw).unwrap();
        assert_eq!(engine.entry_count().unwrap(), 3);

        assert_eq!(engine.invalidate_chunk(10).unwrap(), 2);
        assert!(engine.get_verified(&k1).unwrap().is_none());
        assert!(engine.get_verified(&k3).unwrap().is_none());
        assert!(engine.get_verified(&k2).unwrap().is_some());

        assert_eq!(engine.invalidate_shaderpack(blake3_bytes(b"pack-a")).unwrap(), 1);
        assert_eq!(engine.entry_count().unwrap(), 0);
        let _ = fs::remove_dir_all(&dir);
    }
}
