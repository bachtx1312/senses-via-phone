use super::VideoQueue;
use anyhow::{bail, Context, Result};
use std::{
    ffi::{CStr, CString},
    sync::{atomic::AtomicBool, Arc},
};

pub const PREFERRED_LABEL: &str = "Phone Camera";

extern "C" {
    fn svp_v4l2_find_loopback(
        preferred_label: *const libc::c_char,
        path_out: *mut libc::c_char,
        path_cap: usize,
    ) -> libc::c_int;
    fn svp_v4l2_open(path: *const libc::c_char) -> libc::c_int;
    fn svp_v4l2_configure_yuyv(
        fd: libc::c_int,
        width: u32,
        height: u32,
        actual_w: *mut u32,
        actual_h: *mut u32,
        sizeimage: *mut u32,
    ) -> libc::c_int;
    fn svp_v4l2_write_frame(
        fd: libc::c_int,
        data: *const u8,
        len: usize,
    ) -> libc::c_int;
    fn svp_v4l2_close(fd: libc::c_int);
}

pub struct V4l2Sink {
    device_path: String,
    fd: libc::c_int,
    configured_size: Option<(u32, u32)>,
}

impl V4l2Sink {
    /// Open the requested V4L2 loopback device, or auto-detect one if `explicit_path` is `None`.
    pub fn open(explicit_path: Option<&str>) -> Result<Self> {
        let device_path = match explicit_path {
            Some(p) => p.to_string(),
            None => find_loopback_device()?,
        };

        let c_path = CString::new(device_path.as_str()).context("Invalid video device path")?;
        let fd = unsafe { svp_v4l2_open(c_path.as_ptr()) };
        if fd < 0 {
            let err = std::io::Error::last_os_error();
            bail!(
                "Failed to open V4L2 device '{device_path}': {err}.\n\
                 Check permissions (video group) or load v4l2loopback:\n  \
                 sudo modprobe v4l2loopback devices=1 video_nr=10 card_label=\"{PREFERRED_LABEL}\" exclusive_caps=1"
            );
        }

        Ok(Self {
            device_path,
            fd,
            configured_size: None,
        })
    }

    pub fn device_path(&self) -> &str {
        &self.device_path
    }

    fn ensure_format(&mut self, width: u32, height: u32) -> Result<()> {
        if self.configured_size == Some((width, height)) {
            return Ok(());
        }

        let mut actual_w = 0u32;
        let mut actual_h = 0u32;
        let mut sizeimage = 0u32;
        let rc = unsafe {
            svp_v4l2_configure_yuyv(
                self.fd,
                width,
                height,
                &mut actual_w,
                &mut actual_h,
                &mut sizeimage,
            )
        };
        if rc < 0 {
            let err = std::io::Error::last_os_error();
            bail!(
                "VIDIOC_S_FMT failed on {} for {}x{} YUYV: {err}",
                self.device_path,
                width,
                height
            );
        }

        log::info!(
            "Virtual webcam {} configured: {}x{} YUYV ({} bytes/frame)",
            self.device_path,
            actual_w,
            actual_h,
            sizeimage
        );
        self.configured_size = Some((width, height));
        Ok(())
    }

    /// Consume decoded YUYV frames from `queue` and write them into the virtual V4L2 device.
    pub fn run(&mut self, queue: VideoQueue, shutdown: Arc<AtomicBool>) -> Result<()> {
        while let Some(frame) = queue.take_blocking(&shutdown) {
            self.ensure_format(frame.width, frame.height)?;
            let rc = unsafe {
                svp_v4l2_write_frame(self.fd, frame.yuyv.as_ptr(), frame.yuyv.len())
            };
            if rc < 0 {
                let err = std::io::Error::last_os_error();
                bail!("Failed to write frame to {}: {err}", self.device_path);
            }
        }
        Ok(())
    }
}

impl Drop for V4l2Sink {
    fn drop(&mut self) {
        if self.fd >= 0 {
            unsafe { svp_v4l2_close(self.fd) };
            self.fd = -1;
        }
    }
}

fn find_loopback_device() -> Result<String> {
    let label = CString::new(PREFERRED_LABEL).unwrap();
    let mut buf = [0 as libc::c_char; 128];
    let found = unsafe { svp_v4l2_find_loopback(label.as_ptr(), buf.as_mut_ptr(), buf.len()) };
    if found == 1 {
        let path = unsafe { CStr::from_ptr(buf.as_ptr()) }
            .to_string_lossy()
            .into_owned();
        return Ok(path);
    }

    bail!(
        "No v4l2loopback virtual webcam device found.\n\
         Load the kernel module first:\n  \
         sudo modprobe v4l2loopback devices=1 video_nr=10 card_label=\"{PREFERRED_LABEL}\" exclusive_caps=1\n\
         Or pass an explicit device path with `--video-device /dev/videoX`."
    )
}
