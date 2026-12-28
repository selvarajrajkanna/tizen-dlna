mod probe;

use jni_sys::{jbyte, jbyteArray, jclass, jsize, JNIEnv, JNI_ABORT};
use std::ffi::CStr;
use std::ptr;

const KIND_UNKNOWN: u8 = 0;
const KIND_DIR: u8 = 1;
const KIND_FILE: u8 = 2;
const GETDENTS_BUF_SIZE: usize = 131_072; // 128 KB buffer to minimize kernel/FUSE getdents64 round-trips

/// Iterates directory entries using Linux's raw SYS_getdents64 syscall with a caller-owned
/// 128 KB buffer (reusable across folders with zero per-directory heap allocations).
/// Returns false if the directory could not be opened.
unsafe fn for_each_dirent<F>(c_path: *const libc::c_char, buf: &mut [u8], mut on_entry: F) -> bool
where
    F: FnMut(u8, &[u8]) -> bool,
{
    let fd = libc::open(c_path, libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC);
    if fd < 0 {
        return false;
    }

    'outer: loop {
        let nread = libc::syscall(
            libc::SYS_getdents64,
            fd as libc::c_int,
            buf.as_mut_ptr() as *mut libc::c_void,
            buf.len() as libc::size_t,
        );
        if nread <= 0 {
            break;
        }
        let nread = nread as usize;
        let mut pos = 0usize;
        // struct linux_dirent64: d_ino(8) + d_off(8) + d_reclen(2) + d_type(1) + d_name[]
        while pos + 19 <= nread {
            let reclen = u16::from_ne_bytes([buf[pos + 16], buf[pos + 17]]) as usize;
            if reclen < 19 || pos + reclen > nread {
                break;
            }
            let d_type = buf[pos + 18];
            let name_area = &buf[pos + 19..pos + reclen];
            let name_len = name_area
                .iter()
                .position(|&b| b == 0)
                .unwrap_or(name_area.len());
            let name = &name_area[..name_len];
            pos += reclen;

            if name.is_empty() || name[0] == b'.' {
                continue;
            }
            if !on_entry(d_type, name) {
                break 'outer;
            }
        }
    }

    libc::close(fd);
    true
}

