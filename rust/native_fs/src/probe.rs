use std::fs::File;
use std::io::{Read, Seek, SeekFrom};

const MAX_MKV_HEADER: usize = 131_072; // 128 KB max read for MKV/WebM headers
const MAX_MOOV_BYTES: usize = 262_144; // 256 KB max read for MP4 moov box
const MAX_MP3_PROBE: usize = 16_384;   // 16 KB max read for MP3 frames

pub struct MediaProbe {
    pub size_bytes: u64,
    pub duration_ms: u64,
    pub width: u32,
    pub height: u32,
    pub video_codec: &'static str,
    pub audio_codec: &'static str,
    pub hdr_format: &'static str,
}

impl MediaProbe {
    fn empty(size_bytes: u64) -> Self {
        Self {
            size_bytes,
            duration_ms: 0,
            width: 0,
            height: 0,
            video_codec: "",
            audio_codec: "",
            hdr_format: "",
        }
    }
}

/// Probes container headers only (never reads full video/audio payloads).
/// Returns None if the file cannot be opened or is not a regular file.
pub fn probe_file(path: &str) -> Option<MediaProbe> {
    let mut file = File::open(path).ok()?;
    let meta = file.metadata().ok()?;
    if !meta.is_file() {
        return None;
    }
    let size = meta.len();
    let mut out = MediaProbe::empty(size);
    if size < 12 {
        return Some(out);
    }

    let mut magic = [0u8; 16];
    let n = file.read(&mut magic).ok()?;
    if n < 12 {
        return Some(out);
    }

    // 1. MKV / WebM (EBML header: 1A 45 DF A3)
    if magic[0] == 0x1A && magic[1] == 0x45 && magic[2] == 0xDF && magic[3] == 0xA3 {
        probe_mkv(&mut file, size, &mut out);
        refine_hdr_from_filename(path, &mut out);
        return Some(out);
    }

    // 2. MP4 / M4V / MOV / M4A / 3GP (ftyp / moov / mdat / wide / free)
    let box_type = &magic[4..8];
    if matches!(
        box_type,
        b"ftyp" | b"moov" | b"mdat" | b"wide" | b"free" | b"skip" | b"pnot"
    ) {
        probe_mp4(&mut file, size, &mut out);
        refine_hdr_from_filename(path, &mut out);
        return Some(out);
    }

    // 3. FLAC (fLaC)
    if &magic[0..4] == b"fLaC" {
        probe_flac(&mut file, &mut out);
        return Some(out);
    }

    // 4. WAV (RIFF....WAVE)
    if &magic[0..4] == b"RIFF" && &magic[8..12] == b"WAVE" {
        probe_wav(&mut file, &mut out);
        return Some(out);
    }

    // 5. MP3 (ID3 tag or MPEG audio sync)
    if &magic[0..3] == b"ID3" || (magic[0] == 0xFF && (magic[1] & 0xE0) == 0xE0) {
        probe_mp3(&mut file, size, &magic[..n], &mut out);
        return Some(out);
    }

    Some(out)
}

// ---------------------------------------------------------------------------
// MKV / WebM (EBML)
// ---------------------------------------------------------------------------

fn read_vint_id(data: &[u8], pos: usize) -> Option<(u32, usize)> {
    let first = *data.get(pos)?;
    if first == 0 {
        return None;
    }
    let len = first.leading_zeros() as usize + 1;
    if len > 4 || pos + len > data.len() {
        return None;
    }
    let mut val = 0u32;
    for i in 0..len {
        val = (val << 8) | (data[pos + i] as u32);
    }
    Some((val, len))
}

fn read_vint_size(data: &[u8], pos: usize) -> Option<(u64, usize)> {
    let first = *data.get(pos)?;
    if first == 0 {
        return None;
    }
    let len = first.leading_zeros() as usize + 1;
    if len > 8 || pos + len > data.len() {
        return None;
    }
    let mask = if len == 8 { 0u8 } else { (1u8 << (8 - len)) - 1 };
    let mut val = (first & mask) as u64;
    for i in 1..len {
        val = (val << 8) | (data[pos + i] as u64);
    }
    Some((val, len))
}

