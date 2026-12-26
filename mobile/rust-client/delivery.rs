//! Passive proof: TCP payload from a worker written to TUN and acknowledged
//! back through the same FD. No packet contents, addresses or ports logged.
use std::sync::{
    Mutex,
    atomic::{AtomicBool, AtomicI64, AtomicU32, Ordering::Relaxed},
};
use std::time::{Duration, Instant};

#[derive(PartialEq, Debug)]
struct Segment {
    endpoints: [u8; 12],
    next: u32,
}

fn tcp(ip: &[u8], reply: bool) -> Option<Segment> {
    if ip.len() < 40 || ip[0] >> 4 != 4 || ip[9] != 6 || ip[6] & 0x3f != 0 || ip[7] != 0 {
        return None;
    }
    let offset = usize::from(ip[0] & 15) * 4;
    let len = u16::from_be_bytes([ip[2], ip[3]]) as usize;
    if offset < 20 || len > ip.len() || len < offset + 20 {
        return None;
    }
    let t = &ip[offset..len];
    let header = usize::from(t[12] >> 4) * 4;
    if header < 20 || header > t.len() || t[13] & 0x17 != 0x10 {
        return None;
    }
    let mut endpoints = [0; 12];
    let next = if reply {
        if t.len() == header || t[..2] == [0, 53] {
            return None;
        }
        endpoints[..8].copy_from_slice(&ip[12..20]);
        endpoints[8..].copy_from_slice(&t[..4]);
        u32::from_be_bytes(t[4..8].try_into().ok()?).wrapping_add((t.len() - header) as u32)
    } else {
        endpoints[..4].copy_from_slice(&ip[16..20]);
        endpoints[4..8].copy_from_slice(&ip[12..16]);
        endpoints[8..10].copy_from_slice(&t[2..4]);
        endpoints[10..].copy_from_slice(&t[..2]);
        u32::from_be_bytes(t[8..12].try_into().ok()?)
    };
    Some(Segment { endpoints, next })
}

#[derive(Default)]
pub struct Delivery {
    pending: Mutex<Option<(Instant, Segment)>>,
    pub confirmed: AtomicI64,
    assigned: AtomicU32,
    reported_mismatch: AtomicBool,
}

impl Delivery {
    pub fn assign(&self, ip: &str) {
        let addr = ip.parse::<std::net::Ipv4Addr>().map(u32::from).unwrap_or(0);
        if self.assigned.swap(addr, Relaxed) != addr {
            self.reported_mismatch.store(false, Relaxed);
            *self.pending.lock().unwrap() = None;
        }
    }

    // Diagnostic only. Never rewrite addresses or re-route a packet on mismatch.
    fn first_mismatch(&self, packet: &[u8]) -> bool {
        let expected = self.assigned.load(Relaxed);
        expected != 0
            && packet.len() >= 20
            && packet[0] >> 4 == 4
            && packet[12..16] != expected.to_be_bytes()
            && !self.reported_mismatch.swap(true, Relaxed)
    }

    pub fn written(&self, packet: &[u8]) {
        if let Some(segment) = tcp(packet, true) {
            *self.pending.lock().unwrap() = Some((Instant::now(), segment));
        }
    }

    pub fn ack(&self, packet: &[u8]) {
        if self.first_mismatch(packet) {
            crate::log_error!(
                "[TUN] IPv4-источник в пакете не совпадает с адресом туннеля. Проверьте маршрут приложения."
            );
        }
        let Some(ack) = tcp(packet, false) else {
            return;
        };
        let mut pending = self.pending.lock().unwrap();
        if let Some((at, segment)) = pending.as_ref()
            && segment == &ack
            && at.elapsed() < Duration::from_secs(5)
        {
            self.confirmed.fetch_add(1, Relaxed);
            *pending = None;
        }
    }
}

#[test]
fn mismatched_source_warns_once_per_assignment() {
    let d = Delivery::default();
    let mut packet = [0u8; 20];
    packet[0] = 0x45;
    packet[12..16].copy_from_slice(&[10, 0, 0, 2]);
    assert!(!d.first_mismatch(&packet));
    d.assign("10.0.0.2");
    assert!(!d.first_mismatch(&packet));
    d.assign("10.0.0.3");
    assert!(!d.first_mismatch(&packet[..16]));
    assert!(d.first_mismatch(&packet));
    d.assign("10.0.0.3");
    assert!(!d.first_mismatch(&packet));
    d.assign("10.0.0.4");
    assert!(d.first_mismatch(&packet));
}

#[test]
fn requires_reverse_tuple_and_correct_payload_ack() {
    let d = Delivery::default();
    let mut p = [0u8; 45];
    p[0] = 0x45;
    p[3] = 45;
    p[9] = 6;
    p[12] = 1;
    p[16] = 2;
    p[21] = 80;
    p[23] = 12;
    p[32] = 0x50;
    p[33] = 0x10;
    for len in 0..45 {
        d.written(&p[..len]);
    }
    d.written(&p);
    p[3] = 40;
    p[31] = 5;
    d.ack(&p);
    p.swap(12, 16);
    p.swap(21, 23);
    p[31] = 4;
    d.ack(&p);
    assert_eq!(d.confirmed.load(Relaxed), 0);
    p[31] = 5;
    d.ack(&p);
    d.ack(&p);
    assert_eq!(d.confirmed.load(Relaxed), 1);
}
