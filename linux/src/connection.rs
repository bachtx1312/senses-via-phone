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

pub enum ConnectionEvent {
    Connected,
    Packet(Packet),
}

/// Connect to `addr` and invoke `on_event` on connection establishment and for each packet.
/// Retries automatically on disconnect until `shutdown` is set.
pub fn run(
    addr: &str,
    shutdown: Arc<AtomicBool>,
    mut on_event: impl FnMut(ConnectionEvent, &mut TcpStream),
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
                on_event(ConnectionEvent::Connected, &mut stream);

                let mut got_packet = false;
                loop {
                    if shutdown.load(Ordering::Relaxed) {
                        break;
                    }
                    match protocol::read_packet(&mut stream) {
                        Ok(pkt) => {
                            got_packet = true;
                            on_event(ConnectionEvent::Packet(pkt), &mut stream);
                        }
                        Err(e) => {
                            if !shutdown.load(Ordering::Relaxed) {
                                if !got_packet {
                                    log::warn!(
                                        "Stream closed before receiving data ({e}). \
                                         Make sure SVP is open on the phone and Start is tapped. \
                                         Retrying in {}s…",
                                        RETRY_DELAY.as_secs()
                                    );
                                } else {
                                    log::warn!(
                                        "Stream error: {e}. Reconnecting in {}s…",
                                        RETRY_DELAY.as_secs()
                                    );
                                }
                            }
                            break;
                        }
                    }
                }
                if !shutdown.load(Ordering::Relaxed) {
                    std::thread::sleep(RETRY_DELAY);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::video::decoder::H264Decoder;
    use std::net::TcpListener;
    use std::process::Command;

    #[test]
    fn loopback_video_control_and_heartbeat_exchange() {
        let h264 = match Command::new("ffmpeg")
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
            _ => return,
        };

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        // Mock Android server thread
        let server_handle = std::thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            // 1. Expect CTRL_REQUEST_IDR from Linux on connect
            let ctrl = protocol::read_packet(&mut sock).unwrap();
            assert_eq!(
                ctrl,
                Packet::Control {
                    seq: 1,
                    cmd: protocol::CTRL_REQUEST_IDR,
                    data: vec![],
                }
            );

            // 2. Send a rotated H.264 IDR keyframe (90° CW)
            let mut vpayload = Vec::with_capacity(protocol::VIDEO_SUBHEADER_LEN + h264.len());
            vpayload.push(protocol::VIDEO_FLAG_KEYFRAME | protocol::VIDEO_FLAG_CONFIG);
            vpayload.push(1);
            vpayload.push(0);
            vpayload.push(0);
            vpayload.extend_from_slice(&h264);
            protocol::write_packet(&mut sock, protocol::TYPE_VIDEO, 0, 1000, &vpayload).unwrap();

            // 3. Send a heartbeat and verify Linux echoes it back
            protocol::write_packet(&mut sock, protocol::TYPE_HEARTBEAT, 5, 42_000, &[]).unwrap();
            let echo = protocol::read_packet(&mut sock).unwrap();
            assert_eq!(
                echo,
                Packet::Heartbeat {
                    seq: 5,
                    timestamp_us: 42_000,
                }
            );
        });

        let shutdown = Arc::new(AtomicBool::new(false));
        let shutdown_cb = Arc::clone(&shutdown);
        let mut vdec = H264Decoder::new().unwrap();
        let mut decoded_dims = None;

        run(&addr, shutdown, |event, stream| match event {
            ConnectionEvent::Connected => {
                protocol::write_control(stream, 1, protocol::CTRL_REQUEST_IDR, &[]).unwrap();
            }
            ConnectionEvent::Packet(Packet::Video {
                rotation, payload, ..
            }) => {
                let frame = vdec.decode(&payload, rotation).unwrap().unwrap();
                decoded_dims = Some((frame.width, frame.height));
            }
            ConnectionEvent::Packet(Packet::Heartbeat { seq, timestamp_us }) => {
                protocol::write_heartbeat_echo(stream, seq, timestamp_us).unwrap();
                shutdown_cb.store(true, Ordering::Relaxed);
            }
            _ => {}
        });

        server_handle.join().unwrap();
        assert_eq!(decoded_dims, Some((48, 64)));
    }
}