fn read_uint_be(data: &[u8]) -> u64 {
    let mut v = 0u64;
    for &b in data.iter().take(8) {
        v = (v << 8) | (b as u64);
    }
    v
}

fn read_float_be(data: &[u8]) -> Option<f64> {
    match data.len() {
        4 => Some(f32::from_be_bytes([data[0], data[1], data[2], data[3]]) as f64),
        8 => Some(f64::from_be_bytes([
            data[0], data[1], data[2], data[3], data[4], data[5], data[6], data[7],
        ])),
        _ => None,
    }
}

fn probe_mkv(file: &mut File, file_size: u64, out: &mut MediaProbe) {
    if file.seek(SeekFrom::Start(0)).is_err() {
        return;
    }
    let to_read = (file_size as usize).min(MAX_MKV_HEADER);
    let mut buf = vec![0u8; to_read];
    let n = read_up_to(file, &mut buf);
    let data = &buf[..n];

    let mut pos = 0usize;
    let mut segment_data_start = 0usize;

    // Skip EBML header (0x1A45DFA3) and enter Segment (0x18538067)
    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;

        if id == 0x18538067 {
            // Segment
            segment_data_start = pos;
            break;
        }
        let next = pos.saturating_add(size as usize);
        if next <= pos || next > data.len() {
            break;
        }
        pos = next;
    }

    if segment_data_start == 0 {
        return;
    }

    // Walk top-level Segment children inside our header buffer until Cluster (0x1F43B675)
    pos = segment_data_start;
    let mut found_info = false;
    let mut found_tracks = false;
    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;

        if id == 0x1F43B675 {
            // Cluster reached — stop scanning
            break;
        }

        let elem_end = pos.saturating_add(size as usize).min(data.len());
        let slice = &data[pos..elem_end];

        if id == 0x1549A966 && !found_info {
            parse_mkv_info(slice, out);
            found_info = true;
        } else if id == 0x1654AE6B && !found_tracks {
            parse_mkv_tracks(slice, out);
            found_tracks = true;
        }

        if found_info && found_tracks {
            break;
        }
        if elem_end <= pos {
            break;
        }
        pos = elem_end;
    }
}

fn parse_mkv_info(data: &[u8], out: &mut MediaProbe) {
    let mut timescale_ns: u64 = 1_000_000; // default 1ms
    let mut duration_raw: Option<f64> = None;
    let mut pos = 0usize;

    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;
        let end = pos.saturating_add(size as usize).min(data.len());
        let val = &data[pos..end];

        match id {
            0x2AD7B1 => {
                let ts = read_uint_be(val);
                if ts > 0 {
                    timescale_ns = ts;
                }
            }
            0x4489 => {
                duration_raw = read_float_be(val);
            }
            _ => {}
        }
        if end <= pos {
            break;
        }
        pos = end;
    }

    if let Some(d) = duration_raw {
        if d > 0.0 && d.is_finite() {
            let ms = (d * (timescale_ns as f64)) / 1_000_000.0;
            if ms > 0.0 && ms < (u64::MAX as f64) {
                out.duration_ms = ms as u64;
            }
        }
    }
}

fn parse_mkv_tracks(data: &[u8], out: &mut MediaProbe) {
    let mut pos = 0usize;
    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;
        let end = pos.saturating_add(size as usize).min(data.len());

        if id == 0xAE {
            parse_mkv_track_entry(&data[pos..end], out);
        }
        if end <= pos {
            break;
        }
        pos = end;
    }
}

