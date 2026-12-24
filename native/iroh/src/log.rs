//! iroh's own logs (tracing) to logcat, tag "TelumaIroh", at the level the app asks for (default warn).

use std::io;

#[cfg(target_os = "android")]
mod sys {
    use std::os::raw::{c_char, c_int};
    #[link(name = "log")]
    extern "C" {
        pub fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }
}

/// One log line, written when dropped.
pub struct Line(Vec<u8>);

impl io::Write for Line {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0.extend_from_slice(buf);
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Drop for Line {
    fn drop(&mut self) {
        while self.0.last().is_some_and(|c| *c == b'\n') {
            self.0.pop();
        }
        if self.0.is_empty() {
            return;
        }
        self.0.retain(|c| *c != 0);
        #[cfg(target_os = "android")]
        {
            let text = std::ffi::CString::new(std::mem::take(&mut self.0)).unwrap_or_default();
            // 4 = INFO: the level is in the text, the filter is ours
            unsafe { sys::__android_log_write(4, c"TelumaIroh".as_ptr(), text.as_ptr()) };
        }
        #[cfg(not(target_os = "android"))]
        eprintln!("{}", String::from_utf8_lossy(&self.0));
    }
}

/// Installs the logger once per process; later calls keep the first filter.
/// `filter`: an env-filter string ("warn", "iroh=debug,info"...).
pub fn init(filter: &str) {
    let filter = tracing_subscriber::EnvFilter::try_new(filter).unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("warn"));
    let _ = tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_ansi(false)
        .without_time()
        .with_target(true)
        .with_writer(|| Line(Vec::with_capacity(160)))
        .try_init();
}
