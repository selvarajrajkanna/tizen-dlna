mod probe;

use jni_sys::{jbyte, jbyteArray, jclass, jsize, JNIEnv, JNI_ABORT};
use std::ffi::CStr;
use std::ptr;

const KIND_UNKNOWN: u8 = 0;
const KIND_DIR: u8 = 1;
const KIND_FILE: u8 = 2;

/// Zero-stat() directory listing via POSIX opendir()/readdir() + dirent.d_type.
///
/// Input: null-terminated UTF-8 directory path as jbyteArray (avoids JNI Modified UTF-8 issues).
/// Output: packed jbyteArray of non-hidden entries, each formatted as:
///   [kind: u8 (0=unknown/symlink, 1=dir, 2=regular file), utf8_name_bytes..., 0x00]
/// Returns null if the directory cannot be opened.
#[no_mangle]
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

    let dir = libc::opendir(raw_path as *const libc::c_char);
    release_elems(env, path_bytes, raw_path, JNI_ABORT);

    if dir.is_null() {
        return ptr::null_mut();
    }

    let mut out: Vec<u8> = Vec::with_capacity(4096);

    loop {
        let entry = libc::readdir(dir);
        if entry.is_null() {
            break;
        }

        let name_cstr = CStr::from_ptr((*entry).d_name.as_ptr());
        let name = name_cstr.to_bytes();
        // Skip ".", "..", and hidden dotfiles in native code
        if name.is_empty() || name[0] == b'.' {
            continue;
        }

        let kind = match (*entry).d_type {
            libc::DT_DIR => KIND_DIR,
            libc::DT_REG => KIND_FILE,
            _ => KIND_UNKNOWN,
        };

        out.push(kind);
        out.extend_from_slice(name);
        out.push(0u8);
    }

    libc::closedir(dir);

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

/// Recursive zero-stat() directory tree walk via POSIX opendir()/readdir() + dirent.d_type.
/// Includes only folders, video files, and subtitle files (for video badge matching),
/// skipping dotfiles, Android/data & Android/obb, and all other unsupported files in native code.
///
/// Input: null-terminated UTF-8 root directory path as jbyteArray.
/// Output: packed jbyteArray of entries, each formatted as:
///   [kind: u8 (1=dir, 2=video/subtitle file), utf8_relative_path_bytes..., 0x00]
#[no_mangle]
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

        let dir = libc::opendir(c_path_buf.as_ptr() as *const libc::c_char);
        if dir.is_null() {
            continue;
        }

        loop {
            let entry = libc::readdir(dir);
            if entry.is_null() {
                break;
            }
            let name = CStr::from_ptr((*entry).d_name.as_ptr()).to_bytes();
            if name.is_empty() || name[0] == b'.' {
                continue;
            }

            let d_type = (*entry).d_type;
            if d_type != libc::DT_DIR && d_type != libc::DT_REG {
                continue;
            }

            if d_type == libc::DT_REG && !is_indexed_video_or_sub(name) {
                continue;
            }

            // Skip Android/data and Android/obb (restricted app-private trees with huge file counts)
            if d_type == libc::DT_DIR
                && dir_rel.as_slice() == b"Android"
                && (name == b"data" || name == b"obb")
            {
                continue;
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
            if entry_count >= MAX_ENTRIES {
                break;
            }

            if d_type == libc::DT_DIR {
                let mut child_full = Vec::with_capacity(dir_full.len() + 1 + name.len());
                child_full.extend_from_slice(&dir_full);
                if !dir_full.ends_with(b"/") {
                    child_full.push(b'/');
                }
                child_full.extend_from_slice(name);
                stack.push((child_full, child_rel));
            }
        }

        libc::closedir(dir);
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
#[no_mangle]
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
