'use strict';
// XR·LITE desktop app (Windows / Mac): runs the bridge and shows the mixer in its own window.
const { app, BrowserWindow, shell, Menu } = require('electron');
const path = require('path');

if (!app.requestSingleInstanceLock()) { app.quit(); return; }

process.env.NO_OPEN = '1';
process.env.XRLITE_CONFIG = path.join(app.getPath('userData'), 'config.json');
require('./server.js');                       // starts the bridge on port 8018

const URL = `http://127.0.0.1:${process.env.PORT || 8018}/`;
let win;

function createWindow() {
  win = new BrowserWindow({
    width: 1320, height: 860, minWidth: 420, minHeight: 560,
    backgroundColor: '#e8e7e2',
    title: 'XR·LITE',
    autoHideMenuBar: true,
    icon: path.join(__dirname, 'build', 'icon.png'),
    webPreferences: { contextIsolation: true, sandbox: true, backgroundThrottling: false }
  });
  const load = () => win.loadURL(URL).catch(() => setTimeout(load, 500));
  win.webContents.on('did-fail-load', () => setTimeout(load, 600));
  // links to other sites open in the normal browser
  win.webContents.setWindowOpenHandler(({ url }) => { shell.openExternal(url); return { action: 'deny' }; });
  load();
}

app.on('second-instance', () => { if (win) { if (win.isMinimized()) win.restore(); win.focus(); } });

app.whenReady().then(() => {
  if (process.platform === 'darwin') {
    Menu.setApplicationMenu(Menu.buildFromTemplate([
      { role: 'appMenu' }, { role: 'editMenu' }, { role: 'viewMenu' }, { role: 'windowMenu' }
    ]));
  } else {
    Menu.setApplicationMenu(null);
  }
  createWindow();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});

app.on('window-all-closed', () => app.quit());
