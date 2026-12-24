//! Teluma's iroh layer: [`node`] holds everything (testable on the host), [`handle`] runs a node on its
//! own tokio runtime behind non-blocking calls, and `jni` exposes that to
//! `com.thoxy.teluma.feature.link.iroh.IrohJni`.

pub mod handle;
mod jni;
mod log;
pub mod node;
