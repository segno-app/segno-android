#!/usr/bin/env python3
"""GP-1: print only the gapless metadata of M4A/MP3 files (read-only; no audio, tags or names besides the encoder).

Usage: python3 -I tools/gapless/gapless_metadata.py FILE...   (files are numbered in the output, never named)

M4A: movie/track timescales, edit list, stts tail, sample count, iTunSMPB and encoder, plus the frames the app before
and after GP-1 plays for the track (the difference is encoder padding played at the next transition), and a note
when the edit length is a whole number of packets (an indication of FFmpeg aac_at's rounded-up length, not proof).
MP3: Xing/Info + LAME tag (encoder, delay, padding), ID3v2 iTunSMPB, trailing ID3v1/APE/Lyrics3 tags.
"""
import struct
import sys

CONTAINERS = {b'moov', b'trak', b'mdia', b'minf', b'stbl', b'edts', b'udta', b'ilst', b'----'}


def boxes(data, start, end, path=()):
    while start + 8 <= end:
        size, kind = struct.unpack('>I4s', data[start:start + 8])
        header = 8
        if size == 1:
            size, header = struct.unpack('>Q', data[start + 8:start + 16])[0], 16
        elif size == 0:
            size = end - start
        if size < header:
            return
        yield path + (kind,), data[start + header:start + size]
        body = start + header + (4 if kind == b'meta' else 0)
        if kind in CONTAINERS or kind == b'meta':
            yield from boxes(data, body, start + size, path + (kind,))
        start += size


def full_box_timescale(body):
    return struct.unpack('>I', body[20:24] if body[0] == 1 else body[12:16])[0], \
        (struct.unpack('>Q', body[24:32])[0] if body[0] == 1 else struct.unpack('>I', body[16:20])[0])


def m4a(data):
    info, traks, name = {}, [], None
    for path, body in boxes(data, 0, len(data)):
        kind = path[-1]
        if kind == b'mvhd':
            info['movie_timescale'], info['movie_duration'] = full_box_timescale(body)
        elif kind == b'trak':
            traks.append({})
        elif traks and b'trak' in path:
            t = traks[-1]
            if kind == b'tkhd':
                t['tkhd_duration'] = struct.unpack('>Q', body[28:36])[0] if body[0] == 1 else struct.unpack('>I', body[20:24])[0]
            elif kind == b'mdhd':
                t['timescale'], t['mdhd_duration'] = full_box_timescale(body)
            elif kind == b'hdlr':
                t['handler'] = body[8:12].decode('latin1')
            elif kind == b'elst':
                n, step = struct.unpack('>I', body[4:8])[0], 20 if body[0] == 1 else 12
                fmt = '>Qq' if body[0] == 1 else '>Ii'
                t['elst'] = [struct.unpack(fmt, body[8 + i * step:8 + i * step + struct.calcsize(fmt)]) for i in range(n)]
            elif kind == b'stts':
                n = struct.unpack('>I', body[4:8])[0]
                t['stts'] = [struct.unpack('>II', body[8 + i * 8:16 + i * 8]) for i in range(n)]
            elif kind == b'stsz':
                t['samples'] = struct.unpack('>I', body[8:12])[0]
        if kind == b'name':
            name = body[4:].decode('latin1')
        elif kind == b'data' and name == 'iTunSMPB':
            info['iTunSMPB'] = body[8:].decode('latin1').split()[:3]
        elif kind == b'data' and path[-2:-1] == (b'\xa9too',):
            info['encoder'] = body[8:].decode('latin1')
    info['moov_meta'] = any(p[:2] == (b'moov', b'meta') for p, _ in boxes(data, 0, len(data)))
    sound = [t for t in traks if t.get('handler') == 'soun']
    info['sound_tracks'] = len(sound)
    if len(sound) == 1:
        t = sound[0]
        info.update({k: t.get(k) for k in ('timescale', 'mdhd_duration', 'tkhd_duration', 'elst', 'samples')})
        info['stts_entries'] = len(t.get('stts', []))
        info['stts_tail'] = t.get('stts', [])[-2:]
        info.update(predicted(info, t))
    return info


