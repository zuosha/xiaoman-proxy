// 把 ../shared/config.js 同步到 windows/shared/config.js。
// 共享逻辑只有一份真源（../shared/），Windows 端打包时带的是这份副本，
// 避免手工复制后两边不一致。不要直接改 windows/shared/ 下的文件。
'use strict';

const fs = require('fs');
const path = require('path');

const src = path.join(__dirname, '..', '..', 'shared', 'config.js');
const destDir = path.join(__dirname, '..', 'shared');
const dest = path.join(destDir, 'config.js');

if (!fs.existsSync(src)) {
  if (fs.existsSync(dest)) {
    console.log('sync-shared: 找不到 ' + src + '，保留已有副本');
    process.exit(0);
  }
  console.error('sync-shared: 找不到共享逻辑 ' + src);
  process.exit(1);
}

fs.mkdirSync(destDir, { recursive: true });
fs.copyFileSync(src, dest);
console.log('sync-shared: ' + src + ' -> ' + dest);
