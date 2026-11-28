const fs = require('fs');
const z = require('zlib');
const file = process.argv[2];
const needle = process.argv[3] || '十字';
const text = z.zstdDecompressSync(fs.readFileSync(file)).toString();
const lines = text.split(/\r?\n/);
let n = 0;
for (let i = 0; i < lines.length; i++) {
  if (lines[i].includes(needle) && n < 15) {
    n++;
    console.log('--- ' + i);
    console.log(lines[i].slice(0, 900));
  }
}
console.log('total lines', lines.length, 'hits shown', n);