/// Zero-stat() directory listing via Linux SYS_getdents64 (128 KB buffer) + d_type.
///
/// Input: null-terminated UTF-8 directory path as jbyteArray (avoids JNI Modified UTF-8 issues).
/// Output: packed jbyteArray of non-hidden entries, each formatted as:
///   [kind: u8 (0=unknown/symlink, 1=dir, 2=regular file), utf8_name_bytes..., 0x00]
/// Returns null if the directory cannot be opened.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_org_tizendlna_app_fs_NativeDirScanner_nativeListDir(
    env: *mut JNIEnv,
    _class: jclass,
    path_bytes: jbyteArray,
) -> jbyteArray {
    if env.is_null() || path_bytes.is_null() {
        return ptr::null_mut();
    }

    let jni = match (*env).as_ref() {
        Some(v) => v,
        None => return ptr::null_mut(),
    };

    let get_elems = match jni.GetByteArrayElements {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let release_elems = match jni.ReleaseByteArrayElements {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let new_byte_array = match jni.NewByteArray {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let set_region = match jni.SetByteArrayRegion {
        Some(f) => f,
        None => return ptr::null_mut(),
    };

    let raw_path = get_elems(env, path_bytes, ptr::null_mut());
    if raw_path.is_null() {
        return ptr::null_mut();
    }

    let mut dent_buf = vec![0u8; GETDENTS_BUF_SIZE];
    let mut out: Vec<u8> = Vec::with_capacity(4096);
    let opened = for_each_dirent(raw_path as *const libc::c_char, &mut dent_buf, |d_type, name| {
        let kind = match d_type {
            libc::DT_DIR => KIND_DIR,
            libc::DT_REG => KIND_FILE,
            _ => KIND_UNKNOWN,
        };
        out.push(kind);
        out.extend_from_slice(name);
        out.push(0u8);
        true
    });
    release_elems(env, path_bytes, raw_path, JNI_ABORT);

    if !opened {
        return ptr::null_mut();
    }

    let len = out.len();
    if len > i32::MAX as usize {
        return ptr::null_mut();
    }

    let result = new_byte_array(env, len as jsize);
    if result.is_null() {
        return ptr::null_mut();
    }
    if len > 0 {
        set_region(env, result, 0, len as jsize, out.as_ptr() as *const jbyte);
    }
    result
}

/// Recursive zero-stat() directory tree walk via Linux SYS_getdents64 (reused 128 KB buffer) + d_type.
/// Includes only folders, video files, and subtitle files (for video badge matching),
/// skipping dotfiles, Android/data & Android/obb, and all other unsupported files in native code.
///
/// Input: null-terminated UTF-8 root directory path as jbyteArray.
/// Output: packed jbyteArray of entries, each formatted as:
///   [kind: u8 (1=dir, 2=video/subtitle file), utf8_relative_path_bytes..., 0x00]
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_org_tizendlna_app_fs_NativeDirScanner_nativeBuildTree(
    env: *mut JNIEnv,
    _class: jclass,
    root_path_bytes: jbyteArray,
) -> jbyteArray {
    if env.is_null() || root_path_bytes.is_null() {
        return ptr::null_mut();
    }

    let jni = match (*env).as_ref() {
        Some(v) => v,
        None => return ptr::null_mut(),
    };
    let get_elems = match jni.GetByteArrayElements {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let release_elems = match jni.ReleaseByteArrayElements {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let new_byte_array = match jni.NewByteArray {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let set_region = match jni.SetByteArrayRegion {
        Some(f) => f,
        None => return ptr::null_mut(),
    };

    let raw_path = get_elems(env, root_path_bytes, ptr::null_mut());
    if raw_path.is_null() {
        return ptr::null_mut();
    }
    let root_bytes = CStr::from_ptr(raw_path as *const libc::c_char).to_bytes().to_vec();
    release_elems(env, root_path_bytes, raw_path, JNI_ABORT);

    if root_bytes.is_empty() {
        return ptr::null_mut();
    }

    let mut dent_buf = vec![0u8; GETDENTS_BUF_SIZE];
    let mut out: Vec<u8> = Vec::with_capacity(65_536);
    // Iterative DFS stack of (full_path_without_nul, rel_path)
    let mut stack: Vec<(Vec<u8>, Vec<u8>)> = Vec::with_capacity(128);
    stack.push((root_bytes, Vec::new()));

    let mut c_path_buf: Vec<u8> = Vec::with_capacity(512);
    const MAX_ENTRIES: usize = 250_000;
    let mut entry_count: usize = 0;

    while let Some((dir_full, dir_rel)) = stack.pop() {
        if entry_count >= MAX_ENTRIES {
            break;
        }
        c_path_buf.clear();
        c_path_buf.extend_from_slice(&dir_full);
        c_path_buf.push(0u8);

        for_each_dirent(c_path_buf.as_ptr() as *const libc::c_char, &mut dent_buf, |d_type, name| {
            if d_type != libc::DT_DIR && d_type != libc::DT_REG {
                return true;
            }
            if d_type == libc::DT_REG && !is_indexed_video_or_sub(name) {
                return true;
            }
            // Skip Android/data and Android/obb (restricted app-private trees with huge file counts)
            if d_type == libc::DT_DIR
                && dir_rel.as_slice() == b"Android"
                && (name == b"data" || name == b"obb")
            {
                return true;
            }

            let mut child_rel = Vec::with_capacity(dir_rel.len() + 1 + name.len());
            if !dir_rel.is_empty() {
                child_rel.extend_from_slice(&dir_rel);
                child_rel.push(b'/');
            }
            child_rel.extend_from_slice(name);

            let kind = if d_type == libc::DT_DIR { KIND_DIR } else { KIND_FILE };
            out.push(kind);
            out.extend_from_slice(&child_rel);
            out.push(0u8);
            entry_count += 1;

            if d_type == libc::DT_DIR {
                let mut child_full = Vec::with_capacity(dir_full.len() + 1 + name.len());
                child_full.extend_from_slice(&dir_full);
                if !dir_full.ends_with(b"/") {
                    child_full.push(b'/');
                }
                child_full.extend_from_slice(name);
                stack.push((child_full, child_rel));
            }
            entry_count < MAX_ENTRIES
        });
    }

    let len = out.len();
    if len > i32::MAX as usize {
        return ptr::null_mut();
    }
    let result = new_byte_array(env, len as jsize);
    if result.is_null() {
        return ptr::null_mut();
    }
    if len > 0 {
        set_region(env, result, 0, len as jsize, out.as_ptr() as *const jbyte);
    }
    result
}

fn is_indexed_video_or_sub(name: &[u8]) -> bool {
    let Some(dot) = name.iter().rposition(|&b| b == b'.') else {
        return false;
    };
    if dot == 0 || dot + 1 >= name.len() {
        return false;
    }
    let ext = &name[dot + 1..];
    if ext.len() > 4 {
        return false;
    }
    let mut lower = [0u8; 4];
    for (i, &b) in ext.iter().enumerate() {
        lower[i] = b.to_ascii_lowercase();
    }
    matches!(
        &lower[..ext.len()],
        b"mkv"
            | b"mp4"
            | b"m4v"
            | b"webm"
            | b"mov"
            | b"ts"
            | b"m2ts"
            | b"mts"
            | b"avi"
            | b"wmv"
            | b"mpg"
            | b"mpeg"
            | b"flv"
            | b"3gp"
            | b"srt"
            | b"smi"
            | b"vtt"
            | b"ass"
            | b"ssa"
            | b"sub"
    )
}

/// Header-only media probe (reads only container headers, never full media payloads).
///
/// Input: null-terminated UTF-8 file path as jbyteArray.
/// Output: packed jbyteArray:
///   [size_bytes: u64 BE][duration_ms: u64 BE][width: u32 BE][height: u32 BE]
///   [video_codec utf8...][0x00][audio_codec utf8...][0x00]
/// Returns null if the file cannot be opened or is not a regular file.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_org_tizendlna_app_fs_NativeDirScanner_nativeProbeMedia(
    env: *mut JNIEnv,
    _class: jclass,
    path_bytes: jbyteArray,
) -> jbyteArray {
    if env.is_null() || path_bytes.is_null() {
        return ptr::null_mut();
    }

    let jni = match (*env).as_ref() {
        Some(v) => v,
        None => return ptr::null_mut(),
    };
    let get_elems = match jni.GetByteArrayElements {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let release_elems = match jni.ReleaseByteArrayElements {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let new_byte_array = match jni.NewByteArray {
        Some(f) => f,
        None => return ptr::null_mut(),
    };
    let set_region = match jni.SetByteArrayRegion {
        Some(f) => f,
        None => return ptr::null_mut(),
    };

    let raw_path = get_elems(env, path_bytes, ptr::null_mut());
    if raw_path.is_null() {
        return ptr::null_mut();
    }

    let path_str = CStr::from_ptr(raw_path as *const libc::c_char)
        .to_str()
        .ok()
        .map(|s| s.to_owned());
    release_elems(env, path_bytes, raw_path, JNI_ABORT);

    let Some(path) = path_str else {
        return ptr::null_mut();
    };
    let Some(info) = probe::probe_file(&path) else {
        return ptr::null_mut();
    };

    let mut out = Vec::with_capacity(
        34 + info.video_codec.len() + info.audio_codec.len() + info.hdr_format.len(),
    );
    out.extend_from_slice(&info.size_bytes.to_be_bytes());
    out.extend_from_slice(&info.duration_ms.to_be_bytes());
    out.extend_from_slice(&info.width.to_be_bytes());
    out.extend_from_slice(&info.height.to_be_bytes());
    out.extend_from_slice(info.video_codec.as_bytes());
    out.push(0u8);
    out.extend_from_slice(info.audio_codec.as_bytes());
    out.push(0u8);
    out.extend_from_slice(info.hdr_format.as_bytes());
    out.push(0u8);

    let result = new_byte_array(env, out.len() as jsize);
    if result.is_null() {
        return ptr::null_mut();
    }
    set_region(env, result, 0, out.len() as jsize, out.as_ptr() as *const jbyte);
    result
}
