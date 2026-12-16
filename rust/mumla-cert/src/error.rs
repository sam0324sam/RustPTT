//! Error types returned by pure-Rust X.509 and PKCS#12 operations.

use core::fmt;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CertError {
    WrongPassword,
    InvalidFormat(&'static str),
    UnsupportedAlgorithm(&'static str),
}

impl fmt::Display for CertError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::WrongPassword => {
                f.write_str("incorrect PKCS#12 password or MAC verification failure")
            }
            Self::InvalidFormat(msg) => write!(f, "invalid certificate/PKCS#12 format: {msg}"),
            Self::UnsupportedAlgorithm(msg) => {
                write!(f, "unsupported cryptographic algorithm: {msg}")
            }
        }
    }
}

impl std::error::Error for CertError {}
