//! 소켓 하나가 쓸 수 있게(또는 읽을 것이 생기게) 될 때까지 짧게 기다린다. Windows는 `WSAPoll`, 그 밖은 `poll`.
//! 막히지 않는 쓰기와 함께 쓴다: Windows에서 제한 시간이 있는 막히는 쓰기는 시간이 다 되면 "몇 바이트를 보냈는지"를 알 수 없어,
//! 다시 쓰면 암호화 흐름이 깨진다(상대가 "해독할 수 없음"으로 끊는다).
use std::net::TcpStream;
use std::time::Duration;

const POLLIN: i16 = if cfg!(windows) { 0x0100 } else { 0x0001 };
const POLLOUT: i16 = if cfg!(windows) { 0x0010 } else { 0x0004 };

#[cfg(windows)]
mod sys {
    use std::os::windows::io::AsRawSocket;
    #[repr(C)]
    struct PollFd {
        fd: usize,
        events: i16,
        revents: i16,
    }
    #[link(name = "ws2_32")]
    extern "system" {
        fn WSAPoll(fds: *mut PollFd, n: u32, timeout_ms: i32) -> i32;
    }
    pub fn poll_one(s: &std::net::TcpStream, events: i16, ms: i32) -> i32 {
        let mut p = PollFd {
            fd: s.as_raw_socket() as usize,
            events,
            revents: 0,
        };
        // SAFETY: 유효한 구조체 하나의 주소와 개수 1을 넘긴다. 소켓은 빌린 동안 닫히지 않는다.
        unsafe { WSAPoll(&mut p, 1, ms) }
    }
}

#[cfg(unix)]
mod sys {
    use std::os::fd::AsRawFd;
    #[repr(C)]
    struct PollFd {
        fd: i32,
        events: i16,
        revents: i16,
    }
    #[cfg(target_os = "macos")]
    type Count = std::ffi::c_uint;
    #[cfg(not(target_os = "macos"))]
    type Count = std::ffi::c_ulong;
    extern "C" {
        fn poll(fds: *mut PollFd, n: Count, timeout_ms: i32) -> i32;
    }
    pub fn poll_one(s: &std::net::TcpStream, events: i16, ms: i32) -> i32 {
        let mut p = PollFd {
            fd: s.as_raw_fd(),
            events,
            revents: 0,
        };
        // SAFETY: 유효한 구조체 하나의 주소와 개수 1을 넘긴다. 소켓은 빌린 동안 닫히지 않는다.
        unsafe { poll(&mut p, 1, ms) }
    }
}

/// 쓸 수 있게 되거나, `or_readable`이면 읽을 것이 생기거나, 시간이 다 되면 돌아온다. 실패하면 바쁜 되풀이가 되지 않게 1ms 쉰다.
pub fn wait_writable(s: &TcpStream, or_readable: bool, timeout: Duration) {
    let events = if or_readable {
        POLLOUT | POLLIN
    } else {
        POLLOUT
    };
    let ms = timeout.as_millis().clamp(1, 1000) as i32;
    if sys::poll_one(s, events, ms) < 0 {
        std::thread::sleep(Duration::from_millis(1));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::time::Instant;

    #[test]
    fn waits_while_full_and_wakes_when_readable_or_drained() {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let mut a = TcpStream::connect(l.local_addr().unwrap()).unwrap();
        let (mut b, _) = l.accept().unwrap();
        // 빈 소켓은 바로 쓸 수 있다.
        let t = Instant::now();
        wait_writable(&a, false, Duration::from_millis(900));
        assert!(t.elapsed() < Duration::from_millis(500));
        // 가득 채우면 시간이 다 될 때까지 기다린다. Windows는 버퍼가 조금씩 늘어날 수 있어 더 안 들어갈 때까지 채운다.
        a.set_nonblocking(true).unwrap();
        let buf = vec![0u8; 64 * 1024];
        let mut full = 0;
        while full < 5 {
            match a.write(&buf) {
                Ok(n) if n > 0 => full = 0,
                Ok(_) => full += 1,
                Err(_) => {
                    full += 1;
                    std::thread::sleep(Duration::from_millis(20));
                }
            }
        }
        let t = Instant::now();
        wait_writable(&a, false, Duration::from_millis(200));
        assert!(t.elapsed() >= Duration::from_millis(150));
        // 가득 차 있어도 읽을 것이 오면 바로 깬다.
        b.write_all(b"x").unwrap();
        let t = Instant::now();
        wait_writable(&a, true, Duration::from_millis(900));
        assert!(t.elapsed() < Duration::from_millis(500));
        // 상대가 비워 주면 쓸 수 있게 된다.
        let h = std::thread::spawn(move || {
            let mut sink = vec![0u8; 1 << 20];
            while b.read(&mut sink).unwrap_or(0) > 0 {}
        });
        let t = Instant::now();
        wait_writable(&a, false, Duration::from_millis(1000));
        assert!(t.elapsed() < Duration::from_millis(900));
        drop(a);
        h.join().unwrap();
    }
}
