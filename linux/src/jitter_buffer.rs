use ringbuf::{HeapRb, traits::{Producer, Consumer, Split, Observer}};
use std::sync::{Arc, Mutex};

pub const FRAME_SAMPLES: usize = crate::decoder::FRAME_SAMPLES;

/// Lock-free ring buffer split into a producer (network thread) and
/// a consumer (audio callback thread).
pub struct JitterBuffer {
    producer: Arc<Mutex<ringbuf::HeapProd<f32>>>,
    consumer: Arc<Mutex<ringbuf::HeapCons<f32>>>,
}

impl JitterBuffer {
    /// `capacity_frames` — how many decoded frames the buffer can hold.
    /// At 20 ms/frame, 3 frames = 60 ms target depth.
    pub fn new(capacity_frames: usize) -> Self {
        let rb = HeapRb::<f32>::new(capacity_frames * FRAME_SAMPLES);
        let (prod, cons) = rb.split();
        Self {
            producer: Arc::new(Mutex::new(prod)),
            consumer: Arc::new(Mutex::new(cons)),
        }
    }

    /// Push a decoded PCM frame. If the buffer is full, the oldest frame is dropped.
    pub fn push_frame(&self, frame: &[f32]) {
        let mut prod = self.producer.lock().unwrap();
        let free = prod.vacant_len();
        if free < frame.len() {
            // Drop oldest samples to make room
            let mut cons = self.consumer.lock().unwrap();
            let to_drop = frame.len() - free;
            for _ in 0..to_drop {
                cons.try_pop();
            }
        }
        for &s in frame {
            prod.try_push(s).ok();
        }
    }

    /// Pull `n` samples into `out`. Returns the number of samples written.
    /// If the buffer is starved, fills the remainder with silence.
    pub fn pull(&self, out: &mut [f32]) -> usize {
        let mut cons = self.consumer.lock().unwrap();
        let mut written = 0;
        for slot in out.iter_mut() {
            match cons.try_pop() {
                Some(s) => { *slot = s; written += 1; }
                None    => { *slot = 0.0; }
            }
        }
        written
    }

    pub fn len_frames(&self) -> usize {
        self.consumer.lock().unwrap().occupied_len() / FRAME_SAMPLES
    }

}

impl Clone for JitterBuffer {
    fn clone(&self) -> Self {
        Self {
            producer: Arc::clone(&self.producer),
            consumer: Arc::clone(&self.consumer),
        }
    }
}
