// 自绘图标：青绿圆角方块 + 白色电源符号，生成 assets/icon.png 和 assets/icon.ico。
// 纯 Node 实现（手写 PNG 编码，ICO 内嵌 PNG），不依赖任何图片库。
'use strict';

const fs = require('fs');
const path = require('path');
const zlib = require('zlib');

// ---------------------------------------------------------- PNG 编码
const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  }
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(body), 0);
  return Buffer.concat([len, body, crc]);
}

// rgba: Buffer，size*size*4
function encodePng(size, rgba) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(size, 0);
  ihdr.writeUInt32BE(size, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // color type RGBA
  const raw = Buffer.alloc(size * (size * 4 + 1));
  for (let y = 0; y < size; y++) {
    raw[y * (size * 4 + 1)] = 0; // filter: none
    rgba.copy(raw, y * (size * 4 + 1) + 1, y * size * 4, (y + 1) * size * 4);
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlib.deflateSync(raw, { level: 9 })),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);
}

// ---------------------------------------------------------- 绘制
// 在归一化坐标 (0..1) 下判断像素颜色，返回 [r,g,b,a]（0..255）。
function sample(x, y) {
  // 圆角方块背景（对角渐变青绿）
  const r = 0.22;
  const dx = Math.max(r - x, x - (1 - r), 0);
  const dy = Math.max(r - y, y - (1 - r), 0);
  if (dx * dx + dy * dy > r * r) return [0, 0, 0, 0];
  const t = (x + y) / 2;
  const bg = [
    Math.round(13 + (15 - 13) * t), // #0d9488 -> #0f766e
    Math.round(148 + (118 - 148) * t),
    Math.round(136 + (110 - 136) * t),
    255,
  ];

  // 白色电源符号：圆环（顶部留缺口）+ 竖线
  const cx = 0.5;
  const cy = 0.55;
  const dist = Math.hypot(x - cx, y - cy);
  const angle = Math.atan2(y - cy, x - cx); // -PI..PI，-PI/2 为正上方
  const gapHalf = 0.62; // 缺口半角（弧度）
  const inRing =
    Math.abs(dist - 0.255) < 0.042 &&
    Math.abs(angle + Math.PI / 2) > gapHalf;
  const inBar =
    Math.abs(x - 0.5) < 0.042 && y > 0.2 && y < 0.52;
  const barCapTop = Math.hypot(x - 0.5, y - 0.2) < 0.042;
  const barCapBottom = Math.hypot(x - 0.5, y - 0.52) < 0.042;
  if (inRing || inBar || barCapTop || barCapBottom) return [255, 255, 255, 255];

  return bg;
}

function renderPng(size) {
  const SS = 4; // 4x4 超采样抗锯齿
  const rgba = Buffer.alloc(size * size * 4);
  for (let py = 0; py < size; py++) {
    for (let px = 0; px < size; px++) {
      let r = 0, g = 0, b = 0, a = 0;
      for (let sy = 0; sy < SS; sy++) {
        for (let sx = 0; sx < SS; sx++) {
          const x = (px + (sx + 0.5) / SS) / size;
          const y = (py + (sy + 0.5) / SS) / size;
          const [sr, sg, sb, sa] = sample(x, y);
          // 预乘 alpha 累加，避免透明边缘出黑边
          r += (sr * sa) / 255;
          g += (sg * sa) / 255;
          b += (sb * sa) / 255;
          a += sa;
        }
      }
      const n = SS * SS;
      const alpha = a / n;
      const i = (py * size + px) * 4;
      if (alpha > 0) {
        rgba[i] = Math.round((r / n) * (255 / alpha));
        rgba[i + 1] = Math.round((g / n) * (255 / alpha));
        rgba[i + 2] = Math.round((b / n) * (255 / alpha));
      }
      rgba[i + 3] = Math.round(alpha);
    }
  }
  return encodePng(size, rgba);
}

// ---------------------------------------------------------- ICO 打包
function encodeIco(pngs) {
  // pngs: [{size, data}]，ICO 内嵌 PNG（Windows Vista 及以后支持）
  const header = Buffer.alloc(6);
  header.writeUInt16LE(0, 0); // reserved
  header.writeUInt16LE(1, 2); // type: icon
  header.writeUInt16LE(pngs.length, 4);
  const entries = [];
  let offset = 6 + pngs.length * 16;
  for (const { size, data } of pngs) {
    const entry = Buffer.alloc(16);
    entry[0] = size >= 256 ? 0 : size;
    entry[1] = size >= 256 ? 0 : size;
    entry[2] = 0; // palette
    entry[3] = 0; // reserved
    entry.writeUInt16LE(1, 4); // planes
    entry.writeUInt16LE(32, 6); // bpp
    entry.writeUInt32LE(data.length, 8);
    entry.writeUInt32LE(offset, 12);
    entries.push(entry);
    offset += data.length;
  }
  return Buffer.concat([header, ...entries, ...pngs.map((p) => p.data)]);
}

const assetsDir = path.join(__dirname, '..', 'assets');
fs.mkdirSync(assetsDir, { recursive: true });

const sizes = [16, 32, 48, 64, 128, 256];
const pngs = sizes.map((size) => ({ size, data: renderPng(size) }));

fs.writeFileSync(path.join(assetsDir, 'icon.png'), pngs[pngs.length - 1].data);
fs.writeFileSync(path.join(assetsDir, 'icon.ico'), encodeIco(pngs));
console.log('make-icon: assets/icon.png + assets/icon.ico (' + sizes.join('/') + ')');
