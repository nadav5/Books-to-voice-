// Turns the SVGs written by icons.py into the PNG files the web app and older Android versions need.
const {chromium} = require('playwright'); const fs = require('fs');
(async () => {
  const b = await chromium.launch(); const p = await b.newPage();
  for (const [src, size, out] of [['icon', 192, 'icon-192.png'], ['icon', 512, 'icon-512.png'], ['maskable', 512, 'icon-maskable-512.png'],
    ['icon', 192, 'android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png']]){
    await p.setViewportSize({width: size, height: size});
    await p.setContent(`<style>*{margin:0}svg{display:block;width:${size}px;height:${size}px}</style>` + fs.readFileSync(`tools/out/${src}.svg`, 'utf8'));
    await p.screenshot({path: out, omitBackground: true});
  }
  await b.close();
})();
