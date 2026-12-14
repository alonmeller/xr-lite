package com.alonmeller.xrlite;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.content.ClipData;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.IOException;
import java.io.InputStream;

public class MainActivity extends Activity {
  private static final String TAG = "XR-LITE";
  private static final int REQ_TREE = 1, REQ_MIC = 2, REQ_FILES = 3;
  private ValueCallback<Uri[]> fileCallback;
  private static final String URL = "http://127.0.0.1:" + Bridge.HTTP_PORT + "/";

  // one bridge + recorder for the whole process (survives activity re-creation)
  static Bridge bridge;
  static Recorder recorder;
  private static WifiManager.MulticastLock mlock;
  private static WifiManager.WifiLock wlock;
  private static MainActivity current;
  private static volatile boolean svcOn;

  private WebView web;

  @Override protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    current = this;
    Window w = getWindow();
    w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    w.setStatusBarColor(Color.parseColor("#e8e7e2"));
    w.setNavigationBarColor(Color.parseColor("#e8e7e2"));
    int ui = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
    if (Build.VERSION.SDK_INT >= 26) ui |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
    w.getDecorView().setSystemUiVisibility(ui);

    startBridge();

    web = new WebView(this);
    WebSettings s = web.getSettings();
    s.setJavaScriptEnabled(true);
    s.setDomStorageEnabled(true);
    s.setSupportZoom(false);
    s.setBuiltInZoomControls(false);
    s.setTextZoom(100);
    s.setMediaPlaybackRequiresUserGesture(false);
    s.setAllowContentAccess(true);
    web.setBackgroundColor(Color.parseColor("#e8e7e2"));
    web.addJavascriptInterface(new JsApi(), "XRNative");
    web.setWebViewClient(new WebViewClient() {
      @Override public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
        if (req.isForMainFrame()) v.postDelayed(new Runnable() { public void run() { web.loadUrl(URL); } }, 700);
      }
    });
    web.setWebChromeClient(new WebChromeClient() {
      // <input type=file> for the music player: pick one or many audio files
      @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        fileCallback = cb;
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
        try { startActivityForResult(Intent.createChooser(i, "XR·LITE"), REQ_FILES); }
        catch (Exception e) { fileCallback = null; return false; }
        return true;
      }
    });
    setContentView(web);
    web.loadUrl(URL);
  }

  private void startBridge() {
    if (bridge != null) return;
    final Context app = getApplicationContext();
    final SharedPreferences prefs = app.getSharedPreferences("xrlite", MODE_PRIVATE);
    bridge = new Bridge(new Bridge.Platform() {
      public InputStream openAsset(String path) throws IOException { return app.getAssets().open(path); }
      public String loadConfig() { return prefs.getString("config", null); }
      public void saveConfig(String json) { prefs.edit().putString("config", json).apply(); }
      public void log(String msg) { Log.i(TAG, msg); }
    });
    recorder = new Recorder(app, bridge, new Recorder.Listener() {
      public void onStatus(final String json) {
        boolean rec = recorder != null && recorder.isRecording();
        if (rec != svcOn) {
          svcOn = rec;
          Intent svc = new Intent(app, RecService.class);
          try {
            if (rec) { if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(svc); else app.startService(svc); }
            else app.stopService(svc);
          } catch (Exception e) { Log.w(TAG, "service", e); }
        }
        final MainActivity a = current;
        if (a != null && a.web != null) a.runOnUiThread(new Runnable() { public void run() {
          a.web.evaluateJavascript("window.xrRec&&window.xrRec(" + json + ")", null);
        }});
      }
    });
    WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
    if (wm != null) {
      mlock = wm.createMulticastLock("xr-lite");
      mlock.setReferenceCounted(false);
      mlock.acquire();
      wlock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "xr-lite");
      wlock.setReferenceCounted(false);
      wlock.acquire();
    }
    Thread t = new Thread(new Runnable() { public void run() {
      try { bridge.start(); } catch (IOException e) { Log.e(TAG, "bridge start failed", e); }
    }});
    t.start();
    try { t.join(3000); } catch (InterruptedException ignored) { }
  }

  /** Called from the page through window.XRNative */
  private final class JsApi {
    @JavascriptInterface public String recStatus() { return recorder.statusJson(); }
    @JavascriptInterface public void recStart() { runOnUiThread(new Runnable() { public void run() { startRecording(); } }); }
    @JavascriptInterface public void recStop() { recorder.stop(); }
    @JavascriptInterface public void pickFolder() { runOnUiThread(new Runnable() { public void run() { openFolderPicker(); } }); }
    @JavascriptInterface public String version() { return BuildConfig.VERSION_NAME; }
  }

  private void startRecording() {
    if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, REQ_MIC);
      else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
      return;
    }
    if (!recorder.hasFolder()) { openFolderPicker(); return; }
    recorder.start();
  }

  private void openFolderPicker() {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
    try { startActivityForResult(i, REQ_TREE); } catch (Exception e) { recorder.setError("picker"); }
  }

  @Override protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_FILES) {
      Uri[] out = null;
      if (res == RESULT_OK && data != null) {
        ClipData cd = data.getClipData();
        if (cd != null && cd.getItemCount() > 0) {
          out = new Uri[cd.getItemCount()];
          for (int k = 0; k < out.length; k++) out[k] = cd.getItemAt(k).getUri();
        } else if (data.getData() != null) {
          out = new Uri[]{data.getData()};
        }
      }
      if (fileCallback != null) fileCallback.onReceiveValue(out);
      fileCallback = null;
      return;
    }
    if (req == REQ_TREE && res == RESULT_OK && data != null && data.getData() != null) {
      Uri u = data.getData();
      try {
        getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      } catch (SecurityException ignored) { }
      recorder.setTree(u);
    }
  }

  @Override public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
    super.onRequestPermissionsResult(req, perms, results);
    if (req != REQ_MIC) return;
    boolean ok = false;
    for (int i = 0; i < perms.length; i++)
      if (Manifest.permission.RECORD_AUDIO.equals(perms[i]) && results[i] == PackageManager.PERMISSION_GRANTED) ok = true;
    if (ok) startRecording(); else recorder.setError("perm");
  }

  @Override public void onBackPressed() {
    web.evaluateJavascript("window.xrBack?window.xrBack():false", new ValueCallback<String>() {
      public void onReceiveValue(String v) {
        if (!"true".equals(v)) moveTaskToBack(true);   // keep the bridge running for other devices
      }
    });
  }

  @Override protected void onResume() {
    super.onResume();
    current = this;
    if (recorder != null) recorder.push();
  }

  @Override protected void onDestroy() {
    if (current == this) current = null;
    if (web != null) web.destroy();
    super.onDestroy();
  }
}
