use super::VideoFrame;
use anyhow::{bail, Result};
use std::ffi::c_void;

#[repr(C)]
struct SvpH264Decoder {
    _private: [u8; 0],
}

extern "C" {
    fn svp_h264_create() -> *mut SvpH264Decoder;
    fn svp_h264_flush(dec: *mut SvpH264Decoder);
    fn svp_h264_destroy(dec: *mut SvpH264Decoder);
    fn svp_h264_decode(
        dec: *mut SvpH264Decoder,
        data: *const u8,
        len: libc::c_int,
        rotation_quarters: libc::c_int,
        out_w: *mut u32,
        out_h: *mut u32,
        out_yuyv: *mut *const u8,
        out_yuyv_len: *mut usize,
    ) -> libc::c_int;
}

pub struct H264Decoder {
    raw: *mut SvpH264Decoder,
}

// FFmpeg AVCodecContext is owned exclusively by this struct (not shared concurrently).
unsafe impl Send for H264Decoder {}

impl H264Decoder {
    pub fn new() -> Result<Self> {
        let raw = unsafe { svp_h264_create() };
        if raw.is_null() {
            bail!("Failed to initialize FFmpeg H.264 decoder (libavcodec)");
        }
        Ok(Self { raw })
    }

    /// Flush internal decoder buffers on reconnect so stale reference frames are discarded.
    pub fn flush(&mut self) {
        unsafe { svp_h264_flush(self.raw) };
    }

    /// Decode an Annex-B H.264 access unit into a YUYV422 `VideoFrame`.
    /// Returns `Ok(None)` for parameter-set-only packets (SPS/PPS) or while waiting for IDR.
    pub fn decode(&mut self, nal_data: &[u8], rotation_quarters: u8) -> Result<Option<VideoFrame>> {
        if nal_data.is_empty() {
            return Ok(None);
        }
        let len = libc::c_int::try_from(nal_data.len())
            .map_err(|_| anyhow::anyhow!("H.264 packet too large"))?;

        let mut width = 0u32;
        let mut height = 0u32;
        let mut ptr: *const u8 = std::ptr::null();
        let mut byte_len = 0usize;

        let rc = unsafe {
            svp_h264_decode(
                self.raw,
                nal_data.as_ptr(),
                len,
                (rotation_quarters & 0x03) as libc::c_int,
                &mut width,
                &mut height,
                &mut ptr,
                &mut byte_len,
            )
        };

        match rc {
            1 => {
                if ptr.is_null() || byte_len == 0 {
                    bail!("Decoder returned empty frame");
                }
                let slice = unsafe { std::slice::from_raw_parts(ptr, byte_len) };
                Ok(Some(VideoFrame {
                    width,
                    height,
                    yuyv: slice.to_vec(),
                }))
            }
            0 => Ok(None),
            code => bail!("H.264 decode failed (code {code})"),
        }
    }
}

impl Drop for H264Decoder {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { svp_h264_destroy(self.raw) };
            self.raw = std::ptr::null_mut::<SvpH264Decoder>() as *mut c_void as *mut SvpH264Decoder;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::Command;

    /// End-to-end test: encode a tiny 64x48 H.264 Annex-B frame with `ffmpeg` CLI (if available),
    /// decode it with our FFmpeg C shim across all 4 rotations (0°, 90°, 180°, 270°), and verify dimensions.
    #[test]
    fn decodes_h264_and_rotates() {
        let out = match Command::new("ffmpeg")
            .args([
                "-v", "error",
                "-f", "lavfi",
                "-i", "testsrc=duration=0.05:size=64x48:rate=30",
                "-frames:v", "1",
                "-c:v", "libx264",
                "-tune", "zerolatency",
                "-pix_fmt", "yuv420p",
                "-f", "h264",
                "pipe:1",
            ])
            .output()
        {
            Ok(o) if o.status.success() && !o.stdout.is_empty() => o.stdout,
            _ => return, // Skip gracefully if ffmpeg CLI or libx264 is unavailable in test env
        };

        for (rot, (exp_w, exp_h)) in [(0, (64, 48)), (1, (48, 64)), (2, (64, 48)), (3, (48, 64))] {
            let mut dec = H264Decoder::new().unwrap();
            let frame = dec.decode(&out, rot).unwrap().expect("expected decoded frame");
            assert_eq!((frame.width, frame.height), (exp_w, exp_h));
            assert_eq!(frame.yuyv.len(), (exp_w * exp_h * 2) as usize);
        }
    }
}
