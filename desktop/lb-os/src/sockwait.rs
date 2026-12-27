//! 소켓 하나가 쓸 수 있게(또는 읽을 것이 생기게) 될 때까지 짧게 기다린다. Windows는 `WSAPoll`, 그 밖은 `poll`.
//! 막히지 않는 쓰기와 함께 쓴다: Windows에서 제한 시간이 있는 막히는 쓰기는 시간이 다 되면 "몇 바이트를 보냈는지"를 알 수 없어,
//! 다시 쓰면 암호화 흐름이 깨진다(상대가 "해독할 수 없음"으로 끊는다).
//! [`Waker`]는 다른 스레드가 "보낼 것이 생겼다"고 그 기다림을 바로 깨우는 초인종이다.
use std::net::{TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

const POLLIN: i16 = if cfg!(windows) { 0x0100 } else { 0x0001 };
const POLLOUT: i16 = if cfg!(windows) { 0x0010 } else { 0x0004 };

#[cfg(windows)]
mod sys {
    use std::os::windows::io::AsRawSocket;
    #[repr(C)]
    pub struct PollFd {
        fd: usize,
        events: i16,
        revents: i16,
    }
    #[link(name = "ws2_32")]
    extern "system" {
        fn WSAPoll(fds: *mut PollFd, n: u32, timeout_ms: i32) -> i32;
    }
    pub fn fd(s: &impl AsRawSocket, events: i16) -> PollFd {
        PollFd {
            fd: s.as_raw_socket() as usize,
            events,
            revents: 0,
        }
    }
    pub fn poll_all(p: &mut [PollFd], ms: i32) -> i32 {
        // SAFETY: 유효한 구조체 배열의 주소와 그 개수를 넘긴다. 소켓은 부르는 쪽이 빌린 동안 닫히지 않는다.
        unsafe { WSAPoll(p.as_mut_ptr(), p.len() as u32, ms) }
    }
}

#[cfg(unix)]
mod sys {
    use std::os::fd::AsRawFd;
    #[repr(C)]
    pub struct PollFd {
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
    pub fn fd(s: &impl AsRawFd, events: i16) -> PollFd {
        PollFd {
            fd: s.as_raw_fd(),
            events,
            revents: 0,
        }
    }
    pub fn poll_all(p: &mut [PollFd], ms: i32) -> i32 {
        // SAFETY: 유효한 구조체 배열의 주소와 그 개수를 넘긴다. 소켓은 부르는 쪽이 빌린 동안 닫히지 않는다.
        unsafe { poll(p.as_mut_ptr(), p.len() as Count, ms) }
    }
}

fn wait(fds: &mut [sys::PollFd], timeout: Duration) {
    let ms = timeout.as_millis().clamp(1, 1000) as i32;
    if sys::poll_all(fds, ms) < 0 {
        std::thread::sleep(Duration::from_millis(1));
    }
}

/// 쓸 수 있게 되거나, `or_readable`이면 읽을 것이 생기거나, 시간이 다 되면 돌아온다. 실패하면 바쁜 되풀이가 되지 않게 1ms 쉰다.
pub fn wait_writable(s: &TcpStream, or_readable: bool, timeout: Duration) {
    let events = if or_readable {
        POLLOUT | POLLIN
    } else {
        POLLOUT
    };
    wait(&mut [sys::fd(s, events)], timeout);
}

/// 다른 스레드가 소켓 기다림을 바로 깨우는 초인종. 이 컴퓨터 안에서만 오가는 UDP 소켓 한 쌍(127.0.0.1, 서로만 받는다)이라 내용도 비밀도 없다.
/// 만들지 못하거나 막혀도 [`wait_readable`]의 시간 제한이 있어 예전처럼 돌아간다.
#[derive(Debug)]
pub struct Waker {
    rx: UdpSocket,
    tx: UdpSocket,
    rung: AtomicBool,
}

impl Waker {
    pub fn new() -> Option<Waker> {
        let rx = UdpSocket::bind(("127.0.0.1", 0)).ok()?;
        let tx = UdpSocket::bind(("127.0.0.1", 0)).ok()?;
        tx.connect(rx.local_addr().ok()?).ok()?;
        rx.connect(tx.local_addr().ok()?).ok()?;
        rx.set_nonblocking(true).ok()?;
        tx.set_nonblocking(true).ok()?;
        // 서로 잇기 전에는 아무 프로그램이나 보낼 수 있었다: 그때 들어온 것을 버린다.
        drain(&rx);
        Some(Waker {
            rx,
            tx,
            rung: AtomicBool::new(false),
        })
    }

    /// 깨운다. 이미 눌려 있으면 다시 보내지 않는다.
    pub fn wake(&self) {
        if !self.rung.swap(true, Ordering::SeqCst) && self.tx.send(&[1]).is_err() {
            self.rung.store(false, Ordering::SeqCst);
        }
    }

    /// 초인종을 되돌린다. **할 일 목록을 확인하기 전에** 불러야 그 사이 온 것을 놓치지 않는다.
    ///
    /// 늘 먼저 비우고, 그다음에 `rung`을 내린다(깨우는 쪽은 할 일을 넣고 → `rung`을 올리고 → 보낸다).
    /// - `rung`이 내려가기 **전에** 올린 쪽의 할 일은 곧이어 보는 목록에 이미 있다(`swap`이 그 값을 읽으므로 보이는 것이 보장된다).
    /// - 내려간 **뒤에** 올린 쪽은 새로 보내므로 다음 기다림이 바로 끝난다. 거꾸로 하면(내리고 비우기) 그 새 신호까지 비워 놓친다.
    /// - 올리고 보내기 사이에 멈췄던 쪽의 신호는 `rung`이 내려간 채 늦게 온다. 다음 기다림을 한 번 헛깨우고 여기서 비워진다
    ///   (`rung`이 올라가 있을 때만 비우면 이것이 영영 남아 쉬지 않고 돈다).
    pub fn reset(&self) {
        drain(&self.rx);
        self.rung.swap(false, Ordering::SeqCst);
    }
}

/// 쌓인 신호를 버린다. 너무 큰 것은 Windows가 오류(`WSAEMSGSIZE`)로 알리지만 이미 꺼낸 것이라 이어서 비운다.
/// 오류가 되풀이돼도 끝나게 횟수를 묶는다(남은 것은 다음 번에 비운다).
fn drain(rx: &UdpSocket) {
    let mut b = [0u8; 8];
    for _ in 0..64 {
        if matches!(rx.recv(&mut b), Err(e) if e.kind() == std::io::ErrorKind::WouldBlock) {
            break;
        }
    }
}

/// 읽을 것이 생기거나, 초인종이 울리거나, 시간이 다 되면 돌아온다.
pub fn wait_readable(s: &TcpStream, waker: Option<&Waker>, timeout: Duration) {
    match waker {
        Some(w) => wait(&mut [sys::fd(s, POLLIN), sys::fd(&w.rx, POLLIN)], timeout),
        None => wait(&mut [sys::fd(s, POLLIN)], timeout),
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

    #[test]
    fn waker_ends_the_wait_at_once_and_can_ring_again() {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let a = TcpStream::connect(l.local_addr().unwrap()).unwrap();
        let (mut b, _) = l.accept().unwrap();
        let w = std::sync::Arc::new(Waker::new().unwrap());
        for _ in 0..3 {
            let w2 = w.clone();
            let h = std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(50));
                for _ in 0..20 {
                    w2.wake();
                }
            });
            let t = Instant::now();
            wait_readable(&a, Some(&w), Duration::from_millis(1000));
            assert!(
                t.elapsed() < Duration::from_millis(600),
                "{:?}",
                t.elapsed()
            );
            h.join().unwrap();
            w.reset();
            // 되돌린 뒤에는 다시 기다린다.
            let t = Instant::now();
            wait_readable(&a, Some(&w), Duration::from_millis(80));
            assert!(
                t.elapsed() >= Duration::from_millis(50),
                "{:?}",
                t.elapsed()
            );
        }
        b.write_all(b"x").unwrap();
        let t = Instant::now();
        wait_readable(&a, Some(&w), Duration::from_millis(1000));
        assert!(t.elapsed() < Duration::from_millis(600));
    }

    fn idle_pair() -> (TcpStream, TcpStream) {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let a = TcpStream::connect(l.local_addr().unwrap()).unwrap();
        (a, l.accept().unwrap().0)
    }

    fn waited(a: &TcpStream, w: &Waker, ms: u64) -> Duration {
        let t = Instant::now();
        wait_readable(a, Some(w), Duration::from_millis(ms));
        t.elapsed()
    }

    #[test]
    fn a_late_signal_wakes_once_and_is_then_drained() {
        let (a, _b) = idle_pair();
        let w = Waker::new().unwrap();
        // 깨우는 쪽이 `rung`만 올리고 보내기 전에 멈춘 사이 되돌렸다: 신호는 `rung`이 내려간 채 온다. 큰 신호도 섞는다.
        w.rung.store(true, Ordering::SeqCst);
        w.reset();
        w.tx.send(&[1]).unwrap();
        w.tx.send(&[0; 100]).unwrap();
        assert!(!w.rung.load(Ordering::SeqCst));
        assert!(waited(&a, &w, 1000) < Duration::from_millis(600));
        w.reset();
        assert!(
            waited(&a, &w, 80) >= Duration::from_millis(50),
            "쉬지 않고 돈다"
        );
        // 그 뒤에도 초인종은 그대로 울린다.
        w.wake();
        assert!(waited(&a, &w, 1000) < Duration::from_millis(600));
    }

    #[test]
    fn many_threads_never_lose_a_message_and_never_spin() {
        const THREADS: usize = 8;
        const EACH: usize = 3000;
        const LIMIT: u64 = 300;
        let (a, _b) = idle_pair();
        let w = std::sync::Arc::new(Waker::new().unwrap());
        let (tx, rx) = std::sync::mpsc::channel::<Instant>();
        let hs: Vec<_> = (0..THREADS)
            .map(|k| {
                let (w, tx) = (w.clone(), tx.clone());
                std::thread::spawn(move || {
                    for i in 0..EACH {
                        tx.send(Instant::now()).unwrap();
                        w.wake();
                        if (i + k) % 16 == 0 {
                            std::thread::sleep(Duration::from_micros(200));
                        }
                    }
                })
            })
            .collect();
        let start = Instant::now();
        let (mut got, mut loops, mut worst) = (0, 0u64, Duration::ZERO);
        while got < THREADS * EACH {
            assert!(start.elapsed() < Duration::from_secs(60), "{got}");
            loops += 1;
            w.reset();
            while let Ok(at) = rx.try_recv() {
                worst = worst.max(at.elapsed());
                got += 1;
            }
            wait_readable(&a, Some(&w), Duration::from_millis(LIMIT));
        }
        for h in hs {
            h.join().unwrap();
        }
        // 놓쳐도 기다림 한 번 안에는 본다(느린 시험 기계를 위해 여유를 둔다).
        assert!(worst < Duration::from_millis(LIMIT + 400), "{worst:?}");
        // 헛돈 적이 없다: 깨어난 수는 보낸 신호 수와 시간이 다 된 수를 넘지 못한다.
        let most = (THREADS * EACH) as u64 + start.elapsed().as_millis() as u64 / LIMIT + 2;
        assert!(loops <= most, "{loops} > {most}");
        w.reset();
        assert!(waited(&a, &w, 80) >= Duration::from_millis(50));
    }
}
