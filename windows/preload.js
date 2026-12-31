// 渲染进程只能通过这里暴露的接口和主进程说话（contextIsolation 开启）。
'use strict';

const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('xiaoman', {
  getState: () => ipcRenderer.invoke('get-state'),
  importLink: (link) => ipcRenderer.invoke('import-link', link),
  clearNode: () => ipcRenderer.invoke('clear-node'),
  setMode: (mode) => ipcRenderer.invoke('set-mode', mode),
  setPower: (on) => ipcRenderer.invoke('set-power', on),
  probeLatency: () => ipcRenderer.invoke('probe-latency'),
  speedtestStart: () => ipcRenderer.invoke('speedtest-start'),
  speedtestCancel: () => ipcRenderer.invoke('speedtest-cancel'),
  getLogs: () => ipcRenderer.invoke('get-logs'),
  openLogDir: () => ipcRenderer.invoke('open-log-dir'),
  onState: (callback) => {
    ipcRenderer.on('state-changed', (_event, state) => callback(state));
  },
  onSpeedProgress: (callback) => {
    ipcRenderer.on('speedtest-progress', (_event, progress) => callback(progress));
  },
});
