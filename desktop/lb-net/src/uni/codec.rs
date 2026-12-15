//! 통합 입력 U5: 가로챈 입력을 INPUT_EVENT 의 `events`(규격 2.7)로 바꾼다. 순수 함수(단위 시험).
//! 입력 내용(키 코드·글자)은 어디에도 기록하지 않는다. 여기서는 값을 바꾸기만 한다.
use serde_json::{json, Value};

/// 가로챈 입력 한 건(lb-os 의 이벤트에서 복사).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RawIn {
    Rel { dx: i32, dy: i32 },
    Button { b: char, down: bool },
    Wheel { notches: i32, horizontal: bool },
    Key { vk: u16, down: bool, repeat: bool },
}

/// INPUT_EVENT 한 번에 담는 최대 개수(규격 2.7).
pub const MAX_EVENTS: usize = 32;
/// `rel` 한 번의 상한(규격 2.7).
pub const REL_MAX: i32 = 1000;

/// 길게 눌러 끌기: 왼쪽 버튼을 누르고 이 시간(ms) 이상 가만히 있다가 움직이면 폰이 "길게 누른 뒤 끌기"로 바꾼다(`btn down`의 `hold_ms`).
pub const HOLD_MS: u32 = 450;

/// 가상 키 코드 → 물리 키 이름(브라우저 `KeyboardEvent.code` 와 같은 이름). 모르는 키는 `None`(폰으로 보내지 않는다).
/// 폰이 접근성으로 할 수 없는 키(F1~F12·Insert·PrintScreen·미디어 키 등)는 아예 보내지 않는다.
pub fn vk_to_code(vk: u16) -> Option<String> {
    Some(
        match vk {
            0x08 => "Backspace",
            0x09 => "Tab",
            0x0D => "Enter",
            0x14 => "CapsLock",
            0x15 => "HangulMode",
            0x1B => "Escape",
            0x20 => "Space",
            0x21 => "PageUp",
            0x22 => "PageDown",
            0x23 => "End",
            0x24 => "Home",
            0x25 => "ArrowLeft",
            0x26 => "ArrowUp",
            0x27 => "ArrowRight",
            0x28 => "ArrowDown",
            0x2E => "Delete",
            0x5B => "MetaLeft",
            0x5C => "MetaRight",
            0xA0 | 0x10 => "ShiftLeft",
            0xA1 => "ShiftRight",
            0xA2 | 0x11 => "ControlLeft",
            0xA3 => "ControlRight",
            0xA4 | 0x12 => "AltLeft",
            0xA5 => "AltRight",
            0xBA => "Semicolon",
            0xBB => "Equal",
            0xBC => "Comma",
            0xBD => "Minus",
            0xBE => "Period",
            0xBF => "Slash",
            0xC0 => "Backquote",
            0xDB => "BracketLeft",
            0xDC => "Backslash",
            0xDD => "BracketRight",
            0xDE => "Quote",
            0x30..=0x39 => return Some(format!("Digit{}", vk - 0x30)),
            0x41..=0x5A => return Some(format!("Key{}", (b'A' + (vk - 0x41) as u8) as char)),
            _ => return None,
        }
        .to_string(),
    )
}

fn push_rel(out: &mut Vec<Value>, mut dx: i32, mut dy: i32) {
    // ±REL_MAX 로 나눠 보낸다.
    while dx != 0 || dy != 0 {
        let sx = dx.clamp(-REL_MAX, REL_MAX);
        let sy = dy.clamp(-REL_MAX, REL_MAX);
        out.push(json!({"k": "rel", "dx": sx, "dy": sy}));
        dx -= sx;
        dy -= sy;
    }
}

/// 입력 목록을 INPUT_EVENT `events` 묶음(각 최대 32개)으로 만든다. 이어진 이동·휠은 합친다.
pub fn to_event_batches(input: &[RawIn]) -> Vec<Vec<Value>> {
    let mut out: Vec<Value> = Vec::new();
    let mut i = 0;
    while i < input.len() {
        match &input[i] {
            RawIn::Rel { .. } => {
                let (mut dx, mut dy) = (0i32, 0i32);
                while let Some(RawIn::Rel { dx: x, dy: y }) = input.get(i) {
                    dx = dx.saturating_add(*x);
                    dy = dy.saturating_add(*y);
                    i += 1;
                }
                push_rel(&mut out, dx, dy);
                continue;
            }
            RawIn::Wheel { horizontal, .. } => {
                let (mut n, h) = (0i32, *horizontal);
                while let Some(RawIn::Wheel {
                    notches: k,
                    horizontal: hh,
                }) = input.get(i)
                {
                    if *hh != h {
                        break;
                    }
                    n = n.saturating_add(*k);
                    i += 1;
                }
                if n != 0 {
                    let n = n.clamp(-50, 50);
                    out.push(if h {
                        json!({"k": "scroll", "dx": n, "dy": 0})
                    } else {
                        json!({"k": "scroll", "dx": 0, "dy": n})
                    });
                }
                continue;
            }
            RawIn::Button { b, down } => {
                if matches!(b, 'l' | 'r' | 'm') {
                    let mut e =
                        json!({"k": "btn", "b": b.to_string(), "a": if *down {"down"} else {"up"}});
                    if *down && *b == 'l' {
                        e["hold_ms"] = json!(HOLD_MS);
                    }
                    out.push(e);
                }
            }
            RawIn::Key { vk, down, repeat } => {
                if let Some(code) = vk_to_code(*vk) {
                    let mut e =
                        json!({"k": "key", "code": code, "a": if *down {"down"} else {"up"}});
                    if *repeat {
                        e["repeat"] = Value::Bool(true);
                    }
                    out.push(e);
                }
            }
        }
        i += 1;
    }
    out.chunks(MAX_EVENTS).map(|c| c.to_vec()).collect()
}

