#[cfg(target_os = "macos")]
fn main() {
    use std::{env, path::PathBuf, process::Command};
    println!("cargo:rerun-if-changed=macos.m");
    let file = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("macos.o");
    assert!(
        Command::new("xcrun")
            .args([
                "clang",
                "-fobjc-arc",
                "-Oz",
                "-mmacosx-version-min=14.0",
                "-c",
                "macos.m",
                "-o"
            ])
            .arg(&file)
            .status()
            .unwrap()
            .success()
    );
    println!("cargo:rustc-link-arg={}", file.display());
    for framework in ["AppKit", "WebKit", "Foundation"] {
        println!("cargo:rustc-link-lib=framework={framework}");
    }
    println!("cargo:rustc-link-lib=objc");
}

// Windows 和 Linux 版由 shell.rs 的原生窗口承载界面，不需要编译 macOS 的 Objective-C 桥接。
#[cfg(not(target_os = "macos"))]
fn main() {}