def predicted(info, t):
    """Frames played for this track (rate = track timescale): main before GP-1, and with GP-1."""
    elst, stts, M, T = t.get('elst'), t.get('stts'), info.get('movie_timescale'), t.get('timescale')
    if not elst or len(elst) != 1 or not stts or not M or not T or elst[0][1] < 0:
        return {'prediction': 'no single-entry edit list: Media3 and GP-1 use iTunSMPB if present, else nothing'}
    E, m = elst[0]
    D = sum(c * d for c, d in stts)
    nominal = stts[0][1]
    decoded = t.get('samples', sum(c for c, _ in stts)) * nominal
    edit = E * T // M
    padding = max(0, D - (m + edit))  # Media3's gapless padding from the edit list
    old = decoded - m - padding if padding else min(decoded - m, round(t.get('tkhd_duration', 0) * T / M))
    shortened = stts[-1][1] < nominal
    new = (D - m) if shortened and abs((D - m) * M - E * T) < T else edit  # Mp4EditScanner.audibleLength
    result = {'media3_padding': padding, 'played_before_gp1': old, 'played_with_gp1': new,
              'extra_frames_before_gp1': old - new}
    if E * T % M == 0 and (E * T // M) % nominal == 0:
        # GP-1: FFmpeg's AudioToolbox encoder (aac_at, delay 2112, final stts sample 64) writes the edit length
        # rounded up to whole packets, so up to 1023 frames of encoder padding play as part of the track. A whole
        # number of packets is only an indication: a track can be packet-aligned by chance (1 in 1024).
        signature = m == 2112 and stts[-1][1] == 64
        result['note'] = ('edit length is a whole number of packets' +
                          (' with the FFmpeg aac_at layout (delay 2112, final sample 64): the declared end is likely'
                           ' rounded up and padding may play; compare with the source length' if signature else
                           ': possibly rounded up; compare with the source length'))
    return result


def mp3(data):
    info, start = {}, 0
    if data[:3] == b'ID3':
        start = 10 + sum((data[6 + i] & 0x7F) << (7 * (3 - i)) for i in range(4))
        tag = data[10:start]
        at = tag.find(b'iTunSMPB')
        info['id3v2_version'] = data[3]
        info['id3_iTunSMPB'] = tag[at + 8:at + 120].decode('latin1', 'replace').split()[:3] if at >= 0 else None
    while start + 4 < len(data) and not (data[start] == 0xFF and data[start + 1] & 0xE0 == 0xE0):
        start += 1
    info['first_frame_offset'] = start
    frame = data[start:start + 2048]
    for magic in (b'Xing', b'Info'):
        at = frame.find(magic, 0, 64)
        if at >= 0:
            flags = struct.unpack('>I', frame[at + 4:at + 8])[0]
            p = at + 8
            info['tag'] = magic.decode()
            if flags & 1:
                info['xing_frames'] = struct.unpack('>I', frame[p:p + 4])[0]; p += 4
            if flags & 2:
                p += 4
            if flags & 4:
                p += 100
            if flags & 8:
                p += 4
            info['encoder'] = frame[p:p + 9].decode('latin1', 'replace')
            raw = int.from_bytes(frame[p + 21:p + 24], 'big')
            info['lame_delay'], info['lame_padding'] = raw >> 12, raw & 0xFFF
    info.setdefault('tag', None)
    info['vbri'] = frame.find(b'VBRI', 0, 64) >= 0
    info['trailing'] = [n for n, ok in (('ID3v1', data[-128:-125] == b'TAG'),
                                        ('APEv2', b'APETAGEX' in data[-4096:]),
                                        ('Lyrics3', b'LYRICS200' in data[-4096:] or b'LYRICSEND' in data[-4096:])) if ok]
    return info


for index, path in enumerate(sys.argv[1:], 1):
    data = open(path, 'rb').read()
    kind = 'm4a' if data[4:8] == b'ftyp' else 'mp3'
    print(f'file {index} ({kind}):', m4a(data) if kind == 'm4a' else mp3(data))
