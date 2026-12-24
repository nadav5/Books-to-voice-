// Every book gets its own hue. Large areas must stay inside what a screen can show, for every hue in every theme:
// WebView 113 (seen on the Android 14 emulator) wraps a value just above the maximum to zero, which paints a light blue area yellow.
const css = require('fs').readFileSync(__dirname + '/../app.css', 'utf8');
const rgb = (L, C, h) => {
  const a = C * Math.cos(h * Math.PI / 180), b = C * Math.sin(h * Math.PI / 180);
  const l = (L + .3963377774 * a + .2158037573 * b) ** 3, m = (L - .1055613458 * a - .0638541728 * b) ** 3, s = (L - .0894841775 * a - 1.291485548 * b) ** 3;
  return [4.0767416621 * l - 3.3077115913 * m + .2309699292 * s, -1.2684380046 * l + 2.6097574011 * m - .3413193965 * s, -.0041960863 * l - .7034186147 * m + 1.707614701 * s]
    .map(x => x <= .0031308 ? 12.92 * x : 1.055 * x ** (1 / 2.4) - .055);
};
const rules = [...css.matchAll(/oklch\(var\(--L-(\w+)\) (?:var\(--C-\w+\)|([\d.]+)) var\(--h\)/g)].map(m => [m[1], m[2]]);
const themes = [...css.matchAll(/\{[^{}]*--L-bg:[^{}]*\}/g)].map(m => Object.fromEntries([...m[0].matchAll(/--([LC]-\w+):\s*([\d.]+)/g)].map(x => [x[1], +x[2]])));
let bad = 0, n = 0;
for (const [i, t] of themes.entries()) for (const name of ['bg', 'sf', 'rs', 'on', 'hl']){
  const rule = rules.find(r => r[0] === name); if (!rule) throw Error('no colour ' + name);
  for (let h = 0; h < 360; h++){ n++;
    const c = rgb(t['L-' + name], rule[1] ? +rule[1] : t['C-' + name], h);
    if (!(Math.max(...c) <= 1 && Math.min(...c) >= 0)){ bad++; if (bad < 6) console.log('FAIL', ['light', 'dark'][i], name, 'hue', h, c.map(x => x.toFixed(4)).join(' ')); }
  }
}
if (themes.length !== 2) throw Error('themes found: ' + themes.length);
console.log(bad ? `FAIL ${bad} of ${n} colours cannot be shown` : `PASS all ${n} colours can be shown`);
process.exit(bad ? 1 : 0);
