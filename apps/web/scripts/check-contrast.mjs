// Checks the theme in app/globals.css against WCAG 2.2 AA: 4.5:1 for text, 3:1 for input borders, focus rings and chart
// marks (1.4.11). Reads the OKLCH tokens for light (:root) and dark (the prefers-color-scheme block), converts them to sRGB
// and fails with a list of pairs that fall short. Run: node scripts/check-contrast.mjs
import { readFileSync } from 'node:fs';

const css = readFileSync(new URL('../app/globals.css', import.meta.url), 'utf8');

function block(src, start) {
  const i = src.indexOf('{', start);
  let depth = 0;
  for (let j = i; j < src.length; j++) {
    if (src[j] === '{') depth++;
    else if (src[j] === '}' && --depth === 0) return src.slice(i + 1, j);
  }
  throw new Error('unbalanced braces');
}
function tokens(body) {
  const out = {};
  for (const m of body.matchAll(/--([a-z0-9-]+):\s*oklch\(([^)]+)\)/g)) {
    const [lch, alpha] = m[2].split('/').map((s) => s.trim());
    const [l, c, h] = lch.split(/\s+/).map(Number);
    out[m[1]] = { l, c, h, a: alpha ? parseFloat(alpha) / (alpha.endsWith('%') ? 100 : 1) : 1 };
  }
  return out;
}
const light = tokens(block(css, css.indexOf(':root {')));
const darkStart = css.indexOf('@media (prefers-color-scheme: dark) {');
const dark = { ...light, ...tokens(block(block(css, darkStart), 0)) };

// OKLCH -> linear sRGB (Björn Ottosson's OKLab matrices).
function linear({ l, c, h }) {
  const hr = (h * Math.PI) / 180, a = c * Math.cos(hr), b = c * Math.sin(hr);
  const l_ = (l + 0.3963377774 * a + 0.2158037573 * b) ** 3;
  const m_ = (l - 0.1055613458 * a - 0.0638541728 * b) ** 3;
  const s_ = (l - 0.0894841775 * a - 1.291485548 * b) ** 3;
  return [
    4.0767416621 * l_ - 3.3077115913 * m_ + 0.2309699292 * s_,
    -1.2684380046 * l_ + 2.6097574011 * m_ - 0.3413193965 * s_,
    -0.0041960863 * l_ - 0.7034186147 * m_ + 1.707614701 * s_,
  ].map((v) => Math.min(1, Math.max(0, v)));
}
const toSrgb = (v) => (v <= 0.0031308 ? 12.92 * v : 1.055 * v ** (1 / 2.4) - 0.055);
const toLin = (v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
// Translucent colours are composited over their background in gamma space, as browsers do.
function rgb(t, bg) {
  const fg = linear(t).map(toSrgb);
  if (t.a >= 1 || !bg) return fg;
  const b = rgb(bg);
  return fg.map((v, i) => v * t.a + b[i] * (1 - t.a));
}
const lum = (c) => { const [r, g, b] = c.map(toLin); return 0.2126 * r + 0.7152 * g + 0.0722 * b; };
const ratio = (a, b) => { const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p); return (x + 0.05) / (y + 0.05); };

const TEXT = 4.5, UI = 3;
const pairs = [
  ['foreground', 'background', TEXT], ['card-foreground', 'card', TEXT], ['popover-foreground', 'popover', TEXT],
  ['muted-foreground', 'background', TEXT], ['muted-foreground', 'card', TEXT], ['muted-foreground', 'muted', TEXT],
  ['primary-foreground', 'primary', TEXT], ['primary', 'background', TEXT], ['primary', 'card', TEXT],
  ['secondary-foreground', 'secondary', TEXT], ['accent-foreground', 'accent', TEXT],
  ['destructive', 'card', TEXT], ['destructive', 'danger-muted', TEXT], ['destructive-foreground', 'destructive', TEXT],
  ['warning', 'card', TEXT], ['warning', 'warning-muted', TEXT], ['success', 'card', TEXT], ['success', 'success-muted', TEXT],
  ['sidebar-foreground', 'sidebar', TEXT], ['sidebar-accent-foreground', 'sidebar-accent', TEXT],
  ['sidebar-primary-foreground', 'sidebar-primary', TEXT], ['muted-foreground', 'sidebar', TEXT],
  ['input', 'card', UI], ['input', 'background', UI], ['ring', 'background', UI], ['ring', 'card', UI],
  ['chart-1', 'card', UI], ['chart-2', 'card', UI], ['chart-3', 'card', UI], ['chart-4', 'card', UI], ['chart-5', 'card', UI],
];

let failed = 0;
for (const [name, theme] of [['light', light], ['dark', dark]]) {
  for (const [fg, bg, min] of pairs) {
    const r = ratio(rgb(theme[fg], theme[bg]), rgb(theme[bg], theme.background));
    const ok = r >= min;
    if (!ok) failed++;
    console.log(`${ok ? 'ok  ' : 'FAIL'} ${name.padEnd(5)} ${fg.padEnd(26)} on ${bg.padEnd(14)} ${r.toFixed(2)} (min ${min})`);
  }
}
if (failed) { console.error(`${failed} pairing(s) below WCAG AA`); process.exit(1); }
console.log('all pairings meet WCAG 2.2 AA');
