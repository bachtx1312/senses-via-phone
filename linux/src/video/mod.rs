pub mod decoder;
pub mod v4l2;

use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Condvar, Mutex,
};

/// A decoded video frame in tightly-packed YUYV422 format (2 bytes per pixel).
pub struct VideoFrame {
    pub width: u32,
    pub height: u32,
    pub yuyv: Vec<u8>,
}

/// Single-slot latest-frame mailbox between the network/decoder thread and the
/// V4L2 writer thread. Always keeps only the newest frame so latency stays bounded.
#[derive(Clone)]
pub struct VideoQueue {
    inner: Arc<(Mutex<Option<VideoFrame>>, Condvar)>,
    dropped: Arc<std::sync::atomic::AtomicU64>,
}

impl VideoQueue {
    pub fn new() -> Self {
        Self {
            inner: Arc::new((Mutex::new(None), Condvar::new())),
            dropped: Arc::new(std::sync::atomic::AtomicU64::new(0)),
        }
    }

    /// Replace any unconsumed frame with `frame` and wake the V4L2 writer thread.
    pub fn push_latest(&self, frame: VideoFrame) {
        let (lock, cv) = &*self.inner;
        let mut slot = lock.lock().unwrap();
        if slot.is_some() {
            self.dropped.fetch_add(1, Ordering::Relaxed);
        }
        *slot = Some(frame);
        cv.notify_one();
    }

    /// Block until a frame is available or `shutdown` is set.
    pub fn take_blocking(&self, shutdown: &AtomicBool) -> Option<VideoFrame> {
        let (lock, cv) = &*self.inner;
        let mut slot = lock.lock().unwrap();
        while slot.is_none() {
            if shutdown.load(Ordering::Relaxed) {
                return None;
            }
            let (guard, _) = cv
                .wait_timeout(slot, std::time::Duration::from_millis(200))
                .unwrap();
            slot = guard;
        }
        slot.take()
    }

    pub fn wake_all(&self) {
        let (_, cv) = &*self.inner;
        cv.notify_all();
    }

    pub fn dropped_frames(&self) -> u64 {
        self.dropped.load(Ordering::Relaxed)
    }
}
