// Regenerates icons/icon-*.png from the geometry in icons/icon.svg (kept in sync by hand).
// Pure Node: a signed-distance rasteriser with 4×4 supersampling and a minimal PNG encoder.
// Usage: node scripts/make-icons.mjs

import { writeFileSync } from 'node:fs';
import { deflateSync } from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const SIZES = [16, 32, 48, 96, 128];
const BACKGROUND = [0x00, 0x65, 0x8c];
const FOREGROUND = [0xff, 0xff, 0xff];

/** Shapes in a 128×128 design space; each returns a signed distance (negative inside). */
const roundedRect = (x, y, cx, cy, hw, hh, r) => {
  const qx = Math.abs(x - cx) - hw + r;
  const qy = Math.abs(y - cy) - hh + r;
  return Math.hypot(Math.max(qx, 0), Math.max(qy, 0)) + Math.min(Math.max(qx, qy), 0) - r;
};

const segment = (x, y, ax, ay, bx, by, halfWidth) => {
  const px = x - ax;
  const py = y - ay;
  const dx = bx - ax;
  const dy = by - ay;
  const h = Math.max(0, Math.min(1, (px * dx + py * dy) / (dx * dx + dy * dy)));
  return Math.hypot(px - dx * h, py - dy * h) - halfWidth;
};

const triangle = (x, y, [ax, ay], [bx, by], [cx, cy]) => {
  const edge = (px, py, qx, qy) => (qx - px) * (y - py) - (qy - py) * (x - px);
  const e1 = edge(ax, ay, bx, by);
  const e2 = edge(bx, by, cx, cy);
  const e3 = edge(cx, cy, ax, ay);
  const inside = (e1 >= 0 && e2 >= 0 && e3 >= 0) || (e1 <= 0 && e2 <= 0 && e3 <= 0);
  const d = Math.min(
    segment(x, y, ax, ay, bx, by, 0),
    segment(x, y, bx, by, cx, cy, 0),
    segment(x, y, cx, cy, ax, ay, 0),
  );
  return inside ? -d : d;
};

/** The mark: a track that splits off a branch (a railway shunt) and ends in a download arrow. */
const background = (x, y) => roundedRect(x, y, 64, 64, 64, 64, 28);
const glyph = (x, y) => Math.min(
  segment(x, y, 64, 22, 64, 78, 7),
  segment(x, y, 64, 60, 96, 28, 6),
  triangle(x, y, [38, 74], [90, 74], [64, 104]),
  roundedRect(x, y, 64, 110, 30, 4, 4),
);

function render(size) {
  const samples = 4;
  const scale = 128 / size;
  const rgba = Buffer.alloc(size * size * 4);
  for (let py = 0; py < size; py++) {
    for (let px = 0; px < size; px++) {
      let bg = 0;
      let fg = 0;
      for (let sy = 0; sy < samples; sy++) {
        for (let sx = 0; sx < samples; sx++) {
          const x = (px + (sx + 0.5) / samples) * scale;
          const y = (py + (sy + 0.5) / samples) * scale;
          if (background(x, y) <= 0) {
            bg++;
            if (glyph(x, y) <= 0) fg++;
          }
        }
      }
      const total = samples * samples;
      const coverage = bg / total;
      const mix = bg ? fg / bg : 0;
      const offset = (py * size + px) * 4;
      for (let c = 0; c < 3; c++) rgba[offset + c] = Math.round(BACKGROUND[c] * (1 - mix) + FOREGROUND[c] * mix);
      rgba[offset + 3] = Math.round(coverage * 255);
    }
  }
  return encodePng(size, size, rgba);
}

const CRC_TABLE = Array.from({ length: 256 }, (_, n) => {
  let c = n;
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  return c >>> 0;
});

function crc32(buffer) {
  let crc = 0xffffffff;
  for (const byte of buffer) crc = CRC_TABLE[(crc ^ byte) & 0xff] ^ (crc >>> 8);
  return (crc ^ 0xffffffff) >>> 0;
}

function chunk(type, data) {
  const length = Buffer.alloc(4);
  length.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(body));
  return Buffer.concat([length, body, crc]);
}

function encodePng(width, height, rgba) {
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  header[9] = 6;
  const raw = Buffer.alloc((width * 4 + 1) * height);
  for (let y = 0; y < height; y++) {
    raw[y * (width * 4 + 1)] = 0;
    rgba.copy(raw, y * (width * 4 + 1) + 1, y * width * 4, (y + 1) * width * 4);
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', header),
    chunk('IDAT', deflateSync(raw, { level: 9 })),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

const iconsDir = join(dirname(fileURLToPath(import.meta.url)), '..', 'icons');
for (const size of SIZES) {
  writeFileSync(join(iconsDir, `icon-${size}.png`), render(size));
}
console.log(`Wrote ${SIZES.map((s) => `icon-${s}.png`).join(', ')}`);
