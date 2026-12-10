// Draws the tab icon's PNG fallbacks and favicon.ico from public/images/favicon.svg, in this
// folder's pinned Playwright Chromium (no other image tool needed):
//
//     cd browser-test && npm ci && node favicon.mjs
//
// Writes, next to the SVG: favicon-32.png (the <link rel="icon"> for a browser without SVG
// icons), apple-touch-icon.png (180x180, opaque: iOS fills transparency with black) and
// favicon.ico (16, 32 and 48 px PNG entries; the /favicon.ico route, for pages without a link).
// A PNG can't follow the browser's colour scheme as the SVG does, so the fallbacks draw the
// light mode's mark on a white tile, which reads on a light and a dark tab bar alike.
import { chromium } from '@playwright/test';
import { readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const imagesDir = join(dirname(fileURLToPath(import.meta.url)), '..', 'public', 'images');
const svg = readFileSync(join(imagesDir, 'favicon.svg'));
const svgUrl = 'data:image/svg+xml;base64,' + svg.toString('base64');

// size: the PNG's side; inset: the mark's margin on the tile; radius: the tile's corners (0: a
// full square, as iOS rounds the home-screen icon itself)
function tileHtml(size, inset, radius) {
  return `<!DOCTYPE html><html><head><style>
    html, body { margin: 0; background: transparent; }
    div { width: ${size}px; height: ${size}px; box-sizing: border-box; padding: ${inset}px;
          background: #ffffff; border-radius: ${radius}px; }
    img { display: block; width: 100%; height: 100%; }
  </style></head><body><div><img src="${svgUrl}"></div></body></html>`;
}

async function render(browser, size, inset, radius) {
  const page = await browser.newPage({ viewport: { width: size, height: size }, deviceScaleFactor: 1, colorScheme: 'light' });
  await page.setContent(tileHtml(size, inset, radius));
  await page.locator('img').evaluate(img => img.decode());
  const png = await page.screenshot({ omitBackground: true, clip: { x: 0, y: 0, width: size, height: size } });
  await page.close();
  return png;
}

// An .ico file of PNG entries (supported by every current browser): a 6-byte header, a
// 16-byte entry per image, then the images.
function ico(entries) {
  const header = Buffer.alloc(6 + 16 * entries.length);
  header.writeUInt16LE(0, 0);
  header.writeUInt16LE(1, 2);
  header.writeUInt16LE(entries.length, 4);
  let offset = header.length;
  entries.forEach(({ size, png }, i) => {
    const at = 6 + 16 * i;
    header.writeUInt8(size >= 256 ? 0 : size, at);
    header.writeUInt8(size >= 256 ? 0 : size, at + 1);
    header.writeUInt8(0, at + 2);
    header.writeUInt8(0, at + 3);
    header.writeUInt16LE(1, at + 4);
    header.writeUInt16LE(32, at + 6);
    header.writeUInt32LE(png.length, at + 8);
    header.writeUInt32LE(offset, at + 12);
    offset += png.length;
  });
  return Buffer.concat([header, ...entries.map(e => e.png)]);
}

const browser = await chromium.launch();
try {
  const icoEntries = [];
  for (const size of [16, 32, 48]) {
    const png = await render(browser, size, Math.round(size / 16), Math.round(size * 3 / 16));
    icoEntries.push({ size, png });
    if (size === 32) writeFileSync(join(imagesDir, 'favicon-32.png'), png);
  }
  writeFileSync(join(imagesDir, 'favicon.ico'), ico(icoEntries));
  writeFileSync(join(imagesDir, 'apple-touch-icon.png'), await render(browser, 180, 28, 0));
} finally {
  await browser.close();
}
