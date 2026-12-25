"""Keeps only the points of a watch's FIT file, for `probe.py stadium --source file`: FitReader takes no other messages.

python -I deploy/fit_points.py watch.fit points.fit
"""
import struct
import sys

KEPT = {253: "I", 0: "i", 1: "i", 5: "I", 78: "I", 73: "I", 3: "B", 4: "B"}
EMPTY = {"I": 0xFFFFFFFF, "i": 0x7FFFFFFF, "B": 0xFF}
BASE = {"I": 0x86, "i": 0x85, "B": 0x02}


def crc16(data):
    crc = 0
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = crc >> 1 ^ 0xA001 if crc & 1 else crc >> 1
    return crc


def points(data):
    pos, end = data[0], data[0] + struct.unpack_from("<I", data, 4)[0]
    definitions, last = {}, 0
    while pos < end:
        head = data[pos]
        pos += 1
        if head & 0x40 and not head & 0x80:
            order = ">" if data[pos + 1] else "<"
            message, count = struct.unpack_from(order + "HB", data, pos + 2)
            pos += 5
            fields = [tuple(data[pos + 3 * i:pos + 3 * i + 2]) for i in range(count)]
            pos += 3 * count
            extra = 0
            if head & 0x20:
                extra = sum(data[pos + 2 + 3 * i] for i in range(data[pos]))
                pos += 1 + 3 * data[pos]
            definitions[head & 15] = order, message, fields, extra
            continue
        short = head & 0x80
        order, message, fields, extra = definitions[head >> 5 & 3 if short else head & 15]
        values = {}
        for number, size in fields:
            code = KEPT.get(number)
            if code and struct.calcsize(code) == size:
                values[number] = struct.unpack_from(order + code, data, pos)[0]
            pos += size
        pos += extra
        if short:
            values[253] = last + ((head & 31) - last & 31)
        last = values.get(253, last)
        if message == 20:
            yield values


def convert(data):
    body = struct.pack("<BBBHB", 0x40, 0, 0, 20, len(KEPT))
    body += b"".join(bytes((n, struct.calcsize(c), BASE[c])) for n, c in KEPT.items())
    for values in points(data):
        body += b"\0" + b"".join(struct.pack("<" + c, values.get(n, EMPTY[c])) for n, c in KEPT.items())
    head = struct.pack("<BBHI4s", 14, 0x20, 2132, len(body), b".FIT")
    whole = head + struct.pack("<H", crc16(head)) + body
    return whole + struct.pack("<H", crc16(whole))


if __name__ == "__main__":
    with open(sys.argv[1], "rb") as source:
        result = convert(source.read())
    with open(sys.argv[2], "wb") as target:
        target.write(result)
