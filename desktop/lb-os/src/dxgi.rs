//! DXGI Desktop Duplication 화면 캡처(Windows 8+). GDI `BitBlt`보다 빠르고(GPU에서 복사, 보통 몇 ms), 화면이 안 바뀌면 기다리다 `Unchanged`를 돌려줘
//! 그 사이 압축·전송을 통째로 건너뛸 수 있다. 마우스 커서는 그림에 들어오지 않는다(커서는 따로 보낸다, 규격 2.40).
//! 실기기에서 확인하지 못했다: 어떤 단계라도 실패하면 [`DxgiCapturer::new`]가 `None`이라 호출 쪽이 GDI로 물러난다.
use crate::Rect;
use std::sync::{Mutex, MutexGuard};
use windows::core::Interface;
use windows::Win32::Foundation::HMODULE;
use windows::Win32::Graphics::Direct3D::D3D_DRIVER_TYPE_UNKNOWN;
use windows::Win32::Graphics::Direct3D11::{
    D3D11CreateDevice, ID3D11Device, ID3D11DeviceContext, ID3D11Texture2D, D3D11_CPU_ACCESS_READ,
    D3D11_CREATE_DEVICE_BGRA_SUPPORT, D3D11_MAPPED_SUBRESOURCE, D3D11_MAP_READ, D3D11_SDK_VERSION,
    D3D11_TEXTURE2D_DESC, D3D11_USAGE_STAGING,
};
use windows::Win32::Graphics::Dxgi::{
    CreateDXGIFactory1, IDXGIAdapter1, IDXGIFactory1, IDXGIOutput1, IDXGIOutputDuplication,
    IDXGIResource, DXGI_ERROR_ACCESS_LOST, DXGI_ERROR_NOT_FOUND, DXGI_ERROR_WAIT_TIMEOUT,
    DXGI_OUTDUPL_FRAME_INFO,
};

/// 한 번 읽은 결과.
pub enum Grab {
    /// 새 화면(BGRA, 위에서 아래, 한 줄 = 너비 x 4바이트).
    New(Vec<u8>),
    /// 시간 안에 화면이 바뀌지 않았다.
    Unchanged,
    /// 읽지 못했다(일시적이거나 복제 객체를 다시 만들어야 함).
    Failed,
}

/// 다시 쓸 화면 버퍼 한 장과 살아 있는 캡처 객체 수. 매 장 수 MB를 새로 잡으면 그때마다 운영체제가 메모리를 0으로 채우느라 몇 ms가 든다.
/// 캡처 객체가 없으면 쥐고 있지 않는다(세션이 끝난 뒤 메모리를 돌려준다).
static SPARE: Mutex<(u32, Option<Vec<u8>>)> = Mutex::new((0, None));

fn spare() -> MutexGuard<'static, (u32, Option<Vec<u8>>)> {
    SPARE.lock().unwrap_or_else(|e| e.into_inner())
}

impl crate::win::Capturer {
    /// 다 쓴 화면 버퍼를 돌려받아 다음 장에 다시 쓴다.
    pub fn recycle(&mut self, buf: Vec<u8>) {
        let mut g = spare();
        if g.0 > 0 {
            g.1 = Some(buf);
        }
    }
}

impl Drop for DxgiCapturer {
    fn drop(&mut self) {
        let mut g = spare();
        g.0 = g.0.saturating_sub(1);
        if g.0 == 0 {
            g.1 = None;
        }
    }
}

pub struct DxgiCapturer {
    ctx: ID3D11DeviceContext,
    dup: IDXGIOutputDuplication,
    staging: Option<ID3D11Texture2D>,
    w: u32,
    h: u32,
}

// SAFETY: 이 객체는 만든 뒤 캡처 스레드 하나로 옮겨 그 스레드에서만 쓴다(여러 스레드가 동시에 만지지 않는다).
unsafe impl Send for DxgiCapturer {}

