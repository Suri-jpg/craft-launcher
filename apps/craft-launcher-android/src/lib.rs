//! Craft Launcher native Android tablet shell.

pub mod backend;

#[cfg(target_os = "android")]
mod jni_bridge;
#[cfg(target_os = "android")]
mod shell;