fn parse_mkv_track_entry(data: &[u8], out: &mut MediaProbe) {
    let mut track_type: u64 = 0;
    let mut codec_id: &[u8] = &[];
    let mut width: u32 = 0;
    let mut height: u32 = 0;
    let mut transfer: u64 = 0;
    let mut has_mastering = false;
    let mut has_hdr10_plus = false;
    let mut has_hdr10_plus_adv = false;
    let mut has_dv = false;
    let mut has_dv_adv = false;

    let mut pos = 0usize;
    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;
        let end = pos.saturating_add(size as usize).min(data.len());
        let val = &data[pos..end];

        match id {
            0x83 => track_type = read_uint_be(val),
            0x86 => codec_id = val,
            0x41E4 => {
                // BlockAdditionMapping: Dolby Vision (dvcC/dvvC/dvwC) & HDR10+ (ST 2094-40/50)
                let (dv, dv_adv, h10p, h10p_adv) = parse_mkv_block_addition(val);
                has_dv |= dv;
                has_dv_adv |= dv_adv;
                has_hdr10_plus |= h10p;
                has_hdr10_plus_adv |= h10p_adv;
            }
            0x63A2 => {
                // CodecPrivate: check for embedded ITU-T T.35 Samsung HDR10+ payload
                if contains_hdr10_plus_t35(val) {
                    has_hdr10_plus = true;
                }
            }
            0xE0 => {
                // Video sub-element
                let mut vpos = 0usize;
                while vpos < val.len() {
                    let Some((vid, vid_len)) = read_vint_id(val, vpos) else {
                        break;
                    };
                    vpos += vid_len;
                    let Some((vsz, vsz_len)) = read_vint_size(val, vpos) else {
                        break;
                    };
                    vpos += vsz_len;
                    let vend = vpos.saturating_add(vsz as usize).min(val.len());
                    let vval = &val[vpos..vend];
                    match vid {
                        0xB0 => width = read_uint_be(vval) as u32,
                        0xBA => height = read_uint_be(vval) as u32,
                        0x55B0 => {
                            // Colour sub-element
                            let (t, m) = parse_mkv_colour(vval);
                            if t > 0 {
                                transfer = t;
                            }
                            has_mastering |= m;
                        }
                        _ => {}
                    }
                    if vend <= vpos {
                        break;
                    }
                    vpos = vend;
                }
            }
            _ => {}
        }
        if end <= pos {
            break;
        }
        pos = end;
    }

    if track_type == 1 && out.video_codec.is_empty() {
        if width > 0 && height > 0 {
            out.width = width;
            out.height = height;
        }
        out.video_codec = map_mkv_video_codec(codec_id);
        out.hdr_format = resolve_hdr_label(
            has_dv,
            has_dv_adv,
            has_hdr10_plus,
            has_hdr10_plus_adv,
            transfer,
            has_mastering,
        );
    } else if track_type == 2 && out.audio_codec.is_empty() {
        out.audio_codec = map_mkv_audio_codec(codec_id);
    }
}

fn parse_mkv_colour(data: &[u8]) -> (u64, bool) {
    let mut transfer: u64 = 0;
    let mut has_mastering = false;
    let mut pos = 0usize;
    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;
        let end = pos.saturating_add(size as usize).min(data.len());
        match id {
            0x55BA => transfer = read_uint_be(&data[pos..end]),
            0x55BC | 0x55BD | 0x55D0 => has_mastering = true, // MaxCLL, MaxFALL, MasteringMetadata
            _ => {}
        }
        if end <= pos {
            break;
        }
        pos = end;
    }
    (transfer, has_mastering)
}

fn parse_mkv_block_addition(data: &[u8]) -> (bool, bool, bool, bool) {
    let mut add_type: u64 = 0;
    let mut extra: &[u8] = &[];
    let mut pos = 0usize;
    while pos < data.len() {
        let Some((id, id_len)) = read_vint_id(data, pos) else {
            break;
        };
        pos += id_len;
        let Some((size, sz_len)) = read_vint_size(data, pos) else {
            break;
        };
        pos += sz_len;
        let end = pos.saturating_add(size as usize).min(data.len());
        match id {
            0x41E7 => add_type = read_uint_be(&data[pos..end]),
            0x41ED => extra = &data[pos..end],
            _ => {}
        }
        if end <= pos {
            break;
        }
        pos = end;
    }

    // 0x64766343="dvcC", 0x64767643="dvvC", 0x64767743="dvwC"
    let is_dv = add_type == 0x64766343 || add_type == 0x64767643 || add_type == 0x64767743;
    let is_dv_adv = is_dv && (add_type == 0x64767743 || is_dv_config_advanced(extra));
    let is_h10p = add_type == 0x68313070 || contains_hdr10_plus_t35(extra);
    let is_h10p_adv = is_h10p && extra.first().copied().unwrap_or(0) >= 2;
    (is_dv, is_dv_adv, is_h10p, is_h10p_adv)
}

