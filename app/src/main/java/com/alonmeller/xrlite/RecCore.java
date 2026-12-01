package com.alonmeller.xrlite;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/**
 * Pure-Java recording core: splits an interleaved multichannel buffer into one 24-bit WAV
 * per channel, and renders a stereo mixdown that follows the live fader / pan / mute values.
 */
final class RecCore {

  /** Streaming 24-bit PCM WAV writer; the header is fixed up on close. */
  static final class WavFile {
    private final FileOutputStream fos;
    private final BufferedOutputStream out;
    private final int ch, rate;
    private long bytes;

    WavFile(FileOutputStream fos, int channels, int rate) throws IOException {
      this.fos = fos;
      this.ch = channels;
      this.rate = rate;
      this.out = new BufferedOutputStream(fos, 1 << 17);
      out.write(header(0));
    }
    void write(byte[] b, int len) throws IOException { out.write(b, 0, len); bytes += len; }
    long bytes() { return bytes; }
    void close() throws IOException {
      try {
        out.flush();
        FileChannel c = fos.getChannel();
        c.position(0);
        c.write(ByteBuffer.wrap(header(bytes)));
        try { c.force(true); } catch (IOException ignored) { }
      } finally {
        fos.close();
      }
    }
    private byte[] header(long data) {
      long d = Math.min(data, 0xFFFFFFFFL - 36);
      ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
      b.put(new byte[]{'R', 'I', 'F', 'F'}).putInt((int) (36 + d)).put(new byte[]{'W', 'A', 'V', 'E'});
      b.put(new byte[]{'f', 'm', 't', ' '}).putInt(16).putShort((short) 1).putShort((short) ch)
          .putInt(rate).putInt(rate * ch * 3).putShort((short) (ch * 3)).putShort((short) 24);
      b.put(new byte[]{'d', 'a', 't', 'a'}).putInt((int) d);
      return b.array();
    }
  }

  /** Where the live mix values come from (the Bridge in the app). */
  interface MixState {
    float getFloat(String addr, float def);
    int getInt(String addr, int def);
  }

  private final MixState st;
  private final int n;
  private final WavFile[] tracks;
  private final WavFile mix;
  private byte[] tmp = new byte[0];
  private byte[] mixTmp = new byte[0];
  private final float[] gL, gR;
  private volatile boolean clipped;

  RecCore(MixState st, int channels, WavFile[] tracks, WavFile mix) {
    this.st = st;
    this.n = channels;
    this.tracks = tracks;
    this.mix = mix;
    this.gL = new float[channels];
    this.gR = new float[channels];
  }

  boolean clipped() { return clipped; }

  long totalBytes() {
    long t = mix == null ? 0 : mix.bytes();
    for (WavFile w : tracks) t += w.bytes();
    return t;
  }

  /* X‑Air fader law */
  static double f2db(double f) {
    if (f <= 0) return Double.NEGATIVE_INFINITY;
    if (f >= .5) return f * 40 - 30;
    if (f >= .25) return f * 80 - 50;
    if (f >= .0625) return f * 160 - 70;
    return f * 480 - 90;
  }
  static float lin(double db) { return db <= -89 ? 0f : (float) Math.pow(10, db / 20); }

  static String base(int c) {
    if (c < 16) return "/ch/" + (c < 9 ? "0" : "") + (c + 1);
    return "/rtn/aux";
  }

  /** Recompute per‑channel gains from the current mixer state. */
  void updateGains() {
    float main = st.getInt("/lr/mix/on", 1) == 0 ? 0f : lin(f2db(st.getFloat("/lr/mix/fader", .75f)));
    for (int c = 0; c < n; c++) {
      String b = base(c);
      float g = st.getInt(b + "/mix/on", 1) == 0 ? 0f : lin(f2db(st.getFloat(b + "/mix/fader", .75f))) * main;
      float p = st.getFloat(b + "/mix/pan", .5f);
      if (c < 16) {
        double th = p * Math.PI / 2;           // constant-power pan (-3 dB centre)
        gL[c] = (float) (g * Math.cos(th));
        gR[c] = (float) (g * Math.sin(th));
      } else if (c == 16) {                    // AUX 17 = left of the stereo pair
        gL[c] = g * Math.min(1f, 2 * (1 - p)); gR[c] = 0;
      } else if (c == 17) {                    // AUX 18 = right
        gL[c] = 0; gR[c] = g * Math.min(1f, 2 * p);
      } else { gL[c] = 0; gR[c] = 0; }
    }
  }

  private static void put24(byte[] b, int i, float v) {
    if (v > 1f) v = 1f; else if (v < -1f) v = -1f;
    int x = Math.round(v * 8388607f);
    b[i] = (byte) x; b[i + 1] = (byte) (x >> 8); b[i + 2] = (byte) (x >> 16);
  }

  /** in = interleaved samples (frames * n). */
  void process(float[] in, int frames) throws IOException {
    if (tmp.length < frames * 3) tmp = new byte[frames * 3];
    for (int c = 0; c < n; c++) {
      for (int j = 0, k = c; j < frames; j++, k += n) put24(tmp, j * 3, in[k]);
      tracks[c].write(tmp, frames * 3);
    }
    if (mix == null) return;
    updateGains();
    if (mixTmp.length < frames * 6) mixTmp = new byte[frames * 6];
    for (int j = 0; j < frames; j++) {
      float l = 0, r = 0;
      int o = j * n;
      for (int c = 0; c < n; c++) { float s = in[o + c]; l += s * gL[c]; r += s * gR[c]; }
      if (l > 1f || l < -1f || r > 1f || r < -1f) clipped = true;
      put24(mixTmp, j * 6, l);
      put24(mixTmp, j * 6 + 3, r);
    }
    mix.write(mixTmp, frames * 6);
  }

  void close() throws IOException {
    IOException first = null;
    for (WavFile w : tracks) { try { w.close(); } catch (IOException e) { if (first == null) first = e; } }
    if (mix != null) { try { mix.close(); } catch (IOException e) { if (first == null) first = e; } }
    if (first != null) throw first;
  }
}
