//! A suggestion's identity across analyses — Fingerprint.kt.
//!
//! `fingerprint` never includes the analysis date, so a rejection holds until the inputs change (AC 65, 66).
//! Kotlin's `sha256Hex` runs the text through `desktopCompatibleUtf8`, which replaces unpaired UTF-16
//! surrogates with `'?'`; a Rust `String` is always valid UTF-8 and cannot hold a surrogate, so
//! `text.as_bytes()` is the exact encoding for every string this crate can represent.

/// A suggestion's identity across analyses: rule, target and a SHA-256 of the proposed workout text and
/// the values the rule compared. It never includes the analysis date, so a rejection holds until the
/// inputs change (AC 65, 66).
pub fn fingerprint(
    rule_id: &str,
    workout_id: Option<i64>,
    encoded_text: &str,
    compared_values: &[String],
) -> String {
    let compared = compared_values
        .iter()
        .map(|s| s.as_str())
        .collect::<Vec<_>>()
        .join("|");
    format!(
        "{}|{}|{}",
        rule_id,
        workout_id
            .map(|w| w.to_string())
            .unwrap_or_else(|| "-".to_string()),
        sha256_hex(&format!("{encoded_text}\n{compared}"))
    )
}

/// `text`'s SHA-256 as lowercase hex: a suggestion's fingerprint, and a move preview's (`MoveService`).
pub fn sha256_hex(text: &str) -> String {
    sha256(text.as_bytes())
}

fn sha256(input: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut v = input.to_vec();
    v.push(128);
    while v.len() % 64 != 56 {
        v.push(0)
    }
    v.extend_from_slice(&(input.len() as u64 * 8).to_be_bytes());
    let mut s = [
        0x6a09e667u32,
        0xbb67ae85,
        0x3c6ef372,
        0xa54ff53a,
        0x510e527f,
        0x9b05688c,
        0x1f83d9ab,
        0x5be0cd19,
    ];
    for b in v.as_chunks::<64>().0 {
        let mut w = [0; 64];
        for (i, x) in b.as_chunks::<4>().0.iter().enumerate() {
            w[i] = u32::from_be_bytes(*x)
        }
        for i in 16..64 {
            let a = w[i - 15];
            let q = w[i - 2];
            w[i] = w[i - 16]
                .wrapping_add(a.rotate_right(7) ^ a.rotate_right(18) ^ (a >> 3))
                .wrapping_add(w[i - 7])
                .wrapping_add(q.rotate_right(17) ^ q.rotate_right(19) ^ (q >> 10))
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = s;
        for i in 0..64 {
            let t1 = h
                .wrapping_add(e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25))
                .wrapping_add((e & f) ^ (!e & g))
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let t2 = (a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22))
                .wrapping_add((a & b) ^ (a & c) ^ (b & c));
            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2)
        }
        for (sv, x) in s.iter_mut().zip([a, b, c, d, e, f, g, h]) {
            *sv = sv.wrapping_add(x)
        }
    }
    s.iter().map(|x| format!("{x:08x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The SHA-256 empty string and "abc", against the published FIPS 180-4 vectors, so the hand-rolled
    /// hash is known-correct before anything fingerprints with it.
    #[test]
    fn sha256_hex_matches_the_published_vectors() {
        assert_eq!(
            sha256_hex(""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex("abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }

    /// The fingerprint's shape: rule, target (or `-`), and the hash of the text plus the pipe-joined
    /// compared values; the same inputs give the same fingerprint, a different target a different one.
    #[test]
    fn fingerprint_is_stable_and_target_sensitive() {
        let compared = vec!["a".to_string(), "b".to_string()];
        let base = fingerprint("1", Some(42), "text", &compared);
        assert_eq!(base, fingerprint("1", Some(42), "text", &compared));
        assert_ne!(base, fingerprint("1", None, "text", &compared));
        assert_ne!(base, fingerprint("1", Some(43), "text", &compared));
        // The prefix is rule|target| and the rest is the 64-char hex digest.
        assert!(base.starts_with("1|42|"));
        assert_eq!(base.rsplit('|').next().unwrap().len(), 64);
        // A null target renders as "-".
        assert!(fingerprint("1", None, "text", &compared).starts_with("1|-|"));
    }
}