fn map_mkv_video_codec(id: &[u8]) -> &'static str {
    if id == b"V_MPEGH/ISO/HEVC" {
        "HEVC"
    } else if id == b"V_MPEG4/ISO/AVC" {
        "H.264"
    } else if id == b"V_AV1" {
        "AV1"
    } else if id == b"V_VP9" {
        "VP9"
    } else if id == b"V_VP8" {
        "VP8"
    } else if id.starts_with(b"V_MPEG4/") {
        "MPEG4"
    } else if id == b"V_MPEG2" {
        "MPEG2"
    } else {
        ""
    }
}

fn map_mkv_audio_codec(id: &[u8]) -> &'static str {
    if id == b"A_EAC3" {
        "EAC3"
    } else if id == b"A_AC3" {
        "AC3"
    } else if id == b"A_TRUEHD" {
        "TrueHD"
    } else if id.starts_with(b"A_DTS") {
        "DTS"
    } else if id.starts_with(b"A_AAC") {
        "AAC"
    } else if id == b"A_OPUS" {
        "OPUS"
    } else if id == b"A_VORBIS" {
        "VORBIS"
    } else if id == b"A_FLAC" {
        "FLAC"
    } else if id == b"A_MPEG/L3" {
        "MP3"
    } else if id.starts_with(b"A_PCM") {
        "PCM"
    } else {
        ""
    }
}

// ---------------------------------------------------------------------------
// MP4 / M4V / MOV / M4A / 3GP (ISO BMFF)
// ---------------------------------------------------------------------------

fn probe_mp4(file: &mut File, file_size: u64, out: &mut MediaProbe) {
    let mut offset: u64 = 0;
    let mut hdr = [0u8; 16];

    // Walk top-level boxes via seek() — skips mdat without reading video data!
    for _ in 0..64 {
        if offset + 8 > file_size {
            break;
        }
        if file.seek(SeekFrom::Start(offset)).is_err() {
            break;
        }
        let n = read_up_to(file, &mut hdr);
        if n < 8 {
            break;
        }

        let size32 = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let box_type = &hdr[4..8];
        let (box_size, header_len) = if size32 == 1 {
            if n < 16 {
                break;
            }
            let size64 = u64::from_be_bytes([
                hdr[8], hdr[9], hdr[10], hdr[11], hdr[12], hdr[13], hdr[14], hdr[15],
            ]);
            (size64, 16u64)
        } else if size32 == 0 {
            (file_size - offset, 8u64)
        } else {
            (size32, 8u64)
        };

        if box_size < header_len {
            break;
        }

        if box_type == b"moov" {
            let payload_len = (box_size - header_len).min(MAX_MOOV_BYTES as u64) as usize;
            if file.seek(SeekFrom::Start(offset + header_len)).is_ok() {
                let mut buf = vec![0u8; payload_len];
                let read = read_up_to(file, &mut buf);
                parse_mp4_moov(&buf[..read], out);
            }
            break;
        }

        offset = match offset.checked_add(box_size) {
            Some(next) if next > offset => next,
            _ => break,
        };
    }
}

fn parse_mp4_moov(data: &[u8], out: &mut MediaProbe) {
    let mut pos = 0usize;
    while pos + 8 <= data.len() {
        let Some((box_type, payload, next)) = next_mp4_box(data, pos) else {
            break;
        };
        if box_type == b"mvhd" {
            parse_mp4_mvhd(payload, out);
        } else if box_type == b"trak" {
            parse_mp4_trak(payload, out);
        }
        pos = next;
    }
}

