use crate::protocol::{self, Packet};
use std::{
    net::TcpStream,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};

const RETRY_DELAY: Duration = Duration::from_secs(1);

/// Connect to `addr`, parse packets, and call `on_packet` for each one.
/// Retries automatically on disconnect until `shutdown` is set.
pub fn run(
    addr: &str,
    shutdown: Arc<AtomicBool>,
    mut on_packet: impl FnMut(Packet, &mut TcpStream),
) {
    while !shutdown.load(Ordering::Relaxed) {
        log::info!("Connecting to {addr}…");
        match TcpStream::connect(addr) {
            Err(e) => {
                log::warn!("Connect failed: {e}. Retrying in {}s", RETRY_DELAY.as_secs());
                std::thread::sleep(RETRY_DELAY);
            }
            Ok(mut stream) => {
                stream.set_nodelay(true).ok();
                stream.set_read_timeout(Some(Duration::from_secs(5))).ok();
                log::info!("Connected to {addr}");

                loop {
                    if shutdown.load(Ordering::Relaxed) {
                        break;
                    }
                    match protocol::read_packet(&mut stream) {
                        Ok(pkt) => on_packet(pkt, &mut stream),
                        Err(e) => {
                            log::warn!("Stream error: {e}. Reconnecting…");
                            break;
                        }
                    }
                }
            }
        }
    }
}
