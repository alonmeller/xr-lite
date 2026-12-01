package com.alonmeller.xrlite;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Multitrack recorder: reads all channels the XR18 sends over USB (up to 18) and writes one WAV per
 * channel plus a stereo mixdown to a folder the user picked (USB stick / drive / phone storage).
 */
final class Recorder {

  interface Listener { void onStatus(String json); }

  private final Context ctx;
  private final Bridge bridge;
  private final Listener listener;
  private final SharedPreferences prefs;

  private volatile boolean recording;
  private volatile String error;
  private volatile long startMs;
  private volatile int channels;
  private volatile String device;
  private volatile String lastFolder;
  private volatile long bytes;
  private volatile boolean clipped;

  Recorder(Context ctx, Bridge bridge, Listener listener) {
    this.ctx = ctx.getApplicationContext();
    this.bridge = bridge;
    this.listener = listener;
    this.prefs = this.ctx.getSharedPreferences("xrlite", Context.MODE_PRIVATE);
  }

  boolean isRecording() { return recording; }
  boolean hasFolder() { return prefs.getString("tree", null) != null; }

  void setTree(Uri uri) {
    prefs.edit().putString("tree", uri.toString()).apply();
    error = null;
    push();
  }

  void setError(String e) { error = e; push(); }

  private String folderLabel() {
    String t = prefs.getString("tree", null);
    if (t == null) return null;
    try {
      String id = DocumentsContract.getTreeDocumentId(Uri.parse(t)); // e.g. "1A2B-3C4D:Recordings" or "primary:Music"
      int c = id.indexOf(':');
      String vol = c > 0 ? id.substring(0, c) : id;
      String path = c > 0 ? id.substring(c + 1) : "";
      String volName = "primary".equals(vol) ? "Phone" : "USB " + vol;
      return path.length() > 0 ? volName + " / " + path : volName;
    } catch (Exception e) { return "?"; }
  }