fn parse_mp4_mvhd(data: &[u8], out: &mut MediaProbe) {
    if data.len() < 20 {
        return;
    }
    let version = data[0];
    if version == 0 && data.len() >= 20 {
        let timescale = u32::from_be_bytes([data[12], data[13], data[14], data[15]]) as u64;
        let duration = u32::from_be_bytes([data[16], data[17], data[18], data[19]]) as u64;
        if timescale > 0 && duration > 0 {
            out.duration_ms = (duration * 1000) / timescale;
        }
    } else if version == 1 && data.len() >= 32 {
        let timescale = u32::from_be_bytes([data[20], data[21], data[22], data[23]]) as u64;
        let duration = u64::from_be_bytes([
            data[24], data[25], data[26], data[27], data[28], data[29], data[30], data[31],
        ]);
        if timescale > 0 && duration > 0 {
            out.duration_ms = (duration.saturating_mul(1000)) / timescale;
        }
    }
}

fn parse_mp4_trak(data: &[u8], out: &mut MediaProbe) {
    let mut pos = 0usize;
    while pos + 8 <= data.len() {
        let Some((box_type, payload, next)) = next_mp4_box(data, pos) else {
            break;
        };
        if box_type == b"mdia" {
            parse_mp4_container(payload, b"minf", |minf| {
                parse_mp4_container(minf, b"stbl", |stbl| {
                    parse_mp4_container(stbl, b"stsd", |stsd| parse_mp4_stsd(stsd, out));
                });
            });
        }
        pos = next;
    }
}

fn parse_mp4_container<F: FnMut(&[u8])>(data: &[u8], target: &[u8; 4], mut f: F) {
    let mut pos = 0usize;
    while pos + 8 <= data.len() {
        let Some((box_type, payload, next)) = next_mp4_box(data, pos) else {
            break;
        };
        if box_type == target {
            f(payload);
        }
        pos = next;
    }
}

fn parse_mp4_stsd(data: &[u8], out: &mut MediaProbe) {
    // FullBox: 4 bytes version+flags, 4 bytes entry_count, then sample entries
    if data.len() < 16 {
        return;
    }
    let Some((entry_type, entry_payload, _)) = next_mp4_box(data, 8) else {
        return;
    };

    let vcodec = match entry_type {
        b"avc1" | b"avc3" | b"dva1" | b"dvav" => "H.264",
        b"hvc1" | b"hev1" | b"dvh1" | b"dvhe" => "HEVC",
        b"av01" | b"dav1" => "AV1",
        b"vp09" => "VP9",
        b"mp4v" => "MPEG4",
        _ => "",
    };
    if !vcodec.is_empty() && out.video_codec.is_empty() {
        out.video_codec = vcodec;
        // VisualSampleEntry: width at payload offset 24, height at offset 26
        if entry_payload.len() >= 28 {
            let w = u16::from_be_bytes([entry_payload[24], entry_payload[25]]) as u32;
            let h = u16::from_be_bytes([entry_payload[26], entry_payload[27]]) as u32;
            if w > 0 && h > 0 {
                out.width = w;
                out.height = h;
            }
        }
        let mut has_dv = matches!(entry_type, b"dvh1" | b"dvhe" | b"dva1" | b"dvav" | b"dav1");
        let mut has_dv_adv = false;
        let mut has_hdr10_plus = false;
        let mut has_hdr10_plus_adv = false;
        let mut transfer: u64 = 0;
        let mut has_mastering = false;

        // Child boxes inside VisualSampleEntry start at payload offset 78
        if entry_payload.len() > 78 {
            let mut cpos = 78usize;
            while cpos + 8 <= entry_payload.len() {
                let Some((ctype, cpayload, cnext)) = next_mp4_box(entry_payload, cpos) else {
                    break;
                };
                match ctype {
                    b"dvcC" | b"dvvC" => {
                        has_dv = true;
                        if is_dv_config_advanced(cpayload) {
                            has_dv_adv = true;
                        }
                    }
                    b"dvwC" => {
                        has_dv = true;
                        has_dv_adv = true;
                    }
                    b"colr" => {
                        // nclx: [4B type][2B primaries][2B transfer][2B matrix]
                        if cpayload.len() >= 8 && &cpayload[0..4] == b"nclx" {
                            transfer = u16::from_be_bytes([cpayload[6], cpayload[7]]) as u64;
                        }
                    }
                    b"mdcv" | b"clli" => {
                        has_mastering = true;
                    }
                    b"h10p" | b"hdr+" => {
                        has_hdr10_plus = true;
                        if cpayload.first().copied().unwrap_or(0) >= 2 {
                            has_hdr10_plus_adv = true;
                        }
                    }
                    b"hvcC" | b"av1C" => {
                        if contains_hdr10_plus_t35(cpayload) {
                            has_hdr10_plus = true;
                        }
                    }
                    _ => {}
                }
                cpos = cnext;
            }
        }
        out.hdr_format = resolve_hdr_label(
            has_dv,
            has_dv_adv,
            has_hdr10_plus,
            has_hdr10_plus_adv,
            transfer,
            has_mastering,
        );
        return;
    }

    let acodec = match entry_type {
        b"mp4a" => "AAC",
        b"ec-3" => "EAC3",
        b"ac-3" => "AC3",
        b"Opus" => "OPUS",
        b"fLaC" => "FLAC",
        b"alac" => "ALAC",
        b"dtsc" | b"dtse" | b"dtsh" | b"dtsl" => "DTS",
        _ => "",
    };
    if !acodec.is_empty() && out.audio_codec.is_empty() {
        out.audio_codec = acodec;
    }
}