impl DxgiCapturer {
    /// `area`(가상 데스크톱 좌표)와 같은 모니터를 복제한다. 못 하면 `None`.
    pub fn new(area: Rect) -> Option<DxgiCapturer> {
        let (w, h) = (area.right - area.left, area.bottom - area.top);
        if w <= 0 || h <= 0 {
            return None;
        }
        // SAFETY: windows 크레이트의 형이 있는 COM 호출이다. 실패는 모두 `?`로 `None`이 되고, 만든 COM 객체는 Drop이 해제한다.
        unsafe {
            let factory: IDXGIFactory1 = CreateDXGIFactory1().ok()?;
            let mut ai = 0;
            loop {
                let adapter: IDXGIAdapter1 = match factory.EnumAdapters1(ai) {
                    Ok(a) => a,
                    Err(e) if e.code() == DXGI_ERROR_NOT_FOUND => return None,
                    Err(_) => return None,
                };
                ai += 1;
                let mut oi = 0;
                while let Ok(out) = adapter.EnumOutputs(oi) {
                    oi += 1;
                    let Ok(desc) = out.GetDesc() else { continue };
                    let c = desc.DesktopCoordinates;
                    if c.left != area.left
                        || c.top != area.top
                        || c.right != area.right
                        || c.bottom != area.bottom
                    {
                        continue;
                    }
                    let Ok(out1) = out.cast::<IDXGIOutput1>() else {
                        continue;
                    };
                    let mut device: Option<ID3D11Device> = None;
                    let mut ctx: Option<ID3D11DeviceContext> = None;
                    if D3D11CreateDevice(
                        &adapter,
                        D3D_DRIVER_TYPE_UNKNOWN,
                        HMODULE::default(),
                        D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                        None,
                        D3D11_SDK_VERSION,
                        Some(&mut device),
                        None,
                        Some(&mut ctx),
                    )
                    .is_err()
                    {
                        continue;
                    }
                    let (Some(device), Some(ctx)) = (device, ctx) else {
                        continue;
                    };
                    let Ok(dup) = out1.DuplicateOutput(&device) else {
                        continue;
                    };
                    spare().0 += 1;
                    return Some(DxgiCapturer {
                        ctx,
                        dup,
                        staging: None,
                        w: w as u32,
                        h: h as u32,
                    });
                }
            }
        }
    }

    /// 다음 새 화면을 최대 `timeout_ms` 기다려 읽는다.
    pub fn grab(&mut self, timeout_ms: u32) -> Grab {
        // SAFETY: 받은 프레임은 이 함수 안에서 항상 `ReleaseFrame`으로 돌려주고, 버퍼는 w*h*4바이트로 확보한 뒤 줄 단위로 복사한다.
        unsafe {
            let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
            let mut res: Option<IDXGIResource> = None;
            match self.dup.AcquireNextFrame(timeout_ms, &mut info, &mut res) {
                Ok(()) => {}
                Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => return Grab::Unchanged,
                Err(e) if e.code() == DXGI_ERROR_ACCESS_LOST => return Grab::Failed,
                Err(_) => return Grab::Failed,
            }
            let out = self.copy_frame(&info, res);
            let _ = self.dup.ReleaseFrame();
            out
        }
    }

    unsafe fn copy_frame(
        &mut self,
        info: &DXGI_OUTDUPL_FRAME_INFO,
        res: Option<IDXGIResource>,
    ) -> Grab {
        // 마우스만 움직였다면(그림은 그대로) 새 장이 아니다.
        if info.LastPresentTime == 0 {
            return Grab::Unchanged;
        }
        let Some(res) = res else { return Grab::Failed };
        let Ok(tex) = res.cast::<ID3D11Texture2D>() else {
            return Grab::Failed;
        };
        let mut desc = D3D11_TEXTURE2D_DESC::default();
        tex.GetDesc(&mut desc);
        // 모니터가 회전돼 크기가 다르면 이 길을 쓰지 않는다(호출 쪽이 GDI로 물러난다).
        if desc.Width != self.w || desc.Height != self.h {
            return Grab::Failed;
        }
        if self.staging.is_none() {
            let mut d = desc;
            d.Usage = D3D11_USAGE_STAGING;
            d.BindFlags = 0;
            d.CPUAccessFlags = D3D11_CPU_ACCESS_READ.0 as u32;
            d.MiscFlags = 0;
            let mut t: Option<ID3D11Texture2D> = None;
            let Ok(dev) = self.ctx.GetDevice() else {
                return Grab::Failed;
            };
            if dev.CreateTexture2D(&d, None, Some(&mut t)).is_err() {
                return Grab::Failed;
            }
            self.staging = t;
        }
        let Some(staging) = self.staging.as_ref() else {
            return Grab::Failed;
        };
        self.ctx.CopyResource(staging, &tex);
        let mut m = D3D11_MAPPED_SUBRESOURCE::default();
        if self
            .ctx
            .Map(staging, 0, D3D11_MAP_READ, 0, Some(&mut m))
            .is_err()
        {
            return Grab::Failed;
        }
        let (w, h) = (self.w as usize, self.h as usize);
        let row = w * 4;
        let pitch = m.RowPitch as usize;
        if pitch < row || m.pData.is_null() {
            self.ctx.Unmap(staging, 0);
            return Grab::Failed;
        }
        let mut buf = spare().1.take().unwrap_or_default();
        // 크기가 같으면 아무 일도 하지 않는다(아래에서 전부 덮어쓴다).
        buf.resize(row * h, 0);
        let src = m.pData as *const u8;
        for y in 0..h {
            std::ptr::copy_nonoverlapping(src.add(y * pitch), buf.as_mut_ptr().add(y * row), row);
        }
        self.ctx.Unmap(staging, 0);
        Grab::New(buf)
    }
}