  static AudioDeviceInfo findUsb(Context ctx) {
    AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    if (am == null) return null;
    for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
      int t = d.getType();
      if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) return d;
    }
    return null;
  }

  private static int maxChannels(AudioDeviceInfo d) {
    int m = 0;
    for (int c : d.getChannelCounts()) m = Math.max(m, c);
    for (int mask : d.getChannelIndexMasks()) m = Math.max(m, Integer.bitCount(mask));
    return m;
  }

  String statusJson() {
    Map<String, Object> o = new LinkedHashMap<String, Object>();
    AudioDeviceInfo d = recording ? null : findUsb(ctx);
    o.put("recording", recording);
    o.put("seconds", recording ? (System.currentTimeMillis() - startMs) / 1000 : 0);
    o.put("channels", recording ? channels : (d != null ? Math.min(18, maxChannels(d)) : 0));
    o.put("device", recording ? device : (d != null ? String.valueOf(d.getProductName()) : null));
    o.put("folder", folderLabel());
    o.put("error", error);
    o.put("last", lastFolder);
    o.put("mb", bytes / (1024 * 1024));
    o.put("clipped", clipped);
    return Json.str(o);
  }

  void push() { if (listener != null) listener.onStatus(statusJson()); }

  synchronized void start() {
    if (recording) return;
    error = null;
    clipped = false;
    final AudioDeviceInfo d = findUsb(ctx);
    if (d == null) { error = "nousb"; push(); return; }
    if (!hasFolder()) { error = "nofolder"; push(); return; }
    recording = true;
    startMs = System.currentTimeMillis();
    Thread t = new Thread(new Runnable() { public void run() { record(d); } }, "xr-rec");
    t.setPriority(Thread.MAX_PRIORITY);
    t.start();
    push();
  }

  void stop() { recording = false; }

  private static boolean contains(int[] a, int v) { for (int x : a) if (x == v) return true; return false; }

  private AudioRecord open(AudioDeviceInfo d, int rate, int n, int enc) {
    int[] sources = {MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
    for (int src : sources) {
      AudioRecord r = null;
      try {
        AudioFormat f = new AudioFormat.Builder()
            .setEncoding(enc)
            .setSampleRate(rate)
            .setChannelIndexMask((1 << n) - 1)
            .build();
        int bps = enc == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
        r = new AudioRecord.Builder()
            .setAudioSource(src)
            .setAudioFormat(f)
            .setBufferSizeInBytes(rate * n * bps / 2)   // 500 ms
            .build();
        if (r.getState() == AudioRecord.STATE_INITIALIZED && r.getChannelCount() == n) {
          r.setPreferredDevice(d);
          return r;
        }
        r.release();
      } catch (Exception e) {
        if (r != null) r.release();
      }
    }
    return null;
  }

  private void record(AudioDeviceInfo d) {
    AudioRecord ar = null;
    RecCore core = null;
    List<ParcelFileDescriptor> pfds = new ArrayList<ParcelFileDescriptor>();
    try {
      int[] rates = d.getSampleRates();
      int rate = rates.length == 0 || contains(rates, 48000) ? 48000 : contains(rates, 44100) ? 44100 : rates[0];
      int max = maxChannels(d);
      int want = Math.min(18, max > 0 ? max : 18);
      int[] tryCounts = {want, 18, 16, 12, 10, 8, 6, 4, 2};
      int enc = AudioFormat.ENCODING_PCM_FLOAT;
      int n = 0;
      outer:
      for (int c : tryCounts) {
        if (c > want) continue;
        for (int e : new int[]{AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT}) {
          ar = open(d, rate, c, e);
          if (ar != null) { n = c; enc = e; break outer; }
        }
      }
      if (ar == null) { error = "open"; return; }
      channels = n;
      device = String.valueOf(d.getProductName());

      // folder + files
      ContentResolver cr = ctx.getContentResolver();
      Uri tree = Uri.parse(prefs.getString("tree", ""));
      Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
      String folder = "XR-LITE " + new SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(new Date());
      Uri dir = DocumentsContract.createDocument(cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, folder);
      if (dir == null) { error = "folder"; return; }
      RecCore.WavFile[] tracks = new RecCore.WavFile[n];
      for (int c = 0; c < n; c++) tracks[c] = wav(cr, dir, trackName(c), 1, rate, pfds);
      RecCore.WavFile mix = wav(cr, dir, "00 MIX", 2, rate, pfds);
      core = new RecCore(bridge, n, tracks, mix);
      lastFolder = folder;

      int frames = rate / 20; // 50 ms blocks
      float[] fbuf = new float[frames * n];
      short[] sbuf = enc == AudioFormat.ENCODING_PCM_16BIT ? new short[frames * n] : null;
      ar.startRecording();
      startMs = System.currentTimeMillis();
      push();
      long lastPush = 0;
      while (recording) {
        int got;
        if (sbuf == null) {
          got = ar.read(fbuf, 0, fbuf.length, AudioRecord.READ_BLOCKING);
        } else {
          got = ar.read(sbuf, 0, sbuf.length, AudioRecord.READ_BLOCKING);
          for (int i = 0; i < Math.max(0, got); i++) fbuf[i] = sbuf[i] / 32768f;
        }
        if (got < 0) { error = "read:" + got; break; }
        int fr = got / n;
        if (fr > 0) core.process(fbuf, fr);
        long now = System.currentTimeMillis();
        if (now - lastPush > 1000) {
          lastPush = now;
          bytes = core.totalBytes();
          clipped = core.clipped();
          push();
        }
      }
    } catch (Exception e) {
      error = "io:" + e.getMessage();
    } finally {
      if (ar != null) {
        try { ar.stop(); } catch (Exception ignored) { }
        ar.release();
      }
      if (core != null) {
        try { core.close(); } catch (Exception e) { if (error == null) error = "io:" + e.getMessage(); }
        bytes = core.totalBytes();
      }
      for (ParcelFileDescriptor p : pfds) { try { p.close(); } catch (Exception ignored) { } }
      recording = false;
      push();
    }
  }

  private String trackName(int c) {
    if (c == 16) return "17 AUX L";
    if (c == 17) return "18 AUX R";
    String num = (c < 9 ? "0" : "") + (c + 1);
    String name = bridge.getString(RecCore.base(c) + "/config/name", "CH " + num);
    name = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    return num + " " + name;
  }

  private static RecCore.WavFile wav(ContentResolver cr, Uri dir, String name, int ch, int rate, List<ParcelFileDescriptor> pfds) throws Exception {
    Uri f = DocumentsContract.createDocument(cr, dir, "audio/x-wav", name + ".wav");
    if (f == null) throw new java.io.IOException("cannot create " + name);
    ParcelFileDescriptor pfd = cr.openFileDescriptor(f, "rw");
    if (pfd == null) throw new java.io.IOException("cannot open " + name);
    pfds.add(pfd);
    return new RecCore.WavFile(new FileOutputStream(pfd.getFileDescriptor()), ch, rate);
  }
}