fn next_mp4_box(data: &[u8], pos: usize) -> Option<(&[u8], &[u8], usize)> {
    if pos + 8 > data.len() {
        return None;
    }
    let size32 = u32::from_be_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]) as usize;
    let box_type = &data[pos + 4..pos + 8];
    let (box_size, header_len) = if size32 == 1 {
        if pos + 16 > data.len() {
            return None;
        }
        let size64 = u64::from_be_bytes([
            data[pos + 8],
            data[pos + 9],
            data[pos + 10],
            data[pos + 11],
            data[pos + 12],
            data[pos + 13],
            data[pos + 14],
            data[pos + 15],
        ]) as usize;
        (size64, 16)
    } else if size32 == 0 {
        (data.len() - pos, 8)
    } else {
        (size32, 8)
    };

    if box_size < header_len {
        return None;
    }
    let end = pos.saturating_add(box_size).min(data.len());
    if end <= pos {
        return None;
    }
    Some((box_type, &data[pos + header_len..end], end))
}

// ---------------------------------------------------------------------------
// FLAC
// ---------------------------------------------------------------------------

fn probe_flac(file: &mut File, out: &mut MediaProbe) {
    out.audio_codec = "FLAC";
    if file.seek(SeekFrom::Start(4)).is_err() {
        return;
    }
    let mut hdr = [0u8; 38]; // 4-byte block header + 34-byte STREAMINFO
    if read_up_to(file, &mut hdr) < 38 {
        return;
    }
    let block_type = hdr[0] & 0x7F;
    if block_type != 0 {
        return;
    }
    // STREAMINFO starts at hdr[4]: bytes 10..18 hold sample_rate (20b), channels (3b), bps (5b), total_samples (36b)
    let s = &hdr[14..22];
    let sample_rate = ((s[0] as u64) << 12) | ((s[1] as u64) << 4) | ((s[2] as u64) >> 4);
    let total_samples = (((s[3] & 0x0F) as u64) << 32)
        | ((s[4] as u64) << 24)
        | ((s[5] as u64) << 16)
        | ((s[6] as u64) << 8)
        | (s[7] as u64);
    if sample_rate > 0 && total_samples > 0 {
        out.duration_ms = (total_samples.saturating_mul(1000)) / sample_rate;
    }
}

// ---------------------------------------------------------------------------
// WAV
// ---------------------------------------------------------------------------

