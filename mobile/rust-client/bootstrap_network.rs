//! Standalone Android child only. Do not silently fall back to another route.
use anyhow::{Context, Result, ensure};

pub fn unreachable(error: &anyhow::Error) -> bool {
    error.chain().any(|cause| {
        cause.downcast_ref::<std::io::Error>().is_some_and(|io| {
            matches!(
                io.raw_os_error(),
                Some(libc::ENETUNREACH | libc::EHOSTUNREACH)
            )
        })
    })
}

#[cfg(any(target_os = "android", test))]
pub struct Binding(fn(u64) -> std::io::Result<()>);

#[cfg(any(target_os = "android", test))]
impl Binding {
    fn new(raw: &str, set: fn(u64) -> std::io::Result<()>) -> Result<Self> {
        let handle = raw.parse::<u64>().context("network handle")?;
        ensure!(handle != 0, "missing network");
        set(handle).context("android_setprocnetwork")?;
        Ok(Self(set))
    }

    #[cfg(target_os = "android")]
    pub fn from_env() -> Result<Option<Self>> {
        #[link(name = "android")]
        unsafe extern "C" {
            fn android_setprocnetwork(network: u64) -> libc::c_int;
        }
        fn set(handle: u64) -> std::io::Result<()> {
            // SAFETY: NDK Network handle from Android; zero clears future routing.
            if unsafe { android_setprocnetwork(handle) } != 0 {
                return Err(std::io::Error::last_os_error());
            }
            crate::log_error!("[NET] bootstrap network={handle}");
            Ok(())
        }
        match std::env::var("KILINK_BOOTSTRAP_NETWORK") {
            Err(std::env::VarError::NotPresent) => Ok(None),
            value => Self::new(&value?, set).map(Some),
        }
    }
}

#[cfg(any(target_os = "android", test))]
impl Drop for Binding {
    fn drop(&mut self) {
        if (self.0)(0).is_err() {
            crate::events::Events::from_env().error("route_reset", "Ошибка сброса маршрута", true);
            std::process::exit(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn release_on_error_and_reject_bad_routes() {
        use std::sync::atomic::{AtomicU64, Ordering::SeqCst};
        static CURRENT: AtomicU64 = AtomicU64::new(0);
        fn set(n: u64) -> std::io::Result<()> {
            if n == 9 {
                return Err(std::io::Error::from_raw_os_error(libc::ENETUNREACH));
            }
            CURRENT.store(n, SeqCst);
            Ok(())
        }
        assert!(Binding::new("0", set).is_err());
        assert!(unreachable(&Binding::new("9", set).err().unwrap()));
        let failed = || -> Result<()> {
            let _guard = Binding::new("17", set)?;
            assert_eq!(CURRENT.load(SeqCst), 17);
            anyhow::bail!("VK")
        };
        assert!(!unreachable(&failed().unwrap_err()));
        assert_eq!(CURRENT.load(SeqCst), 0);
    }
}
