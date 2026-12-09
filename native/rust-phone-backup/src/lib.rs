//! Rust archive engine for PhoneBackup.
//! Reuses the WeChatBackup `.wxbak` discipline: manifest + chunked data +
//! SHA-256 verification. Compression / encryption (LZ4/Zstd + AES-GCM)
//! land here, not in Kotlin, so the format stays identical across callers.

use sha2::{Digest, Sha256};

pub fn sha256_hex(data: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(data);
    h.finalize().iter().map(|b| format!("{:02x}", b)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn sha256_is_stable() {
        assert_eq!(
            sha256_hex(b"phonebackup"),
            sha256_hex(b"phonebackup")
        );
    }
}