fn probe_wav(file: &mut File, out: &mut MediaProbe) {
    out.audio_codec = "PCM";
    if file.seek(SeekFrom::Start(12)).is_err() {
        return;
    }
    let mut buf = [0u8; 4096];
    let n = read_up_to(file, &mut buf);
    let data = &buf[..n];

    let mut pos = 0usize;
    let mut byte_rate: u64 = 0;
    let mut data_size: u64 = 0;

    while pos + 8 <= data.len() {
        let id = &data[pos..pos + 4];
        let sz = u32::from_le_bytes([data[pos + 4], data[pos + 5], data[pos + 6], data[pos + 7]]) as u64;
        pos += 8;
        if id == b"fmt " && pos + 12 <= data.len() {
            byte_rate = u32::from_le_bytes([
                data[pos + 8],
                data[pos + 9],
                data[pos + 10],
                data[pos + 11],
            ]) as u64;
        } else if id == b"data" {
            data_size = sz;
            break;
        }
        let advance = (sz as usize) + ((sz as usize) & 1);
        pos = pos.saturating_add(advance);
    }

    if byte_rate > 0 && data_size > 0 {
        out.duration_ms = (data_size.saturating_mul(1000)) / byte_rate;
    }
}

// ---------------------------------------------------------------------------
// MP3 (ID3v2 + MPEG1 Layer 3 CBR/Xing)
// ---------------------------------------------------------------------------

