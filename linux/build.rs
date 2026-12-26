use std::{
    env,
    path::PathBuf,
    process::Command,
};

fn main() {
    println!("cargo:rerun-if-changed=csrc/h264_decoder.c");
    println!("cargo:rerun-if-changed=csrc/v4l2_output.c");

    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR not set"));
    let cc = env::var("CC").unwrap_or_else(|_| "cc".to_string());

    let cflags = pkg_config(&["--cflags", "libavcodec", "libavutil", "libswscale"]);
    let libs = pkg_config(&["--libs", "libavcodec", "libavutil", "libswscale"]);

    let h264_obj = out_dir.join("h264_decoder.o");
    let v4l2_obj = out_dir.join("v4l2_output.o");
    let archive = out_dir.join("libsvp_video.a");

    compile_c(&cc, "csrc/h264_decoder.c", &h264_obj, &cflags);
    compile_c(&cc, "csrc/v4l2_output.c", &v4l2_obj, &[]);

    let status = Command::new("ar")
        .arg("rcs")
        .arg(&archive)
        .arg(&h264_obj)
        .arg(&v4l2_obj)
        .status()
        .expect("Failed to execute `ar`");
    assert!(status.success(), "`ar` failed while building libsvp_video.a");

    println!("cargo:rustc-link-search=native={}", out_dir.display());
    println!("cargo:rustc-link-lib=static=svp_video");

    for flag in libs {
        if let Some(dir) = flag.strip_prefix("-L") {
            println!("cargo:rustc-link-search=native={dir}");
        } else if let Some(lib) = flag.strip_prefix("-l") {
            println!("cargo:rustc-link-lib={lib}");
        }
    }
}

fn pkg_config(args: &[&str]) -> Vec<String> {
    let out = Command::new("pkg-config")
        .args(args)
        .output()
        .expect(
            "Failed to run `pkg-config`. Install FFmpeg development packages \
             (Arch: `pacman -S ffmpeg pkg-config`, Debian/Ubuntu: `apt install libavcodec-dev libavutil-dev libswscale-dev pkg-config`).",
        );

    if !out.status.success() {
        panic!(
            "pkg-config {:?} failed: {}\nInstall FFmpeg dev libs (libavcodec, libavutil, libswscale).",
            args,
            String::from_utf8_lossy(&out.stderr)
        );
    }

    String::from_utf8_lossy(&out.stdout)
        .split_whitespace()
        .map(str::to_string)
        .collect()
}

fn compile_c(cc: &str, src: &str, obj: &PathBuf, extra_flags: &[String]) {
    let mut cmd = Command::new(cc);
    cmd.args(["-O2", "-fPIC", "-Wall", "-Wextra", "-c", src, "-o"])
        .arg(obj)
        .args(extra_flags);

    let status = cmd
        .status()
        .unwrap_or_else(|e| panic!("Failed to invoke C compiler `{cc}`: {e}"));
    assert!(status.success(), "C compilation failed for {src}");
}