/// 가로채기가 끝날 때 폰에 보낼 "눌린 것 모두 떼기" 입력.
pub fn release_inputs(keys: &[u16], buttons: &[char]) -> Vec<RawIn> {
    let mut v: Vec<RawIn> = buttons
        .iter()
        .map(|b| RawIn::Button { b: *b, down: false })
        .collect();
    v.extend(keys.iter().map(|k| RawIn::Key {
        vk: *k,
        down: false,
        repeat: false,
    }));
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_codes() {
        assert_eq!(vk_to_code(0x47).as_deref(), Some("KeyG"));
        assert_eq!(vk_to_code(0x31).as_deref(), Some("Digit1"));
        assert_eq!(
            vk_to_code(0x7B),
            None,
            "F키는 폰에서 할 일이 없어 보내지 않는다"
        );
        assert_eq!(vk_to_code(0x2D), None, "Insert");
        for (vk, name) in [
            (0x25, "ArrowLeft"),
            (0x26, "ArrowUp"),
            (0x27, "ArrowRight"),
            (0x28, "ArrowDown"),
            (0x24, "Home"),
            (0x23, "End"),
            (0x2E, "Delete"),
            (0x09, "Tab"),
            (0x21, "PageUp"),
            (0x22, "PageDown"),
        ] {
            assert_eq!(vk_to_code(vk).as_deref(), Some(name));
        }
        assert_eq!(vk_to_code(0x15).as_deref(), Some("HangulMode"));
        assert_eq!(vk_to_code(0xBD).as_deref(), Some("Minus"));
        assert_eq!(vk_to_code(0xFF), None);
        assert_eq!(vk_to_code(0x07), None);
    }

    #[test]
    fn consecutive_moves_merge_and_split_at_1000() {
        let b = to_event_batches(&[
            RawIn::Rel { dx: 600, dy: -5 },
            RawIn::Rel { dx: 700, dy: -5 },
        ]);
        assert_eq!(b.len(), 1);
        assert_eq!(
            b[0],
            vec![
                json!({"k":"rel","dx":1000,"dy":-10}),
                json!({"k":"rel","dx":300,"dy":0})
            ]
        );
    }

    #[test]
    fn order_is_preserved_around_buttons() {
        let b = to_event_batches(&[
            RawIn::Rel { dx: 5, dy: 0 },
            RawIn::Button { b: 'l', down: true },
            RawIn::Rel { dx: 3, dy: 0 },
            RawIn::Rel { dx: 4, dy: 0 },
            RawIn::Button {
                b: 'l',
                down: false,
            },
        ]);
        let e = &b[0];
        assert_eq!(e.len(), 4);
        assert_eq!(e[0]["k"], "rel");
        assert_eq!(
            e[1],
            json!({"k":"btn","b":"l","a":"down","hold_ms":HOLD_MS})
        );
        assert_eq!(e[2], json!({"k":"rel","dx":7,"dy":0}));
        assert_eq!(e[3], json!({"k":"btn","b":"l","a":"up"}));
    }

    #[test]
    fn wheel_and_unknown_keys() {
        let b = to_event_batches(&[
            RawIn::Wheel {
                notches: 1,
                horizontal: false,
            },
            RawIn::Wheel {
                notches: 2,
                horizontal: false,
            },
            RawIn::Wheel {
                notches: -1,
                horizontal: true,
            },
            RawIn::Key {
                vk: 0xFF,
                down: true,
                repeat: false,
            },
            RawIn::Key {
                vk: 0x41,
                down: true,
                repeat: true,
            },
        ]);
        assert_eq!(
            b[0],
            vec![
                json!({"k":"scroll","dx":0,"dy":3}),
                json!({"k":"scroll","dx":-1,"dy":0}),
                json!({"k":"key","code":"KeyA","a":"down","repeat":true}),
            ]
        );
    }

    #[test]
    fn only_left_down_carries_hold_ms() {
        let b = to_event_batches(&[
            RawIn::Button { b: 'r', down: true },
            RawIn::Button { b: 'l', down: true },
            RawIn::Button {
                b: 'l',
                down: false,
            },
        ]);
        assert!(b[0][0].get("hold_ms").is_none());
        assert_eq!(b[0][1]["hold_ms"], HOLD_MS);
        assert!(b[0][2].get("hold_ms").is_none());
    }

    #[test]
    fn horizontal_wheel_is_dx() {
        let b = to_event_batches(&[RawIn::Wheel {
            notches: 2,
            horizontal: true,
        }]);
        assert_eq!(b[0], vec![json!({"k":"scroll","dx":2,"dy":0})]);
    }

    #[test]
    fn batches_are_at_most_32() {
        let mut v = Vec::new();
        for i in 0..100 {
            v.push(RawIn::Key {
                vk: 0x41,
                down: i % 2 == 0,
                repeat: false,
            });
        }
        let b = to_event_batches(&v);
        assert_eq!(b.len(), 4);
        assert!(b.iter().all(|c| c.len() <= MAX_EVENTS));
        assert_eq!(b.iter().map(Vec::len).sum::<usize>(), 100);
    }

    #[test]
    fn empty_and_zero_inputs_make_nothing() {
        assert!(to_event_batches(&[]).is_empty());
        assert!(to_event_batches(&[RawIn::Rel { dx: 0, dy: 0 }]).is_empty());
    }

    #[test]
    fn release_inputs_lists_buttons_then_keys_as_ups() {
        let b = to_event_batches(&release_inputs(&[0x41, 0xA0], &['l']));
        assert_eq!(b[0].len(), 3);
        assert_eq!(b[0][0], json!({"k":"btn","b":"l","a":"up"}));
        assert_eq!(b[0][2]["a"], "up");
    }
}