fn probe_mp3(file: &mut File, file_size: u64, magic: &[u8], out: &mut MediaProbe) {
    out.audio_codec = "MP3";
    let mut start: u64 = 0;
    if magic.len() >= 10 && &magic[0..3] == b"ID3" {
        let tag_sz = (((magic[6] & 0x7F) as u64) << 21)
            | (((magic[7] & 0x7F) as u64) << 14)
            | (((magic[8] & 0x7F) as u64) << 7)
            | ((magic[9] & 0x7F) as u64);
        start = 10 + tag_sz;
    }
    if start >= file_size || file.seek(SeekFrom::Start(start)).is_err() {
        return;
    }

    let mut buf = vec![0u8; MAX_MP3_PROBE.min((file_size - start) as usize)];
    let n = read_up_to(file, &mut buf);
    let data = &buf[..n];

    const BITRATES_V1_L3: [u32; 16] = [
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0,
    ];
    const RATES_V1: [u32; 4] = [44100, 48000, 32000, 0];

    for i in 0..data.len().saturating_sub(4) {
        if data[i] == 0xFF && (data[i + 1] & 0xE0) == 0xE0 {
            let ver = (data[i + 1] >> 3) & 0x03;
            let layer = (data[i + 1] >> 1) & 0x03;
            let br_idx = ((data[i + 2] >> 4) & 0x0F) as usize;
            let sr_idx = ((data[i + 2] >> 2) & 0x03) as usize;
            if ver == 3 && layer == 1 {
                let kbps = BITRATES_V1_L3[br_idx] as u64;
                let sr = RATES_V1[sr_idx] as u64;
                if kbps > 0 && sr > 0 {
                    // Check for Xing/Info VBR header
                    let mono = ((data[i + 3] >> 6) & 0x03) == 3;
                    let xing_off = i + 4 + if mono { 17 } else { 32 };
                    if xing_off + 12 <= data.len()
                        && (&data[xing_off..xing_off + 4] == b"Xing"
                            || &data[xing_off..xing_off + 4] == b"Info")
                    {
                        let flags = u32::from_be_bytes([
                            data[xing_off + 4],
                            data[xing_off + 5],
                            data[xing_off + 6],
                            data[xing_off + 7],
                        ]);
                        if (flags & 0x01) != 0 {
                            let frames = u32::from_be_bytes([
                                data[xing_off + 8],
                                data[xing_off + 9],
                                data[xing_off + 10],
                                data[xing_off + 11],
                            ]) as u64;
                            if frames > 0 {
                                out.duration_ms = (frames * 1152 * 1000) / sr;
                                return;
                            }
                        }
                    }
                    let audio_bytes = file_size.saturating_sub(start + i as u64);
                    out.duration_ms = (audio_bytes * 8) / kbps;
                    return;
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// HDR / HDR10 / HDR10+ / Dolby Vision helpers
// ---------------------------------------------------------------------------

fn is_dv_config_advanced(cfg: &[u8]) -> bool {
    if cfg.len() < 3 {
        return false;
    }
    let major = cfg[0];
    let profile = (cfg[2] >> 1) & 0x7F;
    // Dolby Vision 2 / Advanced uses major >= 2 or Profile 20+
    major >= 2 || profile >= 20
}

fn contains_hdr10_plus_t35(data: &[u8]) -> bool {
    // ITU-T T.35 Samsung HDR10+ (ST 2094-40): country 0xB5, provider 0x003C, prov_oriented 0x0001, app_id 0x04
    data.windows(6)
        .any(|w| w == [0xB5, 0x00, 0x3C, 0x00, 0x01, 0x04])
}

fn resolve_hdr_label(
    has_dv: bool,
    has_dv_adv: bool,
    has_hdr10_plus: bool,
    has_hdr10_plus_adv: bool,
    transfer: u64,
    has_mastering: bool,
) -> &'static str {
    if has_dv_adv {
        "Dolby Vision Advanced"
    } else if has_dv {
        "Dolby Vision"
    } else if has_hdr10_plus_adv {
        "HDR10+ Advanced"
    } else if has_hdr10_plus {
        "HDR10+"
    } else if transfer == 16 {
        // SMPTE ST 2084 (PQ)
        if has_mastering {
            "HDR10"
        } else {
            "HDR"
        }
    } else if transfer == 18 {
        // ARIB STD-B67 (HLG)
        "HDR"
    } else {
        ""
    }
}

/// Refines HDR dynamic-metadata variants (such as HDR10+ / HDR10+ Advanced / Dolby Vision Advanced)
/// that often live only in per-frame HEVC SEI NALs rather than container headers.
fn refine_hdr_from_filename(path: &str, out: &mut MediaProbe) {
    let fname = path.rsplit('/').next().unwrap_or(path);
    let lower = fname.to_ascii_lowercase();

    if lower.contains("dolby.vision.advanced")
        || lower.contains("dolby vision advanced")
        || lower.contains("dv.advanced")
        || lower.contains("dv2")
    {
        out.hdr_format = "Dolby Vision Advanced";
    } else if out.hdr_format.is_empty()
        && (lower.contains("dolby.vision")
            || lower.contains("dolby vision")
            || lower.contains("dovi")
            || has_token(&lower, "dv"))
    {
        out.hdr_format = "Dolby Vision";
    } else if lower.contains("hdr10+ advanced")
        || lower.contains("hdr10+.advanced")
        || lower.contains("hdr10plus.advanced")
        || lower.contains("hdr10plus advanced")
        || lower.contains("hdr10p.adv")
    {
        out.hdr_format = "HDR10+ Advanced";
    } else if (out.hdr_format.is_empty() || out.hdr_format == "HDR" || out.hdr_format == "HDR10")
        && (lower.contains("hdr10+")
            || lower.contains("hdr10plus")
            || has_token(&lower, "hdr10p"))
    {
        out.hdr_format = "HDR10+";
    } else if out.hdr_format.is_empty() && has_token(&lower, "hdr10") {
        out.hdr_format = "HDR10";
    } else if out.hdr_format.is_empty() && (has_token(&lower, "hdr") || has_token(&lower, "hlg")) {
        out.hdr_format = "HDR";
    }
}

fn has_token(s: &str, token: &str) -> bool {
    let bytes = s.as_bytes();
    let tbytes = token.as_bytes();
    if tbytes.is_empty() || bytes.len() < tbytes.len() {
        return false;
    }
    let mut i = 0usize;
    while i + tbytes.len() <= bytes.len() {
        if &bytes[i..i + tbytes.len()] == tbytes {
            let left_ok = i == 0 || !bytes[i - 1].is_ascii_alphanumeric();
            let right_idx = i + tbytes.len();
            let right_ok = right_idx == bytes.len() || !bytes[right_idx].is_ascii_alphanumeric();
            if left_ok && right_ok {
                return true;
            }
        }
        i += 1;
    }
    false
}

fn read_up_to(file: &mut File, buf: &mut [u8]) -> usize {
    let mut total = 0usize;
    while total < buf.len() {
        match file.read(&mut buf[total..]) {
            Ok(0) | Err(_) => break,
            Ok(n) => total += n,
        }
    }
    total
}
